package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.FasterEntity;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.entity.Entity;
import net.minecraft.network.datasync.DataParameter;
import net.minecraft.network.datasync.EntityDataManager;
import org.apache.commons.lang3.ObjectUtils;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

/**
 * 1.12.2 EntityDataManager hot read/write path: vanilla getEntry() takes a ReentrantReadWriteLock read lock on
 * every get()/set() even though all entity data reads/writes on the logical server happen on the server thread
 * (same Lithium "entity.data_tracker.no_locks" idea as the 1.20.1 branch). Also replaces the HashMap<Integer,...>
 * lookup with an id-indexed array (ids are 0..254 by DataParameter contract) and inlines the array fast path into
 * get()/set()/getEntry() so the hot getters/setters do not pay an extra virtual getEntry call.
 * Controlled by FeatureFlags.fastEntityData.
 */
@Mixin(value = EntityDataManager.class, priority = 1100)
public abstract class EntityDataManagerMixin {

    @Shadow @Final private Entity entity;
    @Shadow @Final private Map<Integer, EntityDataManager.DataEntry<?>> entries;
    @Shadow private boolean dirty;
    @Unique private EntityDataManager.DataEntry<?>[] fasterentity$byId;
    @Unique private long fasterentity$verifyChecks;

    @Inject(method = "setEntry", at = @At("TAIL"))
    private void fasterentity$afterSetEntry(DataParameter<?> key, Object value, CallbackInfo ci) {
        EntityDataManager.DataEntry<?>[] arr = this.fasterentity$byId;
        if (arr == null) {
            return;
        }
        int id = key.getId();
        if (id >= 0 && id < arr.length) {
            arr[id] = this.entries.get(id);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Unique
    private <T> EntityDataManager.DataEntry<T> fasterentity$fastEntry(DataParameter<T> key) {
        int id = key.getId();
        EntityDataManager.DataEntry<?>[] arr = this.fasterentity$byId;
        if (arr != null && id >= 0 && id < arr.length) {
            EntityDataManager.DataEntry<?> entry = arr[id];
            if (entry != null) {
                if (FeatureFlags.verifyMode) {
                    this.fasterentity$verifyEntry(id, entry);
                }
                return (EntityDataManager.DataEntry<T>) entry;
            }
        }
        return (EntityDataManager.DataEntry<T>) this.fasterentity$loadEntry(key, id);
    }

    @Unique
    private EntityDataManager.DataEntry<?> fasterentity$loadEntry(DataParameter<?> key, int id) {
        EntityDataManager.DataEntry<?>[] arr = this.fasterentity$byId;
        if (arr == null) {
            arr = new EntityDataManager.DataEntry[256];
            for (Map.Entry<Integer, EntityDataManager.DataEntry<?>> e : this.entries.entrySet()) {
                Integer k = e.getKey();
                if (k != null && k.intValue() >= 0 && k.intValue() < arr.length) {
                    arr[k.intValue()] = e.getValue();
                }
            }
            this.fasterentity$byId = arr;
        }
        EntityDataManager.DataEntry<?> entry = id >= 0 && id < arr.length ? arr[id] : null;
        if (entry == null) {
            entry = this.entries.get(id);
            if (entry != null && id >= 0 && id < arr.length) {
                arr[id] = entry;
            }
        }
        if (FeatureFlags.verifyMode) {
            this.fasterentity$verifyEntry(id, entry);
        }
        return entry;
    }

    @Unique
    private void fasterentity$verifyEntry(int id, EntityDataManager.DataEntry<?> entry) {
        EntityDataManager.DataEntry<?> expected = this.entries.get(id);
        if (expected != entry) {
            FasterEntity.LOGGER.error("[fasterentity] EntityDataManager cache mismatch id={}", id);
        } else if ((++this.fasterentity$verifyChecks & 0xFFFFL) == 0L) {
            FasterEntity.LOGGER.info("[fasterentity] EntityDataManager verify checks={}", this.fasterentity$verifyChecks);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "getEntry", at = @At("HEAD"), cancellable = true)
    private <T> void fasterentity$getEntryFast(DataParameter<T> key,
                                                CallbackInfoReturnable<EntityDataManager.DataEntry<T>> cir) {
        if (!FeatureFlags.fastEntityData) {
            return;
        }
        cir.setReturnValue(this.fasterentity$fastEntry(key));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "get", at = @At("HEAD"), cancellable = true)
    private <T> void fasterentity$getFast(DataParameter<T> key, CallbackInfoReturnable<T> cir) {
        if (!FeatureFlags.fastEntityData) {
            return;
        }
        int id = key.getId();
        EntityDataManager.DataEntry<?>[] arr = this.fasterentity$byId;
        if (arr != null && id >= 0 && id < arr.length) {
            EntityDataManager.DataEntry<?> entry = arr[id];
            if (entry != null) {
                if (FeatureFlags.verifyMode) {
                    this.fasterentity$verifyEntry(id, entry);
                }
                cir.setReturnValue((T) entry.getValue());
                return;
            }
        }
        cir.setReturnValue((T) this.fasterentity$loadEntry(key, id).getValue());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "set", at = @At("HEAD"), cancellable = true)
    private <T> void fasterentity$setFast(DataParameter<T> key, T value, CallbackInfo ci) {
        if (!FeatureFlags.fastEntityData) {
            return;
        }
        int id = key.getId();
        EntityDataManager.DataEntry<?>[] arr = this.fasterentity$byId;
        EntityDataManager.DataEntry<T> entry = null;
        if (arr != null && id >= 0 && id < arr.length) {
            entry = (EntityDataManager.DataEntry<T>) arr[id];
        }
        if (entry == null) {
            entry = this.fasterentity$fastEntry(key);
        } else if (FeatureFlags.verifyMode) {
            this.fasterentity$verifyEntry(id, entry);
        }
        if (ObjectUtils.notEqual(value, entry.getValue())) {
            entry.setValue(value);
            this.entity.notifyDataManagerChange(key);
            entry.setDirty(true);
            this.dirty = true;
        }
        ci.cancel();
    }
}
