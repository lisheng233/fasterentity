package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.annotation.Nullable;

/**
 * {@link ServerChunkCache#getChunk(int, int, ChunkStatus, boolean)} 主线程 FULL 区块同 tick 缓存：
 * 原版只有 4 槽 lastChunk 缓冲，而高速 AI/寻路/碰撞场景每 tick 会在同一批区块（如 48×48 围场的 9 个区块）上
 * 反复执行成千上万次 FULL 区块查询（{@code Level.getBlockState/getChunkForCollisions}、
 * {@code PathNavigationRegion} 构造为每只生物遍历 ~64 个区块等），4 槽缓冲几乎每轮都未命中，
 * 反复进入 {@code getChunkFutureMainThread}、Long2Object 查找与 profiler 计数。
 *
 * <p>这里在 {@link ServerChunkCache} 上维护「当前 gameTime 内已加载 FULL 区块」的
 * {@code Long2ObjectOpenHashMap<ChunkAccess>} 缓存（仅主线程、仅 {@code ChunkStatus.FULL}、仅非 null 结果）：
 * HEAD 命中直接返回；未命中走原版并在 RETURN 缓存结果；gameTime 变化时整表清空（每 tick 自动失效，
 * 不会返回跨 tick 卸载/重建的旧区块）。区块对象本身不变，tick 内方块更新仍实时可见。
 * 由 {@code ai.fastChunkLookup}（toggle chunk）控制；关闭时完全走原版。
 */
@Mixin(value = ServerChunkCache.class, priority = 1100)
public abstract class ServerChunkCacheMixin {

    @Shadow @Final public ServerLevel level;

    @Shadow @Final Thread mainThread;

    @Unique private Long2ObjectOpenHashMap<ChunkAccess> fasterentity$fullChunkCache;
    @Unique private long fasterentity$fullChunkCacheTick = Long.MIN_VALUE;

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$beforeGetChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
                                         CallbackInfoReturnable<ChunkAccess> cir) {
        if (!FeatureFlags.fastChunkLookup || status != ChunkStatus.FULL
            || Thread.currentThread() != this.mainThread) {
            return;
        }
        long tick = this.level.getGameTime();
        Long2ObjectOpenHashMap<ChunkAccess> cache = this.fasterentity$fullChunkCache;
        if (cache == null) {
            return;
        }
        if (this.fasterentity$fullChunkCacheTick != tick) {
            cache.clear();
            this.fasterentity$fullChunkCacheTick = tick;
            return;
        }
        ChunkAccess chunk = cache.get(ChunkPos.asLong(chunkX, chunkZ));
        if (chunk != null) {
            cir.setReturnValue(chunk);
        }
    }

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At("RETURN"))
    private void fasterentity$afterGetChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
                                        CallbackInfoReturnable<ChunkAccess> cir) {
        if (!FeatureFlags.fastChunkLookup || status != ChunkStatus.FULL
            || Thread.currentThread() != this.mainThread) {
            return;
        }
        ChunkAccess result = cir.getReturnValue();
        if (result == null) {
            return;
        }
        long tick = this.level.getGameTime();
        Long2ObjectOpenHashMap<ChunkAccess> cache = this.fasterentity$fullChunkCache;
        if (cache == null) {
            cache = new Long2ObjectOpenHashMap<>(256);
            this.fasterentity$fullChunkCache = cache;
        } else if (this.fasterentity$fullChunkCacheTick != tick) {
            cache.clear();
        }
        this.fasterentity$fullChunkCacheTick = tick;
        cache.put(ChunkPos.asLong(chunkX, chunkZ), result);
    }
}
