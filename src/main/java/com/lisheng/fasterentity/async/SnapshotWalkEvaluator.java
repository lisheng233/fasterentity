package com.lisheng.fasterentity.async;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;

/**
 * 无 {@code Mob} 依赖的 1.21.1 {@code WalkNodeEvaluator} 移植，只在 {@link PathSnapshot} 上读取方块/碰撞。
 *
 * <p>语义与 1.21.1 原版对齐（{@code getNeighbors} / {@code findAcceptedNode} / {@code tryJumpOn} /
 * {@code isDiagonalValid} / {@code canReachWithoutCollision} / {@code getPathTypeOfMob} 聚合规则），
 * 差别只在实现层面：
 * <ul>
 *   <li>用可复用 {@code boolean[]} + 升序枚举扫描替代每次 {@code getPathTypeOfMob} 分配 {@code EnumSet}；</li>
 *   <li>节点表 / 方块类型缓存用手动 get/put，去掉 {@code computeIfAbsent} 的 lambda 调用；</li>
 *   <li>路径类型规则走 {@link SnapshotPathTypeSupport}（保留 NeoForge 方块/流体路径类型扩展点）；</li>
 *   <li>碰撞查询不携带实体（PathSnapshot 是纯方块快照，世界边界附近已回退同步寻路）。</li>
 * </ul>
 * 输出路径在 {@code /fasterentity verify} 模式下与主线程原版 PathFinder 逐节点比对（预期 0 不一致）。
 */
public class SnapshotWalkEvaluator implements SnapshotPathEvaluator {

    protected final PathSnapshot level;
    protected final MobPathProfile mob;

    private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<PathType> pathTypesByPosCache = new Long2ObjectOpenHashMap<>();
    private final HashMap<AABB, Boolean> collisionCache = new HashMap<>();
    private final Node[] reusableNeighbors = new Node[Direction.Plane.HORIZONTAL.length()];

    protected final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
    private final boolean[] seenTypes;
    private final int[] touchedTypes;
    private final int fenceOrdinal;
    private final int unpasableRailOrdinal;
    private final boolean railAtMobPos;
    private final boolean railBelowMobPos;

    public SnapshotWalkEvaluator(PathSnapshot level, MobPathProfile mob, Node start) {
        this.level = level;
        this.mob = mob;
        this.seenTypes = new boolean[mob.typeCount()];
        this.touchedTypes = new int[Mth.ceil(mob.typeCount() * 1.5F) + 4];
        this.fenceOrdinal = PathType.FENCE.ordinal();
        this.unpasableRailOrdinal = PathType.UNPASSABLE_RAIL.ordinal();
        this.railAtMobPos = SnapshotPathTypeSupport.getPathTypeFromState(level, this.scratchPos.set(mob.mobBlockPos))
            == PathType.RAIL;
        this.railBelowMobPos = SnapshotPathTypeSupport.getPathTypeFromState(level,
            this.scratchPos.set(mob.mobBlockPos.getX(), mob.mobBlockPos.getY() - 1, mob.mobBlockPos.getZ())) == PathType.RAIL;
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

    /** 1.21.1 {@code WalkNodeEvaluator#isDiagonalValid(Node, Node, Node)}（两侧邻居校验）。 */
    protected boolean isDiagonalValid(Node from, @Nullable Node sideA, @Nullable Node sideB) {
        if (sideB == null || sideA == null || sideB.y > from.y || sideA.y > from.y) {
            return false;
        } else if (sideA.type != PathType.WALKABLE_DOOR && sideB.type != PathType.WALKABLE_DOOR) {
            boolean flag = sideB.type == PathType.FENCE && sideA.type == PathType.FENCE
                && (double) this.mob.bbWidth < 0.5D;
            return (sideB.y < from.y || sideB.costMalus >= 0.0F || flag)
                && (sideA.y < from.y || sideA.costMalus >= 0.0F || flag);
        } else {
            return false;
        }
    }

    /** 1.21.1 {@code WalkNodeEvaluator#isDiagonalValid(Node)}（对角节点校验）。 */
    protected boolean isDiagonalValid(@Nullable Node node) {
        if (node == null || node.closed) {
            return false;
        }
        return node.type != PathType.WALKABLE_DOOR && node.costMalus >= 0.0F;
    }

    private static boolean doesBlockHavePartialCollision(PathType type) {
        return type == PathType.FENCE || type == PathType.DOOR_WOOD_CLOSED || type == PathType.DOOR_IRON_CLOSED;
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

    /** 供 FastPathFinder 调用：扩展邻域（顺序与 1.21.1 WalkNodeEvaluator 完全一致：N/E/S/W 后按顺时针方向对角）。 */
    @Override
    public int getNeighbors(Node[] output, Node node) {
        int i = 0;
        PathType above = this.getCachedBlockType(node.x, node.y + 1, node.z);
        PathType here = this.getCachedBlockType(node.x, node.y, node.z);
        int jumpLevels = 0;
        if (this.mob.malus(above) >= 0.0F && here != PathType.STICKY_HONEY) {
            jumpLevels = Mth.floor(Math.max(1.0F, this.mob.stepHeight));
        }

        double floorLevel = this.getFloorLevel(node.x, node.y, node.z);
        Node[] reusable = this.reusableNeighbors;
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            Node neighbor = this.findAcceptedNode(node.x + direction.getStepX(), node.y,
                node.z + direction.getStepZ(), jumpLevels, floorLevel, direction, here);
            reusable[direction.get2DDataValue()] = neighbor;
            if (this.isNeighborValid(neighbor, node)) {
                output[i++] = neighbor;
            }
        }

        for (Direction direction1 : Direction.Plane.HORIZONTAL) {
            Direction direction2 = direction1.getClockWise();
            if (this.isDiagonalValid(node, reusable[direction1.get2DDataValue()],
                reusable[direction2.get2DDataValue()])) {
                Node diagonal = this.findAcceptedNode(
                    node.x + direction1.getStepX() + direction2.getStepX(), node.y,
                    node.z + direction1.getStepZ() + direction2.getStepZ(),
                    jumpLevels, floorLevel, direction1, here);
                if (this.isDiagonalValid(diagonal)) {
                    output[i++] = diagonal;
                }
            }
        }
        return i;
    }

    @Nullable
    protected Node findAcceptedNode(int x, int y, int z, int remainingDepth, double startFloorLevel, Direction direction,
                                    PathType fromType) {
        Node node = null;
        double floorHere = this.getFloorLevel(x, y, z);
        if (floorHere - startFloorLevel > this.mob.jumpHeight) {
            return null;
        }

        PathType type = this.getCachedBlockType(x, y, z);
        float f = this.mob.malus(type);
        if (f >= 0.0F) {
            node = this.getNodeAndUpdateCostToMax(x, y, z, type, f);
        }

        if (doesBlockHavePartialCollision(fromType) && node != null && node.costMalus >= 0.0F
            && !this.canReachWithoutCollision(node)) {
            node = null;
        }

        if (type != PathType.WALKABLE && (!this.isAmphibious() || type != PathType.WATER)) {
            if ((node == null || node.costMalus < 0.0F) && remainingDepth > 0
                && (type != PathType.FENCE || this.mob.canWalkOverFences)
                && type != PathType.UNPASSABLE_RAIL
                && type != PathType.TRAPDOOR
                && type != PathType.POWDER_SNOW) {
                node = this.tryJumpOn(x, y, z, remainingDepth, startFloorLevel, direction, fromType);
            } else if (!this.isAmphibious() && type == PathType.WATER && !this.mob.canFloat) {
                node = this.tryFindFirstNonWaterBelow(x, y, z, node);
            } else if (type == PathType.OPEN) {
                node = this.tryFindFirstGroundNodeBelow(x, y, z);
            } else if (doesBlockHavePartialCollision(type) && node == null) {
                node = this.getClosedNode(x, y, z, type);
            }

            return node;
        } else {
            return node;
        }
    }

    @Nullable
    private Node tryJumpOn(int x, int y, int z, int remainingDepth, double startFloorLevel, Direction direction,
                           PathType fromType) {
        Node node = this.findAcceptedNode(x, y + 1, z, remainingDepth - 1, startFloorLevel, direction, fromType);
        if (node == null) {
            return null;
        } else if (this.mob.bbWidth >= 1.0F) {
            return node;
        } else if (node.type != PathType.OPEN && node.type != PathType.WALKABLE) {
            return node;
        } else {
            double d0 = (double) (x - direction.getStepX()) + 0.5D;
            double d1 = (double) (z - direction.getStepZ()) + 0.5D;
            double d2 = (double) this.mob.bbWidth / 2.0D;
            AABB aabb = new AABB(
                d0 - d2,
                this.getFloorLevelAt(d0, (double) (y + 1), d1) + 0.001D,
                d1 - d2,
                d0 + d2,
                (double) this.mob.bbHeight + this.getFloorLevel(node.x, node.y, node.z) - 0.002D,
                d1 + d2);
            return this.hasCollisions(aabb) ? null : node;
        }
    }

    @Nullable
    private Node tryFindFirstNonWaterBelow(int x, int y, int z, @Nullable Node node) {
        int py = y - 1;
        while (py > this.level.getMinBuildHeight()) {
            PathType type = this.getCachedBlockType(x, py, z);
            if (type != PathType.WATER) {
                return node;
            }
            node = this.getNodeAndUpdateCostToMax(x, py, z, type, this.mob.malus(type));
            py--;
        }
        return node;
    }

    private Node tryFindFirstGroundNodeBelow(int x, int y, int z) {
        for (int i = y - 1; i >= this.level.getMinBuildHeight(); i--) {
            if (y - i > this.mob.maxFallDistance) {
                return this.getBlockedNode(x, i, z);
            }
            PathType type = this.getCachedBlockType(x, i, z);
            float f = this.mob.malus(type);
            if (type != PathType.OPEN) {
                if (f >= 0.0F) {
                    return this.getNodeAndUpdateCostToMax(x, i, z, type, f);
                }
                return this.getBlockedNode(x, i, z);
            }
        }
        return this.getBlockedNode(x, y, z);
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

    private double getFloorLevelAt(double x, double y, double z) {
        int ix = Mth.floor(x);
        int iy = Mth.floor(y);
        int iz = Mth.floor(z);
        return this.getFloorLevel(ix, iy, iz);
    }

    private static double floorLevel(PathSnapshot level, int x, int y, int z, BlockPos.MutableBlockPos pos) {
        int belowY = y - 1;
        pos.set(x, belowY, z);
        VoxelShape shape = level.getBlockState(x, belowY, z).getCollisionShape(level, pos);
        return (double) belowY + (shape.isEmpty() ? 0.0D : shape.max(Direction.Axis.Y));
    }

    private Node getNodeAndUpdateCostToMax(int x, int y, int z, PathType type, float malus) {
        Node node = this.getNode(x, y, z);
        node.type = type;
        node.costMalus = Math.max(node.costMalus, malus);
        return node;
    }

    private Node getBlockedNode(int x, int y, int z) {
        Node node = this.getNode(x, y, z);
        node.type = PathType.BLOCKED;
        node.costMalus = -1.0F;
        return node;
    }

    private Node getClosedNode(int x, int y, int z, PathType type) {
        Node node = this.getNode(x, y, z);
        node.closed = true;
        node.type = type;
        node.costMalus = type.getMalus();
        return node;
    }

    protected PathType getCachedBlockType(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        PathType type = this.pathTypesByPosCache.get(key);
        if (type == null) {
            type = this.computeBlockPathType(x, y, z);
            this.pathTypesByPosCache.put(key, type);
        }
        return type;
    }

    /**
     * 1.21.1 {@code WalkNodeEvaluator#getPathTypeOfMob} 的零分配实现：
     * 遍历实体占位体积内每个方块（经门/铁轨规则转换后去重），按 FENCE > UNPASSABLE_RAIL > 负 malus >
     * 最大 malus（并列取枚举序靠后者）选择；最后套用 entityWidth ≤ 1 时的 OPEN 还原规则。
     */
    protected PathType computeBlockPathType(int x, int y, int z) {
        final boolean[] seen = this.seenTypes;
        final int[] touched = this.touchedTypes;
        int touchedCount = 0;

        int w = this.mob.entityWidth;
        int h = this.mob.entityHeight;
        int d = this.mob.entityDepth;
        for (int i = 0; i < w; ++i) {
            for (int j = 0; j < h; ++j) {
                for (int k = 0; k < d; ++k) {
                    PathType type = this.cellBlockPathType(x + i, y + j, z + k);
                    type = this.evaluateBlockPathType(type);
                    int ord = type.ordinal();
                    if (!seen[ord]) {
                        seen[ord] = true;
                        touched[touchedCount++] = ord;
                    }
                }
            }
        }

        PathType result = PathType.BLOCKED;
        try {
            if (seen[this.fenceOrdinal]) {
                return PathType.FENCE;
            }
            if (seen[this.unpasableRailOrdinal]) {
                return PathType.UNPASSABLE_RAIL;
            }
            float bestMalus = this.mob.malusAt(PathType.BLOCKED.ordinal());
            boolean hasNegative = false;
            for (int ord = 0, n = this.mob.typeCount(); ord < n; ++ord) {
                if (!seen[ord]) {
                    continue;
                }
                PathType candidate = this.mob.typeAt(ord);
                float candidateMalus = this.mob.malusAt(ord);
                if (candidateMalus < 0.0F) {
                    result = candidate;
                    hasNegative = true;
                    break;
                }
                if (candidateMalus >= bestMalus) {
                    result = candidate;
                    bestMalus = candidateMalus;
                }
            }
            if (!hasNegative && this.mob.entityWidth <= 1 && result != PathType.OPEN
                && this.mob.malus(result) == 0.0F && this.singleCellBlockPathType(x, y, z) == PathType.OPEN) {
                return PathType.OPEN;
            }
            return result;
        } finally {
            for (int i = 0; i < touchedCount; ++i) {
                seen[touched[i]] = false;
            }
        }
    }

    /** 单个方块的 Walk 静态路径类型；两栖评估器覆盖为 AmphibiousNodeEvaluator.getPathType。 */
    protected PathType cellBlockPathType(int x, int y, int z) {
        return SnapshotPathTypeSupport.walkStatic(this.level, x, y, z, this.scratchPos);
    }

    /** 聚合后 OPEN 还原规则中调用的「单格 getPathType(x,y,z)」；Fly 子类覆盖为 fly 规则。 */
    protected PathType singleCellBlockPathType(int x, int y, int z) {
        return this.cellBlockPathType(x, y, z);
    }

    protected PathType evaluateBlockPathType(PathType type) {
        boolean canPass = this.mob.canPassDoors;
        if (type == PathType.DOOR_WOOD_CLOSED && this.mob.canOpenDoors && canPass) {
            type = PathType.WALKABLE_DOOR;
        }
        if (type == PathType.DOOR_OPEN && !canPass) {
            type = PathType.BLOCKED;
        }
        if (type == PathType.RAIL && !this.railAtMobPos && !this.railBelowMobPos) {
            type = PathType.UNPASSABLE_RAIL;
        }
        return type;
    }
}
