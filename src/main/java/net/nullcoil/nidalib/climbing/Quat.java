package net.nullcoil.nidalib.climbing;

import net.minecraft.world.phys.Vec3;

/**
 * A rotation (unit quaternion, doubles) for the climbing core, which stays free of client and
 * math-library classes so it runs the same in game and in tests. Immutable. Convert to JOML with
 * {@code new Quaternionf((float) q.x, (float) q.y, (float) q.z, (float) q.w)}.
 */
public record Quat(double x, double y, double z, double w) {
    public static final Quat IDENTITY = new Quat(0.0, 0.0, 0.0, 1.0);

    public static Quat axisAngle(Vec3 axis, double angle) {
        double s = Math.sin(angle / 2), length = axis.length();
        if (length < 1.0E-12) return IDENTITY;
        return new Quat(axis.x / length * s, axis.y / length * s, axis.z / length * s, Math.cos(angle / 2));
    }

    public static Quat rotationX(double angle) {
        return new Quat(Math.sin(angle / 2), 0.0, 0.0, Math.cos(angle / 2));
    }

    public static Quat rotationY(double angle) {
        return new Quat(0.0, Math.sin(angle / 2), 0.0, Math.cos(angle / 2));
    }

    public static Quat rotationZ(double angle) {
        return new Quat(0.0, 0.0, Math.sin(angle / 2), Math.cos(angle / 2));
    }

    /** The smallest rotation taking unit vector {@code from} to unit vector {@code to}. */
    public static Quat rotationTo(Vec3 from, Vec3 to) {
        double dot = from.dot(to);
        if (dot > 1.0 - 1.0E-12) return IDENTITY;
        if (dot < -1.0 + 1.0E-12) {
            // Opposite: any axis at right angles works
            Vec3 axis = Math.abs(from.x) < 0.9 ? new Vec3(1.0, 0.0, 0.0).cross(from) : new Vec3(0.0, 1.0, 0.0).cross(from);
            return axisAngle(axis, Math.PI);
        }
        Vec3 c = from.cross(to);
        return new Quat(c.x, c.y, c.z, 1.0 + dot).normalize();
    }

    public Quat normalize() {
        double length = Math.sqrt(this.x * this.x + this.y * this.y + this.z * this.z + this.w * this.w);
        if (length < 1.0E-12) return IDENTITY;
        return new Quat(this.x / length, this.y / length, this.z / length, this.w / length);
    }

    /** {@code this * o}: {@code o} first, then this (like JOML's {@code mul}). */
    public Quat mul(Quat o) {
        return new Quat(
                this.w * o.x + this.x * o.w + this.y * o.z - this.z * o.y,
                this.w * o.y - this.x * o.z + this.y * o.w + this.z * o.x,
                this.w * o.z + this.x * o.y - this.y * o.x + this.z * o.w,
                this.w * o.w - this.x * o.x - this.y * o.y - this.z * o.z);
    }

    public Quat conjugate() {
        return new Quat(-this.x, -this.y, -this.z, this.w);
    }

    public double dot(Quat o) {
        return this.x * o.x + this.y * o.y + this.z * o.z + this.w * o.w;
    }

    /** Angle between the two rotations (radians, 0 to pi). */
    public double angleTo(Quat o) {
        return 2.0 * Math.acos(Math.min(1.0, Math.abs(this.dot(o))));
    }

    public Vec3 transform(Vec3 v) {
        // v + 2w(q × v) + 2 q × (q × v)
        Vec3 q = new Vec3(this.x, this.y, this.z);
        Vec3 t = q.cross(v).scale(2.0);
        return v.add(t.scale(this.w)).add(q.cross(t));
    }

    public Vec3 transformInverse(Vec3 v) {
        return this.conjugate().transform(v);
    }

    /** Spherical interpolation, the short way round. */
    public Quat slerp(Quat to, double t) {
        double dot = this.dot(to);
        Quat target = to;
        if (dot < 0.0) {
            dot = -dot;
            target = new Quat(-to.x, -to.y, -to.z, -to.w);
        }
        double a, b;
        if (dot > 0.9995) {
            a = 1.0 - t;
            b = t;
        } else {
            double angle = Math.acos(dot), sin = Math.sin(angle);
            a = Math.sin((1.0 - t) * angle) / sin;
            b = Math.sin(t * angle) / sin;
        }
        return new Quat(a * this.x + b * target.x, a * this.y + b * target.y, a * this.z + b * target.z, a * this.w + b * target.w).normalize();
    }

    /** Turns toward {@code to} by at most {@code maxAngle} radians. */
    public Quat turnToward(Quat to, double maxAngle) {
        double angle = this.angleTo(to);
        if (angle <= maxAngle || angle < 1.0E-9) return to;
        return this.slerp(to, maxAngle / angle);
    }

    /** Its own x, y and z axes in the world. */
    public Vec3[] axes() {
        return new Vec3[]{this.transform(new Vec3(1.0, 0.0, 0.0)), this.transform(new Vec3(0.0, 1.0, 0.0)), this.transform(new Vec3(0.0, 0.0, 1.0))};
    }
}
