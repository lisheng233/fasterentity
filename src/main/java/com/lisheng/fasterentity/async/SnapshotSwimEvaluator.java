package com.lisheng.fasterentity.async;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathComputationType;
import org.jetbrains.annotations.Nullable;

/**
 * 无 {@code Mob} 依赖的 {@link net.minecraft.world.level.pathfinder.SwimNodeEvaluator} 移植（水生生物：鱼 / 海豚 / 守卫者 / 溺尸等）。
 *
 * <p>与 1.20.1 原版逐条对齐：
 * <ul>
 *   <li>6 方向 + 4 水平对角邻域（{@code Direction.values()} 与 {@code Direction.Plane.HORIZONTAL} 的遍历顺序一致）；</li>
 *   <li>{@code findAcceptedNode} 只接受 {@code WATER}（以及 allowBreaching 时的 {@code BREACH}），按 malus 建节点，
 *       所在格无流体时 costMalus + 8；</li>
 *   <li>{@code getBlockPathType} 的实体占位循环：格子无流体且方块可寻路（WATER）且为空气 → BREACH；
 *       非水流体 → BLOCKED；循环结束后用最后遍历到的格子再判一次可寻路性（保持原版 mutable pos 语义）。</li>
 * </ul>
 */
public final class SnapshotSwimEvaluator implements SnapshotPathEvaluator {

    private final PathSnapshot level;
    private final MobPathProfile mob;

    private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<BlockPathTypes> pathTypesByPosCache = new Long2ObjectOpenHashMap<>();
    private final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
    /** 按 Direction.ordinal() 暂存 6 方向结果，替代原版 newEnumMap，供对角校验使用。 */
    private final Node[] directionNodes = new Node[6];

    public SnapshotSwimEvaluator(PathSnapshot level, MobPathProfile mob, Node start) {
        this.level = level;
        this.mob = mob;
        // 与原版一致：起点节点由主线程 SwimNodeEvaluator.getStart() 产生并留在节点表里
        this.nodes.put(BlockPos.asLong(start.x, start.y, start.z), start);
    }

    private Node getNode(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        Node node = this.nodes.get(key);
        if (node == null) {
            node = new Node(x, y, z);
            this.nodes.put(key, node);
        }
        return node;
    }

    private static boolean isNodeValid(@Nullable Node node) {
        return node != null && !node.closed;
    }

    private static boolean isDiagonalNodeValid(@Nullable Node diagonal, @Nullable Node sideA, @Nullable Node sideB) {
        return isNodeValid(diagonal) && sideA != null && sideA.costMalus >= 0.0F
            && sideB != null && sideB.costMalus >= 0.0F;
    }

    @Override
    public int getNeighbors(Node[] output, Node node) {
        int i = 0;
        int x = node.x;
        int y = node.y;
        int z = node.z;

        for (Direction direction : Direction.values()) {
            Node neighbor = this.findAcceptedNode(x + direction.getStepX(), y + direction.getStepY(), z + direction.getStepZ());
            this.directionNodes[direction.ordinal()] = neighbor;
            if (isNodeValid(neighbor)) {
                output[i++] = neighbor;
            }
        }

        for (Direction direction : Direction.Plane.HORIZONTAL) {
            Direction clockwise = direction.getClockWise();
            Node diagonal = this.findAcceptedNode(
                x + direction.getStepX() + clockwise.getStepX(), y,
                z + direction.getStepZ() + clockwise.getStepZ());
            if (isDiagonalNodeValid(diagonal,
                this.directionNodes[direction.ordinal()], this.directionNodes[clockwise.ordinal()])) {
                output[i++] = diagonal;
            }
        }

        return i;
    }

    @Nullable
    private Node findAcceptedNode(int x, int y, int z) {
        Node node = null;
        BlockPathTypes type = this.getCachedBlockType(x, y, z);
        if (this.mob.allowBreaching && type == BlockPathTypes.BREACH || type == BlockPathTypes.WATER) {
            float malus = this.mob.malus(type);
            if (malus >= 0.0F) {
                node = this.getNode(x, y, z);
                node.type = type;
                node.costMalus = Math.max(node.costMalus, malus);
                if (this.level.getFluidState(x, y, z).isEmpty()) {
                    node.costMalus += 8.0F;
                }
            }
        }
        return node;
    }

    private BlockPathTypes getCachedBlockType(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        BlockPathTypes type = this.pathTypesByPosCache.get(key);
        if (type == null) {
            type = this.computeBlockPathType(x, y, z);
            this.pathTypesByPosCache.put(key, type);
        }
        return type;
    }

    /** 原版 {@code SwimNodeEvaluator#getBlockPathType(BlockGetter,int,int,int,Mob)} 的实体占位循环。 */
    private BlockPathTypes computeBlockPathType(int x, int y, int z) {
        BlockPos.MutableBlockPos pos = this.scratchPos;
        int width = this.mob.entityWidth;
        int height = this.mob.entityHeight;
        int depth = this.mob.entityDepth;
        for (int i = x; i < x + width; ++i) {
            for (int j = y; j < y + height; ++j) {
                for (int k = z; k < z + depth; ++k) {
                    pos.set(i, j, k);
                    FluidState fluid = this.level.getFluidState(i, j, k);
                    BlockState state = this.level.getBlockState(i, j, k);
                    if (fluid.isEmpty() && state.isPathfindable(this.level, pos.below(), PathComputationType.WATER)
                        && state.isAir()) {
                        return BlockPathTypes.BREACH;
                    }
                    if (!fluid.is(FluidTags.WATER)) {
                        return BlockPathTypes.BLOCKED;
                    }
                }
            }
        }
        // 原版 mutable pos 在循环结束后停在最后一个格子，再以该位置的方块判断一次 WATER/BLOCKED
        BlockState last = this.level.getBlockState(pos);
        return last.isPathfindable(this.level, pos, PathComputationType.WATER)
            ? BlockPathTypes.WATER : BlockPathTypes.BLOCKED;
    }
}
