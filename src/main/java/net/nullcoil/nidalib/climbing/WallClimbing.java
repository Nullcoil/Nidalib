package net.nullcoil.nidalib.climbing;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * Climbing state for one mob that can climb (see {@link WallClimbers}): which block face it's standing on (synced to
 * clients), how it picks a new one, its oriented box, and (client side) the smoothed, tilted model rotation.
 *
 * <p>The "surface" is the direction from the mob to the face it stands on: {@code DOWN} is the
 * floor (normal walking), {@code NORTH} a wall to its north, {@code UP} a ceiling.
 *
 * <p><b>Oriented box.</b> It collides, gets hit and suffocates with an {@link OrientedBox}: its
 * normal box (width × height × width) turned the way its model is drawn: onto its surface,
 * leaned with the ground under it, and (if {@link ClimbSettings#turnBox}) turned to face its way.
 * That turn is synced to clients, so both sides collide the same. {@code getBoundingBox()} is the
 * smallest axis-aligned box around it, which vanilla keeps for everything cheap.
 *
 * <p>The box turns toward the model's rotation every tick, at most {@link #BOX_TURN} degrees,
 * keeping the side against its surface where it is. A turn that would swing it into a block is
 * pushed back out (a little) or, failing that, made smaller; one that can't be made at all waits.
 * So the box never turns into a block, and the model is free to lead it.
 *
 * <p>Its yaw ({@code yRot}, {@code yBodyRot}, {@code yHeadRot}) is measured in the surface's own
 * frame while it's climbing: the renderer first turns the model so its feet face the surface,
 * then applies yaw as usual. {@link #localYaw} and {@link #forward} convert between the two.
 */
public class WallClimbing {
    /** How far from a face it can be and still grab it. */
    private static final double REACH = 0.3;
    /** How directly it has to be heading into another face to step onto it (cosine). */
    private static final double STEP_ONTO = 0.5;
    /** Ticks it keeps holding on after losing its face, while following a path (edges, outer corners). */
    private static final int HOLD_PATHING = 10;
    /** Same, while idle. */
    private static final int HOLD_IDLE = 2;
    /** It has to get this far (squared, so half a block) from where it started trying, or it's making no progress. */
    private static final double STUCK_PROGRESS_SQR = 0.25;
    /** After letting go because it was stuck, it can't grab anything for this long, so it actually drops. */
    private static final int STUCK_NO_GRAB = 30;
    /** Share of the way the model turns toward its target rotation each tick (client). */
    private static final float TURN = 0.35F;

    /** Box: most it turns per tick (degrees). */
    private static final float BOX_TURN = 30.0F;
    /** Box: shares of a turn tried, biggest first, when the whole turn doesn't fit. */
    private static final float[] BOX_TURN_TRIES = {1.0F, 0.5F, 0.25F};
    /** Box: turns smaller than this (1 - |cos half angle|) aren't worth a resync. */
    private static final float BOX_TURN_EPSILON = 1.0E-6F;
    /** Box: furthest it gets pushed to make room for a turn (blocks). */
    private static final double BOX_MAX_PUSH = 0.3;
    /** Suffocation: its box is sampled at this many points per side. */
    private static final int SUFFOCATION_SAMPLES = 8;

    /** Head: degrees per tick it turns toward what it's looking at (vanilla's default). */
    private static final float HEAD_TURN = 10.0F;
    /** Head: ticks it keeps looking at the last look target after goals stop asking (goals tick every other tick). */
    private static final int LOOK_HOLD = 3;

    /** Tilt: samples sit this share of its width out from its middle, on both sides. */
    private static final double TILT_SPREAD = 0.45;
    /** Tilt: a sample with nothing under it within this far below its feet counts as a drop this deep. */
    private static final double TILT_DROP = 1.0;
    /** Tilt: most it leans away from the face it's on. */
    private static final double MAX_TILT = Math.toRadians(45.0);

    private final Mob mob;
    private final EntityDataAccessor<Byte> surfaceData;
    private final EntityDataAccessor<Float> rotX, rotY, rotZ, rotW;

    // Server
    private boolean touching = true;
    private int lostTicks;
    private int grabCooldown;
    private @Nullable Vec3 stuckAnchor;
    private int stuckTime;
    private boolean headInitialized;
    private float headYaw;
    private float headPitch;
    private int lookHold;
    private double lookX, lookY, lookZ;

    // Client
    private boolean initialized;
    private final Quaternionf rotation = new Quaternionf();
    private final Quaternionf prevRotation = new Quaternionf();
    private final Vector3f offset = new Vector3f();
    private final Vector3f prevOffset = new Vector3f();

    /** Made by Nidalib for each mob that can climb; get it with {@link #get}. */
    public WallClimbing(Mob mob, EntityDataAccessor<Byte> surfaceData,
                        EntityDataAccessor<Float> rotX, EntityDataAccessor<Float> rotY,
                        EntityDataAccessor<Float> rotZ, EntityDataAccessor<Float> rotW) {
        this.mob = mob;
        this.surfaceData = surfaceData;
        this.rotX = rotX;
        this.rotY = rotY;
        this.rotZ = rotZ;
        this.rotW = rotW;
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

    /** The smallest its box ever gets on any axis: the smaller of its width and height (any turn of its box is at least this wide). */
    public static double climbBoxSize(Entity entity) {
        return Math.min(entity.getBbWidth(), entity.getBbHeight());
    }

    // ---------------------------------------------------------------- state

    /** The face it's standing on ({@code DOWN} = floor). */
    public Direction getSurface() {
        // The box is first made inside Entity's constructor, before synced data exists
        SynchedEntityData entityData = this.mob.getEntityData();
        return entityData != null ? Direction.from3DDataValue(entityData.get(this.surfaceData) & 7) : Direction.DOWN;
    }

    /** Whether this is one of the synced values that shape its box (surface or box rotation). */
    public boolean isSurfaceData(EntityDataAccessor<?> accessor) {
        return accessor == this.surfaceData || accessor == this.rotX || accessor == this.rotY || accessor == this.rotZ || accessor == this.rotW;
    }

    /** On a wall or ceiling (not the floor). */
    public boolean isClimbing() {
        return this.getSurface() != Direction.DOWN;
    }

    public boolean isOnCeiling() {
        return this.getSurface() == Direction.UP;
    }

    /** Server: whether it's actually touching its surface this tick (false while holding on past an edge). */
    public boolean isTouching() {
        return this.touching;
    }

    /** Unit vector pointing away from its surface: its "up". */
    public Vec3 getUp() {
        Direction s = this.getSurface();
        return new Vec3(-s.getStepX(), -s.getStepY(), -s.getStepZ());
    }

    /** Lets go: back to the floor with gravity, and no grabbing anything for this many ticks (e.g. dropping on a player). */
    public void detach(int noGrabTicks) {
        this.grabCooldown = Math.max(this.grabCooldown, noGrabTicks);
        this.setSurface(Direction.DOWN);
    }

    // ---------------------------------------------------------------- box

    /** Whether its box is the oriented one yet (not while it's being constructed, before synced data exists). */
    public boolean hasOrientedBox() {
        return this.mob.getEntityData() != null;
    }

    /** How its box is turned right now (synced). Unturned, it's vanilla's box. */
    public Quaternionf getBoxRotation() {
        SynchedEntityData d = this.mob.getEntityData();
        if (d == null) return new Quaternionf();
        float x = d.get(this.rotX), y = d.get(this.rotY), z = d.get(this.rotZ), w = d.get(this.rotW);
        if (x * x + y * y + z * z + w * w < 1.0E-6F) return new Quaternionf();
        return new Quaternionf(x, y, z, w).normalize();
    }

    private void setBoxRotation(Quaternionf q) {
        SynchedEntityData d = this.mob.getEntityData();
        d.set(this.rotX, q.x);
        d.set(this.rotY, q.y);
        d.set(this.rotZ, q.z);
        d.set(this.rotW, q.w);
    }

    /** Its box's own x, y, z directions in the world for this rotation. */
    private static Vec3[] axesOf(Quaternionf q) {
        Vector3f x = q.transform(new Vector3f(1.0F, 0.0F, 0.0F));
        Vector3f y = q.transform(new Vector3f(0.0F, 1.0F, 0.0F));
        Vector3f z = q.transform(new Vector3f(0.0F, 0.0F, 1.0F));
        return new Vec3[]{new Vec3(x.x, x.y, x.z), new Vec3(y.x, y.y, y.z), new Vec3(z.x, z.y, z.z)};
    }

    /** Its oriented box with its feet (the bottom centre of the box around it) at {@code pos}. */
    public OrientedBox getOrientedBox(Vec3 pos) {
        return this.orientedBoxAt(pos, axesOf(this.getBoxRotation()));
    }

    private OrientedBox orientedBoxAt(Vec3 pos, Vec3[] axes) {
        double hw = this.mob.getBbWidth() / 2, hh = this.mob.getBbHeight() / 2;
        Vec3 r = OrientedBox.enclosingHalf(axes, hw, hh, hw);
        return new OrientedBox(pos.add(0.0, r.y, 0.0), axes, hw, hh, hw);
    }

    /** Size of the axis-aligned box around its oriented box right now. */
    public Vec3 getExtents() {
        double hw = this.mob.getBbWidth() / 2, hh = this.mob.getBbHeight() / 2;
        return OrientedBox.enclosingHalf(axesOf(this.getBoxRotation()), hw, hh, hw).scale(2.0);
    }

    /** The axis-aligned box around its oriented box at this position (bottom centre, as always). */
    public AABB makeBoundingBox(Vec3 pos) {
        Vec3 e = this.getExtents();
        return new AABB(pos.x - e.x / 2, pos.y, pos.z - e.z / 2, pos.x + e.x / 2, pos.y + e.y, pos.z + e.z / 2);
    }

    /** How the model is turned (before vanilla's yaw): onto its surface, then leaned to {@code normal}. */
    private static Quaternionf modelRotation(Direction surface, Vec3 up, Vec3 normal, Quaternionf dest) {
        return dest.rotationTo((float) up.x, (float) up.y, (float) up.z, (float) normal.x, (float) normal.y, (float) normal.z)
                .mul(surfaceRotation(surface, new Quaternionf()));
    }

    /**
     * Where its box is heading: the model's whole rotation (onto its surface, leaned with the
     * ground, then the body's yaw, which the renderer adds on top), so box and model match.
     */
    private Quaternionf targetBoxRotation() {
        Direction s = this.getSurface();
        Quaternionf q = modelRotation(s, this.getUp(), this.groundNormal(s), new Quaternionf());
        if (this.getSettings().turnBox()) q.mul(new Quaternionf().rotationY(-this.mob.yBodyRot * Mth.DEG_TO_RAD));
        return q;
    }

    /**
     * Server, every tick: turns its box toward {@link #targetBoxRotation}, at most
     * {@link #BOX_TURN} degrees. If the whole turn doesn't fit, it tries half, then a quarter;
     * if none fits, the box waits (the model still turns, so it can lead the box for a moment).
     */
    private void turnBox() {
        Quaternionf current = this.getBoxRotation();
        Quaternionf target = nearestSame(current, this.targetBoxRotation());
        float dot = Math.abs(current.x * target.x + current.y * target.y + current.z * target.z + current.w * target.w);
        if (dot > 1.0F - BOX_TURN_EPSILON) return;

        float angle = 2.0F * (float) Math.acos(Math.min(dot, 1.0F)) * Mth.RAD_TO_DEG;
        float step = Math.min(1.0F, BOX_TURN / angle);
        for (float share : BOX_TURN_TRIES) {
            Quaternionf q = new Quaternionf(current).slerp(target, step * share).normalize();
            Vec3 pos = this.placeTurned(q);
            if (pos != null) {
                this.setBoxRotation(q);
                this.mob.setPos(pos);
                return;
            }
        }
    }

    /**
     * Its box is square across (width × height × width), so it's the same box after a quarter
     * turn about its own up, or turned end over end: of the 8 rotations that give the box
     * {@code target} gives, the one nearest {@code current}. So turning round, or going from
     * floor to ceiling, doesn't swing the box at all.
     */
    private static Quaternionf nearestSame(Quaternionf current, Quaternionf target) {
        Quaternionf best = target;
        float bestDot = -1.0F;
        for (int flip = 0; flip < 2; flip++) {
            for (int quarter = 0; quarter < 4; quarter++) {
                Quaternionf q = new Quaternionf(target).mul(new Quaternionf().rotationX(flip * Mth.PI)).mul(new Quaternionf().rotationY(quarter * Mth.HALF_PI));
                float dot = Math.abs(current.x * q.x + current.y * q.y + current.z * q.z + current.w * q.w);
                if (dot > bestDot) {
                    best = q;
                    bestDot = dot;
                }
            }
        }
        return best;
    }

    /**
     * Where its feet go if its box turns to {@code q}: the side against its surface stays where
     * it is, the rest stays centred; then, if that's in a block, pushed out (no further than
     * {@link #BOX_MAX_PUSH}). Null if it doesn't fit.
     */
    private @Nullable Vec3 placeTurned(Quaternionf q) {
        Vec3[] axes = axesOf(q);
        double hw = this.mob.getBbWidth() / 2, hh = this.mob.getBbHeight() / 2;
        Vec3 r = OrientedBox.enclosingHalf(axes, hw, hh, hw);
        AABB old = this.mob.getBoundingBox();
        Direction s = this.getSurface();
        Direction.Axis[] all = Direction.Axis.values();
        double[] c = new double[3];
        for (int i = 0; i < 3; i++) {
            Direction.Axis axis = all[i];
            double radius = r.get(axis);
            if (axis == s.getAxis()) {
                c[i] = s.getAxisDirection() == Direction.AxisDirection.POSITIVE ? old.max(axis) - radius : old.min(axis) + radius;
            } else {
                c[i] = (old.min(axis) + old.max(axis)) / 2;
            }
        }
        OrientedBox box = new OrientedBox(new Vec3(c[0], c[1], c[2]), axes, hw, hh, hw);

        Vec3 push = Vec3.ZERO;
        for (int i = 0; i < 4; i++) {
            Vec3 deepest = null;
            for (AABB solid : this.blockBoxes(box.enclosing())) {
                Vec3 out = box.pushOut(solid);
                if (out != null && (deepest == null || out.lengthSqr() > deepest.lengthSqr())) deepest = out;
            }
            if (deepest == null) {
                Vec3 center = box.center();
                return new Vec3(center.x, center.y - r.y, center.z);
            }
            push = push.add(deepest);
            if (push.lengthSqr() > BOX_MAX_PUSH * BOX_MAX_PUSH) return null;
            box = box.move(deepest);
        }
        return null;
    }

    /** The collision boxes of the blocks in this area (world coordinates). */
    private List<AABB> blockBoxes(AABB area) {
        List<AABB> boxes = new ArrayList<>();
        for (VoxelShape shape : this.mob.level().getBlockCollisions(this.mob, area.inflate(1.0E-3))) {
            boxes.addAll(shape.toAabbs());
        }
        return boxes;
    }

    /**
     * Replaces vanilla's {@code Entity.collide}: how far it can actually move this tick, with its
     * oriented box against blocks and solid entities (boats, shulkers). On the floor it steps up
     * like vanilla does: if a step lets it go further sideways, it takes the step.
     */
    public Vec3 collide(Vec3 movement) {
        if (movement.lengthSqr() == 0.0) return movement;
        OrientedBox box = this.getOrientedBox(this.mob.position());
        float stepHeight = this.mob.maxUpStep();
        AABB area = box.enclosing().expandTowards(movement).expandTowards(0.0, Math.max(stepHeight, 0.0F), 0.0);
        List<AABB> solids = this.blockBoxes(area);
        for (VoxelShape shape : this.mob.level().getEntityCollisions(this.mob, area)) solids.addAll(shape.toAabbs());

        Vec3 moved = box.collide(movement, solids);
        boolean blockedSideways = moved.x != movement.x || moved.z != movement.z;
        boolean landing = moved.y != movement.y && movement.y < 0.0;
        if (stepHeight > 0.0F && blockedSideways && (this.mob.onGround() || landing) && this.getSurface() == Direction.DOWN) {
            double up = box.collideAlong(Direction.Axis.Y, stepHeight, solids);
            OrientedBox raised = box.move(new Vec3(0.0, up, 0.0));
            Vec3 across = raised.collide(new Vec3(movement.x, 0.0, movement.z), solids);
            double down = raised.move(across).collideAlong(Direction.Axis.Y, -up + Math.min(movement.y, 0.0), solids);
            Vec3 stepped = new Vec3(across.x, up + down, across.z);
            if (stepped.x * stepped.x + stepped.z * stepped.z > moved.x * moved.x + moved.z * moved.z + 1.0E-7) return stepped;
        }
        return moved;
    }

    /**
     * Where its eyes are when it stands at {@code pos}: out from the middle of its oriented box
     * along the box's own height axis (whichever way of it points away from its surface; the box
     * may be stored end over end, see {@link #nearestSame}), by as much as vanilla's are above
     * the middle of its normal box. On flat ground that's exactly vanilla's; always inside the box.
     */
    public Vec3 getEyePosition(Vec3 pos) {
        OrientedBox box = this.getOrientedBox(pos);
        Vec3 boxUp = box.axis(1);
        if (boxUp.dot(this.getUp()) < 0.0) boxUp = boxUp.scale(-1.0);
        double h = this.mob.getBbHeight();
        double lift = Mth.clamp(this.mob.getEyeHeight() - h / 2, -h * 0.4, h * 0.4);
        return box.center().add(boxUp.scale(lift));
    }

    /**
     * Replaces vanilla's suffocation check: it suffocates once more than
     * {@link ClimbSettings#suffocationFill} of its box's volume is inside suffocating blocks
     * (crushed, buried, a block placed on it), rather than whenever a block touches its eyes.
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

    /** Loading: put it back on the face and with the box turn it was saved with, as it was (no moving). */
    public void restore(Direction surface, @Nullable Quaternionf rotation) {
        if (surface != Direction.DOWN && !this.getSettings().canClimbOn(surface)) surface = Direction.DOWN;
        this.mob.getEntityData().set(this.surfaceData, (byte) surface.get3DDataValue());
        if (rotation != null && rotation.x * rotation.x + rotation.y * rotation.y + rotation.z * rotation.z + rotation.w * rotation.w > 1.0E-6F) {
            this.setBoxRotation(rotation.normalize());
        }
    }

    private void setSurface(Direction surface) {
        Direction old = this.getSurface();
        if (old == surface) return;
        // Keep facing the same way across the switch. Walking straight into a wall, "forward"
        // points into the new surface; then it faces away from the old one (up the wall)
        Vec3 fwd = forward(old, this.mob.getYRot());
        Float yaw = localYaw(surface, fwd);
        if (yaw == null) {
            yaw = localYaw(surface, new Vec3(-old.getStepX(), -old.getStepY(), -old.getStepZ()));
        }
        this.mob.getEntityData().set(this.surfaceData, (byte) surface.get3DDataValue());
        if (yaw != null) {
            this.mob.setYRot(yaw);
            this.mob.setYBodyRot(yaw);
            this.mob.setYHeadRot(yaw);
        }
        this.headInitialized = false;
        this.lostTicks = 0;
    }

    // ---------------------------------------------------------------- server

    /**
     * Server, every tick (the {@link WallClimberMoveControl} calls this): picks the surface and
     * reshapes its box.
     *
     * @param want where it wants to go, relative to its position, or null if it isn't moving
     */
    public void serverTick(@Nullable Vec3 want) {
        if (this.grabCooldown > 0) this.grabCooldown--;

        Direction current = this.getSurface();
        EnumSet<Direction> contacts = this.grabCooldown > 0 ? EnumSet.noneOf(Direction.class) : this.findContacts();
        Direction next = this.choose(current, contacts, want);
        // The box doesn't change on a switch (it turns gradually below), so every switch works
        if (next != current) this.setSurface(next);

        this.touching = next == Direction.DOWN || contacts.contains(next);
        if (next != Direction.DOWN) this.mob.resetFallDistance();
        this.turnBox();
        this.checkStuck(want);
    }

    /**
     * Trying to move on a wall or ceiling but not getting anywhere (a path it can't follow, a
     * face it doesn't fit onto): let go, drop, and let its goals plan again from the ground.
     */
    private void checkStuck(@Nullable Vec3 want) {
        int limit = this.getSettings().stuckTicks();
        if (limit <= 0 || !this.isClimbing() || want == null || want.lengthSqr() < 1.0E-4) {
            this.stuckAnchor = null;
            this.stuckTime = 0;
            return;
        }
        Vec3 pos = this.mob.position();
        if (this.stuckAnchor == null || pos.distanceToSqr(this.stuckAnchor) > STUCK_PROGRESS_SQR) {
            this.stuckAnchor = pos;
            this.stuckTime = 0;
        } else if (++this.stuckTime >= limit) {
            this.stuckAnchor = null;
            this.stuckTime = 0;
            this.mob.getNavigation().stop();
            this.detach(STUCK_NO_GRAB);
        }
    }

    private Direction choose(Direction current, EnumSet<Direction> contacts, @Nullable Vec3 want) {
        boolean moving = want != null && want.lengthSqr() > 1.0E-4;

        if (moving) {
            Vec3 w = want.normalize();
            // Heading into another face it's touching: that face becomes its floor
            // (bottom of a wall onto the floor, wall into ceiling, inner corners)
            Direction best = null;
            double bestDot = STEP_ONTO;
            for (Direction d : contacts) {
                if (d == current) continue;
                // Only leave the floor for a wall when where it's going is above it
                if (current == Direction.DOWN && d.getAxis().isHorizontal() && want.y < 0.5) continue;
                double dot = w.x * d.getStepX() + w.y * d.getStepY() + w.z * d.getStepZ();
                if (dot > bestDot) {
                    best = d;
                    bestDot = dot;
                }
            }
            if (best != null) return best;

            // On the floor, path goes straight up: climb whichever wall it's next to
            if (current == Direction.DOWN && want.y > 0.5) {
                Direction wall = this.closestWall(contacts, w);
                if (wall != null) return wall;
            }
        }

        // At the foot of a wall and not heading up it: walk on the floor instead
        if (current != Direction.DOWN && contacts.contains(Direction.DOWN) && (!moving || want.y < 0.1)) {
            return Direction.DOWN;
        }

        if (contacts.contains(current)) {
            this.lostTicks = 0;
            return current;
        }

        if (current != Direction.DOWN) {
            // Lost its face: landed on top (cresting a wall), or came round an outer corner
            if (contacts.contains(Direction.DOWN)) return Direction.DOWN;
            Direction wall = this.closestWall(contacts, moving ? want.normalize() : Vec3.ZERO);
            if (wall != null) return wall;
            if (contacts.contains(Direction.UP)) return Direction.UP;
            // Nothing in reach: hold on a moment (lets it swing over edges), then fall
            if (++this.lostTicks <= (moving ? HOLD_PATHING : HOLD_IDLE)) return current;
            return Direction.DOWN;
        }

        // Falling past a wall (or loaded mid-climb): grab it, like a spider
        if (!this.mob.onGround() && !contacts.contains(Direction.DOWN)) {
            Direction wall = this.closestWall(contacts, Vec3.ZERO);
            if (wall != null) return wall;
        }
        return Direction.DOWN;
    }

    private @Nullable Direction closestWall(EnumSet<Direction> contacts, Vec3 heading) {
        Direction best = null;
        double bestDot = -2;
        for (Direction d : contacts) {
            if (!d.getAxis().isHorizontal()) continue;
            double dot = heading.x * d.getStepX() + heading.z * d.getStepZ();
            if (dot > bestDot) {
                best = d;
                bestDot = dot;
            }
        }
        return best;
    }

    /**
     * Faces within {@link #REACH}: directions its oriented box can't move {@code REACH} without
     * hitting a block. Blocks it only grazes side-on don't count (they don't stop it).
     */
    private EnumSet<Direction> findContacts() {
        EnumSet<Direction> found = EnumSet.noneOf(Direction.class);
        OrientedBox box = this.getOrientedBox(this.mob.position());
        List<AABB> solids = this.blockBoxes(box.enclosing().inflate(REACH));
        if (solids.isEmpty()) return found;
        ClimbSettings settings = this.getSettings();
        for (Direction d : Direction.values()) {
            if (!settings.canClimbOn(d)) continue;
            double distance = d.getAxisDirection().getStep() * REACH;
            if (Math.abs(box.collideAlong(d.getAxis(), distance, solids)) < REACH - 1.0E-4) found.add(d);
        }
        return found;
    }

    /**
     * Server, after its look control ran: vanilla aims the head in world space, which is
     * meaningless on a wall. Re-aim it in the surface's frame instead, turning at vanilla's rate.
     *
     * <p>The head is kept here rather than read back from the mob, because vanilla's look control
     * has already turned it toward a world-space angle this tick. The look target is held for a
     * few ticks: goals like {@code LookAtPlayerGoal} only tick every other tick, and by the time
     * this runs the look control has already counted down the tick they set, so
     * {@code isLookingAtTarget()} is false every other tick.
     */
    public void alignHead() {
        Direction s = this.getSurface();
        if (s == Direction.DOWN) {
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
            Vector3f local = toLocal(s, new Vec3(this.lookX - eye.x, this.lookY - eye.y, this.lookZ - eye.z));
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

    // ---------------------------------------------------------------- frames

    /** Rotation that turns the model's feet toward {@code surface}. */
    public static Quaternionf surfaceRotation(Direction surface, Quaternionf dest) {
        return switch (surface) {
            case DOWN -> dest.identity();
            case UP -> dest.rotationX(Mth.PI);
            case NORTH -> dest.rotationX(Mth.HALF_PI);
            case SOUTH -> dest.rotationX(-Mth.HALF_PI);
            case EAST -> dest.rotationZ(Mth.HALF_PI);
            case WEST -> dest.rotationZ(-Mth.HALF_PI);
        };
    }

    private static Vector3f toLocal(Direction surface, Vec3 world) {
        Vector3f v = new Vector3f((float) world.x, (float) world.y, (float) world.z);
        return surfaceRotation(surface, new Quaternionf()).transformInverse(v);
    }

    /** The yaw (in the surface's frame) that faces along {@code world}, or null if it points into/out of the surface. */
    public static @Nullable Float localYaw(Direction surface, Vec3 world) {
        Vector3f local = toLocal(surface, world);
        if (local.x * local.x + local.z * local.z < 1.0E-6F) return null;
        return (float) (Mth.atan2(local.z, local.x) * Mth.RAD_TO_DEG) - 90.0F;
    }

    /** World direction it faces with this yaw (in the surface's frame). */
    public static Vec3 forward(Direction surface, float yaw) {
        float rad = yaw * Mth.DEG_TO_RAD;
        Vector3f v = new Vector3f(-Mth.sin(rad), 0.0F, Mth.cos(rad));
        surfaceRotation(surface, new Quaternionf()).transform(v);
        return new Vec3(v.x, v.y, v.z);
    }

    // ---------------------------------------------------------------- tilt

    /** The other two axes, for a face on {@code axis}. */
    private static Direction.Axis[] tangents(Direction.Axis axis) {
        return switch (axis) {
            case X -> new Direction.Axis[]{Direction.Axis.Y, Direction.Axis.Z};
            case Y -> new Direction.Axis[]{Direction.Axis.X, Direction.Axis.Z};
            case Z -> new Direction.Axis[]{Direction.Axis.X, Direction.Axis.Y};
        };
    }

    private static Vec3 along(Direction.Axis axis, double value) {
        return switch (axis) {
            case X -> new Vec3(value, 0.0, 0.0);
            case Y -> new Vec3(0.0, value, 0.0);
            case Z -> new Vec3(0.0, 0.0, value);
        };
    }

    /**
     * The "up" of the ground under it (both sides: the server sizes the box with it, the client
     * draws with it). Measures how high the ground is (along its up) at 3 × 3 spots across its
     * footprint and fits a slope through them: flat ground gives its plain up, steps and slopes
     * lean it, and an edge it's walking over tips it toward the drop. Off the ground it's the plain up.
     */
    private Vec3 groundNormal(Direction surface) {
        Vec3 up = this.getUp();
        if (!this.getSettings().tilt() || (surface == Direction.DOWN && !this.mob.onGround())) return up;

        Direction.Axis a = surface.getAxis();
        Direction.Axis[] t = tangents(a);
        // Heights are measured along "up": sign flips the axis when up points toward negative
        double sign = -surface.getAxisDirection().getStep();
        AABB box = this.mob.getBoundingBox();
        double feet = sign > 0 ? box.min(a) : -box.max(a);
        double start = feet + (box.max(a) - box.min(a));
        double bottom = feet - TILT_DROP;

        Vec3 center = box.getCenter();
        double r = this.mob.getBbWidth() * TILT_SPREAD;
        double c1 = center.get(t[0]);
        double c2 = center.get(t[1]);

        // Everything solid in the columns it samples
        double lo = sign > 0 ? bottom : -start;
        double hi = sign > 0 ? start : -bottom;
        Vec3 min = along(a, lo).add(along(t[0], c1 - r - 0.01)).add(along(t[1], c2 - r - 0.01));
        Vec3 max = along(a, hi).add(along(t[0], c1 + r + 0.01)).add(along(t[1], c2 + r + 0.01));
        List<AABB> solids = new ArrayList<>();
        AABB area = new AABB(min.x, min.y, min.z, max.x, max.y, max.z);
        for (VoxelShape shape : this.mob.level().getBlockCollisions(this.mob, area)) {
            solids.addAll(shape.toAabbs());
        }
        if (solids.isEmpty()) return up;

        // Ground height in each column, from the top of its box down
        double[][] height = new double[3][3];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                double p1 = c1 + (i - 1) * r;
                double p2 = c2 + (j - 1) * r;
                double best = bottom;
                for (AABB s : solids) {
                    if (p1 < s.min(t[0]) || p1 > s.max(t[0]) || p2 < s.min(t[1]) || p2 > s.max(t[1])) continue;
                    double top = sign > 0 ? s.max(a) : -s.min(a);
                    double base = sign > 0 ? s.min(a) : -s.max(a);
                    if (base < start && top > start) {
                        // Solid all the way up past its box here: ground at least that high
                        best = start;
                        break;
                    }
                    if (top <= start + 1.0E-7 && top > best) best = top;
                }
                height[i][j] = best;
            }
        }

        double slope1 = 0.0, slope2 = 0.0;
        for (int k = 0; k < 3; k++) {
            slope1 += (height[2][k] - height[0][k]) / (2 * r);
            slope2 += (height[k][2] - height[k][0]) / (2 * r);
        }
        slope1 /= 3;
        slope2 /= 3;

        // Ground rising toward +t leans "up" back toward -t (the same on floors, walls and ceilings,
        // since heights are already measured along up)
        Vec3 n = up.add(along(t[0], -slope1)).add(along(t[1], -slope2));
        if (n.lengthSqr() < 1.0E-6) return up;
        n = n.normalize();

        // No more than MAX_TILT away from the face it's on
        double dot = n.dot(up);
        double cos = Math.cos(MAX_TILT);
        if (dot < cos) {
            Vec3 side = n.subtract(up.scale(dot));
            double length = side.length();
            if (length < 1.0E-6) return up;
            n = up.scale(cos).add(side.scale(Math.sin(MAX_TILT) / length));
        }
        return n;
    }

    // ---------------------------------------------------------------- client

    /**
     * Client, every tick: eases the model toward its surface, tilted to the ground under it, and
     * centers it in its box (the box is sized around the turned model, so centered it fits).
     */
    public void clientTick() {
        Direction s = this.getSurface();
        Quaternionf targetRot = modelRotation(s, this.getUp(), this.groundNormal(s), new Quaternionf());
        boolean first = !this.initialized;
        if (first) {
            this.initialized = true;
            this.rotation.set(targetRot);
        }
        this.prevRotation.set(this.rotation);
        this.prevOffset.set(this.offset);
        this.rotation.slerp(targetRot, TURN).normalize();

        // Model's middle (half its height above its feet, turned) on the middle of its box
        Vec3 e = this.getExtents();
        Vector3f middle = this.rotation.transform(new Vector3f(0.0F, this.mob.getBbHeight() / 2.0F, 0.0F));
        this.offset.set(0.0F, (float) (e.y / 2), 0.0F).sub(middle);
        if (first) this.prevOffset.set(this.offset);
    }

    /** Client: whether the model needs moving at all. */
    public boolean hasRenderRotation() {
        return this.initialized;
    }

    /** Client: the model's rotation and feet position this frame. */
    public void getRenderPose(float partialTick, Quaternionf rotDest, Vector3f offsetDest) {
        this.prevRotation.slerp(this.rotation, partialTick, rotDest);
        this.prevOffset.lerp(this.offset, partialTick, offsetDest);
    }
}
