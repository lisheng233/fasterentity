package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.ServerEntityDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * 无追踪玩家时跳过实体网络同步计算：
 * 原版 {@code ChunkMap.tick} 会对所有处于 entity ticking 范围内的 {@link ServerEntity} 调用
 * {@code sendChanges()}，即使 {@code TrackedEntity.seenBy} 为空（没有玩家在追踪距离内）。此时仍会
 * 逐实体构造位置/朝向/速度/实体数据包并更新内部状态，最后广播给空集合。
 *
 * <p>spark 在 1000 村民 + 50 僵尸场景（无玩家在线）中显示 {@code ServerEntity.sendChanges /
 * sendDirtyEntityData} 合计占服务器线程约 7%~11%；真实服务器中超出玩家追踪距离的实体也会白白计算。
 * 这里维护 {@code fasterentity$observers}（由 addPairing / removePairing 增减；{@link ServerPlayer}
 * 自身需要给自己发包，始终不跳过），没有观察者时直接跳过 {@code sendChanges()}；
 * 首个观察者加入前刷新 {@code trackedDataValues}，随后下一次 sendChanges 会正常补发传送/朝向/脏数据。
 *
 * <p>由 {@code ai.fastUnobservedTracking} 控制；关闭时原版方法照常执行。
 */
@Mixin(value = ServerEntity.class, priority = 1100)
public abstract class ServerEntityMixin implements ServerEntityDuck {

    @Shadow @Final private Entity entity;

    @Shadow @Nullable private List<SynchedEntityData.DataValue<?>> trackedDataValues;

    /** 当前追踪该实体的玩家连接数（由 addPairing / removePairing 维护，与开关无关）。 */
    @Unique private int fasterentity$observers;

    @Override
    public boolean fasterentity$shouldSync() {
        return this.fasterentity$observers > 0 || this.entity instanceof ServerPlayer;
    }

    @Inject(method = "sendChanges", at = @At("HEAD"), cancellable = true)
    private void fasterentity$skipUnobserved(CallbackInfo ci) {
        if (!FeatureFlags.fastUnobservedTracking) {
            return;
        }
        if (!this.fasterentity$shouldSync()) {
            ci.cancel();
        }
    }

    @Inject(method = "addPairing", at = @At("HEAD"))
    private void fasterentity$beforeAddPairing(ServerPlayer player, CallbackInfo ci) {
        if (FeatureFlags.fastUnobservedTracking && this.fasterentity$observers == 0) {
            // 之前没有观察者时跳过了 sendDirtyEntityData，配对包需要最新的实体数据快照
            this.trackedDataValues = this.entity.getEntityData().getNonDefaultValues();
        }
    }

    @Inject(method = "addPairing", at = @At("TAIL"))
    private void fasterentity$afterAddPairing(ServerPlayer player, CallbackInfo ci) {
        this.fasterentity$observers++;
    }

    @Inject(method = "removePairing", at = @At("TAIL"))
    private void fasterentity$afterRemovePairing(ServerPlayer player, CallbackInfo ci) {
        if (this.fasterentity$observers > 0) {
            this.fasterentity$observers--;
        }
    }
}
