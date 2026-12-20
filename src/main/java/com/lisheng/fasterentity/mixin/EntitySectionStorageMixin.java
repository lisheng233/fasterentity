package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.EntitySectionIndexDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 实体查询的区块段范围遍历优化：
 * 原版 {@link EntitySectionStorage#forEachAccessibleNonEmptySection} 对 AABB 覆盖的每个 x 列
 * 构造 {@code LongAVLTreeSet.subSet(...).iterator()}，再扫描该列所有区块段并逐个过滤 y/z；
 * 实体挤压（pushEntities）等每 tick 调用上千次，spark 显示该遍历自身占服务器线程约 3%~5%。
 *
 * <p>这里改为直接按坐标做紧凑的多层循环查 {@code sections} 哈希表，只访问 AABB 范围内的区块段。
 * 单区块段查询只查一次表；大范围查询（覆盖维度超过 32×16×32 区块段或总量超过 4096）改为遍历已加载段、
 * 筛选后按 sectionKey 排序访问，避免原版按方块坐标立方循环或逐列扫描在整维度包围盒上卡死主线程。
 * 遍历顺序与原版完全一致：x 有符号升序；同一 x 内按 sectionKey 升序（z 位模式升序、再 y 位模式升序：
 * 非负坐标在前，负坐标升序排在后面）。
 *
 * <p>由 {@code ai.fastEntityLookup} 控制；关闭时原版方法照常执行。
 */
@Mixin(value = EntitySectionStorage.class, priority = 1100)
public abstract class EntitySectionStorageMixin {

    /** 新建区块段时把 SectionPos key 同步给 EntitySection 的宽相索引（用于计算局部子格坐标）。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "createSection", at = @At("RETURN"))
    private void fasterentity$afterCreateSection(long sectionKey, CallbackInfoReturnable<EntitySection> cir) {
        EntitySection section = cir.getReturnValue();
        if (section != null) {
            ((EntitySectionIndexDuck) (Object) section).fasterentity$setSectionKey(sectionKey);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "forEachAccessibleNonEmptySection", at = @At("HEAD"), cancellable = true)
    private void fasterentity$forEachAccessibleFast(AABB box, AbortableIterationConsumer consumer, CallbackInfo ci) {
        if (!FeatureFlags.fastEntityLookup) {
            return;
        }
        int x0 = SectionPos.posToSectionCoord(box.minX - 2.0D);
        int y0 = SectionPos.posToSectionCoord(box.minY - 4.0D);
        int z0 = SectionPos.posToSectionCoord(box.minZ - 2.0D);
        int x1 = SectionPos.posToSectionCoord(box.maxX + 2.0D);
        int y1 = SectionPos.posToSectionCoord(box.maxY);
        int z1 = SectionPos.posToSectionCoord(box.maxZ + 2.0D);
        long nx = (long) x1 - (long) x0 + 1L;
        long ny = (long) y1 - (long) y0 + 1L;
        long nz = (long) z1 - (long) z0 + 1L;
        if (nx <= 0L || ny <= 0L || nz <= 0L) {
            ci.cancel();
            return;
        }
        Long2ObjectMap<EntitySection<?>> sections =
            ((EntitySectionStorageAccessor) (Object) this).fasterentity$sections();
        if (sections.isEmpty()) {
            ci.cancel();
            return;
        }
        // 常见的小碰撞箱只覆盖单个区块段：一次查表即可，省去嵌套循环与重复 key 计算
        if (x0 == x1 && y0 == y1 && z0 == z1) {
            EntitySection<?> section = sections.get(SectionPos.asLong(x0, y0, z0));
            if (section != null && !section.isEmpty() && section.getStatus().isAccessible()) {
                consumer.accept(section);
            }
            ci.cancel();
            return;
        }
        // 大范围查询（例如模组用整个维度包围盒做类型化扫描）不走坐标立方循环：
        // 坐标循环的代价是 O(nx*ny*nz)，对 ±3e7 的整维度箱会直接卡死主线程；
        // 这里直接遍历已加载的段集合，筛选出在范围内的段并按原版顺序排序后访问。
        // 原版按 x 列调用 LongAVLTreeSet.subSet 在整维度箱上也要遍历数百万列，同样极慢。
        if (nx > 32L || ny > 16L || nz > 32L || nx * ny * nz > 4096L) {
            long[] keys = new long[sections.size()];
            int n = 0;
            it.unimi.dsi.fastutil.longs.LongIterator it = sections.keySet().longIterator();
            while (it.hasNext()) {
                long key = it.nextLong();
                int sx = SectionPos.x(key);
                int sy = SectionPos.y(key);
                int sz = SectionPos.z(key);
                if (sx >= x0 && sx <= x1 && sy >= y0 && sy <= y1 && sz >= z0 && sz <= z1) {
                    keys[n++] = key;
                }
            }
            java.util.Arrays.sort(keys, 0, n);
            for (int i = 0; i < n; i++) {
                EntitySection<?> section = sections.get(keys[i]);
                if (section != null && !section.isEmpty() && section.getStatus().isAccessible()
                    && consumer.accept(section).shouldAbort()) {
                    ci.cancel();
                    return;
                }
            }
            ci.cancel();
            return;
        }
        // 原版顺序：x 按有符号升序；同一 x 内按 sectionKey 升序 = z 位模式升序、再 y 位模式升序
        // （位模式升序：非负坐标 [0, hi] 在前，负坐标 [lo, -1] 升序在后）
        for (int x = x0; x <= x1; x++) {
            for (int zs = 0; zs < 2; zs++) {
                int za = zs == 0 ? Math.max(z0, 0) : z0;
                int zb = zs == 0 ? z1 : Math.min(z1, -1);
                for (int z = za; z <= zb; z++) {
                    for (int ys = 0; ys < 2; ys++) {
                        int ya = ys == 0 ? Math.max(y0, 0) : y0;
                        int yb = ys == 0 ? y1 : Math.min(y1, -1);
                        for (int y = ya; y <= yb; y++) {
                            EntitySection<?> section = sections.get(SectionPos.asLong(x, y, z));
                            if (section != null && !section.isEmpty() && section.getStatus().isAccessible()
                                && consumer.accept(section).shouldAbort()) {
                                ci.cancel();
                                return;
                            }
                        }
                    }
                }
            }
        }
        ci.cancel();
    }
}
