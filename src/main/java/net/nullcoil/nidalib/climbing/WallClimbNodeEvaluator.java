package net.nullcoil.nidalib.climbing;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

/**
 * Walking pathfinding, plus nodes on walls (and ceilings, if the mob allows them).
 *
 * <p>Floor nodes are vanilla's. On top of those, from any node it can step one block in each of
 * the six directions to an open spot that touches a face it can climb. Spots that only touch a
 * climbable block at an edge or corner (just over the top of a wall, round an outer corner) are
 * allowed one step out from a supported spot, so paths can crest walls and wrap round pillars.
 *
 * <p>If the mob jumps ({@link ClimbSettings#jumps}), it can also leap: to a spot 2 or more blocks
 * away across a gap, if it's strong enough to make that leap ({@link Leaps}); and a step between
 * spots on opposite faces (floor to ceiling, a wall to the wall across) is a leap too, which a
 * mob that doesn't jump can't take.
 */
public class WallClimbNodeEvaluator extends WalkNodeEvaluator {
    /** Extra cost of an edge spot, so paths don't hug edges when they don't need to. */
    private static final float EDGE_COST = 1.0F;
    /** Extra cost of a leap (on top of its length), so it walks or climbs when that's about as short. */
    private static final float LEAP_COST = 0.5F;

    private double leapKeyStrength = -1.0, leapKeyWidth = -1.0;
    private double leapMaxSpeed;
    private java.util.List<int[]> leapOffsets = java.util.List.of();

    private final BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();

    @Override
    public Node getStart() {
        // Vanilla drops the start to the ground below; on a wall, start where it is
        WallClimbing climbing = WallClimbing.get(this.mob);
        if (climbing != null && climbing.isClimbing()) {
            int x = Mth.floor(this.mob.getX() - this.entityWidth * 0.5 + 0.5);
            int y = Mth.floor(this.mob.getY() + 0.1);
            int z = Mth.floor(this.mob.getZ() - this.entityDepth * 0.5 + 0.5);
            Node node = this.getNode(x, y, z);
            node.type = this.getCachedPathType(x, y, z);
            node.costMalus = this.mob.getPathfindingMalus(node.type);
            return node;
        }
        return super.getStart();
    }

    @Override
    public int getNeighbors(Node[] neighbors, Node node) {
        int count = super.getNeighbors(neighbors, node);
        ClimbSettings climber = WallClimbers.get(this.mob);
        if (climber == null) return count;

        boolean fromSupported = node.type == PathType.WALKABLE || this.isSupported(climber, node.x, node.y, node.z);
        int fromMask = this.mask(climber, node.x, node.y, node.z);
        for (Direction dir : Direction.values()) {
            if (count >= neighbors.length) break;
            Node next = this.climbNode(climber, node.x + dir.getStepX(), node.y + dir.getStepY(), node.z + dir.getStepZ(), fromSupported, fromMask);
            if (next != null && !contains(neighbors, count, next)) {
                neighbors[count++] = next;
            }
        }
        if (climber.jumps() && fromMask != 0) count = this.addLeaps(climber, neighbors, count, node);
        return count;
    }

    /** Leaps across gaps from this spot, to spots it can reach (see {@link Leaps#offsets}). */
    private int addLeaps(ClimbSettings climber, Node[] neighbors, int count, Node from) {
        double strength = this.mob.getAttributeValue(Attributes.JUMP_STRENGTH);
        double width = this.mob.getBbWidth();
        double slack = Math.max(0.0, this.entityWidth - width);
        if (strength != this.leapKeyStrength || width != this.leapKeyWidth) {
            this.leapKeyStrength = strength;
            this.leapKeyWidth = width;
            this.leapMaxSpeed = Leaps.maxSpeed(strength, width);
            this.leapOffsets = Leaps.offsets(Leaps.reach(this.leapMaxSpeed, slack));
        }
        for (int[] o : this.leapOffsets) {
            if (count >= neighbors.length) break;
            int x = from.x + o[0], y = from.y + o[1], z = from.z + o[2];
            PathType type = this.getCachedPathType(x, y, z);
            float malus = this.mob.getPathfindingMalus(type);
            if (malus < 0.0F || this.mask(climber, x, y, z) == 0) continue;
            if (!this.leapClear(climber, from, o)) continue;
            if (!Leaps.canLeap(o[0], o[1], o[2], this.leapMaxSpeed, slack)) continue;
            Node node = this.getNode(x, y, z);
            if (node.closed || contains(neighbors, count, node)) continue;
            node.type = type;
            node.costMalus = Math.max(node.costMalus, malus + LEAP_COST);
            neighbors[count++] = node;
        }
        return count;
    }

    /** Every spot along the leap has room for it, and at least one touches nothing (it really is a gap). */
    private boolean leapClear(ClimbSettings climber, Node from, int[] o) {
        int steps = Math.max(Math.abs(o[0]), Math.max(Math.abs(o[1]), Math.abs(o[2])));
        boolean gap = false;
        for (int k = 1; k < steps; k++) {
            int x = from.x + Math.round((float) o[0] * k / steps);
            int y = from.y + Math.round((float) o[1] * k / steps);
            int z = from.z + Math.round((float) o[2] * k / steps);
            if (this.mob.getPathfindingMalus(this.getCachedPathType(x, y, z)) < 0.0F) return false;
            if (this.mask(climber, x, y, z) == 0) gap = true;
        }
        return gap;
    }

    /** Faces it can stand on that its footprint at this spot is right up against ({@link PathSides#supportMask}). */
    private int mask(ClimbSettings climber, int x, int y, int z) {
        return PathSides.supportMask(this::isSolid, x, y, z, this.entityWidth, this.entityHeight, this.entityDepth, climber::canClimbOn);
    }

    private boolean isSolid(int x, int y, int z) {
        this.scratch.set(x, y, z);
        return !this.currentContext.getBlockState(this.scratch).getCollisionShape(this.currentContext.level(), this.scratch).isEmpty();
    }

    private @Nullable Node climbNode(ClimbSettings climber, int x, int y, int z, boolean fromSupported, int fromMask) {
        PathType type = this.getCachedPathType(x, y, z);
        float malus = this.mob.getPathfindingMalus(type);
        if (malus < 0.0F) return null;

        boolean supported = type == PathType.WALKABLE || this.isSupported(climber, x, y, z);
        if (!supported && !(fromSupported && this.isNearSupport(climber, x, y, z))) return null;

        // Floor to ceiling, a wall to the wall across: only by leaping
        boolean leap = PathSides.needsLeap(fromMask, this.mask(climber, x, y, z));
        if (leap && !climber.jumps()) return null;

        Node node = this.getNode(x, y, z);
        if (node.closed) return null;
        node.type = type;
        float cost = malus + (type == PathType.WALKABLE ? 0.0F : climber.pathCost()) + (supported ? 0.0F : EDGE_COST) + (leap ? LEAP_COST : 0.0F);
        node.costMalus = Math.max(node.costMalus, cost);
        return node;
    }

    private static boolean contains(Node[] nodes, int count, Node node) {
        for (int i = 0; i < count; i++) {
            if (nodes[i] == node) return true;
        }
        return false;
    }

    /** Whether the mob's footprint at this node is right against a face it can climb, with room for its turned box there. */
    private boolean isSupported(ClimbSettings climber, int x, int y, int z) {
        int w = this.entityWidth, h = this.entityHeight, d = this.entityDepth;
        if (climber.canClimbOn(Direction.NORTH) && this.anySolid(x, x + w - 1, y, y + h - 1, z - 1, z - 1) && this.fits(Direction.NORTH, x, y, z)) return true;
        if (climber.canClimbOn(Direction.SOUTH) && this.anySolid(x, x + w - 1, y, y + h - 1, z + d, z + d) && this.fits(Direction.SOUTH, x, y, z)) return true;
        if (climber.canClimbOn(Direction.WEST) && this.anySolid(x - 1, x - 1, y, y + h - 1, z, z + d - 1) && this.fits(Direction.WEST, x, y, z)) return true;
        if (climber.canClimbOn(Direction.EAST) && this.anySolid(x + w, x + w, y, y + h - 1, z, z + d - 1) && this.fits(Direction.EAST, x, y, z)) return true;
        return climber.canClimbOn(Direction.UP) && this.anySolid(x, x + w - 1, y + h, y + h, z, z + d - 1);
    }

    /**
     * Whether its box, turned onto a wall on that side (what its adaptive box grows toward there,
     * facing up or down the wall), fits at this node: flush against the wall, from the bottom of
     * the node up, centered across the node's footprint. (Ceilings use vanilla's checks: turned
     * upside down its box is the same size.)
     */
    private boolean fits(Direction wall, int x, int y, int z) {
        double w = this.mob.getBbWidth();
        double h = this.mob.getBbHeight();
        double cx = x + this.entityWidth * 0.5;
        double cz = z + this.entityDepth * 0.5;
        AABB box = switch (wall) {
            case NORTH -> new AABB(cx - w / 2, y, z, cx + w / 2, y + w, z + h);
            case SOUTH -> new AABB(cx - w / 2, y, z + this.entityDepth - h, cx + w / 2, y + w, z + this.entityDepth);
            case WEST -> new AABB(x, y, cz - w / 2, x + h, y + w, cz + w / 2);
            case EAST -> new AABB(x + this.entityWidth - h, y, cz - w / 2, x + this.entityWidth, y + w, cz + w / 2);
            default -> null;
        };
        return box == null || this.currentContext.level().noCollision(box.deflate(1.0E-5));
    }

    /** Whether anything solid is diagonally next to the footprint (edges and corners). */
    private boolean isNearSupport(ClimbSettings climber, int x, int y, int z) {
        int w = this.entityWidth, h = this.entityHeight, d = this.entityDepth;
        int top = climber.canClimbOn(Direction.UP) ? y + h : y + h - 1;
        return this.anySolid(x - 1, x + w, y - 1, top, z - 1, z + d);
    }

    private boolean anySolid(int x0, int x1, int y0, int y1, int z0, int z1) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    this.scratch.set(x, y, z);
                    BlockState state = this.currentContext.getBlockState(this.scratch);
                    if (!state.getCollisionShape(this.currentContext.level(), this.scratch).isEmpty()) return true;
                }
            }
        }
        return false;
    }
}
