package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.TrackedEntityDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code ChunkMap.tick()} 实体追踪循环优化：
 * 原版对 entityMap 中每个被追踪实体每 tick 都调用 {@code SectionPos.of(entity)}（新建 SectionPos）与
 * {@code sectionPos.chunk().toLong()}（新建 ChunkPos），并用 SectionPos.equals 判断区块段是否变化；
 * 1000+ 实体场景下每 tick 产生大量短命对象与重复的 {@code DistanceManager.inEntityTickingRange} 查询。
 *
 * <p>这里保持完全相同的逻辑与顺序，但：
 * <ul>
 *   <li>直接用 {@code entity.blockPosition()} 计算 section 坐标并与 {@code lastSectionPos} 的 x/y/z 比较，
 *       只有真的跨区块段时才分配新的 {@code SectionPos} 并调用 {@code updatePlayers}；</li>
 *   <li>用 {@code ChunkPos.asLong(sx, sz)} 直接得到 chunk key（不分配 ChunkPos）；</li>
 *   <li>同一 tick 内用 16 槽直接映射缓存 {@code inEntityTickingRange} 结果（槽位 (sx*5+sz)&15，实体通常空间相邻，命中率高）。</li>
 * </ul>
 * 与 {@code ServerEntityMixin} 的无观察者跳过共同由 {@code ai.fastUnobservedTracking}（toggle tracking）控制；
 * 关闭时原版 {@code tick()} 照常执行。
 */
@Mixin(value = ChunkMap.class, priority = 1100)
public abstract class ChunkMapMixin {

    @Unique private final long[] fasterentity$tickingKeys = new long[16];
    @Unique private final boolean[] fasterentity$tickingValues = new boolean[16];

    @SuppressWarnings({"rawtypes", "unchecked"})
    // 必须带描述符：ChunkMap 有两个 tick 重载。只写 "tick" 时注解处理器会把它重映射成
    // tick(BooleanSupplier)（m_140280_，负责 POI 与区块卸载），导致下面 cancel 掉的是
    // 原版卸载流程而不是实体追踪循环 —— 区块永不卸载，退出时 stopServer 的 hasWork 循环卡死。
    // 实体追踪循环是无参的 tick()（m_140421_）。
    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true)
    private void fasterentity$tickFast(CallbackInfo ci) {
        if (!FeatureFlags.fastUnobservedTracking) {
            return;
        }
        ChunkMapAccessor accessor = (ChunkMapAccessor) (Object) this;
        List<ServerPlayer> players = accessor.fasterentity$level().players();
        // 1.21.1 ChunkMap.tick() 先为每个在线玩家更新区块追踪视图，必须在取消原版 tick 前一并保留
        for (int i = 0; i < players.size(); i++) {
            accessor.fasterentity$updateChunkTracking(players.get(i));
        }
        List<ServerPlayer> changedPlayers = new ArrayList<>();
        DistanceManager distanceManager = ((ChunkMap) (Object) this).getDistanceManager();
        long[] tickingKeys = this.fasterentity$tickingKeys;
        boolean[] tickingValues = this.fasterentity$tickingValues;
        for (int i = 0; i < tickingKeys.length; i++) {
            tickingKeys[i] = Long.MIN_VALUE;
        }
        for (Object value : accessor.fasterentity$entityMap().values()) {
            TrackedEntityDuck tracked = (TrackedEntityDuck) value;
            SectionPos last = tracked.fasterentity$lastSectionPos();
            Entity entity = tracked.fasterentity$entity();
            BlockPos pos = entity.blockPosition();
            int sx = SectionPos.blockToSectionCoord(pos.getX());
            int sy = SectionPos.blockToSectionCoord(pos.getY());
            int sz = SectionPos.blockToSectionCoord(pos.getZ());
            boolean changed = last == null || last.x() != sx || last.y() != sy || last.z() != sz;
            if (changed) {
                tracked.fasterentity$updatePlayers(players);
                if (entity instanceof ServerPlayer player) {
                    changedPlayers.add(player);
                }
                tracked.fasterentity$setLastSectionPos(SectionPos.of(pos));
            }
            long chunkKey = ChunkPos.asLong(sx, sz);
            int slot = (sx * 5 + sz) & 15;
            boolean ticking;
            if (tickingKeys[slot] == chunkKey) {
                ticking = tickingValues[slot];
            } else {
                ticking = distanceManager.inEntityTickingRange(chunkKey);
                tickingKeys[slot] = chunkKey;
                tickingValues[slot] = ticking;
            }
            if ((changed || ticking) && tracked.fasterentity$shouldSendChanges()) {
                tracked.fasterentity$sendChanges();
            }
        }
        if (!changedPlayers.isEmpty()) {
            for (Object value : accessor.fasterentity$entityMap().values()) {
                ((TrackedEntityDuck) value).fasterentity$updatePlayers(changedPlayers);
            }
        }
        ci.cancel();
    }
}
