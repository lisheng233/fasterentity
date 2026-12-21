package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Arrays;

/**
 * {@link Level#getChunk(int, int, ChunkStatus, boolean)} 主线程 FULL 区块直映缓存（快速路径）：
 * 1000 僵尸围场 profile 中 {@code Level.getChunk} 自耗时约 720 ms/20 s，其中约 99.97% 是对同 tick 已加载
 * 热区块的重复查询（每 tick 约 5 万次调用，但每 tick 实际涉及的区块仅 8~21 个）。
 * 这里在 {@link ServerChunkCacheMixin} 的完整同 tick map 缓存之前再加一层 128 槽直接映射缓存：
 * 槽位由 (chunkX*31 + chunkZ*17) & 127 计算，槽内保存 key、tick 与 chunk 引用；命中直接返回，
 * 不再经过 {@code getChunkSource().getChunk(...)} 虚拟调用与哈希表查找。tick 不同自动失效（无需清表）。
 * 仅服务端主线程、仅 {@code ChunkStatus.FULL}、仅非 null 结果；未命中时照常走原版后续逻辑，
 * 并在 RETURN 时写入槽位。由 {@code ai.fastChunkLookup}（toggle chunk）控制，关闭时完全走原版。
 */
@Mixin(value = Level.class, priority = 1100)
public abstract class LevelMixin {

    @Unique private long[] fasterentity$chunkKeys;
    @Unique private long[] fasterentity$chunkTicks;
    @Unique private ChunkAccess[] fasterentity$chunkValues;

    @Unique
    private static int fasterentity$slot(int chunkX, int chunkZ) {
        return (chunkX * 31 + chunkZ * 17) & 127;
    }

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$beforeGetChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
                                         CallbackInfoReturnable<ChunkAccess> cir) {
        if (!FeatureFlags.fastChunkLookup || status != ChunkStatus.FULL) {
            return;
        }
        if (!(((Object) this) instanceof ServerLevel serverLevel)) {
            return;
        }
        MinecraftServer server = serverLevel.getServer();
        if (server == null || !server.isSameThread()) {
            return;
        }
        long[] keys = this.fasterentity$chunkKeys;
        if (keys == null) {
            return;
        }
        int slot = fasterentity$slot(chunkX, chunkZ);
        if (keys[slot] == ChunkPos.asLong(chunkX, chunkZ)
            && this.fasterentity$chunkTicks[slot] == serverLevel.getGameTime()) {
            ChunkAccess cached = this.fasterentity$chunkValues[slot];
            if (cached != null) {
                cir.setReturnValue(cached);
            }
        }
    }

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At("RETURN"))
    private void fasterentity$afterGetChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
                                        CallbackInfoReturnable<ChunkAccess> cir) {
        if (!FeatureFlags.fastChunkLookup || status != ChunkStatus.FULL) {
            return;
        }
        if (!(((Object) this) instanceof ServerLevel serverLevel)) {
            return;
        }
        MinecraftServer server = serverLevel.getServer();
        if (server == null || !server.isSameThread()) {
            return;
        }
        ChunkAccess result = cir.getReturnValue();
        if (result == null) {
            return;
        }
        long[] keys = this.fasterentity$chunkKeys;
        if (keys == null) {
            keys = new long[128];
            Arrays.fill(keys, Long.MIN_VALUE);
            long[] ticks = new long[128];
            Arrays.fill(ticks, Long.MIN_VALUE);
            this.fasterentity$chunkKeys = keys;
            this.fasterentity$chunkTicks = ticks;
            this.fasterentity$chunkValues = new ChunkAccess[128];
        }
        int slot = fasterentity$slot(chunkX, chunkZ);
        keys[slot] = ChunkPos.asLong(chunkX, chunkZ);
        this.fasterentity$chunkTicks[slot] = serverLevel.getGameTime();
        this.fasterentity$chunkValues[slot] = result;
    }
}
