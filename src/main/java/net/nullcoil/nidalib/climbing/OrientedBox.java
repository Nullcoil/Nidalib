package net.nullcoil.nidalib.climbing;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * A box that can be tilted, turned and rolled: what a climber collides, gets hit and suffocates
 * with. Its {@code getBoundingBox()} is the smallest axis-aligned box around this one, which
 * vanilla keeps using for everything cheap (finding nearby entities, pushing, culling).
 *
 * <p>All the tests are the Separating Axis Theorem: two convex boxes are apart exactly when some
 * axis separates their shadows, and against an axis-aligned box 15 axes cover every case (the 3
 * world axes, this box's 3 axes, and the 9 cross products of the two sets).
 *
 * <p>Immutable; {@link #move} and {@link #inflate} return new boxes.
 */
public final class OrientedBox {
    /** The tolerance vanilla's {@code Shapes.collide} uses: touching isn't overlapping. */
    public static final double EPS = 1.0E-7;

    private static final Vec3[] WORLD = {new Vec3(1, 0, 0), new Vec3(0, 1, 0), new Vec3(0, 0, 1)};
    private static final Direction.Axis[] AXES = Direction.Axis.values();

    private final Vec3 center;
    private final Vec3[] axes;
    private final double[] half;
    private @Nullable Vec3[] satAxes;

    /**
     * @param center its middle
     * @param axes   its own x, y, z directions in the world (unit length, at right angles)
     * @param halfX  half its size along its own x (likewise y, z)
     */
    public OrientedBox(Vec3 center, Vec3[] axes, double halfX, double halfY, double halfZ) {
        this.center = center;
        this.axes = axes;
        this.half = new double[]{halfX, halfY, halfZ};
    }

    private OrientedBox(Vec3 center, Vec3[] axes, double[] half, @Nullable Vec3[] satAxes) {
        this.center = center;
        this.axes = axes;
        this.half = half;
        this.satAxes = satAxes;
    }

    public Vec3 center() {
        return this.center;
    }

    /** Its own axis {@code i} (0 = x, 1 = y, 2 = z) in world space. */
    public Vec3 axis(int i) {
        return this.axes[i];
    }

    public double half(int i) {
        return this.half[i];
    }

    public OrientedBox move(Vec3 by) {
        return new OrientedBox(this.center.add(by), this.axes, this.half, this.satAxes);
    }

    /** The same box grown by {@code amount} on every side (an entity's pick radius). */
    public OrientedBox inflate(double amount) {
        return new OrientedBox(this.center, this.axes,
                new double[]{this.half[0] + amount, this.half[1] + amount, this.half[2] + amount}, this.satAxes);
    }

    /** Half the size of the axis-aligned box around a box with these axes and half sizes. */
    public static Vec3 enclosingHalf(Vec3[] axes, double halfX, double halfY, double halfZ) {
        double[] r = new double[3];
        for (int j = 0; j < 3; j++) {
            r[j] = halfX * Math.abs(axes[0].get(AXES[j])) + halfY * Math.abs(axes[1].get(AXES[j])) + halfZ * Math.abs(axes[2].get(AXES[j]));
        }
        return new Vec3(r[0], r[1], r[2]);
    }

    /** The smallest axis-aligned box around it. */
    public AABB enclosing() {
        Vec3 r = enclosingHalf(this.axes, this.half[0], this.half[1], this.half[2]);
        return new AABB(this.center.x - r.x, this.center.y - r.y, this.center.z - r.z,
                this.center.x + r.x, this.center.y + r.y, this.center.z + r.z);
    }

    // ---------------------------------------------------------------- separating axes

    private double radius(Vec3 l) {
        return this.half[0] * Math.abs(this.axes[0].dot(l)) + this.half[1] * Math.abs(this.axes[1].dot(l)) + this.half[2] * Math.abs(this.axes[2].dot(l));
    }

    private static double radius(AABB b, Vec3 l) {
        return (b.maxX - b.minX) / 2 * Math.abs(l.x) + (b.maxY - b.minY) / 2 * Math.abs(l.y) + (b.maxZ - b.minZ) / 2 * Math.abs(l.z);
    }

    private static Vec3 middle(AABB b) {
        return new Vec3((b.minX + b.maxX) / 2, (b.minY + b.maxY) / 2, (b.minZ + b.maxZ) / 2);
    }

    /** The 15 candidate axes against any axis-aligned box (unit length; parallel cross products dropped). */
    private Vec3[] satAxes() {
        if (this.satAxes != null) return this.satAxes;
        Vec3[] out = new Vec3[15];
        int n = 0;
        for (Vec3 w : WORLD) out[n++] = w;
        for (Vec3 a : this.axes) out[n++] = a;
        for (Vec3 w : WORLD) {
            for (Vec3 a : this.axes) {
                Vec3 c = w.cross(a);
                double length = c.length();
                if (length > 1.0E-6) out[n++] = c.scale(1 / length);
            }
        }
        Vec3[] trimmed = new Vec3[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return this.satAxes = trimmed;
    }

    /** Whether it overlaps {@code b} by more than {@link #EPS} (touching doesn't count). */
    public boolean intersects(AABB b) {
        Vec3 d = this.center.subtract(middle(b));
        for (Vec3 l : this.satAxes()) {
            if (Math.abs(d.dot(l)) >= this.radius(l) + radius(b, l) - EPS) return false;
        }
        return true;
    }

    /** The shortest push that takes it out of {@code b}, or null if it isn't in it. */
    public @Nullable Vec3 pushOut(AABB b) {
        Vec3 d = this.center.subtract(middle(b));
        Vec3 best = null;
        double bestDepth = Double.MAX_VALUE;
        for (Vec3 l : this.satAxes()) {
            double p = d.dot(l);
            double depth = this.radius(l) + radius(b, l) - Math.abs(p);
            if (depth <= EPS) return null;
            if (depth < bestDepth) {
                bestDepth = depth;
                best = l.scale(p >= 0 ? depth : -depth);
            }
        }
        return best;
    }

    // ---------------------------------------------------------------- movement

    /**
     * How far it can move along one world axis, up to {@code distance} (signed), before it runs
     * into one of {@code obstacles}: the oriented version of vanilla's {@code Shapes.collide}.
     *
     * <p>Exact, not stepped. Moving in a straight line, its shadow on each separating axis slides
     * at a constant rate, so each axis gives the window of time the two overlap there; they touch
     * when every window is open at once. Like vanilla, boxes it's already inside don't stop it, so
     * it can't get stuck in them, but they don't let it go deeper either.
     */
    public double collideAlong(Direction.Axis worldAxis, double distance, List<AABB> obstacles) {
        if (Math.abs(distance) < EPS) return 0.0;
        double allowed = distance;
        Vec3[] axes = this.satAxes();
        for (AABB b : obstacles) {
            double enter = Double.NEGATIVE_INFINITY;
            double exit = Double.POSITIVE_INFINITY;
            Vec3 d = this.center.subtract(middle(b));
            boolean apart = false;
            for (Vec3 l : axes) {
                double p = d.dot(l);
                double r = this.radius(l) + radius(b, l);
                double v = distance * l.get(worldAxis);
                if (Math.abs(v) < 1.0E-12) {
                    if (Math.abs(p) >= r - EPS) {
                        apart = true;
                        break;
                    }
                    continue;
                }
                double t1 = (-r - p) / v;
                double t2 = (r - p) / v;
                enter = Math.max(enter, Math.min(t1, t2));
                exit = Math.min(exit, Math.max(t1, t2));
                if (enter >= exit) {
                    apart = true;
                    break;
                }
            }
            // Overlapping for no time at all (touching, and moving off or along it): no hit
            if (apart || exit * Math.abs(distance) <= EPS || enter >= 1) continue;
            if (enter < 0.0) {
                Vec3 out = this.pushOut(b);
                if (out != null) {
                    // Already inside it (a hair, from rounding): free to move out or along, not deeper
                    if (distance * out.get(worldAxis) < 0.0) allowed = 0.0;
                    continue;
                }
                // Only touching it (within rounding) and moving into it: stopped right here
            }
            double here = Math.max(0.0, enter) * distance;
            if (Math.abs(here) < Math.abs(allowed)) allowed = here;
        }
        return allowed;
    }

    /**
     * Where a straight move first touches something.
     *
     * @param fraction share of the move it gets through (0 to 1)
     * @param normal   the face it touches, pointing back against the move (unit)
     */
    public record Hit(double fraction, Vec3 normal) {
    }

    /**
     * Sweeps it along {@code motion} (any direction): the first obstacle it touches, or null if
     * the whole move is clear. Same method as {@link #collideAlong}, and the touching face is the
     * separating axis that closed last.
     */
    public @Nullable Hit sweep(Vec3 motion, List<AABB> obstacles) {
        double length = motion.length();
        if (length < EPS) return null;
        Vec3[] axes = this.satAxes();
        double best = 1.0;
        Vec3 bestAxis = null;
        for (AABB b : obstacles) {
            double enter = Double.NEGATIVE_INFINITY;
            double exit = Double.POSITIVE_INFINITY;
            Vec3 enterAxis = null;
            Vec3 d = this.center.subtract(middle(b));
            boolean apart = false;
            for (Vec3 l : axes) {
                double p = d.dot(l);
                double r = this.radius(l) + radius(b, l);
                double v = motion.dot(l);
                if (Math.abs(v) < 1.0E-12) {
                    if (Math.abs(p) >= r - EPS) {
                        apart = true;
                        break;
                    }
                    continue;
                }
                double t1 = (-r - p) / v;
                double t2 = (r - p) / v;
                double in = Math.min(t1, t2);
                if (in > enter) {
                    enter = in;
                    enterAxis = l;
                }
                exit = Math.min(exit, Math.max(t1, t2));
                if (enter >= exit) {
                    apart = true;
                    break;
                }
            }
            // Overlapping for no time at all (touching, and moving off or along it): no hit
            if (apart || enterAxis == null || exit * length <= EPS || enter >= best) continue;
            if (enter < 0.0) {
                Vec3 out = this.pushOut(b);
                if (out != null) {
                    // Already inside it (a hair, from rounding): free to move out or along, not deeper
                    if (motion.dot(out) < 0.0) {
                        best = 0.0;
                        bestAxis = out.normalize();
                    }
                    continue;
                }
                // Only touching it (within rounding) and moving into it: stopped right here
            }
            best = Math.max(0.0, enter);
            bestAxis = enterAxis;
        }
        if (bestAxis == null) return null;
        Vec3 normal = bestAxis.dot(motion) > 0 ? bestAxis.scale(-1.0) : bestAxis;
        return new Hit(best, normal);
    }

    /**
     * How far it actually moves, sliding along whatever it touches (up to four contacts: a face,
     * the crease between two, the corner of three). Unlike moving one world axis at a time, this
     * slides along tilted contacts, such as its own tilted underside resting on an edge.
     */
    public Vec3 collideAndSlide(Vec3 motion, List<AABB> obstacles) {
        Vec3 remaining = motion;
        Vec3 total = Vec3.ZERO;
        OrientedBox box = this;
        for (int i = 0; i < 4 && remaining.lengthSqr() > EPS * EPS; i++) {
            Hit hit = box.sweep(remaining, obstacles);
            if (hit == null) {
                total = total.add(remaining);
                break;
            }
            Vec3 step = remaining.scale(hit.fraction());
            total = total.add(step);
            box = box.move(step);
            Vec3 rest = remaining.scale(1.0 - hit.fraction());
            remaining = rest.subtract(hit.normal().scale(rest.dot(hit.normal())));
        }
        return total;
    }

    /** Vanilla's order (Y, then the bigger of X and Z, then the other): how far it actually moves. */
    public Vec3 collide(Vec3 movement, List<AABB> obstacles) {
        double x = movement.x, y = movement.y, z = movement.z;
        OrientedBox box = this;
        if (y != 0.0) {
            y = box.collideAlong(Direction.Axis.Y, y, obstacles);
            box = box.move(new Vec3(0.0, y, 0.0));
        }
        if (Math.abs(x) >= Math.abs(z)) {
            if (x != 0.0) {
                x = box.collideAlong(Direction.Axis.X, x, obstacles);
                box = box.move(new Vec3(x, 0.0, 0.0));
            }
            if (z != 0.0) z = box.collideAlong(Direction.Axis.Z, z, obstacles);
        } else {
            if (z != 0.0) {
                z = box.collideAlong(Direction.Axis.Z, z, obstacles);
                box = box.move(new Vec3(0.0, 0.0, z));
            }
            if (x != 0.0) x = box.collideAlong(Direction.Axis.X, x, obstacles);
        }
        return new Vec3(x, y, z);
    }

    // ---------------------------------------------------------------- picking, volume

    /** Where a ray from {@code from} to {@code to} first enters it (the start, if it starts inside), or null. */
    public @Nullable Vec3 clip(Vec3 from, Vec3 to) {
        Vec3 o = this.toLocal(from.subtract(this.center));
        Vec3 dir = this.toLocal(to.subtract(from));
        double tMin = 0.0, tMax = 1.0;
        for (int i = 0; i < 3; i++) {
            double oi = o.get(AXES[i]), di = dir.get(AXES[i]), h = this.half[i];
            if (Math.abs(di) < 1.0E-12) {
                if (oi < -h || oi > h) return null;
                continue;
            }
            double t1 = (-h - oi) / di, t2 = (h - oi) / di;
            tMin = Math.max(tMin, Math.min(t1, t2));
            tMax = Math.min(tMax, Math.max(t1, t2));
            if (tMin > tMax) return null;
        }
        return from.add(to.subtract(from).scale(tMin));
    }

    public boolean contains(Vec3 point) {
        Vec3 p = this.toLocal(point.subtract(this.center));
        return Math.abs(p.x) <= this.half[0] && Math.abs(p.y) <= this.half[1] && Math.abs(p.z) <= this.half[2];
    }

    /**
     * Share of its volume (0 to 1) inside any of {@code solids}, measured at {@code n}³ evenly
     * spread points. Overlapping solids count once, so a block made of several boxes (stairs)
     * works. Accurate to about {@code 1/n} of a side, which is plenty for a threshold.
     */
    public double fillFraction(List<AABB> solids, int n) {
        if (solids.isEmpty()) return 0.0;
        int inside = 0;
        for (int i = 0; i < n; i++) {
            Vec3 a = this.axes[0].scale(((i + 0.5) / n * 2 - 1) * this.half[0]);
            for (int j = 0; j < n; j++) {
                Vec3 ab = a.add(this.axes[1].scale(((j + 0.5) / n * 2 - 1) * this.half[1]));
                for (int k = 0; k < n; k++) {
                    Vec3 p = this.center.add(ab).add(this.axes[2].scale(((k + 0.5) / n * 2 - 1) * this.half[2]));
                    for (AABB s : solids) {
                        if (p.x > s.minX && p.x < s.maxX && p.y > s.minY && p.y < s.maxY && p.z > s.minZ && p.z < s.maxZ) {
                            inside++;
                            break;
                        }
                    }
                }
            }
        }
        return inside / (double) (n * n * n);
    }

    private Vec3 toLocal(Vec3 world) {
        return new Vec3(world.dot(this.axes[0]), world.dot(this.axes[1]), world.dot(this.axes[2]));
    }

    /** Its 8 corners (for drawing it). */
    public Vec3[] corners() {
        Vec3[] out = new Vec3[8];
        int n = 0;
        for (int sx = -1; sx <= 1; sx += 2) {
            for (int sy = -1; sy <= 1; sy += 2) {
                for (int sz = -1; sz <= 1; sz += 2) {
                    out[n++] = this.center
                            .add(this.axes[0].scale(sx * this.half[0]))
                            .add(this.axes[1].scale(sy * this.half[1]))
                            .add(this.axes[2].scale(sz * this.half[2]));
                }
            }
        }
        return out;
    }
}
