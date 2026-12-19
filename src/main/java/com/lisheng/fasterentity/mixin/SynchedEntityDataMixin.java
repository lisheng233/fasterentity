package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@link SynchedEntityData} 快速读取：原版 {@code get(accessor)} → {@code getItem(accessor)} 每次都会
 * {@code ReentrantReadWriteLock.readLock().lock()/unlock()}，但实际只是对 {@code itemsById}
 * （Int2ObjectOpenHashMap）做一次 int 索引查找。
 *
 * <p>spark 在 1000 村民 + 50 僵尸的 Brain 压测中，这套读写锁的 lock/unlock 合计占服务器线程约 11%
 * 的自耗时（Brain/实体每 tick 大量读写 entityData）。服务端实体数据只在主线程读写，网络线程只处理
 * packDirty/assignValues 产生的已打包副本；这里与 Lithium 的 {@code entity.data_tracker.no_locks}
 * 采用相同思路，跳过热路径上的读锁，其它 packDirty/assignValues 等仍保持原锁。
 *
 * <p>由 {@code ai.fastEntityDataAccess} 控制，关闭后原版加锁路径照常执行。
 */
@Mixin(value = SynchedEntityData.class, priority = 1100)
public abstract class SynchedEntityDataMixin {

    @Shadow @Final private Int2ObjectMap<SynchedEntityData.DataItem<?>> itemsById;

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "getItem", at = @At("HEAD"), cancellable = true)
    private void fasterentity$getItemFast(EntityDataAccessor accessor, CallbackInfoReturnable cir) {
        if (!FeatureFlags.fastEntityDataAccess) {
            return;
        }
        cir.setReturnValue(this.itemsById.get(accessor.getId()));
    }
}
