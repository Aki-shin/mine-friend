package dev.minefriend.navigation;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Self-contained 3D voxel A* pathfinder working across vanilla and modded blocks via real VoxelShapes and Tags.
 * Never force-loads unloaded chunks on ServerLevel and keeps PriorityQueue heap invariants immutable.
 */
public final class VoxelPathfinder {

    private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    public record PathOptions(
            boolean allowWater,
            boolean allowDoors,
            boolean avoidHazards,
            int maxDrop,
            boolean allowClimb,
            boolean allowPartial,
            Set<String> extraHazardPatterns
    ) {
        public PathOptions {
            extraHazardPatterns = extraHazardPatterns == null ? Set.of() : Set.copyOf(extraHazardPatterns);
        }

        public PathOptions(
                boolean allowWater,
                boolean allowDoors,
                boolean avoidHazards,
                int maxDrop,
                boolean allowClimb,
                boolean allowPartial
        ) {
            this(allowWater, allowDoors, avoidHazards, maxDrop, allowClimb, allowPartial, Set.of());
        }

        public static final PathOptions DEFAULT = new PathOptions(true, true, true, 3, true, true, Set.of());
    }

    public record PathResult(
            boolean complete,
            boolean partial,
            boolean timedOut,
            double finalDistToGoal,
            List<BlockPos> waypoints
    ) {
        public PathResult(boolean complete, boolean partial, double finalDistToGoal, List<BlockPos> waypoints) {
            this(complete, partial, false, finalDistToGoal, waypoints);
        }
    }

    private VoxelPathfinder() {}

    private static boolean isChunkLoaded(BlockGetter level, BlockPos pos) {
        if (level == null || pos == null) return false;
        return !(level instanceof Level lv) || lv.isLoaded(pos);
    }

    public static List<BlockPos> findPath(Level level, BlockPos start, BlockPos goal, int maxNodes, double acceptDist) {
        return findPathEx(level, start, goal, maxNodes, acceptDist, PathOptions.DEFAULT).waypoints();
    }

    public static PathResult findPathEx(
            Level level,
            BlockPos start,
            BlockPos goal,
            int maxNodes,
            double acceptDist,
            PathOptions rawOpts
    ) {
        return findPathEx(level, start, goal, maxNodes, acceptDist, rawOpts, false, 0L);
    }

    public static boolean isDeadlineExceeded(boolean hasDeadline, long deadlineNs) {
        return hasDeadline && (System.nanoTime() - deadlineNs >= 0L);
    }

    public static double diagonalMoveCost() {
        return Math.hypot(1.0, 1.0) + 0.002;
    }

    public static double dropMoveCost(double baseMoveCost, int drop) {
        return Math.hypot(baseMoveCost, drop) + 0.1 * drop;
    }

    public static PathResult findPathEx(
            Level level,
            BlockPos start,
            BlockPos goal,
            int maxNodes,
            double acceptDist,
            PathOptions rawOpts,
            boolean hasDeadline,
            long deadlineNs
    ) {
        if (isDeadlineExceeded(hasDeadline, deadlineNs)) {
            double dist = (start != null && goal != null)
                    ? (start.distSqr(goal) > 0 ? Math.sqrt(start.distSqr(goal)) : 0.0)
                    : Double.POSITIVE_INFINITY;
            return new PathResult(false, false, true, dist, Collections.emptyList());
        }
        if (level == null || start == null || goal == null) {
            return new PathResult(false, false, false, Double.POSITIVE_INFINITY, Collections.emptyList());
        }
        if (!level.isLoaded(start)) {
            return new PathResult(false, false, false, start.distSqr(goal) > 0 ? Math.sqrt(start.distSqr(goal)) : 0.0, Collections.emptyList());
        }
        PathOptions opts = rawOpts != null ? rawOpts : PathOptions.DEFAULT;

        BlockPos groundedStart = snapToStandable(level, start, 3, opts);
        BlockPos groundedGoal = level.isLoaded(goal) ? snapToStandable(level, goal, 4, opts) : goal;

        PriorityQueue<Node> open = new PriorityQueue<>();
        Map<Long, Double> bestG = new HashMap<>(512);
        Set<Long> closed = new HashSet<>(512);

        Node startNode = new Node(groundedStart, null, 0.0, heuristic(groundedStart, groundedGoal));
        open.add(startNode);
        bestG.put(groundedStart.asLong(), 0.0);

        Node bestFallback = startNode;
        double acceptDistSq = Math.max(0.25, acceptDist * acceptDist);
        int visited = 0;
        boolean timedOut = false;

        while (!open.isEmpty() && visited < maxNodes) {
            if (hasDeadline && visited > 0 && (visited & 31) == 0 && (System.nanoTime() - deadlineNs >= 0L)) {
                timedOut = true;
                break;
            }
            Node current = open.poll();
            long curKey = current.pos.asLong();
            if (closed.contains(curKey)) continue;
            if (current.g > bestG.getOrDefault(curKey, Double.POSITIVE_INFINITY) + 1e-6) continue;
            closed.add(curKey);
            visited++;

            if (current.h < bestFallback.h) {
                bestFallback = current;
            }
            if (current.pos.distSqr(groundedGoal) <= acceptDistSq) {
                return new PathResult(true, false, false, Math.sqrt(current.pos.distSqr(groundedGoal)), reconstruct(current));
            }

            boolean inFluid = opts.allowWater() && isFluid(level, current.pos);
            boolean onClimbable = opts.allowClimb() && isClimbable(level, current.pos);

            // Vertical swim / climbable transitions (ladders, vines, modded climbables, deep fluids)
            if (inFluid || onClimbable) {
                BlockPos up = current.pos.above();
                if (canStandAt(level, up, opts)) {
                    offerNeighbor(level, current, up, 1.2, groundedGoal, opts, open, bestG, closed);
                }
                BlockPos down = current.pos.below();
                if (canStandAt(level, down, opts)) {
                    offerNeighbor(level, current, down, 1.1, groundedGoal, opts, open, bestG, closed);
                }
            }

            // Cardinal neighbors (walk, step/jump +1, drop -1..-maxDrop)
            for (int[] dir : CARDINALS) {
                expandStep(level, current, dir[0], dir[1], 1.0, inFluid || onClimbable, groundedGoal, opts, open, bestG, closed);
            }

            // Diagonal neighbors on flat terrain when both adjacent cardinals are safe and unobstructed
            double diagCost = diagonalMoveCost();
            for (int[] diag : DIAGONALS) {
                BlockPos c1 = current.pos.offset(diag[0], 0, 0);
                BlockPos c2 = current.pos.offset(0, 0, diag[1]);
                if (hasTwoBlockClearance(level, c1, opts) && hasTwoBlockClearance(level, c2, opts)
                        && (!opts.avoidHazards() || (!isHazardBlock(level, c1, opts.extraHazardPatterns()) && !isHazardBlock(level, c1.above(), opts.extraHazardPatterns()) && !isHazardBlock(level, c1.below(), opts.extraHazardPatterns())
                        && !isHazardBlock(level, c2, opts.extraHazardPatterns()) && !isHazardBlock(level, c2.above(), opts.extraHazardPatterns()) && !isHazardBlock(level, c2.below(), opts.extraHazardPatterns())))
                        && !isClosedDoorOrGate(level, c1) && !isClosedDoorOrGate(level, c2)) {
                    expandFlatOnly(level, current, diag[0], diag[1], diagCost, groundedGoal, opts, open, bestG, closed);
                }
            }
        }

        if (opts.allowPartial() && bestFallback != startNode) {
            return new PathResult(false, true, timedOut, Math.sqrt(bestFallback.pos.distSqr(groundedGoal)), reconstruct(bestFallback));
        }
        return new PathResult(false, false, timedOut, Math.sqrt(groundedStart.distSqr(groundedGoal)), Collections.emptyList());
    }

    private static void expandFlatOnly(
            Level level, Node current, int dx, int dz, double baseMoveCost,
            BlockPos goal, PathOptions opts, PriorityQueue<Node> open, Map<Long, Double> bestG, Set<Long> closed
    ) {
        BlockPos candidate = current.pos.offset(dx, 0, dz);
        if (canStandAt(level, candidate, opts)) {
            offerNeighbor(level, current, candidate, baseMoveCost, goal, opts, open, bestG, closed);
        }
    }

    private static void expandStep(
            Level level, Node current, int dx, int dz, double baseMoveCost, boolean allowStepUpFromStandable,
            BlockPos goal, PathOptions opts, PriorityQueue<Node> open, Map<Long, Double> bestG, Set<Long> closed
    ) {
        BlockPos horiz = current.pos.offset(dx, 0, dz);
        boolean flatOk = canStandAt(level, horiz, opts);
        if (flatOk) {
            offerNeighbor(level, current, horiz, baseMoveCost, goal, opts, open, bestG, closed);
            if (!allowStepUpFromStandable) {
                return;
            }
        }

        // Jump / step up +1 (also allows climbing out of water/ladders onto adjacent bank/ledge)
        BlockPos up = horiz.above();
        if (isPassable(level, current.pos.above(2), opts) && canStandAt(level, up, opts)) {
            offerNeighbor(level, current, up, baseMoveCost + 0.55, goal, opts, open, bestG, closed);
            return;
        }
        if (flatOk) {
            return;
        }

        // Safe drop down -1 to -maxDrop only when horizontal entry column is clear
        int maxDrop = Math.max(0, Math.min(6, opts.maxDrop()));
        if (maxDrop > 0 && hasTwoBlockClearance(level, horiz, opts)
                && (!opts.avoidHazards() || (!isHazardBlock(level, horiz, opts.extraHazardPatterns()) && !isHazardBlock(level, horiz.above(), opts.extraHazardPatterns())))) {
            for (int drop = 1; drop <= maxDrop; drop++) {
                BlockPos down = horiz.below(drop);
                if (!isPassable(level, down.above(), opts) || (opts.avoidHazards() && isHazardBlock(level, down.above(), opts.extraHazardPatterns()))) {
                    break;
                }
                if (canStandAt(level, down, opts)) {
                    offerNeighbor(level, current, down, dropMoveCost(baseMoveCost, drop), goal, opts, open, bestG, closed);
                    break;
                }
                if (!isPassable(level, down, opts) || (opts.avoidHazards() && (isHazardBlock(level, down, opts.extraHazardPatterns()) || isHazardBlock(level, down.below(), opts.extraHazardPatterns())))) {
                    break;
                }
            }
        }
    }

    private static void offerNeighbor(
            Level level, Node current, BlockPos nextPos, double stepCost,
            BlockPos goal, PathOptions opts, PriorityQueue<Node> open, Map<Long, Double> bestG, Set<Long> closed
    ) {
        long key = nextPos.asLong();
        if (closed.contains(key)) {
            return;
        }

        double penalty = opts.avoidHazards() ? hazardProximityPenalty(level, nextPos, opts.extraHazardPatterns()) : 0.0;
        if (isFluid(level, nextPos)) {
            penalty += isWater(level, nextPos) ? 0.9 : 2.5;
        }
        if (opts.avoidHazards() && isHazardBlock(level, nextPos, opts.extraHazardPatterns())) {
            penalty += 12.0;
        }
        double newG = current.g + stepCost + penalty;
        Double prevG = bestG.get(key);
        if (prevG == null || newG < prevG - 1e-6) {
            bestG.put(key, newG);
            open.add(new Node(nextPos, current, newG, heuristic(nextPos, goal)));
        }
    }

    public static boolean canStandAt(Level level, BlockPos feetPos) {
        return canStandAt(level, feetPos, PathOptions.DEFAULT);
    }

    public static boolean canStandAt(Level level, BlockPos feetPos, PathOptions opts) {
        if (!isChunkLoaded(level, feetPos) || !isChunkLoaded(level, feetPos.above()) || !isChunkLoaded(level, feetPos.below())) {
            return false;
        }
        if (opts.avoidHazards() && (isHazardBlock(level, feetPos, opts.extraHazardPatterns()) || isHazardBlock(level, feetPos.above(), opts.extraHazardPatterns()))) {
            return false;
        }
        if (!hasTwoBlockClearance(level, feetPos, opts)) {
            return false;
        }
        if (opts.allowClimb() && isClimbable(level, feetPos)) {
            return true;
        }
        BlockPos below = feetPos.below();
        if (isFluid(level, feetPos)) {
            if (!opts.allowWater()) return false;
            return (!opts.avoidHazards() || !isHazardBlock(level, below, opts.extraHazardPatterns()))
                    && (isFluid(level, below) || isSolidSupport(level, below) || isSolidSupport(level, below.below()));
        }
        if (opts.avoidHazards() && isHazardBlock(level, below, opts.extraHazardPatterns())) {
            return false;
        }
        return isSolidSupport(level, below);
    }

    public static boolean hasTwoBlockClearance(Level level, BlockPos feetPos) {
        return hasTwoBlockClearance(level, feetPos, PathOptions.DEFAULT);
    }

    private static boolean hasTwoBlockClearance(Level level, BlockPos feetPos, PathOptions opts) {
        return isPassable(level, feetPos, opts) && isPassable(level, feetPos.above(), opts);
    }

    public static boolean isClimbable(BlockGetter level, BlockPos pos) {
        if (!isChunkLoaded(level, pos)) return false;
        return level.getBlockState(pos).is(BlockTags.CLIMBABLE);
    }

    private static boolean isClosedDoorOrGate(Level level, BlockPos pos) {
        if (!isChunkLoaded(level, pos)) return true;
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof DoorBlock) {
            return !state.getValue(DoorBlock.OPEN);
        }
        if (state.getBlock() instanceof FenceGateBlock) {
            return !state.getValue(FenceGateBlock.OPEN);
        }
        return false;
    }

    public static boolean isPassable(Level level, BlockPos pos) {
        return isPassable(level, pos, PathOptions.DEFAULT);
    }

    public static boolean isPassable(Level level, BlockPos pos, PathOptions opts) {
        if (!isChunkLoaded(level, pos)) return false;
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return true;
        if (opts.avoidHazards() && isHazardBlock(level, pos, opts.extraHazardPatterns())) return false;
        if (opts.allowClimb() && state.is(BlockTags.CLIMBABLE)) return true;
        if (state.getBlock() instanceof DoorBlock db && db.type().canOpenByHand()) {
            return opts.allowDoors() || state.getValue(DoorBlock.OPEN);
        }
        if (state.getBlock() instanceof FenceGateBlock) {
            return opts.allowDoors() || state.getValue(FenceGateBlock.OPEN);
        }
        if (!state.getFluidState().isEmpty() && !opts.allowWater()) {
            return false;
        }
        if (state.canBeReplaced() && state.getFluidState().isEmpty()) {
            return true;
        }
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) return true;
        double maxY = shape.max(Direction.Axis.Y);
        return maxY <= 0.375;
    }

    public static boolean isSolidSupport(BlockGetter level, BlockPos pos) {
        if (!isChunkLoaded(level, pos)) return false;
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return false;
        if (state.is(BlockTags.FENCES) || state.is(BlockTags.WALLS)
                || state.getBlock() instanceof FenceGateBlock
                || state.is(BlockTags.CLIMBABLE)) {
            return false;
        }
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) return false;
        AABB box = shape.bounds();
        double widthX = box.maxX - box.minX;
        double widthZ = box.maxZ - box.minZ;
        if (widthX < 0.5 || widthZ < 0.5) {
            return false; // Reject open vertical trapdoors, chains, glass panes, iron bars, end rods
        }
        return (box.maxY >= 0.45 && box.maxY <= 1.05)
                || (box.maxY >= 0.12 && widthX >= 0.8 && widthZ >= 0.8);
    }

    public static boolean isWater(Level level, BlockPos pos) {
        return isChunkLoaded(level, pos) && level.getFluidState(pos).is(FluidTags.WATER);
    }

    public static boolean isFluid(Level level, BlockPos pos) {
        return isChunkLoaded(level, pos) && !level.getFluidState(pos).isEmpty();
    }

    public static boolean isHazardBlock(Level level, BlockPos pos) {
        return isHazardBlock(level, pos, Set.of());
    }

    public static boolean isHazardBlock(Level level, BlockPos pos, Set<String> extraHazards) {
        if (!isChunkLoaded(level, pos)) return false;
        BlockState state = level.getBlockState(pos);
        if (state.getFluidState().is(FluidTags.LAVA)) return true;
        if (state.is(BlockTags.FIRE) || state.is(BlockTags.CAMPFIRES)) return true;
        if (state.is(Blocks.MAGMA_BLOCK)
                || state.is(Blocks.CACTUS)
                || state.is(Blocks.SWEET_BERRY_BUSH)
                || state.is(Blocks.POWDER_SNOW)
                || state.is(Blocks.WITHER_ROSE)
                || state.is(Blocks.COBWEB)) {
            return true;
        }
        if (extraHazards != null && !extraHazards.isEmpty()) {
            String blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().toLowerCase(Locale.ROOT);
            var fluidState = state.getFluidState();
            String fluidId = fluidState.isEmpty()
                    ? ""
                    : BuiltInRegistries.FLUID.getKey(fluidState.getType()).toString().toLowerCase(Locale.ROOT);
            for (String pat : extraHazards) {
                if (pat == null || pat.isEmpty()) continue;
                if (pat.startsWith("#")) {
                    ResourceLocation rl = ResourceLocation.tryParse(pat.substring(1));
                    if (rl != null && (state.is(TagKey.create(Registries.BLOCK, rl))
                            || (!fluidState.isEmpty() && fluidState.is(TagKey.create(Registries.FLUID, rl))))) {
                        return true;
                    }
                } else if (blockId.contains(pat) || (!fluidId.isEmpty() && fluidId.contains(pat))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double hazardProximityPenalty(Level level, BlockPos pos, Set<String> extraHazards) {
        double pen = 0.0;
        for (int[] d : CARDINALS) {
            BlockPos adj = pos.offset(d[0], 0, d[1]);
            if (isHazardBlock(level, adj, extraHazards) || isHazardBlock(level, adj.below(), extraHazards)) {
                pen += 4.5;
            }
        }
        return pen;
    }

    private static BlockPos snapToStandable(Level level, BlockPos origin, int range, PathOptions opts) {
        if (canStandAt(level, origin, opts)) return origin;
        for (int dy = 1; dy <= range; dy++) {
            if (canStandAt(level, origin.below(dy), opts)) return origin.below(dy);
            if (canStandAt(level, origin.above(dy), opts)) return origin.above(dy);
        }
        return origin;
    }

    private static double heuristic(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dy = a.getY() - b.getY();
        double dz = a.getZ() - b.getZ();
        return Math.sqrt(dx * dx + dy * dy + dz * dz) * 1.001;
    }

    private static List<BlockPos> reconstruct(Node end) {
        List<BlockPos> path = new ArrayList<>();
        Node cur = end;
        while (cur != null) {
            path.add(cur.pos);
            cur = cur.parent;
        }
        Collections.reverse(path);
        return path;
    }

    private static final class Node implements Comparable<Node> {
        final BlockPos pos;
        final Node parent;
        final double g;
        final double h;
        final double f;

        Node(BlockPos pos, Node parent, double g, double h) {
            this.pos = pos;
            this.parent = parent;
            this.g = g;
            this.h = h;
            this.f = g + h;
        }

        @Override
        public int compareTo(Node other) {
            return Double.compare(this.f, other.f);
        }
    }
}
