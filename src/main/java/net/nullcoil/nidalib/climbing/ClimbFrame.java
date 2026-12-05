package net.nullcoil.nidalib.climbing;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * The frame a climber's yaw is measured in: its face's frame (feet toward the face), leaned
 * the least amount that brings its up onto its actual surface normal.
 *
 * <p>The face is coarse (one of six) and only changes with some slack, while the normal moves
 * smoothly. Within one face, leaning is the minimal rotation, so yaw doesn't drift as it rounds
 * an edge; when the face changes, the climber's yaw is re-expressed so it keeps facing the same
 * way in the world ({@link #reexpressYaw}). Together, the whole rotation is continuous.
 */
public final class ClimbFrame {
    private ClimbFrame() {
    }

    /** Unit vector pointing away from a face: its up. */
    public static Vec3 up(Direction face) {
        return new Vec3(-face.getStepX(), -face.getStepY(), -face.getStepZ());
    }

    /** Rotation that turns the model's feet toward {@code face}. */
    public static Quat faceRotation(Direction face) {
        return switch (face) {
            case DOWN -> Quat.IDENTITY;
            case UP -> Quat.rotationX(Math.PI);
            case NORTH -> Quat.rotationX(Math.PI / 2);
            case SOUTH -> Quat.rotationX(-Math.PI / 2);
            case EAST -> Quat.rotationZ(Math.PI / 2);
            case WEST -> Quat.rotationZ(-Math.PI / 2);
        };
    }

    /** The frame for standing on {@code face} with up {@code normal} (before yaw). */
    public static Quat frame(Direction face, Vec3 normal) {
        return Quat.rotationTo(up(face), normal).mul(faceRotation(face));
    }

    /** Frame, then yaw: the whole rotation of the model (and of its box, if it turns with it). */
    public static Quat withYaw(Quat frame, float yaw) {
        return frame.mul(Quat.rotationY(-Math.toRadians(yaw)));
    }

    /** World direction it faces with this yaw in this frame. */
    public static Vec3 forward(Quat frame, float yaw) {
        double rad = Math.toRadians(yaw);
        return frame.transform(new Vec3(-Math.sin(rad), 0.0, Math.cos(rad)));
    }

    /** The yaw in this frame that faces along {@code world}, or null if it points straight off the surface. */
    public static @Nullable Float localYaw(Quat frame, Vec3 world) {
        Vec3 local = frame.transformInverse(world);
        if (local.x * local.x + local.z * local.z < 1.0E-8) return null;
        return (float) Math.toDegrees(Math.atan2(local.z, local.x)) - 90.0F;
    }

    /**
     * The yaw that keeps facing the same way in the world after the frame changes from
     * {@code from} to {@code to}. If its old facing points straight off the new surface (walking
     * square into a wall), it faces away from the old surface instead: up the wall.
     */
    public static float reexpressYaw(Quat from, Quat to, float yaw, Vec3 oldUp) {
        Float local = localYaw(to, forward(from, yaw));
        if (local == null) local = localYaw(to, oldUp);
        return local != null ? local : yaw;
    }

    /** The face whose up is closest to {@code normal}. */
    public static Direction faceOf(Vec3 normal) {
        double ax = Math.abs(normal.x), ay = Math.abs(normal.y), az = Math.abs(normal.z);
        if (ay >= ax && ay >= az) return normal.y >= 0 ? Direction.DOWN : Direction.UP;
        if (ax >= az) return normal.x >= 0 ? Direction.WEST : Direction.EAST;
        return normal.z >= 0 ? Direction.NORTH : Direction.SOUTH;
    }
}
