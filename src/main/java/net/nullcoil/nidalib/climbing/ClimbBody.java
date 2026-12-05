package net.nullcoil.nidalib.climbing;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * How a climber moves: everything between "where it wants to go" and "where it ends up",
 * independent of Minecraft's entity classes (it talks to its {@link ClimbActor}).
 *
 * <p><b>Two modes.</b> On a floor it walks like any mob (vanilla movement and gravity); the
 * only difference is that its model and box lean with the ground. It climbs (no gravity, held
 * against its surface, steered along it) when its path wants a wall or ceiling it's touching,
 * or when it falls past one it can grab. It goes back to walking once it's settled on a floor
 * and its path doesn't want anything else.
 *
 * <p><b>Up</b> is read every tick off the blocks around it ({@link SurfaceField}) and followed
 * at up to {@link #NORMAL_TURN} per tick, so it rounds edges and corners smoothly instead of
 * snapping between faces. Its face ({@link ClimbActor#surface}) is the coarse version of the
 * same thing, which changes with some slack ({@link #FACE_SLACK}); its yaw is measured in the
 * frame of that face, leaned onto its up ({@link ClimbFrame}).
 *
 * <p><b>Leaps</b> (if {@link ClimbSettings#jumps}): when its path leaps a gap, or wants a face
 * behind its back that's out of reach (the ceiling of a low space while it's on the floor, the
 * wall across from the one it's on, the floor from a ceiling), it launches exactly hard enough
 * to get there ({@link Leaps}), turns in the air to meet that face, and grabs only that face.
 *
 * <p><b>Its box</b> is an {@link OrientedBox} turned like its model, which turns toward the
 * model's rotation only as far as it fits, so it never ends up inside a block.
 */
public final class ClimbBody {
    /** How far from a face (box to face) it can be and still be holding it. */
    static final double REACH = 0.3;
    /** How far around its box it looks for faces. */
    static final double FIELD_RANGE = 1.0;
    /** Most its up turns per tick (radians). */
    static final double NORMAL_TURN = Math.toRadians(25.0);
    /** A new face has to be this much closer to its up than its current one (cosine) before it switches. */
    static final double FACE_SLACK = 0.15;
    /** On a floor and its up within this of straight up (cosine of 8°): it can walk normally again. */
    static final double FLOOR_SETTLED = Math.cos(Math.toRadians(8.0));
    /** Most it leans on a floor while walking. */
    static final double MAX_FLOOR_TILT = Math.toRadians(45.0);
    /** Ticks it keeps holding on with nothing in reach, while following a path (swinging round edges). */
    static final int HOLD_PATHING = 8;
    /** Same, while idle. */
    static final int HOLD_IDLE = 2;

    /** How hard it presses into its surface (blocks per tick). */
    static final double STICK = 0.08;
    /** Share of the gap to its target velocity closed each tick. */
    static final double ACCELERATION = 0.6;
    /** Most it turns per tick while climbing (degrees). */
    static final float MAX_TURN = 30.0F;

    /** It has to get this far (squared) from where it started trying, or it's making no progress. */
    static final double STUCK_PROGRESS_SQR = 0.25;
    /** A hop off its surface, at half its stuck time. */
    static final double HOP = 0.35;
    /** After letting go because it was stuck, it can't grab anything for this long, so it actually drops. */
    static final int STUCK_NO_GRAB = 30;

    /** Leap: ticks it stays in its leap after it should have arrived (it may land a little late). */
    static final int LEAP_EXTRA_TICKS = 15;
    /** Leap: for this long after launching it won't grab a face like the one it left. */
    static final int LEAP_IGNORE_LAUNCH = 5;
    /** Leap: ticks after a leap before it leaps again. */
    static final int LEAP_COOLDOWN = 10;
    /** Leap: it aims this far into the face it's leaping at, so it arrives against it. */
    static final double LEAP_AIM_INTO = 0.5;
    /** Leap: it looks for a face behind its back this much further than it can jump high. */
    static final double LEAP_SEARCH_EXTRA = 1.0;

    /** Box: most it turns per tick (radians). */
    static final double BOX_TURN = Math.toRadians(30.0);
    /** Box: shares of a turn tried, biggest first, when the whole turn doesn't fit. */
    static final double[] BOX_TURN_TRIES = {1.0, 0.5, 0.25};
    /** Box: turns smaller than this aren't worth a resync (radians). */
    static final double BOX_TURN_EPSILON = 1.0E-3;
    /** Box: furthest it gets pushed to make room for a turn. */
    static final double BOX_MAX_PUSH = 0.3;

    private static final Vec3 WORLD_UP = new Vec3(0.0, 1.0, 0.0);

    private final ClimbActor actor;

    private boolean climbing;
    private int lostTicks;
    private int grabCooldown;
    private @Nullable Vec3 stuckAnchor;
    private int stuckTime;
    private SurfaceField.Reading reading = SurfaceField.Reading.NOTHING;
    private int leapTicks;
    private int leapAge;
    private @Nullable Direction leapFace;
    private Vec3 launchUp = WORLD_UP;
    private int leapCooldown;

    public ClimbBody(ClimbActor actor) {
        this.actor = actor;
    }

    // ---------------------------------------------------------------- state

    /** Server: climbing (no gravity, steered along its surface) rather than walking. */
    public boolean isClimbing() {
        return this.climbing;
    }

    /** Server: in the air on a leap (gravity on, no steering). */
    public boolean isLeaping() {
        return this.leapTicks > 0;
    }

    /** Server: whether it's actually in reach of a face this tick (false while swinging round an edge). */
    public boolean isTouching() {
        return this.lostTicks == 0;
    }

    /** Server: what it read off the blocks around it this tick. */
    public SurfaceField.Reading reading() {
        return this.reading;
    }

    /** Its yaw frame: its face, leaned onto its up. */
    public Quat frame() {
        return ClimbFrame.frame(this.actor.surface(), this.actor.normal());
    }

    /** Server, after loading: climbing if it was saved on a wall or ceiling. */
    public void restore() {
        this.climbing = this.actor.surface() != Direction.DOWN;
        this.lostTicks = 0;
    }

    /** Lets go: back to walking, with gravity, and no grabbing anything for this many ticks. */
    public void detach(int noGrabTicks) {
        this.grabCooldown = Math.max(this.grabCooldown, noGrabTicks);
        this.climbing = false;
        this.leapTicks = 0;
        this.lostTicks = 0;
        // Keep its up for now: it turns upright over the next ticks, like any other turn
        this.setFace(Direction.DOWN, this.actor.normal());
    }

    // ---------------------------------------------------------------- box

    /** Its oriented box with its feet (bottom centre of the box around it) at {@code pos}. */
    public OrientedBox box(Vec3 pos) {
        return this.boxAt(pos, this.actor.boxRotation().axes());
    }

    private OrientedBox boxAt(Vec3 pos, Vec3[] axes) {
        double hw = this.actor.width() / 2, hh = this.actor.height() / 2;
        Vec3 r = OrientedBox.enclosingHalf(axes, hw, hh, hw);
        return new OrientedBox(pos.add(0.0, r.y, 0.0), axes, hw, hh, hw);
    }

    /** Size of the axis-aligned box around its oriented box. */
    public Vec3 extents() {
        double hw = this.actor.width() / 2, hh = this.actor.height() / 2;
        return OrientedBox.enclosingHalf(this.actor.boxRotation().axes(), hw, hh, hw).scale(2.0);
    }

    /** The axis-aligned box around its oriented box, feet at {@code pos}. */
    public AABB boundingBox(Vec3 pos) {
        Vec3 e = this.extents();
        return new AABB(pos.x - e.x / 2, pos.y, pos.z - e.z / 2, pos.x + e.x / 2, pos.y + e.y, pos.z + e.z / 2);
    }

    /**
     * How far it can actually move ({@code Entity.collide}, with its oriented box against blocks
     * and solid entities). It slides along whatever it touches, tilted faces included (vanilla
     * moves one axis at a time, which sticks on a tilted box's corners). Walking on a floor it
     * steps up like vanilla.
     */
    public Vec3 collide(Vec3 movement) {
        if (movement.lengthSqr() == 0.0) return movement;
        OrientedBox box = this.box(this.actor.position());
        float stepHeight = this.climbing ? 0.0F : this.actor.stepHeight();
        // Sliding can turn a move sideways, so look as far as it could go in any direction
        AABB area = box.enclosing().inflate(movement.length() + Math.max(stepHeight, 0.0F) + 1.0E-3);
        List<AABB> solids = new ArrayList<>(this.actor.blockBoxes(area));
        solids.addAll(this.actor.entityBoxes(area));

        Vec3 moved = box.collideAndSlide(movement, solids);
        boolean blockedSideways = moved.x != movement.x || moved.z != movement.z;
        boolean landing = moved.y != movement.y && movement.y < 0.0;
        if (stepHeight > 0.0F && blockedSideways && (this.actor.onGround() || landing)) {
            double up = box.collideAlong(Direction.Axis.Y, stepHeight, solids);
            OrientedBox raised = box.move(new Vec3(0.0, up, 0.0));
            Vec3 across = raised.collideAndSlide(new Vec3(movement.x, 0.0, movement.z), solids);
            double down = raised.move(across).collideAlong(Direction.Axis.Y, -up + Math.min(movement.y, 0.0), solids);
            Vec3 stepped = new Vec3(across.x, up + across.y + down, across.z);
            if (stepped.x * stepped.x + stepped.z * stepped.z > moved.x * moved.x + moved.z * moved.z + 1.0E-7) return stepped;
        }
        return moved;
    }

    /** Its eyes, at {@code pos}: out from the middle of its box along its up, as far as vanilla's are above the middle of its normal box. */
    public Vec3 eyePosition(Vec3 pos, double eyeHeight) {
        OrientedBox box = this.box(pos);
        Vec3 boxUp = box.axis(1);
        if (boxUp.dot(this.actor.normal()) < 0.0) boxUp = boxUp.scale(-1.0);
        double h = this.actor.height();
        double lift = Math.max(-h * 0.4, Math.min(h * 0.4, eyeHeight - h / 2));
        return box.center().add(boxUp.scale(lift));
    }

    // ---------------------------------------------------------------- tick

    /**
     * Server, every tick, before it moves: reads its surroundings, decides whether it's climbing,
     * follows its up, picks its face, turns its box, and checks it isn't stuck.
     *
     * @param want       where it wants to go, relative to its position, or null if it isn't moving
     * @param wantedFace the face its path wants it on next (see {@link PathSides}), or null
     */
    public void tick(@Nullable Vec3 want, @Nullable Direction wantedFace) {
        this.tick(want, wantedFace, false);
    }

    /**
     * Same, when the path says the step to its next spot is a leap (spots more than a block apart).
     */
    public void tick(@Nullable Vec3 want, @Nullable Direction wantedFace, boolean leapStep) {
        if (this.grabCooldown > 0) this.grabCooldown--;
        if (this.leapCooldown > 0) this.leapCooldown--;
        ClimbSettings settings = this.actor.settings();
        if (this.leapTicks > 0) {
            this.flyLeap(settings);
            return;
        }
        if (wantedFace != null && !settings.canClimbOn(wantedFace)) wantedFace = null;
        boolean canGrab = this.grabCooldown == 0;

        OrientedBox box = this.box(this.actor.position());
        List<AABB> solids = this.actor.blockBoxes(box.enclosing().inflate(FIELD_RANGE));
        Vec3 up = this.actor.normal();
        Vec3 wantedUp = wantedFace != null ? ClimbFrame.up(wantedFace) : null;
        this.reading = SurfaceField.read(solids, box, up, wantedUp,
                face -> face == Direction.DOWN || (canGrab && settings.canClimbOn(face)),
                face -> face == Direction.DOWN || (this.climbing && settings.canClimbOn(face)));
        SurfaceField.Reading r = this.reading;

        // Where it's going is above it (more than a step) and it's against a wall: climb the wall,
        // whatever the path says (a path can step up through the air over an edge, or a jump can
        // skip a spot). Like a spider: blocked on the way up means up the wall.
        Direction blocking = r.climbFace();
        boolean redirected = false;
        if ((wantedFace == null || wantedFace == Direction.DOWN) && want != null && blocking != null
                && blocking.getAxis().isHorizontal() && r.climbGap() < REACH
                && want.y > Math.max(this.actor.stepHeight(), 0.5)
                && want.x * blocking.getStepX() + want.z * blocking.getStepZ() >= 0.0) {
            wantedFace = blocking;
            wantedUp = ClimbFrame.up(blocking);
            redirected = true;
        }

        if (redirected || (!this.climbing && wantedFace != null && wantedFace != Direction.DOWN)) {
            // About to climb (or heading for a different face than the path said): read again,
            // leaning toward the face it's after
            this.reading = r = SurfaceField.read(solids, box, up, wantedUp,
                    face -> face == Direction.DOWN || settings.canClimbOn(face),
                    face -> face == Direction.DOWN || settings.canClimbOn(face));
        }

        if (this.tryLeap(want, wantedFace, leapStep, settings)) {
            this.turnBox();
            return;
        }

        // Start climbing: its path wants a wall or ceiling it's touching, or it's falling past one
        if (!this.climbing && canGrab && r.climbFace() != null && r.climbGap() < REACH) {
            boolean pathWantsIt = wantedFace != null && wantedFace != Direction.DOWN;
            boolean nearFloor = r.face() == Direction.DOWN && r.gap() < REACH;
            boolean falling = !this.actor.onGround() && !nearFloor;
            if (pathWantsIt || falling) {
                this.climbing = true;
                this.lostTicks = 0;
            }
        }

        // Holding on: nothing in reach for too long and it lets go
        if (this.climbing) {
            if (r.normal() == null || r.gap() > REACH) {
                if (++this.lostTicks > (want != null ? HOLD_PATHING : HOLD_IDLE)) {
                    this.detach(0);
                    this.turnBox();
                    return;
                }
            } else {
                this.lostTicks = 0;
            }
        }

        // Follow up
        Vec3 target;
        if (this.climbing) {
            target = r.normal() != null && this.lostTicks == 0 ? r.normal() : up;
        } else if (settings.tilt() && this.actor.onGround() && r.normal() != null) {
            target = limitTilt(r.normal(), WORLD_UP, MAX_FLOOR_TILT);
        } else {
            target = WORLD_UP;
        }
        Vec3 normal = turnToward(up, target, NORMAL_TURN);

        // Face: the coarse version of up, with slack
        Direction face = this.actor.surface();
        if (this.climbing) {
            Direction nearest = ClimbFrame.faceOf(normal);
            if (nearest != face && settings.canClimbOn(nearest)
                    && normal.dot(ClimbFrame.up(nearest)) > normal.dot(ClimbFrame.up(face)) + FACE_SLACK) {
                face = nearest;
            }
        } else {
            face = Direction.DOWN;
        }
        this.setFace(face, normal);

        if (this.climbing) {
            this.actor.resetFallDistance();
            // Settled back on a floor and nothing else wanted: walk
            boolean onFloor = r.face() == Direction.DOWN && r.gap() < REACH;
            if (face == Direction.DOWN && normal.y > FLOOR_SETTLED && onFloor && (wantedFace == null || wantedFace == Direction.DOWN)) {
                this.climbing = false;
            }
        }

        this.turnBox();
        this.checkStuck(want);
    }

    // ---------------------------------------------------------------- leaps

    /**
     * Leaps if it should: standing (on the ground, or holding its surface), and either its path's
     * next step is a leap, or its path wants a face behind its back (its up and the face's point
     * opposite ways) that's further than it can reach. Aims at the next spot (into its face, so it
     * arrives against it); for a face behind its back, at the face itself, measured by sweeping
     * its box that way. Tries a shorter aim if the full one is too far for it.
     */
    private boolean tryLeap(@Nullable Vec3 want, @Nullable Direction wantedFace, boolean leapStep, ClimbSettings settings) {
        if (!settings.jumps() || want == null || this.leapCooldown > 0) return false;
        boolean standing = this.climbing ? this.lostTicks == 0 : this.actor.onGround();
        if (!standing) return false;

        Direction target = wantedFace != null ? wantedFace : Direction.DOWN;
        Vec3 into = ClimbFrame.up(target).scale(-1.0);
        boolean behind = ClimbFrame.up(target).dot(this.actor.normal()) < -0.5;
        if (!leapStep && !behind) return false;

        List<Vec3> aims = new ArrayList<>();
        if (behind) {
            double distance = this.distanceAlong(into, Leaps.jumpHeight(this.actor.jumpStrength()) + LEAP_SEARCH_EXTRA);
            if (distance < REACH) return false; // nothing that way, or close enough to just grab
            Vec3 along = want.subtract(into.scale(want.dot(into)));
            aims.add(along.add(into.scale(distance + 0.15)));
            aims.add(along.add(into.scale(distance - REACH * 0.7)));
            aims.add(into.scale(distance - REACH * 0.7));
        } else {
            Vec3 push = target == Direction.DOWN ? Vec3.ZERO : into.scale(LEAP_AIM_INTO);
            aims.add(want.add(push));
            // Its body needn't land in the middle of the spot: aim short by the spare room in it
            double slack = Math.max(0.0, Math.floor(this.actor.width() + 1.0) - this.actor.width());
            Vec3 flat = new Vec3(want.x, 0.0, want.z);
            double across = flat.length();
            if (across > 1.0E-6) aims.add(want.subtract(flat.scale(Math.min(slack, across) / across)).add(push));
        }

        double maxSpeed = Leaps.maxSpeed(this.actor.jumpStrength(), this.actor.width());
        for (Vec3 aim : aims) {
            Leaps.Leap leap = Leaps.solve(aim, maxSpeed);
            if (leap != null) {
                this.climbing = false;
                this.lostTicks = 0;
                this.leapTicks = leap.ticks() + LEAP_EXTRA_TICKS;
                this.leapAge = 0;
                this.leapFace = target;
                this.launchUp = this.actor.normal();
                this.stuckAnchor = null;
                this.stuckTime = 0;
                this.actor.setVelocity(leap.velocity());
                return true;
            }
        }
        return false;
    }

    /** How far its box can move along {@code dir} before touching a block (up to {@code max}), or -1 if nothing's there. */
    private double distanceAlong(Vec3 dir, double max) {
        OrientedBox box = this.box(this.actor.position());
        Vec3 motion = dir.scale(max);
        List<AABB> solids = this.actor.blockBoxes(box.enclosing().expandTowards(motion).inflate(1.0E-3));
        OrientedBox.Hit hit = box.sweep(motion, solids);
        return hit == null ? -1.0 : hit.fraction() * max;
    }

    /**
     * In the air on a leap: turns to meet the face it's leaping at, grabs it when it's in reach
     * (only that face, and not one like it left for the first few ticks), or lands on a floor.
     */
    private void flyLeap(ClimbSettings settings) {
        this.leapTicks--;
        this.leapAge++;
        Direction target = this.leapFace;
        Vec3 launchUp = this.launchUp;
        boolean early = this.leapAge <= LEAP_IGNORE_LAUNCH;
        java.util.function.Predicate<Direction> grabbable = face -> face == target && face != Direction.DOWN
                && settings.canClimbOn(face) && !(early && ClimbFrame.up(face).dot(launchUp) > 0.7);

        OrientedBox box = this.box(this.actor.position());
        List<AABB> solids = this.actor.blockBoxes(box.enclosing().inflate(FIELD_RANGE));
        Vec3 up = this.actor.normal();
        Vec3 targetUp = target != null ? ClimbFrame.up(target) : WORLD_UP;
        this.reading = SurfaceField.read(solids, box, up, targetUp,
                face -> face == Direction.DOWN || grabbable.test(face), face -> face == Direction.DOWN || grabbable.test(face));
        SurfaceField.Reading r = this.reading;

        boolean grabbed = r.climbFace() != null && grabbable.test(r.climbFace()) && r.climbGap() < REACH;
        boolean landed = !grabbed && this.actor.onGround() && this.leapAge > 1;
        if (grabbed) {
            this.climbing = true;
            this.lostTicks = 0;
            this.leapTicks = 0;
            this.leapCooldown = LEAP_COOLDOWN;
        } else if (landed || this.leapTicks == 0) {
            this.leapTicks = 0;
            this.leapCooldown = LEAP_COOLDOWN;
        }

        Vec3 normal;
        if (targetUp.dot(launchUp) < -0.5) {
            // Leaping at the face opposite the one it left (floor to ceiling, wall to the wall
            // across): its box is the same upside down, so it doesn't turn in the air, where
            // turning would swing its box into things; it flips the moment it arrives
            normal = grabbed || landed ? targetUp : up;
        } else {
            // Otherwise it turns in the air to meet the face it's leaping at
            Vec3 aimUp = grabbed && r.normal() != null ? r.normal() : targetUp;
            normal = turnToward(up, aimUp, NORMAL_TURN);
        }
        Direction face = this.actor.surface();
        if (this.climbing || this.leapTicks > 0) {
            Direction nearest = ClimbFrame.faceOf(normal);
            if (nearest != face && settings.canClimbOn(nearest)
                    && normal.dot(ClimbFrame.up(nearest)) > normal.dot(ClimbFrame.up(face)) + FACE_SLACK) {
                face = nearest;
            }
        } else {
            face = Direction.DOWN;
        }
        this.setFace(face, normal);
        this.actor.resetFallDistance();
        this.turnBox();
    }

    /** Sets face and up together, keeping its world facing if the face changes. */
    private void setFace(Direction face, Vec3 normal) {
        Direction old = this.actor.surface();
        Vec3 oldNormal = this.actor.normal();
        if (face != old) {
            Quat from = ClimbFrame.frame(old, normal);
            Quat to = ClimbFrame.frame(face, normal);
            float yaw = ClimbFrame.reexpressYaw(from, to, this.actor.yaw(), ClimbFrame.up(old));
            this.actor.setSurface(face);
            this.actor.setYaw(yaw, true);
        }
        if (normal.distanceToSqr(oldNormal) > 1.0E-8) this.actor.setNormal(normal);
    }

    private static Vec3 turnToward(Vec3 from, Vec3 to, double maxAngle) {
        double dot = Math.max(-1.0, Math.min(1.0, from.dot(to)));
        double angle = Math.acos(dot);
        if (angle <= maxAngle) return to;
        return Quat.IDENTITY.slerp(Quat.rotationTo(from, to), maxAngle / angle).transform(from).normalize();
    }

    private static Vec3 limitTilt(Vec3 n, Vec3 up, double maxAngle) {
        double cos = Math.cos(maxAngle);
        double dot = n.dot(up);
        if (dot >= cos) return n;
        Vec3 side = n.subtract(up.scale(dot));
        double length = side.length();
        if (length < 1.0E-6) return up;
        return up.scale(cos).add(side.scale(Math.sin(maxAngle) / length));
    }

    /**
     * Trying to move but not getting anywhere: half way through its stuck time it hops off its
     * surface toward where it's going; if that doesn't help, it lets go and drops.
     */
    private void checkStuck(@Nullable Vec3 want) {
        int limit = this.actor.settings().stuckTicks();
        if (limit <= 0 || !this.climbing || want == null || want.lengthSqr() < 1.0E-4) {
            this.stuckAnchor = null;
            this.stuckTime = 0;
            return;
        }
        Vec3 pos = this.actor.position();
        if (this.stuckAnchor == null || pos.distanceToSqr(this.stuckAnchor) > STUCK_PROGRESS_SQR) {
            this.stuckAnchor = pos;
            this.stuckTime = 0;
        } else if (++this.stuckTime == limit / 2) {
            Vec3 n = this.actor.normal();
            Vec3 along = want.subtract(n.scale(want.dot(n)));
            if (along.lengthSqr() > 1.0E-6) along = along.normalize().scale(0.15);
            this.actor.setVelocity(this.actor.velocity().add(n.scale(HOP)).add(along));
        } else if (this.stuckTime >= limit) {
            this.stuckAnchor = null;
            this.stuckTime = 0;
            this.actor.stopNavigation();
            this.detach(STUCK_NO_GRAB);
        }
    }

    // ---------------------------------------------------------------- steering

    /**
     * Server, while climbing (instead of vanilla's move control): heads along its surface toward
     * {@code want} at {@code speed} blocks per tick, pressed against the surface so it stays on,
     * and turns to face its way in its frame.
     */
    public void steer(@Nullable Vec3 want, double speed) {
        Vec3 n = this.actor.normal();
        Vec3 velocity = Vec3.ZERO;
        if (want != null) {
            // Along the surface while touching it; straight at the target while swinging round an edge
            Vec3 dir = this.isTouching() ? want.subtract(n.scale(want.dot(n))) : want;
            double distance = dir.length();
            if (distance > 1.0E-3) {
                velocity = dir.scale(Math.min(speed, distance) / distance);
                Float yaw = ClimbFrame.localYaw(this.frame(), dir);
                if (yaw != null) {
                    float current = this.actor.yaw();
                    float turned = current + Math.max(-MAX_TURN, Math.min(MAX_TURN, wrapDegrees(yaw - current)));
                    this.actor.setYaw(turned, false);
                }
            }
        }
        velocity = velocity.subtract(n.scale(STICK));
        Vec3 current = this.actor.velocity();
        this.actor.setVelocity(current.add(velocity.subtract(current).scale(ACCELERATION)));
    }

    /** A jump while climbing goes straight off its surface (nothing, if it doesn't jump). */
    public void jump(double power) {
        if (!this.actor.settings().jumps()) return;
        this.actor.setVelocity(this.actor.velocity().add(this.actor.normal().scale(power)));
    }

    static float wrapDegrees(float degrees) {
        float d = degrees % 360.0F;
        if (d >= 180.0F) d -= 360.0F;
        if (d < -180.0F) d += 360.0F;
        return d;
    }

    // ---------------------------------------------------------------- box turning

    /** Where its box is heading: the model's rotation (its frame, then its body's yaw if the box turns). */
    private Quat targetBoxRotation() {
        ClimbSettings settings = this.actor.settings();
        Direction face = this.actor.surface();
        Vec3 normal = settings.tilt() ? this.actor.normal() : ClimbFrame.up(face);
        Quat frame = ClimbFrame.frame(face, normal);
        return settings.turnBox() ? ClimbFrame.withYaw(frame, this.actor.bodyYaw()) : frame;
    }

    /**
     * Turns its box toward {@link #targetBoxRotation}, at most {@link #BOX_TURN} per tick. If
     * that doesn't fit it tries half, then a quarter; if nothing fits, the box waits.
     */
    private void turnBox() {
        Quat current = this.actor.boxRotation();
        Quat target = nearestSame(current, this.targetBoxRotation());
        double angle = current.angleTo(target);
        if (angle < BOX_TURN_EPSILON) return;
        double step = Math.min(1.0, BOX_TURN / angle);
        for (double share : BOX_TURN_TRIES) {
            Quat q = current.slerp(target, step * share);
            Vec3 pos = this.placeTurned(q);
            if (pos != null) {
                this.actor.setBoxRotation(q);
                this.actor.setPosition(pos);
                return;
            }
        }
    }

    /**
     * Its box is square across (width × height × width), so it's the same box after a quarter
     * turn about its own up, or end over end: of the 8 rotations giving the box {@code target}
     * gives, the one nearest {@code current}. So turning round doesn't swing the box at all.
     */
    static Quat nearestSame(Quat current, Quat target) {
        Quat best = target;
        double bestDot = -1.0;
        for (int flip = 0; flip < 2; flip++) {
            for (int quarter = 0; quarter < 4; quarter++) {
                Quat q = target.mul(Quat.rotationX(flip * Math.PI)).mul(Quat.rotationY(quarter * Math.PI / 2));
                double dot = Math.abs(current.dot(q));
                if (dot > bestDot) {
                    best = q;
                    bestDot = dot;
                }
            }
        }
        return best;
    }

    /**
     * Where its feet go if its box turns to {@code q}: the side toward its surface stays where it
     * is (the box's reach along its up is kept), then, if that's in a block, it's pushed out (no
     * further than {@link #BOX_MAX_PUSH}). Null if it doesn't fit.
     */
    private @Nullable Vec3 placeTurned(Quat q) {
        Vec3 n = this.actor.normal();
        OrientedBox old = this.box(this.actor.position());
        Vec3[] axes = q.axes();
        double hw = this.actor.width() / 2, hh = this.actor.height() / 2;
        double oldReach = support(old.axis(0), old.axis(1), old.axis(2), hw, hh, n);
        double newReach = support(axes[0], axes[1], axes[2], hw, hh, n);
        OrientedBox box = new OrientedBox(old.center().add(n.scale(newReach - oldReach)), axes, hw, hh, hw);

        Vec3 push = Vec3.ZERO;
        for (int i = 0; i < 4; i++) {
            Vec3 deepest = null;
            for (AABB solid : this.actor.blockBoxes(box.enclosing().inflate(1.0E-3))) {
                Vec3 out = box.pushOut(solid);
                if (out != null && (deepest == null || out.lengthSqr() > deepest.lengthSqr())) deepest = out;
            }
            if (deepest == null) {
                Vec3 r = OrientedBox.enclosingHalf(axes, hw, hh, hw);
                Vec3 c = box.center();
                return new Vec3(c.x, c.y - r.y, c.z);
            }
            push = push.add(deepest);
            if (push.lengthSqr() > BOX_MAX_PUSH * BOX_MAX_PUSH) return null;
            box = box.move(deepest);
        }
        return null;
    }

    private static double support(Vec3 ax, Vec3 ay, Vec3 az, double hw, double hh, Vec3 dir) {
        return hw * Math.abs(ax.dot(dir)) + hh * Math.abs(ay.dot(dir)) + hw * Math.abs(az.dot(dir));
    }
}
