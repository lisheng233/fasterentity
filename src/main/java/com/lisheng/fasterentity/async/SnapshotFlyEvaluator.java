package com.lisheng.fasterentity.async;

import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import org.jetbrains.annotations.Nullable;

/**
 * 无 {@code Mob} 依赖的 1.21.1 {@link net.minecraft.world.level.pathfinder.FlyNodeEvaluator} 移植（只在 {@link PathSnapshot} 上读取方块）。
 *
 * <p>1.21.1 中 {@code FlyNodeEvaluator} 继承 {@code WalkNodeEvaluator}，因此聚合规则（FENCE / UNPASSABLE_RAIL /
 * 负 malus / 最大 malus / entityWidth ≤ 1 的 OPEN 还原）与 Walk 相同，仅单格路径类型覆盖为
 * {@code FlyNodeEvaluator.getPathType}（{@link SnapshotPathTypeSupport#flyStatic}），邻域扩展为 26 邻域且
 * WALKABLE 节点额外 +1 代价。这里直接继承 {@link SnapshotWalkEvaluator} 复用节点表、缓存与聚合逻辑。</p>
 */
public final class SnapshotFlyEvaluator extends SnapshotWalkEvaluator {

    public SnapshotFlyEvaluator(PathSnapshot level, MobPathProfile mob, Node start) {
        super(level, mob, start);
    }

    @Override
    protected PathType cellBlockPathType(int x, int y, int z) {
        return SnapshotPathTypeSupport.flyStatic(this.level, x, y, z, this.mob.mobBlockPos, this.scratchPos);
    }

    private static boolean hasMalus(@Nullable Node node) {
        return node != null && node.costMalus >= 0.0F;
    }

    private static boolean isOpen(@Nullable Node node) {
        return node != null && !node.closed;
    }

    /** 供 FastPathFinder 调用：26 邻域扩展（顺序与 1.21.1 FlyNodeEvaluator.getNeighbors 完全一致）。 */
    @Override
    public int getNeighbors(Node[] output, Node node) {
        int i = 0;
        int x = node.x;
        int y = node.y;
        int z = node.z;

        Node south = this.findAcceptedNode(x, y, z + 1);
        if (isOpen(south)) {
            output[i++] = south;
        }
        Node west = this.findAcceptedNode(x - 1, y, z);
        if (isOpen(west)) {
            output[i++] = west;
        }
        Node east = this.findAcceptedNode(x + 1, y, z);
        if (isOpen(east)) {
            output[i++] = east;
        }
        Node north = this.findAcceptedNode(x, y, z - 1);
        if (isOpen(north)) {
            output[i++] = north;
        }
        Node up = this.findAcceptedNode(x, y + 1, z);
        if (isOpen(up)) {
            output[i++] = up;
        }
        Node down = this.findAcceptedNode(x, y - 1, z);
        if (isOpen(down)) {
            output[i++] = down;
        }
        Node nUpSouth = this.findAcceptedNode(x, y + 1, z + 1);
        if (isOpen(nUpSouth) && hasMalus(south) && hasMalus(up)) {
            output[i++] = nUpSouth;
        }
        Node nUpWest = this.findAcceptedNode(x - 1, y + 1, z);
        if (isOpen(nUpWest) && hasMalus(west) && hasMalus(up)) {
            output[i++] = nUpWest;
        }
        Node nUpEast = this.findAcceptedNode(x + 1, y + 1, z);
        if (isOpen(nUpEast) && hasMalus(east) && hasMalus(up)) {
            output[i++] = nUpEast;
        }
        Node nUpNorth = this.findAcceptedNode(x, y + 1, z - 1);
        if (isOpen(nUpNorth) && hasMalus(north) && hasMalus(up)) {
            output[i++] = nUpNorth;
        }
        Node nDownSouth = this.findAcceptedNode(x, y - 1, z + 1);
        if (isOpen(nDownSouth) && hasMalus(south) && hasMalus(down)) {
            output[i++] = nDownSouth;
        }
        Node nDownWest = this.findAcceptedNode(x - 1, y - 1, z);
        if (isOpen(nDownWest) && hasMalus(west) && hasMalus(down)) {
            output[i++] = nDownWest;
        }
        Node nDownEast = this.findAcceptedNode(x + 1, y - 1, z);
        if (isOpen(nDownEast) && hasMalus(east) && hasMalus(down)) {
            output[i++] = nDownEast;
        }
        Node nDownNorth = this.findAcceptedNode(x, y - 1, z - 1);
        if (isOpen(nDownNorth) && hasMalus(north) && hasMalus(down)) {
            output[i++] = nDownNorth;
        }
        Node eastNorth = this.findAcceptedNode(x + 1, y, z - 1);
        if (isOpen(eastNorth) && hasMalus(north) && hasMalus(east)) {
            output[i++] = eastNorth;
        }
        Node eastSouth = this.findAcceptedNode(x + 1, y, z + 1);
        if (isOpen(eastSouth) && hasMalus(south) && hasMalus(east)) {
            output[i++] = eastSouth;
        }
        Node westNorth = this.findAcceptedNode(x - 1, y, z - 1);
        if (isOpen(westNorth) && hasMalus(north) && hasMalus(west)) {
            output[i++] = westNorth;
        }
        Node westSouth = this.findAcceptedNode(x - 1, y, z + 1);
        if (isOpen(westSouth) && hasMalus(south) && hasMalus(west)) {
            output[i++] = westSouth;
        }
        Node dUpEastNorth = this.findAcceptedNode(x + 1, y + 1, z - 1);
        if (isOpen(dUpEastNorth) && hasMalus(eastNorth) && hasMalus(north) && hasMalus(east)
            && hasMalus(up) && hasMalus(nUpNorth) && hasMalus(nUpEast)) {
            output[i++] = dUpEastNorth;
        }
        Node dUpEastSouth = this.findAcceptedNode(x + 1, y + 1, z + 1);
        if (isOpen(dUpEastSouth) && hasMalus(eastSouth) && hasMalus(south) && hasMalus(east)
            && hasMalus(up) && hasMalus(nUpSouth) && hasMalus(nUpEast)) {
            output[i++] = dUpEastSouth;
        }
        Node dUpWestNorth = this.findAcceptedNode(x - 1, y + 1, z - 1);
        if (isOpen(dUpWestNorth) && hasMalus(westNorth) && hasMalus(north) && hasMalus(west)
            && hasMalus(up) && hasMalus(nUpNorth) && hasMalus(nUpWest)) {
            output[i++] = dUpWestNorth;
        }
        Node dUpWestSouth = this.findAcceptedNode(x - 1, y + 1, z + 1);
        if (isOpen(dUpWestSouth) && hasMalus(westSouth) && hasMalus(south) && hasMalus(west)
            && hasMalus(up) && hasMalus(nUpSouth) && hasMalus(nUpWest)) {
            output[i++] = dUpWestSouth;
        }
        Node dDownEastNorth = this.findAcceptedNode(x + 1, y - 1, z - 1);
        if (isOpen(dDownEastNorth) && hasMalus(eastNorth) && hasMalus(north) && hasMalus(east)
            && hasMalus(down) && hasMalus(nDownNorth) && hasMalus(nDownEast)) {
            output[i++] = dDownEastNorth;
        }
        Node dDownEastSouth = this.findAcceptedNode(x + 1, y - 1, z + 1);
        if (isOpen(dDownEastSouth) && hasMalus(eastSouth) && hasMalus(south) && hasMalus(east)
            && hasMalus(down) && hasMalus(nDownSouth) && hasMalus(nDownEast)) {
            output[i++] = dDownEastSouth;
        }
        Node dDownWestNorth = this.findAcceptedNode(x - 1, y - 1, z - 1);
        if (isOpen(dDownWestNorth) && hasMalus(westNorth) && hasMalus(north) && hasMalus(west)
            && hasMalus(down) && hasMalus(nDownNorth) && hasMalus(nDownWest)) {
            output[i++] = dDownWestNorth;
        }
        Node dDownWestSouth = this.findAcceptedNode(x - 1, y - 1, z + 1);
        if (isOpen(dDownWestSouth) && hasMalus(westSouth) && hasMalus(south) && hasMalus(west)
            && hasMalus(down) && hasMalus(nDownSouth) && hasMalus(nDownWest)) {
            output[i++] = dDownWestSouth;
        }
        return i;
    }

    @Nullable
    private Node findAcceptedNode(int x, int y, int z) {
        PathType type = this.getCachedBlockType(x, y, z);
        float f = this.mob.malus(type);
        if (f >= 0.0F) {
            Node node = this.getNode(x, y, z);
            node.type = type;
            node.costMalus = Math.max(node.costMalus, f);
            if (type == PathType.WALKABLE) {
                ++node.costMalus;
            }
            return node;
        }
        return null;
    }
}
