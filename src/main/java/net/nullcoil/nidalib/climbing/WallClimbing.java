package net.nullcoil.nidalib.climbing;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

/**
 * Climbing for one mob that can climb (see {@link WallClimbers}): the Minecraft side of it.
 * How it climbs is {@link ClimbBody}; this class connects that to the mob (its synced data,
 * blocks, navigation and head), draws it, and gives other code one place to ask.
 *
 * <p><b>Synced state:</b> the face it's on ({@link #getSurface}: {@code DOWN} floor,
 * {@code NORTH} a wall to its north, {@code UP} a ceiling), its up ({@link #getUp}: smooth, so
 * it rounds edges and leans on uneven ground), and how its {@link OrientedBox} is turned. Its
 * yaw is measured in the frame of its face, leaned onto its up ({@link #frame}).
 */
public class WallClimbing implements ClimbActor {
    /** Suffocation: its box is sampled at this many points per side. */
    private static final int SUFFOCATION_SAMPLES = 8;
    /** Client: share of the way the drawn rotation turns toward the real one each tick. */
    private static final double RENDER_TURN = 0.5;

    /** Head: degrees per tick it turns toward what it's looking at (vanilla's default). */
    private static final float HEAD_TURN = 10.0F;
    /** Head: ticks it keeps looking at the last look target after goals stop asking (goals tick every other tick). */
    private static final int LOOK_HOLD = 3;

    /** The synced values Nidalib defines on every mob for climbing. */
    public record SyncedData(EntityDataAccessor<Byte> surface,
                             EntityDataAccessor<Float> normalX, EntityDataAccessor<Float> normalY, EntityDataAccessor<Float> normalZ,
                             EntityDataAccessor<Float> rotX, EntityDataAccessor<Float> rotY, EntityDataAccessor<Float> rotZ, EntityDataAccessor<Float> rotW) {
    }

    private final Mob mob;
    private final SyncedData data;
    private final ClimbBody body;

    // Server: head
    private boolean headInitialized;
    private float headYaw;
    private float headPitch;
    private int lookHold;
    private double lookX, lookY, lookZ;

    // Client: the drawn rotation (whole: frame and yaw), eased toward the real one
    private boolean initialized;
    private Quat renderRotation = Quat.IDENTITY;
    private Quat prevRenderRotation = Quat.IDENTITY;
    private Vec3 renderOffset = Vec3.ZERO;
    private Vec3 prevRenderOffset = Vec3.ZERO;

    /** Made by Nidalib for each mob that can climb; get it with {@link #get}. */
    public WallClimbing(Mob mob, SyncedData data) {
        this.mob = mob;
        this.data = data;
        this.body = new ClimbBody(this);
    }

    /** The climbing state of this entity, or null if it can't climb. */
    public static @Nullable WallClimbing get(Entity entity) {
        return entity instanceof WallClimbingHolder holder ? holder.nidalib$getWallClimbing() : null;
    }

    /** The settings it climbs with right now. */
    public ClimbSettings getSettings() {
        ClimbSettings settings = WallClimbers.get(this.mob);
        return settings != null ? settings : ClimbSettings.WALLS;
    }

    /** How it climbs (server logic, and its box on both sides). */
    public ClimbBody body() {
        return this.body;
    }

    /** The smallest its box ever gets on any axis: the smaller of its width and height. */
    public static double climbBoxSize(Entity entity) {
        return Math.min(entity.getBbWidth(), entity.getBbHeight());
    }

    // ---------------------------------------------------------------- state

    /** The face it's on ({@code DOWN} = floor). */
    public Direction getSurface() {
        // The box is first made inside Entity's constructor, before synced data exists
        SynchedEntityData d = this.mob.getEntityData();
        return d != null ? Direction.from3DDataValue(d.get(this.data.surface()) & 7) : Direction.DOWN;
    }

    /** Whether this is one of the synced values that shape its box. */
    public boolean isSurfaceData(EntityDataAccessor<?> accessor) {
        return accessor == this.data.surface() || accessor == this.data.rotX() || accessor == this.data.rotY()
                || accessor == this.data.rotZ() || accessor == this.data.rotW();
    }

    /** On a wall or ceiling, or (server) climbing onto one. */
    public boolean isClimbing() {
        return this.body.isClimbing() || this.getSurface() != Direction.DOWN;
    }

    public boolean isOnCeiling() {
        return this.getSurface() == Direction.UP;
    }

    /** Server: whether it's actually in reach of its surface this tick (false while swinging round an edge). */
    public boolean isTouching() {
        return this.body.isTouching();
    }

    /** Its up (unit, synced): away from what it's standing on, leaned with the ground and round edges. */
    public Vec3 getUp() {
        return this.normal();
    }

    /** Its yaw frame: its face, leaned onto its up. */
    public Quat frame() {
        return this.body.frame();
    }

    /** Lets go: back to walking with gravity, and no grabbing anything for this many ticks (e.g. dropping on a player). */
    public void detach(int noGrabTicks) {
        this.body.detach(noGrabTicks);
    }

    /** Loading: put it back as it was saved (no moving). */
    public void restore(Direction surface, @Nullable Vec3 normal, @Nullable Quat rotation) {
        if (surface != Direction.DOWN && !this.getSettings().canClimbOn(surface)) {
            surface = Direction.DOWN;
            normal = null;
        }
        this.setSurface(surface);
        this.setNormal(normal != null && normal.lengthSqr() > 1.0E-6 ? normal.normalize() : ClimbFrame.up(surface));
        if (rotation != null) this.setBoxRotation(rotation.normalize());
        this.body.restore();
    }

    // ---------------------------------------------------------------- box

    /** Whether its box is the oriented one yet (not while it's being constructed, before synced data exists). */
    public boolean hasOrientedBox() {
        return this.mob.getEntityData() != null;
    }

    /** Its oriented box with its feet (the bottom centre of the box around it) at {@code pos}. */
    public OrientedBox getOrientedBox(Vec3 pos) {
        return this.body.box(pos);
    }

    /** Size of the axis-aligned box around its oriented box right now. */
    public Vec3 getExtents() {
        return this.body.extents();
    }

    /** The axis-aligned box around its oriented box at this position. */
    public AABB makeBoundingBox(Vec3 pos) {
        return this.body.boundingBox(pos);
    }

    /** Replaces vanilla's {@code Entity.collide} (see {@link ClimbBody#collide}). */
    public Vec3 collide(Vec3 movement) {
        return this.body.collide(movement);
    }

    /** Where its eyes are when it stands at {@code pos} (inside its box, out along its up). */
    public Vec3 getEyePosition(Vec3 pos) {
        return this.body.eyePosition(pos, this.mob.getEyeHeight());
    }

    /**
     * Replaces vanilla's suffocation check: it suffocates once more than
     * {@link ClimbSettings#suffocationFill} of its box's volume is inside suffocating blocks.
     */
    public boolean isSuffocating() {
        OrientedBox box = this.getOrientedBox(this.mob.position());
        AABB area = box.enclosing();
        Level level = this.mob.level();
        List<AABB> solids = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(BlockPos.containing(area.minX, area.minY, area.minZ), BlockPos.containing(area.maxX, area.maxY, area.maxZ))) {
            BlockState state = level.getBlockState(pos);
            if (state.isAir() || !state.isSuffocating(level, pos)) continue;
            for (AABB part : state.getCollisionShape(level, pos).toAabbs()) {
                solids.add(part.move(pos.getX(), pos.getY(), pos.getZ()));
            }
        }
        if (solids.isEmpty()) return false;
        return box.fillFraction(solids, SUFFOCATION_SAMPLES) > this.getSettings().suffocationFill();
    }

    // ---------------------------------------------------------------- server

    /**
     * Server, every tick, before it moves (the {@link WallClimberMoveControl} calls this).
     *
     * @param want       where it wants to go, relative to its position, or null if it isn't moving
     * @param wantedFace the face its path wants it on next, or null
     * @param leapStep   whether the path's step to its next spot is a leap
     */
    public void serverTick(@Nullable Vec3 want, @Nullable Direction wantedFace, boolean leapStep) {
        this.body.tick(want, wantedFace, leapStep);
    }

    /** Same, with no leap step. */
    public void serverTick(@Nullable Vec3 want, @Nullable Direction wantedFace) {
        this.serverTick(want, wantedFace, false);
    }

    /** Server: in the air on a leap. */
    public boolean isLeaping() {
        return this.body.isLeaping();
    }

    /**
     * Server, after its look control ran: vanilla aims the head in world space, which is
     * meaningless on a wall. Re-aim it in its frame instead, turning at vanilla's rate.
     *
     * <p>The head is kept here rather than read back from the mob, because vanilla's look control
     * has already turned it toward a world-space angle this tick. The look target is held for a
     * few ticks: goals like {@code LookAtPlayerGoal} only tick every other tick.
     */
    public void alignHead() {
        if (this.getSurface() == Direction.DOWN) {
            this.headInitialized = false;
            this.lookHold = 0;
            return;
        }

        var look = this.mob.getLookControl();
        if (look.isLookingAtTarget()) {
            this.lookHold = LOOK_HOLD;
            this.lookX = look.getWantedX();
            this.lookY = look.getWantedY();
            this.lookZ = look.getWantedZ();
        } else if (this.lookHold > 0) {
            this.lookHold--;
        }

        float body = this.mob.yBodyRot;
        if (!this.headInitialized) {
            this.headInitialized = true;
            this.headYaw = body;
            this.headPitch = 0.0F;
        }

        float targetYaw = body;
        float targetPitch = 0.0F;
        if (this.lookHold > 0) {
            Vec3 eye = this.getEyePosition(this.mob.position());
            Vec3 local = this.frame().transformInverse(new Vec3(this.lookX - eye.x, this.lookY - eye.y, this.lookZ - eye.z));
            double horizontal = Math.sqrt(local.x * local.x + local.z * local.z);
            if (horizontal > 1.0E-4) {
                targetYaw = (float) (Mth.atan2(local.z, local.x) * Mth.RAD_TO_DEG) - 90.0F;
                float maxPitch = this.mob.getMaxHeadXRot();
                targetPitch = Mth.clamp((float) (-Mth.atan2(local.y, horizontal) * Mth.RAD_TO_DEG), -maxPitch, maxPitch);
            }
        }

        float maxYaw = this.mob.getMaxHeadYRot();
        float yaw = this.headYaw + Mth.clamp(Mth.wrapDegrees(targetYaw - this.headYaw), -HEAD_TURN, HEAD_TURN);
        this.headYaw = body + Mth.clamp(Mth.wrapDegrees(yaw - body), -maxYaw, maxYaw);
        this.headPitch += Mth.clamp(targetPitch - this.headPitch, -HEAD_TURN, HEAD_TURN);

        this.mob.setYHeadRot(this.headYaw);
        this.mob.setXRot(this.headPitch);
    }

    // ---------------------------------------------------------------- client

    /**
     * Client, every tick: eases the drawn rotation toward the real one (its frame, then its body
     * yaw) and centres the model in its box. The whole rotation is eased, yaw included, so a
     * change of face (which re-measures the yaw in the new frame) doesn't show as a spin.
     */
    public void clientTick() {
        Quat target = ClimbFrame.withYaw(this.frame(), this.mob.yBodyRot);
        boolean first = !this.initialized;
        if (first) {
            this.initialized = true;
            this.renderRotation = target;
        }
        this.prevRenderRotation = this.renderRotation;
        this.prevRenderOffset = this.renderOffset;
        this.renderRotation = this.renderRotation.slerp(target, RENDER_TURN);

        // Model's middle (half its height along its up) on the middle of its box
        Vec3 e = this.getExtents();
        Vec3 middle = this.renderRotation.transform(new Vec3(0.0, this.mob.getBbHeight() / 2.0, 0.0));
        this.renderOffset = new Vec3(0.0, e.y / 2, 0.0).subtract(middle);
        if (first) this.prevRenderOffset = this.renderOffset;
    }

    /** Client: whether the model is drawn turned at all. */
    public boolean hasRenderRotation() {
        return this.initialized;
    }

    /**
     * Client: the model's rotation and feet position this frame. The rotation is applied before
     * vanilla's {@code 180 - bodyRot} yaw, and already undoes it: the model ends up turned by the
     * eased whole rotation, whatever vanilla's interpolated yaw is.
     *
     * @param bodyRot the body yaw vanilla is about to apply (degrees)
     */
    public void getRenderPose(float partialTick, float bodyRot, Quaternionf rotDest, Vector3f offsetDest) {
        Quat q = this.prevRenderRotation.slerp(this.renderRotation, partialTick).mul(Quat.rotationY(Math.toRadians(bodyRot)));
        rotDest.set((float) q.x(), (float) q.y(), (float) q.z(), (float) q.w());
        Vec3 o = this.prevRenderOffset.add(this.renderOffset.subtract(this.prevRenderOffset).scale(partialTick));
        offsetDest.set((float) o.x, (float) o.y, (float) o.z);
    }

    // ---------------------------------------------------------------- ClimbActor (for ClimbBody)

    @Override
    public Vec3 position() {
        return this.mob.position();
    }

    @Override
    public void setPosition(Vec3 pos) {
        this.mob.setPos(pos);
    }

    @Override
    public Vec3 velocity() {
        return this.mob.getDeltaMovement();
    }

    @Override
    public void setVelocity(Vec3 velocity) {
        this.mob.setDeltaMovement(velocity);
    }

    @Override
    public double width() {
        return this.mob.getBbWidth();
    }

    @Override
    public double height() {
        return this.mob.getBbHeight();
    }

    @Override
    public boolean onGround() {
        return this.mob.onGround();
    }

    @Override
    public float stepHeight() {
        return this.mob.maxUpStep();
    }

    @Override
    public double jumpStrength() {
        return this.mob.getAttributeValue(Attributes.JUMP_STRENGTH);
    }

    @Override
    public float yaw() {
        return this.mob.getYRot();
    }

    @Override
    public float bodyYaw() {
        return this.mob.yBodyRot;
    }

    @Override
    public void setYaw(float yaw, boolean head) {
        this.mob.setYRot(yaw);
        this.mob.setYBodyRot(yaw);
        if (head) {
            this.mob.setYHeadRot(yaw);
            this.headInitialized = false;
        }
    }

    @Override
    public Direction surface() {
        return this.getSurface();
    }

    @Override
    public void setSurface(Direction surface) {
        this.mob.getEntityData().set(this.data.surface(), (byte) surface.get3DDataValue());
    }

    @Override
    public Vec3 normal() {
        SynchedEntityData d = this.mob.getEntityData();
        if (d == null) return new Vec3(0.0, 1.0, 0.0);
        Vec3 n = new Vec3(d.get(this.data.normalX()), d.get(this.data.normalY()), d.get(this.data.normalZ()));
        return n.lengthSqr() > 1.0E-6 ? n.normalize() : ClimbFrame.up(this.getSurface());
    }

    @Override
    public void setNormal(Vec3 normal) {
        SynchedEntityData d = this.mob.getEntityData();
        d.set(this.data.normalX(), (float) normal.x);
        d.set(this.data.normalY(), (float) normal.y);
        d.set(this.data.normalZ(), (float) normal.z);
    }

    @Override
    public Quat boxRotation() {
        SynchedEntityData d = this.mob.getEntityData();
        if (d == null) return Quat.IDENTITY;
        Quat q = new Quat(d.get(this.data.rotX()), d.get(this.data.rotY()), d.get(this.data.rotZ()), d.get(this.data.rotW()));
        return q.dot(q) > 1.0E-6 ? q.normalize() : Quat.IDENTITY;
    }

    @Override
    public void setBoxRotation(Quat rotation) {
        SynchedEntityData d = this.mob.getEntityData();
        d.set(this.data.rotX(), (float) rotation.x());
        d.set(this.data.rotY(), (float) rotation.y());
        d.set(this.data.rotZ(), (float) rotation.z());
        d.set(this.data.rotW(), (float) rotation.w());
    }

    @Override
    public ClimbSettings settings() {
        return this.getSettings();
    }

    @Override
    public List<AABB> blockBoxes(AABB area) {
        List<AABB> boxes = new ArrayList<>();
        for (VoxelShape shape : this.mob.level().getBlockCollisions(this.mob, area)) boxes.addAll(shape.toAabbs());
        return boxes;
    }

    @Override
    public List<AABB> entityBoxes(AABB area) {
        List<AABB> boxes = new ArrayList<>();
        for (VoxelShape shape : this.mob.level().getEntityCollisions(this.mob, area)) boxes.addAll(shape.toAabbs());
        return boxes;
    }

    @Override
    public void resetFallDistance() {
        this.mob.resetFallDistance();
    }

    @Override
    public void stopNavigation() {
        this.mob.getNavigation().stop();
    }
}
