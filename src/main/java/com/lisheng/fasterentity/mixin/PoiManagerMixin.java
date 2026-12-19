package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Arrays;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * POI 查询算法优化（Brain 村民 AcquirePoi / 家 / 工作站点扫描）：
 *
 * <p>原版 {@link PoiManager#getInChunk(Predicate, ChunkPos, PoiManager.Occupancy)} 对每个区块都遍历
 * 全部 24 个 y 区块段，逐个 {@code getOrLoad} + 装箱 + {@code Optional} + 嵌套 {@code Stream}。
 * 1000 村民无 POI 场景的 spark 采样中，AcquirePoi 占服务器线程约 14%~19%，
 * 其中 {@code getInChunk} 的 map lambda 自耗时 6.4%~8.4%，另有大量 stream 管线开销。
 *
 * <p>这里为每个区块缓存一个「存在 PoiSection 的 y 区块段位掩码」（无 POI 区块只需一次哈希查找），
 * 有 POI 的区块只遍历掩码中非空的区块段，并仍调用原版 {@link PoiSection#getRecords} 保持过滤/顺序/惰性一致。
 * 任何 POI 变更都会走 {@code PoiManager.setDirty(sectionKey)}，此时清除对应区块缓存以重建。
 * 高度超过 64 个区块段（>1024 格）的维度自动回退原版实现。
 *
 * <p>由 {@code ai.brainOptimization} 控制；关闭时原版方法照常执行。
 */
@Mixin(value = PoiManager.class, priority = 1100)
public abstract class PoiManagerMixin {

    /** sectionKey 的低位布局：y 为 12 位；用 -1 表示未缓存。 */
    @Unique private Long2LongOpenHashMap fasterentity$chunkSectionMasks;

    @Inject(method = "getInChunk(Ljava/util/function/Predicate;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/entity/ai/village/poi/PoiManager$Occupancy;)Ljava/util/stream/Stream;",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$getInChunkFast(Predicate<Holder<PoiType>> typePredicate, ChunkPos chunkPos,
                                         PoiManager.Occupancy occupancy,
                                         CallbackInfoReturnable<Stream<PoiRecord>> cir) {
        if (!FeatureFlags.brainOptimization) {
            return;
        }
        SectionStorageAccessor self = (SectionStorageAccessor) (Object) this;
        LevelHeightAccessor height = self.fasterentity$heightAccessor();
        int minSection = height.getMinSection();
        int sectionCount = height.getMaxSection() - minSection;
        if (sectionCount <= 0 || sectionCount > 64) {
            return; // 极端高度维度：回退原版
        }
        Long2LongOpenHashMap masks = this.fasterentity$chunkSectionMasks;
        if (masks == null) {
            masks = new Long2LongOpenHashMap();
            masks.defaultReturnValue(-1L);
            this.fasterentity$chunkSectionMasks = masks;
        }
        long chunkKey = chunkPos.toLong();
        long mask = masks.get(chunkKey);
        if (mask == -1L) {
            int cx = chunkPos.x;
            int cz = chunkPos.z;
            mask = 0L;
            // getOrLoad 会按需读取整列 POI 数据（与原版一致），之后该列各段均存在于 storage 中
            for (int y = minSection; y < minSection + sectionCount; y++) {
                Optional<Object> opt = self.fasterentity$getOrLoad(SectionPos.asLong(cx, y, cz));
                if (opt != null && opt.isPresent()) {
                    mask |= 1L << (y - minSection);
                }
            }
            masks.put(chunkKey, mask);
        }
        if (mask == 0L) {
            cir.setReturnValue(Stream.empty());
            return;
        }
        Long2ObjectMap<Optional<Object>> raw = self.fasterentity$rawStorage();
        int cx = chunkPos.x;
        int cz = chunkPos.z;
        PoiSection[] sections = new PoiSection[Long.bitCount(mask)];
        int idx = 0;
        long bits = mask;
        while (bits != 0L) {
            int bit = Long.numberOfTrailingZeros(bits);
            bits &= bits - 1L;
            Optional<Object> opt = raw.get(SectionPos.asLong(cx, minSection + bit, cz));
            if (opt != null && opt.isPresent()) {
                sections[idx++] = (PoiSection) opt.get();
            }
        }
        if (idx != sections.length) {
            sections = Arrays.copyOf(sections, idx);
        }
        Stream<PoiRecord> result = Arrays.stream(sections).flatMap(sec -> sec.getRecords(typePredicate, occupancy));
        cir.setReturnValue(result);
    }

    /** POI 增删 / 票变更都会经过 setDirty(sectionKey)：清除该区块掩码缓存以便下次重建。 */
    @Inject(method = "setDirty(J)V", at = @At("TAIL"))
    private void fasterentity$invalidateChunkMask(long sectionKey, CallbackInfo ci) {
        Long2LongOpenHashMap masks = this.fasterentity$chunkSectionMasks;
        if (masks != null) {
            masks.remove(ChunkPos.asLong(SectionPos.x(sectionKey), SectionPos.z(sectionKey)));
        }
    }
}
