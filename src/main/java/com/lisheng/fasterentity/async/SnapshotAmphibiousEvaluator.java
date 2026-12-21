package com.lisheng.fasterentity.async;

import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import org.jetbrains.annotations.Nullable;

/**
 * 无 {@code Mob} 依赖的 1.21.1 {@link net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator} 移植（美西螈 / 海龟等）。
 *
 * <p>在 {@link SnapshotWalkEvaluator} 的 8 邻域基础上，按原版逐条对齐两栖差异：
 * <ul>
 *   <li>{@code isAmphibious() = true}：{@code findAcceptedNode} 遇 WATER 不再下沉/坠落展开；{@code getFloorLevel}
 *       在水格返回 y + 0.5；</li>
 *   <li>{@code getPathType}：先取 {@code PathfindingContext.getPathTypeFromState}，若为 WATER 则检查 6 邻状态是否为
 *       BLOCKED（是则 WATER_BORDER），否则走 {@code super.getPathType}（Walk 静态规则）；</li>
 *   <li>额外上下竖直邻域（仅 WATER 类型有效；向下在 fromType == TRAPDOOR 时跳过）；</li>
 *   <li>prefersShallowSwimming 时，对本轮所有 WATER 邻居且 y &lt; seaLevel - 10 的节点 costMalus + 1。</li>
 * </ul>
 */
public final class SnapshotAmphibiousEvaluator extends SnapshotWalkEvaluator {

    public SnapshotAmphibiousEvaluator(PathSnapshot level, MobPathProfile mob, Node start) {
        super(level, mob, start);
    }

    @Override
    protected boolean isAmphibious() {
        return true;
    }

    @Override
    protected PathType cellBlockPathType(int x, int y, int z) {
        PathType raw = SnapshotPathTypeSupport.getPathTypeFromState(this.level, this.scratchPos.set(x, y, z));
        if (raw == PathType.WATER) {
            for (Direction direction : Direction.values()) {
                this.scratchPos.set(x, y, z).move(direction);
                if (SnapshotPathTypeSupport.getPathTypeFromState(this.level, this.scratchPos) == PathType.BLOCKED) {
                    return PathType.WATER_BORDER;
                }
            }
            return PathType.WATER;
        }
        return SnapshotPathTypeSupport.walkStatic(this.level, x, y, z, this.scratchPos);
    }

    @Override
    public int getNeighbors(Node[] output, Node node) {
        int count = super.getNeighbors(output, node);
        PathType above = this.getCachedBlockType(node.x, node.y + 1, node.z);
        PathType here = this.getCachedBlockType(node.x, node.y, node.z);
        int jumpLevels;
        if (this.mob.malus(above) >= 0.0F && here != PathType.STICKY_HONEY) {
            jumpLevels = Mth.floor(Math.max(1.0F, this.mob.stepHeight));
        } else {
            jumpLevels = 0;
        }

        double floorLevel = this.getFloorLevel(node.x, node.y, node.z);
        Node up = this.findAcceptedNode(node.x, node.y + 1, node.z, Math.max(0, jumpLevels - 1), floorLevel,
            Direction.UP, here);
        Node down = this.findAcceptedNode(node.x, node.y - 1, node.z, jumpLevels, floorLevel,
            Direction.DOWN, here);
        if (this.isVerticalNeighborValid(up, node)) {
            output[count++] = up;
        }
        if (this.isVerticalNeighborValid(down, node) && here != PathType.TRAPDOOR) {
            output[count++] = down;
        }

        if (this.mob.prefersShallowSwimming) {
            int shallowLimit = this.mob.seaLevel - 10;
            for (int i = 0; i < count; ++i) {
                Node neighbor = output[i];
                if (neighbor.type == PathType.WATER && neighbor.y < shallowLimit) {
                    ++neighbor.costMalus;
                }
            }
        }
        return count;
    }

    private boolean isVerticalNeighborValid(@Nullable Node neighbor, Node current) {
        return this.isNeighborValid(neighbor, current) && neighbor.type == PathType.WATER;
    }
}
