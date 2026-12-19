package com.lisheng.fasterentity.async;

import com.lisheng.fasterentity.mixin.PathNavigationRegionAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Cursor3D;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * 寻路区域的线程安全只读快照（16³ 区块段粒度）。
 *
 * <p>由主线程在提交任务前构建：只复制 {@link PathNavigationRegion} 覆盖的区块里非空的区块段，
 * 每个区块段通过 {@link PalettedContainer#copy()} 做深拷贝（调色板 + 位存储均独立），
 * 之后工作线程只读取这份副本，绝不触碰真实的 {@code LevelChunk} / {@code Level}。
 *
 * <p>缺失的区块/区块段与 {@code PathNavigationRegion} 一致地视为空气；超出建筑高度同样返回空气。
 * 碰撞查询走原版 {@code CollisionGetter} 默认实现（空 {@code CollisionContext}、无实体碰撞、不做世界边界碰撞），
 * 世界边界附近已由调用方回退同步寻路。
 */
public final class PathSnapshot implements BlockGetter, CollisionGetter {

    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    private final int centerChunkX;
    private final int centerChunkZ;
    private final int chunkCountX;
    private final int chunkCountZ;
    private final int minSection;
    private final int sectionCount;
    private final int minBuildHeight;
    private final int maxBuildHeight;
    private final int height;
    private final WorldBorder worldBorder;
    private final int copiedSections;
    private final CollisionContext collisionContext;

    /** [chunkX - centerChunkX][chunkZ - centerChunkZ][sectionIndex]，null 表示该段全空气/未加载。 */
    private final PalettedContainer<BlockState>[][][] sections;

    @SuppressWarnings("unchecked")
    private PathSnapshot(int centerChunkX, int centerChunkZ, int chunkCountX, int chunkCountZ,
                         int minSection, int sectionCount, int minBuildHeight, int height,
                         WorldBorder worldBorder, PalettedContainer<BlockState>[][][] sections, int copiedSections,
                         CollisionContext collisionContext) {
        this.centerChunkX = centerChunkX;
        this.centerChunkZ = centerChunkZ;
        this.chunkCountX = chunkCountX;
        this.chunkCountZ = chunkCountZ;
        this.minSection = minSection;
        this.sectionCount = sectionCount;
        this.minBuildHeight = minBuildHeight;
        this.maxBuildHeight = minBuildHeight + height;
        this.height = height;
        this.worldBorder = worldBorder;
        this.sections = sections;
        this.copiedSections = copiedSections;
        this.collisionContext = collisionContext;
    }

    /**
     * 在主线程捕获快照。
     *
     * @return 快照；若需要复制的非空区块段数量超过 {@code maxSections} 则返回 null（调用方回退同步寻路）
     */
    @Nullable
    public static PathSnapshot capture(PathNavigationRegion region, net.minecraft.world.level.Level level,
                                       int maxSections, CollisionContext collisionContext) {
        PathNavigationRegionAccessor accessor = (PathNavigationRegionAccessor) (Object) region;
        ChunkAccess[][] chunks = accessor.fasterentity$chunks();
        int chunkCountX = chunks.length;
        int chunkCountZ = chunkCountX == 0 ? 0 : chunks[0].length;
        int centerChunkX = accessor.fasterentity$centerChunkX();
        int centerChunkZ = accessor.fasterentity$centerChunkZ();

        int minSection = level.getMinSection();
        int sectionCount = level.getSectionsCount();
        int minBuildHeight = level.getMinBuildHeight();
        int height = level.getHeight();

        PalettedContainer<BlockState>[][][] sections =
            (PalettedContainer<BlockState>[][][]) new PalettedContainer[chunkCountX][chunkCountZ][sectionCount];

        int copied = 0;
        for (int cx = 0; cx < chunkCountX; cx++) {
            for (int cz = 0; cz < chunkCountZ; cz++) {
                ChunkAccess chunk = chunks[cx][cz];
                if (chunk == null) {
                    continue;
                }
                LevelChunkSection[] chunkSections = chunk.getSections();
                int n = Math.min(sectionCount, chunkSections.length);
                for (int i = 0; i < n; i++) {
                    LevelChunkSection section = chunkSections[i];
                    if (section == null || section.hasOnlyAir()) {
                        continue;
                    }
                    if (++copied > maxSections) {
                        return null;
                    }
                    // PalettedContainer#copy() 深拷贝 palette + BitStorage；之后只读，线程安全
                    sections[cx][cz][i] = section.getStates().copy();
                }
            }
        }

        return new PathSnapshot(centerChunkX, centerChunkZ, chunkCountX, chunkCountZ,
            minSection, sectionCount, minBuildHeight, height, level.getWorldBorder(), sections, copied, collisionContext);
    }

    /** 已复制的非空区块段数量（用于统计）。 */
    public int copiedSections() {
        return copiedSections;
    }

    public BlockState getBlockState(int x, int y, int z) {
        if (y < minBuildHeight || y >= maxBuildHeight) {
            return AIR;
        }
        int cx = (x >> 4) - centerChunkX;
        int cz = (z >> 4) - centerChunkZ;
        if (cx < 0 || cx >= chunkCountX || cz < 0 || cz >= chunkCountZ) {
            return AIR;
        }
        int sectionIndex = (y >> 4) - minSection;
        if (sectionIndex < 0 || sectionIndex >= sectionCount) {
            return AIR;
        }
        PalettedContainer<BlockState> container = sections[cx][cz][sectionIndex];
        if (container == null) {
            return AIR;
        }
        return container.get(x & 15, y & 15, z & 15);
    }

    public FluidState getFluidState(int x, int y, int z) {
        if (y < minBuildHeight || y >= maxBuildHeight) {
            return Fluids.EMPTY.defaultFluidState();
        }
        BlockState state = getBlockState(x, y, z);
        return state.isAir() ? Fluids.EMPTY.defaultFluidState() : state.getFluidState();
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return getBlockState(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return getFluidState(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    @Nullable
    public BlockEntity getBlockEntity(BlockPos pos) {
        // 寻路只依赖方块状态；不持有真实方块实体引用（避免把主线程对象暴露给工作线程）
        return null;
    }

    @Override
    public int getMinBuildHeight() {
        return minBuildHeight;
    }

    @Override
    public int getHeight() {
        return height;
    }

    @Override
    public WorldBorder getWorldBorder() {
        return worldBorder;
    }

    @Override
    public BlockGetter getChunkForCollisions(int chunkX, int chunkZ) {
        // BlockCollisions 会用返回的 getter 查方块状态；快照本身已处理越界区块
        return this;
    }

    @Override
    public List<VoxelShape> getEntityCollisions(@Nullable Entity entity, AABB box) {
        return List.of();
    }

    /**
     * 与原版 {@code CollisionGetter.noCollision(entity, box)} + {@code BlockCollisions} 相同的扫描流程，
     * 但使用快照捕获的 {@link CollisionContext}（而非 {@code CollisionContext.empty()}），且不做实体/世界边界碰撞。
     * 世界边界附近的安全距离检查由调用方负责（不满足则回退原版同步寻路）。
     */
    @Override
    public boolean noCollision(@Nullable Entity entity, AABB box) {
        VoxelShape entityShape = Shapes.create(box);
        int minX = Mth.floor(box.minX - 1.0E-7D) - 1;
        int maxX = Mth.floor(box.maxX + 1.0E-7D) + 1;
        int minY = Mth.floor(box.minY - 1.0E-7D) - 1;
        int maxY = Mth.floor(box.maxY + 1.0E-7D) + 1;
        int minZ = Mth.floor(box.minZ - 1.0E-7D) - 1;
        int maxZ = Mth.floor(box.maxZ + 1.0E-7D) + 1;
        Cursor3D cursor = new Cursor3D(minX, minY, minZ, maxX, maxY, maxZ);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        while (cursor.advance()) {
            int x = cursor.nextX();
            int y = cursor.nextY();
            int z = cursor.nextZ();
            int type = cursor.getNextType();
            if (type == 3) {
                continue; // 角点：原版 BlockCollisions 同样跳过
            }
            BlockState state = this.getBlockState(x, y, z);
            if (state.isAir()) {
                continue;
            }
            // 与原版 BlockCollisions 的粗筛一致（仅用于减少无碰撞大形状的查询）
            if (type == 1 && !state.hasLargeCollisionShape()) {
                continue;
            }
            if (type == 2 && !state.is(Blocks.MOVING_PISTON)) {
                continue;
            }
            pos.set(x, y, z);
            VoxelShape shape = state.getCollisionShape(this, pos, this.collisionContext);
            if (shape == Shapes.block()) {
                if (box.intersects((double) x, (double) y, (double) z, (double) x + 1.0D,
                    (double) y + 1.0D, (double) z + 1.0D)) {
                    return false;
                }
                continue;
            }
            VoxelShape moved = shape.move((double) x, (double) y, (double) z);
            if (!moved.isEmpty() && Shapes.joinIsNotEmpty(moved, entityShape, BooleanOp.AND)) {
                return false;
            }
        }
        return true;
    }
}
