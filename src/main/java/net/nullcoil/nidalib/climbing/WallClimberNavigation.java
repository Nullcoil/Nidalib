package net.nullcoil.nidalib.climbing;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Navigation for mobs that can climb (see {@link WallClimbers}; Nidalib puts it on them automatically): paths go over floors, up walls and (if allowed) across
 * ceilings, and it keeps following them while it's off the ground. It also works out which face
 * each spot of the path is meant to be walked on ({@link PathSides}) and tells the climber the
 * next one ({@link #getWantedFace}): that's what starts and ends climbs.
 *
 * <p>Unlike vanilla's {@code WallClimberNavigation} (spiders), which paths along the ground and
 * just climbs whatever it bumps into, this one plans the climb. It extends
 * {@code PathNavigation} directly because {@code GroundPathNavigation} moves every target down
 * to the ground below it, which would make spots on walls unreachable.
 */
public class WallClimberNavigation extends PathNavigation {
    private @Nullable Path sidesFor;
    private Direction[] sides = new Direction[0];

    public WallClimberNavigation(Mob mob, Level level) {
        super(mob, level);
    }

    /** The face the path wants it on at its next spot, or null with no path. */
    public @Nullable Direction getWantedFace() {
        Path path = this.path;
        if (path == null || path.isDone()) return null;
        if (path != this.sidesFor) {
            this.sidesFor = path;
            this.sides = this.computeSides(path);
        }
        int next = path.getNextNodeIndex();
        return next >= 0 && next < this.sides.length ? this.sides[next] : null;
    }

    /** Whether the step to its next spot is a leap (the spots are 2 or more blocks apart). */
    public boolean isLeapStep() {
        Path path = this.path;
        if (path == null || path.isDone()) return false;
        int next = path.getNextNodeIndex();
        if (next <= 0 || next >= path.getNodeCount()) return false;
        Node a = path.getNode(next - 1), b = path.getNode(next);
        return Math.max(Math.abs(b.x - a.x), Math.max(Math.abs(b.y - a.y), Math.abs(b.z - a.z))) >= 2;
    }

    private Direction[] computeSides(Path path) {
        ClimbSettings settings = WallClimbers.get(this.mob);
        int count = path.getNodeCount();
        if (settings == null || count == 0) return new Direction[0];
        int w = Mth.floor(this.mob.getBbWidth() + 1.0F);
        int h = Mth.floor(this.mob.getBbHeight() + 1.0F);
        BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
        PathSides.Solid solid = (x, y, z) -> {
            scratch.set(x, y, z);
            return !this.level.getBlockState(scratch).getCollisionShape(this.level, scratch).isEmpty();
        };
        int[] masks = new int[count];
        int[][] steps = new int[count][];
        for (int i = 0; i < count; i++) {
            Node node = path.getNode(i);
            masks[i] = PathSides.supportMask(solid, node.x, node.y, node.z, w, h, w, settings::canClimbOn);
            Node from = i + 1 < count ? node : path.getNode(Math.max(0, i - 1));
            Node to = i + 1 < count ? path.getNode(i + 1) : node;
            steps[i] = new int[]{to.x - from.x, to.y - from.y, to.z - from.z};
        }
        return PathSides.choose(masks, steps);
    }

    @Override
    protected PathFinder createPathFinder(int maxVisitedNodes) {
        this.nodeEvaluator = new WallClimbNodeEvaluator();
        this.nodeEvaluator.setCanPassDoors(true);
        return new PathFinder(this.nodeEvaluator, maxVisitedNodes);
    }

    /** Climbing, and not in the air on a leap (it follows the path again once it lands or grabs). */
    private boolean isClimbing() {
        WallClimbing climbing = WallClimbing.get(this.mob);
        return climbing != null && climbing.isClimbing() && !climbing.isLeaping();
    }

    @Override
    protected Vec3 getTempMobPos() {
        return this.mob.position();
    }

    @Override
    protected boolean canUpdatePath() {
        return this.mob.onGround() || this.isClimbing() || this.mob.isInWater() || this.mob.isInLava() || this.mob.isPassenger();
    }

    /** Random-stroll goals only pick "stable" spots: spots on climbable faces count too. */
    @Override
    public boolean isStableDestination(BlockPos pos) {
        if (super.isStableDestination(pos)) return true;
        ClimbSettings settings = WallClimbers.get(this.mob);
        if (settings == null) return false;
        if (!this.level.getBlockState(pos).getCollisionShape(this.level, pos).isEmpty()) return false;
        for (Direction dir : Direction.values()) {
            if (dir == Direction.DOWN || !settings.canClimbOn(dir)) continue;
            BlockPos side = pos.relative(dir);
            if (this.level.getBlockState(side).isFaceSturdy(this.level, side, dir.getOpposite())) return true;
        }
        return false;
    }

    /** It can walk (vanilla uses this to decide whether floor paths make sense at all). */
    @Override
    public boolean canNavigateGround() {
        return true;
    }

    @Override
    protected void followThePath() {
        if (!this.isClimbing()) {
            super.followThePath();
            return;
        }
        Path path = this.path;
        if (path == null) return;

        // Vanilla only checks horizontal distance. On a wall, move on once its middle is inside
        // the next spot, looking a couple of spots ahead so overshooting one doesn't turn it back
        Vec3 center = this.mob.getBoundingBox().getCenter();
        int next = path.getNextNodeIndex();
        int last = Math.min(next + 2, path.getNodeCount() - 1);
        for (int i = last; i >= next; i--) {
            if (this.isInside(path.getNode(i), center)) {
                path.setNextNodeIndex(i + 1);
                break;
            }
        }
        this.doStuckDetection(this.getTempMobPos());
    }

    private boolean isInside(Node node, Vec3 point) {
        int w = Mth.floor(this.mob.getBbWidth() + 1.0F);
        int h = Mth.floor(this.mob.getBbHeight() + 1.0F);
        return point.x >= node.x && point.x <= node.x + w
                && point.y >= node.y && point.y <= node.y + h
                && point.z >= node.z && point.z <= node.z + w;
    }
}
