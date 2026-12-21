package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.FasterEntity;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.entity.ai.EntityAIBase;
import net.minecraft.entity.ai.EntityAITasks;
import net.minecraft.profiler.Profiler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Iterator;
import java.util.Set;

/**
 * 1.12.2 {@link EntityAITasks} fast path (1.12.2 mobs have no Brain; AI scheduling is this class).
 *
 * <p>Vanilla iterates {@code taskEntries} (LinkedHashSet) on setup ticks and {@code executingTaskEntries}
 * (LinkedHashSet) on continuation/tick phases, allocating iterators and running nested set loops inside
 * {@code canUse}. Here:
 * <ul>
 *   <li>task entry array cache (invalidated by addTask/removeTask, rebuilt if size differs);</li>
 *   <li>an ordered array mirror of {@code executingTaskEntries}; iteration uses a compact array instead of
 *       LinkedHashSet iterators while the original set is kept in sync for compatibility;</li>
 *   <li>{@code canUse} uses the active array directly (no nested set iterator).</li>
 * </ul>
 * Controlled by {@code aiTaskOptimization}; disabled falls back to vanilla. {@code verifyMode} re-checks the
 * mirror against the vanilla set after each tick.
 */
@Mixin(value = EntityAITasks.class, priority = 1100)
public abstract class EntityAITasksMixin {

    @Shadow @Final public Set<EntityAITasks.EntityAITaskEntry> taskEntries;
    @Shadow @Final private Set<EntityAITasks.EntityAITaskEntry> executingTaskEntries;
    @Shadow @Final private Profiler profiler;
    @Shadow private int tickCount;
    @Shadow private int tickRate;
    @Shadow private int disabledControlFlags;

    @Unique private EntityAITasks.EntityAITaskEntry[] fasterentity$allEntries;
    @Unique private int fasterentity$allEntriesSize;
    @Unique private EntityAITasks.EntityAITaskEntry[] fasterentity$activeEntries;
    @Unique private int fasterentity$activeCount;

    @Unique
    private void fasterentity$invalidateAll() {
        this.fasterentity$allEntries = null;
    }

    @Unique
    private EntityAITasks.EntityAITaskEntry[] fasterentity$ensureAll() {
        EntityAITasks.EntityAITaskEntry[] arr = this.fasterentity$allEntries;
        if (arr == null || this.fasterentity$allEntriesSize != this.taskEntries.size()) {
            arr = this.taskEntries.toArray(new EntityAITasks.EntityAITaskEntry[this.taskEntries.size()]);
            this.fasterentity$allEntries = arr;
            this.fasterentity$allEntriesSize = arr.length;
        }
        return arr;
    }

    @Unique
    private void fasterentity$ensureActive() {
        if (this.fasterentity$activeEntries == null) {
            int cap = Math.max(4, this.executingTaskEntries.size() + 2);
            EntityAITasks.EntityAITaskEntry[] arr = new EntityAITasks.EntityAITaskEntry[cap];
            int n = 0;
            for (EntityAITasks.EntityAITaskEntry e : this.executingTaskEntries) {
                if (n == arr.length) {
                    EntityAITasks.EntityAITaskEntry[] grown = new EntityAITasks.EntityAITaskEntry[arr.length * 2];
                    System.arraycopy(arr, 0, grown, 0, n);
                    arr = grown;
                }
                arr[n++] = e;
            }
            this.fasterentity$activeEntries = arr;
            this.fasterentity$activeCount = n;
        }
    }

    @Unique
    private void fasterentity$addActive(EntityAITasks.EntityAITaskEntry entry) {
        EntityAITasks.EntityAITaskEntry[] arr = this.fasterentity$activeEntries;
        int n = this.fasterentity$activeCount;
        if (n == arr.length) {
            EntityAITasks.EntityAITaskEntry[] grown = new EntityAITasks.EntityAITaskEntry[arr.length * 2];
            System.arraycopy(arr, 0, grown, 0, n);
            this.fasterentity$activeEntries = arr = grown;
        }
        arr[n] = entry;
        this.fasterentity$activeCount = n + 1;
        this.executingTaskEntries.add(entry);
    }

    @Unique
    private void fasterentity$removeActive(EntityAITasks.EntityAITaskEntry entry) {
        EntityAITasks.EntityAITaskEntry[] arr = this.fasterentity$activeEntries;
        int n = this.fasterentity$activeCount;
        for (int i = 0; i < n; i++) {
            if (arr[i] == entry) {
                int moved = n - i - 1;
                if (moved > 0) {
                    System.arraycopy(arr, i + 1, arr, i, moved);
                }
                arr[n - 1] = null;
                this.fasterentity$activeCount = n - 1;
                break;
            }
        }
        this.executingTaskEntries.remove(entry);
    }

    @Unique
    private boolean fasterentity$canUse(EntityAITasks.EntityAITaskEntry entry) {
        int n = this.fasterentity$activeCount;
        if (n == 0) {
            return true;
        }
        int mutex = entry.action.getMutexBits();
        if ((this.disabledControlFlags & mutex) > 0) {
            return false;
        }
        EntityAITasks.EntityAITaskEntry[] arr = this.fasterentity$activeEntries;
        for (int i = 0; i < n; i++) {
            EntityAITasks.EntityAITaskEntry other = arr[i];
            if (other == entry) {
                continue;
            }
            if (entry.priority >= other.priority) {
                if ((mutex & other.action.getMutexBits()) != 0) {
                    return false;
                }
            } else if (!other.action.isInterruptible()) {
                return false;
            }
        }
        return true;
    }

    @Unique
    private void fasterentity$verifyMirror() {
        if (this.fasterentity$activeCount != this.executingTaskEntries.size()) {
            FasterEntity.LOGGER.error("[fasterentity] EntityAITasks mirror size mismatch: active={} set={}",
                this.fasterentity$activeCount, this.executingTaskEntries.size());
            return;
        }
        Iterator<EntityAITasks.EntityAITaskEntry> it = this.executingTaskEntries.iterator();
        for (int i = 0; i < this.fasterentity$activeCount; i++) {
            if (it.next() != this.fasterentity$activeEntries[i]) {
                FasterEntity.LOGGER.error("[fasterentity] EntityAITasks mirror order mismatch at {}", i);
                return;
            }
        }
    }

    @Inject(method = "addTask", at = @At("TAIL"))
    private void fasterentity$afterAddTask(int priority, EntityAIBase task, CallbackInfo ci) {
        this.fasterentity$invalidateAll();
    }

    @Inject(method = "removeTask", at = @At("HEAD"), cancellable = true)
    private void fasterentity$removeTask(EntityAIBase task, CallbackInfo ci) {
        if (!FeatureFlags.aiTaskOptimization) {
            return;
        }
        this.fasterentity$ensureActive();
        Iterator<EntityAITasks.EntityAITaskEntry> it = this.taskEntries.iterator();
        while (it.hasNext()) {
            EntityAITasks.EntityAITaskEntry entry = it.next();
            if (entry.action != task) {
                continue;
            }
            if (entry.using) {
                entry.using = false;
                entry.action.resetTask();
                this.fasterentity$removeActive(entry);
            }
            it.remove();
            this.fasterentity$invalidateAll();
            break;
        }
        ci.cancel();
    }

    @Inject(method = "onUpdateTasks", at = @At("HEAD"), cancellable = true)
    private void fasterentity$onUpdateTasks(CallbackInfo ci) {
        if (!FeatureFlags.aiTaskOptimization) {
            this.fasterentity$activeEntries = null;
            this.fasterentity$allEntries = null;
            return;
        }
        this.fasterentity$ensureActive();
        this.profiler.startSection("goalSetup");
        int tick = this.tickCount++;
        if (tick % this.tickRate == 0) {
            EntityAITasks.EntityAITaskEntry[] entries = this.fasterentity$ensureAll();
            for (int idx = 0; idx < entries.length; idx++) {
                EntityAITasks.EntityAITaskEntry entry = entries[idx];
                if (entry.using) {
                    if (this.fasterentity$canUse(entry) && entry.action.shouldContinueExecuting()) {
                        continue;
                    }
                    entry.using = false;
                    entry.action.resetTask();
                    this.fasterentity$removeActive(entry);
                } else {
                    if (!this.fasterentity$canUse(entry) || !entry.action.shouldExecute()) {
                        continue;
                    }
                    entry.using = true;
                    entry.action.startExecuting();
                    this.fasterentity$addActive(entry);
                }
            }
        } else {
            EntityAITasks.EntityAITaskEntry[] arr = this.fasterentity$activeEntries;
            for (int i = 0; i < this.fasterentity$activeCount; ) {
                EntityAITasks.EntityAITaskEntry entry = arr[i];
                if (entry.action.shouldContinueExecuting()) {
                    i++;
                    continue;
                }
                entry.using = false;
                entry.action.resetTask();
                int n = this.fasterentity$activeCount;
                int moved = n - i - 1;
                if (moved > 0) {
                    System.arraycopy(arr, i + 1, arr, i, moved);
                }
                arr[n - 1] = null;
                this.fasterentity$activeCount = n - 1;
                this.executingTaskEntries.remove(entry);
            }
        }
        this.profiler.endSection();
        if (this.fasterentity$activeCount > 0) {
            this.profiler.startSection("goalTick");
            EntityAITasks.EntityAITaskEntry[] arr = this.fasterentity$activeEntries;
            for (int i = 0; i < this.fasterentity$activeCount; i++) {
                arr[i].action.updateTask();
            }
            this.profiler.endSection();
        }
        if (FeatureFlags.verifyMode) {
            this.fasterentity$verifyMirror();
        }
        ci.cancel();
    }
}
