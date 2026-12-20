package com.lisheng.fasterentity.async;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.jetbrains.annotations.Nullable;

/**
 * 无 {@code Mob} 依赖的 {@link net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator} 移植（美西螈 / 海龟等）。
 *
 * <p>在 {@link SnapshotWalkEvaluator} 的 8 邻域基础上，按原版逐条对齐两栖差异：
 * <ul>
 *   <li>{@code isAmphibious() = true}：{@code findAcceptedNode} 遇 WATER 不再下沉/坠落展开；{@code getFloorLevel}
 *       在水格返回 y + 0.5；</li>
 *   <li>3 参方块路径类型先取 raw，若为 WATER 则检查 6 邻方块 raw 是否 BLOCKED（是则 WATER_BORDER），否则静态规则；</li>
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
    protected BlockPathTypes cellBlockPathType(int x, int y, int z) {
        BlockPos.MutableBlockPos pos = this.scratchPos;
        pos.set(x, y, z);
        BlockPathTypes raw = rawBlockPathType(this.level, pos);
        if (raw == BlockPathTypes.WATER) {
            for (Direction direction : Direction.values()) {
                pos.set(x, y, z).move(direction);
                if (rawBlockPathType(this.level, pos) == BlockPathTypes.BLOCKED) {
                    return BlockPathTypes.WATER_BORDER;
                }
            }
            return BlockPathTypes.WATER;
        } else {
            return WalkNodeEvaluator.getBlockPathTypeStatic(this.level, pos.set(x, y, z));
        }
    }

    @Override
    public int getNeighbors(Node[] output, Node node) {
        int count = super.getNeighbors(output, node);
        BlockPathTypes above = this.getCachedBlockType(node.x, node.y + 1, node.z);
        BlockPathTypes here = this.getCachedBlockType(node.x, node.y, node.z);
        int jumpLevels;
        if (this.mob.malus(above) >= 0.0F && here != BlockPathTypes.STICKY_HONEY) {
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
        if (this.isVerticalNeighborValid(down, node) && here != BlockPathTypes.TRAPDOOR) {
            output[count++] = down;
        }

        if (this.mob.prefersShallowSwimming) {
            int shallowLimit = this.mob.seaLevel - 10;
            for (int i = 0; i < count; ++i) {
                Node neighbor = output[i];
                if (neighbor.type == BlockPathTypes.WATER && neighbor.y < shallowLimit) {
                    ++neighbor.costMalus;
                }
            }
        }
        return count;
    }

    private boolean isVerticalNeighborValid(@Nullable Node neighbor, Node current) {
        return this.isNeighborValid(neighbor, current) && neighbor.type == BlockPathTypes.WATER;
    }
}
