package net.nullcoil.nidalib.climbing;

import net.minecraft.core.Direction;

import java.util.function.Predicate;

/**
 * Which face each spot of a path is meant to be walked on. A spot at the foot of a wall touches
 * both the floor and the wall; whether it's "on the floor" or "on the wall" depends on where the
 * path goes next. That choice is what tells a climber to start climbing, stop, or step onto a
 * ceiling (see {@link SurfaceField}).
 */
public final class PathSides {
    private static final Direction[] PREFERENCE = {
            Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, Direction.UP
    };

    private PathSides() {
    }

    /** Whether the block at a position is solid (has a collision shape). */
    @FunctionalInterface
    public interface Solid {
        boolean at(int x, int y, int z);
    }

    public static int bit(Direction face) {
        return 1 << face.get3DDataValue();
    }

    /**
     * Faces a body of {@code w × h × d} blocks at this spot is right up against, as bits
     * ({@link #bit}), counting only faces it's allowed on.
     */
    public static int supportMask(Solid solid, int x, int y, int z, int w, int h, int d, Predicate<Direction> allowed) {
        int mask = 0;
        if (allowed.test(Direction.DOWN) && any(solid, x, x + w - 1, y - 1, y - 1, z, z + d - 1)) mask |= bit(Direction.DOWN);
        if (allowed.test(Direction.UP) && any(solid, x, x + w - 1, y + h, y + h, z, z + d - 1)) mask |= bit(Direction.UP);
        if (allowed.test(Direction.NORTH) && any(solid, x, x + w - 1, y, y + h - 1, z - 1, z - 1)) mask |= bit(Direction.NORTH);
        if (allowed.test(Direction.SOUTH) && any(solid, x, x + w - 1, y, y + h - 1, z + d, z + d)) mask |= bit(Direction.SOUTH);
        if (allowed.test(Direction.WEST) && any(solid, x - 1, x - 1, y, y + h - 1, z, z + d - 1)) mask |= bit(Direction.WEST);
        if (allowed.test(Direction.EAST) && any(solid, x + w, x + w, y, y + h - 1, z, z + d - 1)) mask |= bit(Direction.EAST);
        return mask;
    }

    private static boolean any(Solid solid, int x0, int x1, int y0, int y1, int z0, int z1) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    if (solid.at(x, y, z)) return true;
                }
            }
        }
        return false;
    }

    /**
     * The face for each spot, from each spot's support mask and where the path goes from it:
     * <ul>
     *     <li>prefer faces the step to the next spot runs along (going up from the foot of a wall
     *     runs along the wall, not the floor; walking beside a wall runs along both);</li>
     *     <li>then faces it shares with the next spot that touches anything;</li>
     *     <li>then the face it was already on, so it doesn't flicker;</li>
     *     <li>then floor, walls, ceiling;</li>
     *     <li>a spot touching nothing (just over an edge) takes the face of the next spot that
     *     does: where it's heading.</li>
     * </ul>
     *
     * @param masks support masks ({@link #supportMask})
     * @param steps for each spot, the step from it to the next spot (x, y, z; the last spot uses the step into it)
     */
    public static Direction[] choose(int[] masks, int[][] steps) {
        int count = masks.length;
        Direction[] sides = new Direction[count];
        Direction previous = null;
        for (int i = 0; i < count; i++) {
            int mask = masks[i];
            if (mask == 0) continue;
            int next = 0;
            for (int j = i + 1; j < count && next == 0; j++) next = masks[j];

            int candidates = mask;
            int along = mask & alongMask(steps[i]);
            if (along != 0) candidates = along;
            int shared = candidates & next;
            if (shared != 0) candidates = shared;

            sides[i] = pick(candidates, previous);
            previous = sides[i];
        }
        // Spots over an edge: where it's heading, or failing that where it came from
        Direction ahead = null;
        for (int i = count - 1; i >= 0; i--) {
            if (sides[i] != null) ahead = sides[i];
            else sides[i] = ahead;
        }
        Direction behind = Direction.DOWN;
        for (int i = 0; i < count; i++) {
            if (sides[i] != null) behind = sides[i];
            else sides[i] = behind;
        }
        return sides;
    }

    /** Faces a step runs along (the step is at right angles to their up). */
    private static int alongMask(int[] step) {
        int mask = 0;
        for (Direction d : Direction.values()) {
            if (d.getStepX() * step[0] + d.getStepY() * step[1] + d.getStepZ() * step[2] == 0) mask |= bit(d);
        }
        return mask;
    }

    /**
     * Whether a step between spots with these support masks can only be made by leaping: every
     * face the first touches is opposite every face the second touches (floor to ceiling, a wall
     * to the wall across). Spots touching nothing (over an edge) never need one.
     */
    public static boolean needsLeap(int fromMask, int toMask) {
        if (fromMask == 0 || toMask == 0) return false;
        for (Direction a : Direction.values()) {
            if ((fromMask & bit(a)) == 0) continue;
            for (Direction b : Direction.values()) {
                if ((toMask & bit(b)) != 0 && b != a.getOpposite()) return false;
            }
        }
        return true;
    }

    private static Direction pick(int mask, Direction previous) {
        if (previous != null && (mask & bit(previous)) != 0) return previous;
        for (Direction d : PREFERENCE) {
            if ((mask & bit(d)) != 0) return d;
        }
        return Direction.DOWN;
    }
}
