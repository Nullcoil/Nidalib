package net.nullcoil.nidalib.climbing;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Predicate;

/**
 * Which way is "up" for a climber, read off the blocks around it.
 *
 * <p>The distance from a point to the nearest block is exact and cheap (the nearest point of
 * each collision box), and its direction is the way out from that surface. Taken at one point
 * that direction jumps at inner corners, so it's taken at 15 points spread around the body and
 * averaged:
 * <ul>
 *     <li>a flat floor or wall made of many blocks gives exactly its own up (the nearest point
 *     is straight below every sample, whichever block it's on), so there are no seams;</li>
 *     <li>at an outer edge the nearest point is the edge itself, and the direction swings round
 *     it smoothly as the body moves;</li>
 *     <li>at an inner corner, samples on each side see a different face, and the average leans
 *     between them over the width of the spread.</li>
 * </ul>
 *
 * <p>A block only counts through faces that are actually open: where two blocks meet (the seam
 * between two ceiling blocks, say) the nearest point of one is an edge whose direction looks
 * like a side face, but that side is covered by its neighbour, so it counts as the face that's
 * really there (the ceiling), or not at all.
 *
 * <p>Two biases decide between faces at about the same distance: a face behind its back (on the
 * far side of its current up) counts as further away, so a low ceiling doesn't flip it over; and
 * a face it wants to be on (from its path) counts as nearer, which is what starts a climb, a
 * climb down, or a step onto a ceiling. Faces it isn't allowed on are ignored entirely.
 */
public final class SurfaceField {
    /** Samples sit this far out from the middle, as a share of the smaller of its width and height. */
    private static final double SPREAD = 0.3;
    /** How much further away a face straight behind its back counts (blocks). */
    private static final double BEHIND = 1.0;
    /** How much nearer the face it wants to be on counts (blocks). */
    private static final double WANTED = 0.6;
    /** Only faces within this of the wanted direction get the bonus (cosine). */
    private static final double WANTED_CONE = 0.7;

    private static final Vec3[] OFFSETS;

    static {
        OFFSETS = new Vec3[15];
        int n = 0;
        OFFSETS[n++] = Vec3.ZERO;
        for (int axis = 0; axis < 3; axis++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                OFFSETS[n++] = new Vec3(axis == 0 ? sign : 0, axis == 1 ? sign : 0, axis == 2 ? sign : 0);
            }
        }
        double d = 1.0 / Math.sqrt(3.0);
        for (int sx = -1; sx <= 1; sx += 2) {
            for (int sy = -1; sy <= 1; sy += 2) {
                for (int sz = -1; sz <= 1; sz += 2) OFFSETS[n++] = new Vec3(sx * d, sy * d, sz * d);
            }
        }
    }

    private SurfaceField() {
    }

    /**
     * What it reads.
     *
     * @param normal    the averaged up, or null if nothing it can stand on is in range
     * @param gap       how far the box is from the nearest face it can stand on (estimate; may be slightly negative when touching)
     * @param face      that nearest face
     * @param climbGap  same, counting only walls and ceilings
     * @param climbFace that nearest wall or ceiling, or null
     */
    public record Reading(@Nullable Vec3 normal, double gap, @Nullable Direction face, double climbGap, @Nullable Direction climbFace) {
        public static final Reading NOTHING = new Reading(null, Double.MAX_VALUE, null, Double.MAX_VALUE, null);
    }

    /**
     * @param solids  collision boxes near it (blocks it can stand on)
     * @param box     its oriented box
     * @param up      its current up (faces behind it count as further)
     * @param wanted  the up of the face it wants to be on, or null
     * @param allowed faces it can stand on (as directions from it to the face): what the gaps count
     * @param leanOn  faces the normal follows (on the floor, just the floor: walking past a wall
     *                shouldn't lean it toward the wall)
     */
    public static Reading read(List<AABB> solids, OrientedBox box, Vec3 up, @Nullable Vec3 wanted,
                               Predicate<Direction> allowed, Predicate<Direction> leanOn) {
        if (solids.isEmpty()) return Reading.NOTHING;
        Vec3 center = box.center();
        double spread = SPREAD * 2.0 * Math.min(box.half(0), box.half(1));

        double sx = 0, sy = 0, sz = 0;
        int used = 0;
        double gap = Double.MAX_VALUE, climbGap = Double.MAX_VALUE;
        Direction face = null, climbFace = null;

        for (int i = 0; i < OFFSETS.length; i++) {
            Vec3 p = center.add(OFFSETS[i].scale(spread));
            int n = solids.size();
            double[] dist = new double[n];
            Integer[] order = new Integer[n];
            boolean inside = false;
            for (int k = 0; k < n; k++) {
                AABB b = solids.get(k);
                double dx = p.x - clamp(p.x, b.minX, b.maxX), dy = p.y - clamp(p.y, b.minY, b.maxY), dz = p.z - clamp(p.z, b.minZ, b.maxZ);
                dist[k] = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (dist[k] < 1.0E-9) inside = true;
                order[k] = k;
            }
            if (inside) continue;
            java.util.Arrays.sort(order, (a, b) -> Double.compare(dist[a], dist[b]));

            double bestScore = Double.MAX_VALUE;
            Vec3 bestDir = null;
            for (int k : order) {
                double d = dist[k];
                // Nothing further away can beat the best (the wanted bonus is the most a face gains)
                if (d - WANTED >= bestScore && (i != 0 || (d >= gap + 2.0 && d >= climbGap + 2.0))) break;
                Contact c = contact(solids, k, p);
                if (c == null || !allowed.test(c.face)) continue;

                if (leanOn.test(c.face)) {
                    double score = d + BEHIND * Math.max(0.0, -c.dir.dot(up));
                    if (wanted != null) score -= WANTED * clamp((c.dir.dot(wanted) - WANTED_CONE) / (1.0 - WANTED_CONE), 0.0, 1.0);
                    if (score < bestScore) {
                        bestScore = score;
                        bestDir = c.dir;
                    }
                }

                if (i == 0) {
                    // How far the box is from this face: centre distance minus how far the box reaches that way
                    double reach = box.half(0) * Math.abs(box.axis(0).dot(c.dir)) + box.half(1) * Math.abs(box.axis(1).dot(c.dir)) + box.half(2) * Math.abs(box.axis(2).dot(c.dir));
                    double g = d - reach;
                    if (g < gap) {
                        gap = g;
                        face = c.face;
                    }
                    if (c.face != Direction.DOWN && g < climbGap) {
                        climbGap = g;
                        climbFace = c.face;
                    }
                }
            }
            if (bestDir == null) continue;
            sx += bestDir.x;
            sy += bestDir.y;
            sz += bestDir.z;
            used++;
        }

        Vec3 normal = null;
        double length = Math.sqrt(sx * sx + sy * sy + sz * sz);
        if (used > 0 && length > 1.0E-6) normal = new Vec3(sx / length, sy / length, sz / length);
        return new Reading(normal, gap, face, climbGap, climbFace);
    }

    private record Contact(Vec3 dir, Direction face) {
    }

    /**
     * The nearest point of box {@code k} to {@code p}, the way out from it, and which face of the
     * box it's on (as a direction from {@code p} to the face). The nearest point can be an edge
     * or corner, which touches faces on two or three axes: it's on the most direct of those that
     * isn't covered by another box there. Null if all of them are covered (a seam between boxes).
     */
    private static @Nullable Contact contact(List<AABB> solids, int k, Vec3 p) {
        AABB b = solids.get(k);
        double qx = clamp(p.x, b.minX, b.maxX), qy = clamp(p.y, b.minY, b.maxY), qz = clamp(p.z, b.minZ, b.maxZ);
        double dx = p.x - qx, dy = p.y - qy, dz = p.z - qz;
        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        Vec3 dir = new Vec3(dx / d, dy / d, dz / d);
        double[] comp = {dx, dy, dz};
        // Contact axes, most direct first
        int[] axes = {0, 1, 2};
        for (int a = 0; a < 2; a++) {
            for (int c = a + 1; c < 3; c++) {
                if (Math.abs(comp[axes[c]]) > Math.abs(comp[axes[a]])) {
                    int t = axes[a];
                    axes[a] = axes[c];
                    axes[c] = t;
                }
            }
        }
        double eps = 1.0E-4;
        for (int axis : axes) {
            if (Math.abs(comp[axis]) < 1.0E-9) continue;
            // Just outside this face, and just in from the box's other edges at this point
            double[] probe = {qx, qy, qz};
            for (int other = 0; other < 3; other++) {
                if (other == axis) probe[other] += Math.signum(comp[other]) * eps;
                else if (Math.abs(comp[other]) > 1.0E-9) probe[other] -= Math.signum(comp[other]) * eps;
            }
            if (!coveredBy(solids, k, probe)) {
                Direction face = switch (axis) {
                    case 0 -> comp[0] > 0 ? Direction.WEST : Direction.EAST;
                    case 1 -> comp[1] > 0 ? Direction.DOWN : Direction.UP;
                    default -> comp[2] > 0 ? Direction.NORTH : Direction.SOUTH;
                };
                return new Contact(dir, face);
            }
        }
        return null;
    }

    private static boolean coveredBy(List<AABB> solids, int except, double[] p) {
        for (int k = 0; k < solids.size(); k++) {
            if (k == except) continue;
            AABB o = solids.get(k);
            // Inclusive: the point can sit exactly on a seam between boxes (it's level with the mob)
            if (p[0] >= o.minX && p[0] <= o.maxX && p[1] >= o.minY && p[1] <= o.maxY && p[2] >= o.minZ && p[2] <= o.maxZ) return true;
        }
        return false;
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : Math.min(v, hi);
    }
}
