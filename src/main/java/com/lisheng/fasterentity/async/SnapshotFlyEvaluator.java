package com.lisheng.fasterentity.async;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.jetbrains.annotations.Nullable;

/**
 * 无 {@code Mob} 依赖的 {@link FlyNodeEvaluator} 移植（只在 {@link PathSnapshot} 上读取方块）。
 *
 * <p>与 1.20.1 原版 FlyNodeEvaluator 逐条对齐：</p>
 * <ul>
 *   <li>26 邻域扩展顺序与 {@code isOpen/hasMalus} 组合条件完全一致；</li>
 *   <li>{@code findAcceptedNode} 只按方块路径类型与 malus 建节点，WALKABLE 额外 +1 代价；</li>
 *   <li>路径类型使用 FlyNodeEvaluator 自己的 3 参 {@code getBlockPathType(BlockGetter,x,y,z)}：
 *       下方方块处理（DAMAGE_FIRE/LAVA/DAMAGE_OTHER/COCOA/FENCE/其它）、WALKABLE 与 OPEN 都做
 *       {@code checkNeighbourBlocks}；再按实体占位（entityWidth/entityHeight/entityDepth）聚合，
 *       聚合规则不检查 UNPASSABLE_RAIL 特例、最终 OPEN 判定也不要求 entityWidth &lt;= 1（与原版一致）。</li>
 * </ul>
 */
public final class SnapshotFlyEvaluator implements SnapshotPathEvaluator {

    private final PathSnapshot level;
    private final MobPathProfile mob;

    private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<BlockPathTypes> pathTypesByPosCache = new Long2ObjectOpenHashMap<>();
    private final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
    private final boolean[] seenTypes;
    private final int[] touchedTypes;
    private final int fenceOrdinal;

    public SnapshotFlyEvaluator(PathSnapshot level, MobPathProfile mob, Node start) {
        this.level = level;
        this.mob = mob;
        this.seenTypes = new boolean[mob.typeCount()];
        this.touchedTypes = new int[mob.typeCount() + 4];
        this.fenceOrdinal = BlockPathTypes.FENCE.ordinal();
        // 与原版一致：起点节点由主线程 FlyNodeEvaluator.getStart() 产生并留在节点表里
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

    private static boolean hasMalus(@Nullable Node node) {
        return node != null && node.costMalus >= 0.0F;
    }

    private static boolean isOpen(@Nullable Node node) {
        return node != null && !node.closed;
    }

    /** 供 FastPathFinder 调用：26 邻域扩展（顺序与 FlyNodeEvaluator.getNeighbors 完全一致）。 */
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
        BlockPathTypes type = this.getCachedBlockPathType(x, y, z);
        float f = this.mob.malus(type);
        if (f >= 0.0F) {
            Node node = this.getNode(x, y, z);
            node.type = type;
            node.costMalus = Math.max(node.costMalus, f);
            if (type == BlockPathTypes.WALKABLE) {
                ++node.costMalus;
            }
            return node;
        }
        return null;
    }

    private BlockPathTypes getCachedBlockPathType(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        BlockPathTypes type = this.pathTypesByPosCache.get(key);
        if (type == null) {
            type = this.computeBlockPathType(x, y, z);
            this.pathTypesByPosCache.put(key, type);
        }
        return type;
    }

    /**
     * 原版 FlyNodeEvaluator#getBlockPathType(BlockGetter,x,y,z,Mob)：
     * 对实体占位体积内每个方块调用 Fly 自己的 3 参 getBlockPathType，再用 EnumSet 规则聚合。
     */
    private BlockPathTypes computeBlockPathType(int x, int y, int z) {
        final boolean[] seen = this.seenTypes;
        final int[] touched = this.touchedTypes;
        int touchedCount = 0;
        BlockPathTypes base = BlockPathTypes.BLOCKED;

        int w = this.mob.entityWidth;
        int h = this.mob.entityHeight;
        int d = this.mob.entityDepth;
        for (int i = 0; i < w; ++i) {
            for (int j = 0; j < h; ++j) {
                for (int k = 0; k < d; ++k) {
                    int bx = x + i;
                    int by = y + j;
                    int bz = z + k;
                    BlockPathTypes type = this.flyBlockPathType(bx, by, bz);
                    type = this.evaluateBlockPathType(type);
                    if (i == 0 && j == 0 && k == 0) {
                        base = type;
                    }
                    int ord = type.ordinal();
                    if (!seen[ord]) {
                        seen[ord] = true;
                        touched[touchedCount++] = ord;
                    }
                }
            }
        }

        BlockPathTypes result;
        if (seen[this.fenceOrdinal]) {
            result = BlockPathTypes.FENCE;
        } else {
            BlockPathTypes best = BlockPathTypes.BLOCKED;
            float bestMalus = this.mob.malus(best);
            result = null;
            for (int ord = 0, n = this.mob.typeCount(); ord < n; ++ord) {
                if (!seen[ord]) {
                    continue;
                }
                BlockPathTypes candidate = this.mob.typeAt(ord);
                float candidateMalus = this.mob.malusAt(ord);
                if (candidateMalus < 0.0F) {
                    result = candidate;
                    break;
                }
                if (candidateMalus >= bestMalus) {
                    best = candidate;
                    bestMalus = candidateMalus;
                }
            }
            if (result == null) {
                result = base == BlockPathTypes.OPEN && this.mob.malus(best) == 0.0F
                    ? BlockPathTypes.OPEN : best;
            }
        }

        for (int i = 0; i < touchedCount; ++i) {
            seen[touched[i]] = false;
        }
        return result;
    }

    /**
     * 原版 FlyNodeEvaluator#getBlockPathType(BlockGetter,int,int,int)（注意与 Walk 的静态版本不同：
     * 下方 LAVA/DAMAGE_FIRE 都转为 DAMAGE_FIRE、FENCE 特殊判断、WALKABLE 与 OPEN 都检查邻方块）。
     */
    private BlockPathTypes flyBlockPathType(int x, int y, int z) {
        BlockPathTypes type = RawHelper.raw(this.level, this.scratchPos.set(x, y, z));
        if (type == BlockPathTypes.OPEN && y >= this.level.getMinBuildHeight() + 1) {
            BlockPathTypes below = RawHelper.raw(this.level, this.scratchPos.set(x, y - 1, z));
            if (below != BlockPathTypes.DAMAGE_FIRE && below != BlockPathTypes.LAVA) {
                if (below == BlockPathTypes.DAMAGE_OTHER) {
                    type = BlockPathTypes.DAMAGE_OTHER;
                } else if (below == BlockPathTypes.COCOA) {
                    type = BlockPathTypes.COCOA;
                } else if (below == BlockPathTypes.FENCE) {
                    // 原版此处比较的是已经 set 到 (x, y-1, z) 的 mutable pos 与 mob.blockPosition()
                    BlockPos mobPos = this.mob.mobBlockPos;
                    if (!(x == mobPos.getX() && (y - 1) == mobPos.getY() && z == mobPos.getZ())) {
                        type = BlockPathTypes.FENCE;
                    }
                } else {
                    type = below != BlockPathTypes.WALKABLE && below != BlockPathTypes.OPEN
                        && below != BlockPathTypes.WATER ? BlockPathTypes.WALKABLE : BlockPathTypes.OPEN;
                }
            } else {
                type = BlockPathTypes.DAMAGE_FIRE;
            }
        }
        if (type == BlockPathTypes.WALKABLE || type == BlockPathTypes.OPEN) {
            type = WalkNodeEvaluator.checkNeighbourBlocks(this.level, this.scratchPos.set(x, y, z), type);
        }
        return type;
    }

    private BlockPathTypes evaluateBlockPathType(BlockPathTypes type) {
        boolean canPass = this.mob.canPassDoors;
        if (type == BlockPathTypes.DOOR_WOOD_CLOSED && this.mob.canOpenDoors && canPass) {
            type = BlockPathTypes.WALKABLE_DOOR;
        }
        if (type == BlockPathTypes.DOOR_OPEN && !canPass) {
            type = BlockPathTypes.BLOCKED;
        }
        if (type == BlockPathTypes.RAIL) {
            BlockState state = this.level.getBlockState(this.mob.mobBlockPos);
            if (!(state.getBlock() instanceof BaseRailBlock)
                && !(this.level.getBlockState(this.mob.mobBlockPos.below()).getBlock() instanceof BaseRailBlock)) {
                type = BlockPathTypes.UNPASSABLE_RAIL;
            }
        }
        return type;
    }

    /**
     * {@code WalkNodeEvaluator.getBlockPathTypeRaw} 是 protected static；用一个极小子类把只读调用暴露给本类。
     */
    private static final class RawHelper extends WalkNodeEvaluator {
        private RawHelper() {
            super();
        }

        static BlockPathTypes raw(BlockGetter level, BlockPos.MutableBlockPos pos) {
            return WalkNodeEvaluator.getBlockPathTypeRaw(level, pos);
        }
    }
}
