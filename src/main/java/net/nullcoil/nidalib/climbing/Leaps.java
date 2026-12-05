package net.nullcoil.nidalib.climbing;

import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Leaps: jumps aimed at a point, worked out with Minecraft's own air physics, so pathfinding
 * only plans leaps a mob can make and the mob lands where the path said.
 *
 * <p>In the air, each tick a mob moves by its velocity, then gravity takes {@link #GRAVITY} off
 * its vertical speed and drag scales it ({@link #DRAG_Y} vertically, {@link #DRAG_XZ} sideways).
 * That makes where it is after {@code T} ticks a fixed linear function of its launch velocity,
 * so for each flight time there's exactly one launch velocity that hits the point; the leap
 * uses whichever flight time needs the least launch speed.
 *
 * <p>How far it can leap comes from its jump strength attribute: it can clear a gap as wide as
 * it can jump high ({@link #jumpHeight}; about 1.25 blocks for vanilla's 0.42), whichever way
 * the gap goes. Across a gap its body has to get from one side to the other as well, so it
 * launches hard enough to carry its centre that far plus its own width ({@link #maxSpeed}).
 */
public final class Leaps {
    public static final double GRAVITY = 0.08;
    public static final double DRAG_Y = 0.98;
    public static final double DRAG_XZ = 0.91;
    private static final int MIN_TICKS = 2;
    private static final int MAX_TICKS = 30;

    private Leaps() {
    }

    /**
     * A leap.
     *
     * @param velocity launch velocity
     * @param ticks    ticks until it gets there
     */
    public record Leap(Vec3 velocity, int ticks) {
    }

    /** How high a plain jump at this strength goes (vanilla's 0.42: about 1.25 blocks). */
    public static double jumpHeight(double jumpStrength) {
        double height = 0.0, v = jumpStrength;
        while (v > 0.0) {
            height += v;
            v = (v - GRAVITY) * DRAG_Y;
        }
        return height;
    }

    /**
     * Fastest it can launch: enough to carry its centre, level, across a gap as wide as its jump
     * height plus its own width (starting against one side of the gap, ending against the other).
     */
    public static double maxSpeed(double jumpStrength, double width) {
        if (jumpStrength <= 0.0) return 0.0;
        Leap leap = solve(new Vec3(jumpHeight(jumpStrength) + width, 0.0, 0.0), Double.MAX_VALUE);
        return leap != null ? Math.max(jumpStrength, leap.velocity().length()) : jumpStrength;
    }

    /** The launch that reaches {@code delta} (from where it is now) with the least speed, or null if that's faster than {@code maxSpeed}. */
    public static @Nullable Leap solve(Vec3 delta, double maxSpeed) {
        Leap best = null;
        double bestSpeed = Double.MAX_VALUE;
        double fPow = 1.0, yPow = 1.0;   // drag^k
        double sideways = 0.0;          // sum of DRAG_XZ^k: sideways distance per unit of launch speed
        double upward = 0.0;            // sum of DRAG_Y^k: height per unit of launch speed
        double fallen = 0.0;            // height lost to gravity alone
        double gravityVelocity = 0.0;   // vertical speed lost to gravity so far
        for (int t = 1; t <= MAX_TICKS; t++) {
            // Tick t-1's move uses the velocity after t-1 rounds of gravity and drag
            sideways += fPow;
            upward += yPow;
            fallen += gravityVelocity;
            fPow *= DRAG_XZ;
            yPow *= DRAG_Y;
            gravityVelocity = (gravityVelocity + GRAVITY) * DRAG_Y;
            if (t < MIN_TICKS) continue;
            Vec3 v = new Vec3(delta.x / sideways, (delta.y + fallen) / upward, delta.z / sideways);
            double speed = v.length();
            if (speed < bestSpeed) {
                bestSpeed = speed;
                best = new Leap(v, t);
            }
        }
        return best != null && bestSpeed <= maxSpeed ? best : null;
    }

    /** Where a launch at {@code velocity} is after {@code ticks} ticks in the air (for checking). */
    public static Vec3 simulate(Vec3 velocity, int ticks) {
        Vec3 pos = Vec3.ZERO;
        Vec3 v = velocity;
        for (int t = 0; t < ticks; t++) {
            pos = pos.add(v);
            v = new Vec3(v.x * DRAG_XZ, (v.y - GRAVITY) * DRAG_Y, v.z * DRAG_XZ);
        }
        return pos;
    }

    /**
     * Path spots a leap could go to, as block offsets: straight up or down, and out in the 8
     * directions round it (one block higher, level, or one lower), from 2 blocks to {@code reach}.
     * Nearest first.
     */
    public static List<int[]> offsets(int reach) {
        List<int[]> out = new ArrayList<>();
        int[][] around = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        for (int d = 2; d <= reach; d++) {
            out.add(new int[]{0, d, 0});
            out.add(new int[]{0, -d, 0});
            for (int[] a : around) {
                for (int dy = -1; dy <= 1; dy++) out.add(new int[]{a[0] * d, dy, a[1] * d});
            }
        }
        return out;
    }

    /**
     * Whether it can leap between two path spots this far apart (block offset). Its body needn't
     * start or end in the middle of a spot: up to {@code slack} (a spot's width minus its own)
     * is taken off the distance across.
     */
    public static boolean canLeap(int dx, int dy, int dz, double maxSpeed, double slack) {
        double across = Math.sqrt(dx * dx + dz * dz);
        double shorter = across > 0.0 ? Math.max(0.0, across - slack) / across : 1.0;
        return solve(new Vec3(dx * shorter, dy, dz * shorter), maxSpeed) != null;
    }

    /** Furthest (whole blocks, level, straight out) it can leap between path spots: what {@link #offsets} needs. */
    public static int reach(double maxSpeed, double slack) {
        int reach = 1;
        for (int d = 2; d <= 8; d++) {
            if (!canLeap(d, 0, 0, maxSpeed, slack)) break;
            reach = d;
        }
        return reach;
    }
}
