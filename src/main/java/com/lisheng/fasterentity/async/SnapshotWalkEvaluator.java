package com.lisheng.fasterentity.async;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;

/**
 * 无 {@code Mob} 依赖的 {@link WalkNodeEvaluator} 移植，只在 {@link PathSnapshot} 上读取方块/碰撞。
 *
 * <p>语义与 1.20.1 原版 WalkNodeEvaluator 对齐（1:1 移植 {@code getNeighbors} / {@code findAcceptedNode} /
 * {@code isDiagonalValid} / {@code canReachWithoutCollision} 等），差别只在实现层面：
 * <ul>
 *   <li>用可复用 {@code boolean[]} + 升序枚举扫描替代每次 {@code getBlockPathType} 分配 {@code EnumSet}；</li>
 *   <li>节点表 / 方块类型缓存用手动 get/put，去掉 {@code computeIfAbsent} 的 lambda 调用；</li>
 *   <li>碰撞查询不携带实体（PathSnapshot 是纯方块快照，世界边界附近已回退同步寻路）。</li>
 * </ul>
 * 输出路径在 {@code /fasterentity verify} 模式下与同快照的主线程原版 PathFinder 逐节点比对（预期 0 不一致）。
 */
public class SnapshotWalkEvaluator implements SnapshotPathEvaluator {

    protected final PathSnapshot level;
    protected final MobPathProfile mob;

    private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<BlockPathTypes> pathTypesByPosCache = new Long2ObjectOpenHashMap<>();
    private final HashMap<AABB, Boolean> collisionCache = new HashMap<>();

    protected final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
    private final boolean[] seenTypes;
    private final int[] touchedTypes;
    private final int fenceOrdinal;
    private final int unpasableRailOrdinal;

    public SnapshotWalkEvaluator(PathSnapshot level, MobPathProfile mob, Node start) {
        this.level = level;
        this.mob = mob;
        this.seenTypes = new boolean[mob.typeCount()];
        this.touchedTypes = new int[Mth.ceil(mob.typeCount() * 1.5F) + 4];
        this.fenceOrdinal = BlockPathTypes.FENCE.ordinal();
        this.unpasableRailOrdinal = BlockPathTypes.UNPASSABLE_RAIL.ordinal();
        // 与原版一致：起点节点由主线程 WalkNodeEvaluator.getStart() 产生并留在节点表里，邻居扩展可能再次走到它
        this.nodes.put(BlockPos.asLong(start.x, start.y, start.z), start);
    }

    protected Node getNode(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        Node node = this.nodes.get(key);
        if (node == null) {
            node = new Node(x, y, z);
            this.nodes.put(key, node);
        }
        return node;
    }

    protected boolean isNeighborValid(@Nullable Node neighbor, Node current) {
        return neighbor != null && !neighbor.closed && (neighbor.costMalus >= 0.0F || current.costMalus < 0.0F);
    }

    protected boolean isDiagonalValid(Node from, @Nullable Node sideA, @Nullable Node sideB, @Nullable Node diagonal) {
        if (diagonal != null && sideB != null && sideA != null) {
            if (diagonal.closed) {
                return false;
            } else if (sideB.y <= from.y && sideA.y <= from.y) {
                if (sideA.type != BlockPathTypes.WALKABLE_DOOR
                    && sideB.type != BlockPathTypes.WALKABLE_DOOR
                    && diagonal.type != BlockPathTypes.WALKABLE_DOOR) {
                    boolean flag = sideB.type == BlockPathTypes.FENCE && sideA.type == BlockPathTypes.FENCE
                        && (double) this.mob.bbWidth < 0.5D;
                    return diagonal.costMalus >= 0.0F
                        && (sideB.y < from.y || sideB.costMalus >= 0.0F || flag)
                        && (sideA.y < from.y || sideA.costMalus >= 0.0F || flag);
                } else {
                    return false;
                }
            } else {
                return false;
            }
        } else {
            return false;
        }
    }

    private static boolean doesBlockHavePartialCollision(BlockPathTypes type) {
        return type == BlockPathTypes.FENCE || type == BlockPathTypes.DOOR_WOOD_CLOSED || type == BlockPathTypes.DOOR_IRON_CLOSED;
    }

    private boolean canReachWithoutCollision(Node node) {
        AABB aabb = this.mob.boundingBox;
        Vec3 vec3 = new Vec3((double) node.x - this.mob.mobX + aabb.getXsize() / 2.0D,
            (double) node.y - this.mob.mobY + aabb.getYsize() / 2.0D,
            (double) node.z - this.mob.mobZ + aabb.getZsize() / 2.0D);
        int i = Mth.ceil(vec3.length() / aabb.getSize());
        if (i <= 0) {
            return true;
        }
        vec3 = vec3.scale(1.0F / (float) i);
        for (int j = 1; j <= i; ++j) {
            aabb = aabb.move(vec3);
            if (this.hasCollisions(aabb)) {
                return false;
            }
        }
        return true;
    }

    private boolean hasCollisions(AABB box) {
        Boolean cached = this.collisionCache.get(box);
        if (cached == null) {
            cached = !this.level.noCollision(box) ? Boolean.TRUE : Boolean.FALSE;
            this.collisionCache.put(box, cached);
        }
        return cached;
    }

    /** 供 FastPathFinder 调用：扩展 8 邻域（顺序与 WalkNodeEvaluator 完全一致）。 */
    @Override
    public int getNeighbors(Node[] output, Node node) {
        int i = 0;
        int jumpLevels = 0;
        BlockPathTypes above = this.getCachedBlockType(node.x, node.y + 1, node.z);
        BlockPathTypes here = this.getCachedBlockType(node.x, node.y, node.z);
        if (this.mob.malus(above) >= 0.0F && here != BlockPathTypes.STICKY_HONEY) {
            jumpLevels = Mth.floor(Math.max(1.0F, this.mob.stepHeight));
        }

        double floorLevel = this.getFloorLevel(node.x, node.y, node.z);
        Node south = this.findAcceptedNode(node.x, node.y, node.z + 1, jumpLevels, floorLevel, Direction.SOUTH, here);
        if (this.isNeighborValid(south, node)) {
            output[i++] = south;
        }

        Node west = this.findAcceptedNode(node.x - 1, node.y, node.z, jumpLevels, floorLevel, Direction.WEST, here);
        if (this.isNeighborValid(west, node)) {
            output[i++] = west;
        }

        Node east = this.findAcceptedNode(node.x + 1, node.y, node.z, jumpLevels, floorLevel, Direction.EAST, here);
        if (this.isNeighborValid(east, node)) {
            output[i++] = east;
        }

        Node north = this.findAcceptedNode(node.x, node.y, node.z - 1, jumpLevels, floorLevel, Direction.NORTH, here);
        if (this.isNeighborValid(north, node)) {
            output[i++] = north;
        }

        Node northWest = this.findAcceptedNode(node.x - 1, node.y, node.z - 1, jumpLevels, floorLevel, Direction.NORTH, here);
        if (this.isDiagonalValid(node, west, north, northWest)) {
            output[i++] = northWest;
        }

        Node northEast = this.findAcceptedNode(node.x + 1, node.y, node.z - 1, jumpLevels, floorLevel, Direction.NORTH, here);
        if (this.isDiagonalValid(node, east, north, northEast)) {
            output[i++] = northEast;
        }

        Node southWest = this.findAcceptedNode(node.x - 1, node.y, node.z + 1, jumpLevels, floorLevel, Direction.SOUTH, here);
        if (this.isDiagonalValid(node, west, south, southWest)) {
            output[i++] = southWest;
        }

        Node southEast = this.findAcceptedNode(node.x + 1, node.y, node.z + 1, jumpLevels, floorLevel, Direction.SOUTH, here);
        if (this.isDiagonalValid(node, east, south, southEast)) {
            output[i++] = southEast;
        }

        return i;
    }

    @Nullable
    protected Node findAcceptedNode(int x, int y, int z, int remainingDepth, double startFloorLevel, Direction direction,
                                    BlockPathTypes fromType) {
        Node node = null;
        int py = y;
        double floorHere = this.getFloorLevel(x, py, z);
        if (floorHere - startFloorLevel > this.mob.jumpHeight) {
            return null;
        }

        BlockPathTypes type = this.getCachedBlockType(x, py, z);
        float f = this.mob.malus(type);
        double halfWidth = (double) this.mob.bbWidth / 2.0D;
        if (f >= 0.0F) {
            node = this.getNodeAndUpdateCostToMax(x, py, z, type, f);
        }

        if (doesBlockHavePartialCollision(fromType) && node != null && node.costMalus >= 0.0F
            && !this.canReachWithoutCollision(node)) {
            node = null;
        }

        if (type != BlockPathTypes.WALKABLE && (!this.isAmphibious() || type != BlockPathTypes.WATER)) {
            if ((node == null || node.costMalus < 0.0F) && remainingDepth > 0
                && (type != BlockPathTypes.FENCE || this.mob.canWalkOverFences)
                && type != BlockPathTypes.UNPASSABLE_RAIL
                && type != BlockPathTypes.TRAPDOOR
                && type != BlockPathTypes.POWDER_SNOW) {
                node = this.findAcceptedNode(x, py + 1, z, remainingDepth - 1, startFloorLevel, direction, fromType);
                if (node != null && (node.type == BlockPathTypes.OPEN || node.type == BlockPathTypes.WALKABLE)
                    && this.mob.bbWidth < 1.0F) {
                    double d2 = (double) (x - direction.getStepX()) + 0.5D;
                    double d3 = (double) (z - direction.getStepZ()) + 0.5D;
                    AABB aabb = new AABB(
                        d2 - halfWidth,
                        this.getFloorLevel(Mth.floor(d2), Mth.floor((double) (py + 1)), Mth.floor(d3)) + 0.001D,
                        d3 - halfWidth,
                        d2 + halfWidth,
                        (double) this.mob.bbHeight + this.getFloorLevel(node.x, node.y, node.z) - 0.002D,
                        d3 + halfWidth);
                    if (this.hasCollisions(aabb)) {
                        node = null;
                    }
                }
            }

            if (type == BlockPathTypes.WATER && !this.mob.canFloat) {
                if (this.getCachedBlockType(x, py - 1, z) != BlockPathTypes.WATER) {
                    return node;
                }
                while (py > this.level.getMinBuildHeight()) {
                    --py;
                    type = this.getCachedBlockType(x, py, z);
                    if (type != BlockPathTypes.WATER) {
                        return node;
                    }
                    node = this.getNodeAndUpdateCostToMax(x, py, z, type, this.mob.malus(type));
                }
            }

            if (type == BlockPathTypes.OPEN) {
                int fall = 0;
                int originalY = py;
                while (type == BlockPathTypes.OPEN) {
                    --py;
                    if (py < this.level.getMinBuildHeight()) {
                        return this.getBlockedNode(x, originalY, z);
                    }
                    if (fall++ >= this.mob.maxFallDistance) {
                        return this.getBlockedNode(x, py, z);
                    }
                    type = this.getCachedBlockType(x, py, z);
                    f = this.mob.malus(type);
                    if (type != BlockPathTypes.OPEN && f >= 0.0F) {
                        node = this.getNodeAndUpdateCostToMax(x, py, z, type, f);
                        break;
                    }
                    if (f < 0.0F) {
                        return this.getBlockedNode(x, py, z);
                    }
                }
            }

            if (doesBlockHavePartialCollision(type) && node == null) {
                node = this.getNode(x, py, z);
                node.closed = true;
                node.type = type;
                node.costMalus = type.getMalus();
            }

            return node;
        } else {
            return node;
        }
    }

    protected boolean isAmphibious() {
        return false;
    }

    protected double getFloorLevel(int x, int y, int z) {
        if ((this.mob.canFloat || this.isAmphibious()) && this.level.getFluidState(x, y, z).is(FluidTags.WATER)) {
            return (double) y + 0.5D;
        }
        return floorLevel(this.level, x, y, z, this.scratchPos);
    }

    private static double floorLevel(PathSnapshot level, int x, int y, int z, BlockPos.MutableBlockPos pos) {
        int belowY = y - 1;
        pos.set(x, belowY, z);
        VoxelShape shape = level.getBlockState(x, belowY, z).getCollisionShape(level, pos);
        return (double) belowY + (shape.isEmpty() ? 0.0D : shape.max(Direction.Axis.Y));
    }

    private Node getNodeAndUpdateCostToMax(int x, int y, int z, BlockPathTypes type, float malus) {
        Node node = this.getNode(x, y, z);
        node.type = type;
        node.costMalus = Math.max(node.costMalus, malus);
        return node;
    }

    private Node getBlockedNode(int x, int y, int z) {
        Node node = this.getNode(x, y, z);
        node.type = BlockPathTypes.BLOCKED;
        node.costMalus = -1.0F;
        return node;
    }

    protected BlockPathTypes getCachedBlockType(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        BlockPathTypes type = this.pathTypesByPosCache.get(key);
        if (type == null) {
            type = this.computeBlockPathType(x, y, z);
            this.pathTypesByPosCache.put(key, type);
        }
        return type;
    }

    /**
     * 带实体宽高的方块寻路类型（原版 {@code WalkNodeEvaluator#getBlockPathType(BlockGetter,int,int,int,Mob)}）。
     * 用 seenTypes/touchedTypes 复用数组替代 EnumSet 分配；选择规则逐条保持原版顺序。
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
                    BlockPathTypes type = this.cellBlockPathType(bx, by, bz);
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
        } else if (seen[this.unpasableRailOrdinal]) {
            result = BlockPathTypes.UNPASSABLE_RAIL;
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
                result = base == BlockPathTypes.OPEN && this.mob.malus(best) == 0.0F && this.mob.entityWidth <= 1
                    ? BlockPathTypes.OPEN : best;
            }
        }

        for (int i = 0; i < touchedCount; ++i) {
            seen[touched[i]] = false;
        }
        return result;
    }

    /** 单个方块的 Walk 路径类型（静态规则）；两栖评估器覆盖为 AmphibiousNodeEvaluator 的 3 参版本。 */
    protected BlockPathTypes cellBlockPathType(int x, int y, int z) {
        return WalkNodeEvaluator.getBlockPathTypeStatic(this.level, this.scratchPos.set(x, y, z));
    }

    protected static BlockPathTypes rawBlockPathType(PathSnapshot level, BlockPos.MutableBlockPos pos) {
        return RawHelper.raw(level, pos);
    }

    /** {@code WalkNodeEvaluator.getBlockPathTypeRaw} 是 protected static；用极小子类把只读调用暴露给本类及子类。 */
    private static final class RawHelper extends WalkNodeEvaluator {
        private RawHelper() {
            super();
        }

        static BlockPathTypes raw(PathSnapshot level, BlockPos.MutableBlockPos pos) {
            return WalkNodeEvaluator.getBlockPathTypeRaw(level, pos);
        }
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
}
