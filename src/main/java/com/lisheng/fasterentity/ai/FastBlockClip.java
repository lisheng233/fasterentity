package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.FasterEntity;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code BlockGetter.clip(ClipContext)} 的快速实现（{@code ai.fastBlockRaycast}，由 {@code BlockGetterMixin} 接管）。
 *
 * <p>1:1 复刻原版 {@code BlockGetter.traverseBlocks} 的 DDA 步进、命中优先级与 miss 结果，只做以下等价短路：
 * <ul>
 *   <li>方块状态为空气（{@code isAir()}）且流体为空时直接跳过该格：原版此时方块形状与流体形状都为空，
 *       {@code clipWithInteractionOverride} 与 {@code VoxelShape.clip} 均返回 null，不产生任何状态变化；</li>
 *   <li>方块形状为空时不再调用 {@code clipWithInteractionOverride}（其第一步 {@code shape.clip} 对空形状返回 null）；</li>
 *   <li>流体形状为空时不再调用 {@code VoxelShape.clip}（其第一步即检查 {@code isEmpty()} 返回 null）；</li>
 *   <li>对 {@link Level}（非调试世界）直读 {@link LevelChunkSection}：缓存当前 chunk 与其 sections 数组，
 *       {@code hasOnlyAir()} 段整段跳过，非空段直接读方块状态并用 {@code BlockState.getFluidState()} 取流体状态
 *       （与 {@code LevelChunk.getFluidState} 读取同一调色板条目等价），省去每格两次
 *       {@code Level.getBlockState/getFluidState} 的区块查找与重复调色板读取。</li>
 * </ul>
 * 同时把 {@code ClipContext.getFrom()/getTo()} 提升到循环外，并省去 {@code traverseBlocks} 的 {@code BiFunction} 调用。
 * 视线检测（{@code LivingEntity.hasLineOfSight} 等）的射线大部分是空气格，因此受益最明显。
 *
 * <p>校验模式 {@code -Dfasterentity.raycastVerify=true}：每次调用同时计算快速路径与原版等价路径（不做空气跳过），
 * 逐字段比对类型/方块坐标/方向/命中点/inside 标志并统计不一致数，只用于诊断。
 */
public final class FastBlockClip {

    private static final boolean VERIFY = Boolean.getBoolean("fasterentity.raycastVerify");
    private static final AtomicLong VERIFY_CHECKS = new AtomicLong();
    private static final AtomicLong VERIFY_MISMATCHES = new AtomicLong();
    private static final AtomicLong VERIFY_LOGS = new AtomicLong();

    private FastBlockClip() {
    }

    public static long verifyChecks() {
        return VERIFY_CHECKS.get();
    }

    public static long verifyMismatches() {
        return VERIFY_MISMATCHES.get();
    }

    public static BlockHitResult clip(BlockGetter level, ClipContext ctx) {
        boolean skipAir = FeatureFlags.fastBlockRaycast;
        DirectChunkCache direct = skipAir && level instanceof Level realLevel && !realLevel.isDebug()
            ? new DirectChunkCache(realLevel) : null;
        if (!VERIFY) {
            return fasterentity$clipInternal(level, ctx, skipAir, direct);
        }
        BlockHitResult fast = fasterentity$clipInternal(level, ctx, skipAir, direct);
        BlockHitResult vanilla = fasterentity$clipInternal(level, ctx, false, null);
        boolean ok = fasterentity$sameResult(fast, vanilla);
        long checks = VERIFY_CHECKS.incrementAndGet();
        if (!ok) {
            long mismatches = VERIFY_MISMATCHES.incrementAndGet();
            if (VERIFY_LOGS.getAndIncrement() < 5L) {
                FasterEntity.LOGGER.error("[fasterentity] 射线检测校验不一致: fast={} vanilla={} (checks={}, mismatches={})",
                    fasterentity$describe(fast), fasterentity$describe(vanilla), checks, mismatches);
            }
        } else if (checks % 200000L == 0L) {
            FasterEntity.LOGGER.info("[fasterentity] 射线检测校验中: checks={}, mismatches={}",
                checks, VERIFY_MISMATCHES.get());
        }
        return fast;
    }

    private static BlockHitResult fasterentity$clipInternal(BlockGetter level, ClipContext ctx, boolean skipAir,
                                                            DirectChunkCache direct) {
        Vec3 from = ctx.getFrom();
        Vec3 to = ctx.getTo();
        if (from.equals(to)) {
            Vec3 diff = from.subtract(to);
            return BlockHitResult.miss(to, Direction.getNearest(diff.x, diff.y, diff.z), BlockPos.containing(to));
        }
        double d0 = Mth.lerp(-1.0E-7D, to.x, from.x);
        double d1 = Mth.lerp(-1.0E-7D, to.y, from.y);
        double d2 = Mth.lerp(-1.0E-7D, to.z, from.z);
        double d3 = Mth.lerp(-1.0E-7D, from.x, to.x);
        double d4 = Mth.lerp(-1.0E-7D, from.y, to.y);
        double d5 = Mth.lerp(-1.0E-7D, from.z, to.z);
        int i = Mth.floor(d3);
        int j = Mth.floor(d4);
        int k = Mth.floor(d5);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(i, j, k);
        BlockHitResult hit = direct != null
            ? fasterentity$clipAtDirect(direct, ctx, pos, from, to)
            : fasterentity$clipAt(level, ctx, pos, from, to, skipAir);
        if (hit != null) {
            return hit;
        }
        double d6 = d0 - d3;
        double d7 = d1 - d4;
        double d8 = d2 - d5;
        int l = Mth.sign(d6);
        int i1 = Mth.sign(d7);
        int j1 = Mth.sign(d8);
        double d9 = l == 0 ? Double.MAX_VALUE : (double) l / d6;
        double d10 = i1 == 0 ? Double.MAX_VALUE : (double) i1 / d7;
        double d11 = j1 == 0 ? Double.MAX_VALUE : (double) j1 / d8;
        double d12 = d9 * (l > 0 ? 1.0D - Mth.frac(d3) : Mth.frac(d3));
        double d13 = d10 * (i1 > 0 ? 1.0D - Mth.frac(d4) : Mth.frac(d4));
        double d14 = d11 * (j1 > 0 ? 1.0D - Mth.frac(d5) : Mth.frac(d5));

        while (d12 <= 1.0D || d13 <= 1.0D || d14 <= 1.0D) {
            if (d12 < d13) {
                if (d12 < d14) {
                    i += l;
                    d12 += d9;
                } else {
                    k += j1;
                    d14 += d11;
                }
            } else if (d13 < d14) {
                j += i1;
                d13 += d10;
            } else {
                k += j1;
                d14 += d11;
            }

            hit = direct != null
                ? fasterentity$clipAtDirect(direct, ctx, pos.set(i, j, k), from, to)
                : fasterentity$clipAt(level, ctx, pos.set(i, j, k), from, to, skipAir);
            if (hit != null) {
                return hit;
            }
        }

        Vec3 diff = from.subtract(to);
        return BlockHitResult.miss(to, Direction.getNearest(diff.x, diff.y, diff.z), BlockPos.containing(to));
    }

    /** 通用 BlockGetter 路径（非 Level 或关闭直读）：与原版相同的一次 getBlockState + getFluidState，可空气短路。 */
    private static BlockHitResult fasterentity$clipAt(BlockGetter level, ClipContext ctx, BlockPos pos,
                                                      Vec3 from, Vec3 to, boolean skipAir) {
        BlockState state = level.getBlockState(pos);
        FluidState fluid = level.getFluidState(pos);
        if (skipAir && state.isAir() && fluid.isEmpty()) {
            return null;
        }
        return fasterentity$finishCell(level, ctx, pos, from, to, state, fluid);
    }

    /** Level 直读路径：缓存当前 chunk/sections，空段整段跳过，非空段直接读调色板条目。 */
    private static BlockHitResult fasterentity$clipAtDirect(DirectChunkCache cache, ClipContext ctx, BlockPos pos,
                                                            Vec3 from, Vec3 to) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        Level level = cache.level;
        if (level.isOutsideBuildHeight(y)) {
            return null;
        }
        int cx = x >> 4;
        int cz = z >> 4;
        if (cx != cache.chunkX || cz != cache.chunkZ) {
            LevelChunk chunk = level.getChunk(cx, cz);
            cache.chunkX = cx;
            cache.chunkZ = cz;
            cache.chunk = chunk;
            cache.sections = chunk.getSections();
            cache.sectionY = Integer.MIN_VALUE;
            cache.section = null;
        }
        if (y != cache.sectionY) {
            cache.sectionY = y;
            int index = cache.chunk.getSectionIndex(y);
            LevelChunkSection[] sections = cache.sections;
            if (index < 0 || index >= sections.length) {
                cache.section = null;
            } else {
                LevelChunkSection section = sections[index];
                cache.section = section != null && !section.hasOnlyAir() ? section : null;
            }
        }
        LevelChunkSection section = cache.section;
        if (section == null) {
            return null;
        }
        BlockState state = section.getBlockState(x & 15, y & 15, z & 15);
        FluidState fluid = state.getFluidState();
        if (state.isAir() && fluid.isEmpty()) {
            return null;
        }
        return fasterentity$finishCell(level, ctx, pos, from, to, state, fluid);
    }

    private static BlockHitResult fasterentity$finishCell(BlockGetter level, ClipContext ctx, BlockPos pos,
                                                          Vec3 from, Vec3 to, BlockState state, FluidState fluid) {
        VoxelShape blockShape = ctx.getBlockShape(state, level, pos);
        BlockHitResult blockHit = blockShape.isEmpty()
            ? null : level.clipWithInteractionOverride(from, to, pos, blockShape, state);
        VoxelShape fluidShape = ctx.getFluidShape(fluid, level, pos);
        BlockHitResult fluidHit = fluidShape.isEmpty() ? null : fluidShape.clip(from, to, pos);
        double d0 = blockHit == null ? Double.MAX_VALUE : from.distanceToSqr(blockHit.getLocation());
        double d1 = fluidHit == null ? Double.MAX_VALUE : from.distanceToSqr(fluidHit.getLocation());
        return d0 <= d1 ? blockHit : fluidHit;
    }

    private static boolean fasterentity$sameResult(BlockHitResult a, BlockHitResult b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.getType() != b.getType() || a.isInside() != b.isInside() || a.getDirection() != b.getDirection()
            || !a.getBlockPos().equals(b.getBlockPos())) {
            return false;
        }
        Vec3 la = a.getLocation();
        Vec3 lb = b.getLocation();
        return Double.compare(la.x, lb.x) == 0 && Double.compare(la.y, lb.y) == 0 && Double.compare(la.z, lb.z) == 0;
    }

    private static String fasterentity$describe(BlockHitResult hit) {
        if (hit == null) {
            return "null";
        }
        return hit.getType() + "@" + hit.getBlockPos() + "/" + hit.getDirection() + "/" + hit.getLocation()
            + "/inside=" + hit.isInside();
    }

    /** 单次射线遍历内的 Level chunk / section 缓存（挂在栈上，不跨调用共享）。 */
    private static final class DirectChunkCache {
        final Level level;
        int chunkX = Integer.MIN_VALUE;
        int chunkZ = Integer.MIN_VALUE;
        LevelChunk chunk;
        LevelChunkSection[] sections;
        int sectionY = Integer.MIN_VALUE;
        LevelChunkSection section;

        DirectChunkCache(Level level) {
            this.level = level;
        }
    }
}
