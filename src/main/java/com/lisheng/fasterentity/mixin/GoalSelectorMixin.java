package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.GoalFlagsDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.EnumSet;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * GoalSelector 算法优化（语义对齐原版 1.20.1）：
 * <ul>
 *   <li>遍历 availableGoals 改为遍历按需重建的缓存数组，去掉每 tick 的 LinkedHashSet 迭代器；</li>
 *   <li>lockedFlags 改用 4 格数组（Flag 只有 MOVE/LOOK/JUMP/TARGET 四个），去掉 EnumMap.entrySet().iterator() 与 getOrDefault；</li>
 *   <li>flag 冲突检查使用 Goal 上缓存的 4 位标志位掩码（{@link GoalMixin}，{@code setFlags} 标脏）与 4 格锁数组的位掩码判断，
 *       不分配迭代器；只在真正占用槽位时写回 {@code lockedFlags}；</li>
 *   <li>保留原版 profiler 节点名（goalCleanup / goalUpdate / goalTick）与判断顺序。</li>
 * </ul>
 * 关闭配置项 {@code ai.goalSelectorOptimization} 时原版方法照常执行。
 */
@Mixin(value = GoalSelector.class, priority = 1100)
public abstract class GoalSelectorMixin {

    @Shadow @Final private Set<WrappedGoal> availableGoals;
    @Shadow @Final private Supplier<ProfilerFiller> profiler;
    @Shadow @Final private EnumSet<Goal.Flag> disabledFlags;

    @Unique private WrappedGoal[] fasterentity$cache = new WrappedGoal[0];
    @Unique private boolean fasterentity$cacheDirty = true;
    @Unique private final WrappedGoal[] fasterentity$locked = new WrappedGoal[4];

    @Unique
    private static int fasterentity$flagsMask(WrappedGoal goal) {
        // GoalMixin 在 Goal 上缓存 4 位掩码，setFlags 时失效；这里不再调用 getFlags()+4 次 EnumSet.contains
        return ((GoalFlagsDuck) (Object) goal.getGoal()).fasterentity$flagsMask();
    }

    @Unique
    private WrappedGoal[] fasterentity$goals() {
        int size = this.availableGoals.size();
        WrappedGoal[] goals = this.fasterentity$cache;
        if (!this.fasterentity$cacheDirty && goals.length == size) {
            return goals;
        }
        goals = this.availableGoals.toArray(new WrappedGoal[size]);
        this.fasterentity$cache = goals;
        this.fasterentity$cacheDirty = false;
        return goals;
    }

    @Unique
    private boolean fasterentity$canReplaceAll(WrappedGoal candidate, int flagsMask) {
        WrappedGoal[] locked = this.fasterentity$locked;
        // 空槽对应原版 NO_GOAL（priority = Integer.MAX_VALUE、可打断）：candidate.priority < MAX 才可替换
        if ((flagsMask & 1) != 0 && !fasterentity$slotAllows(locked[0], candidate)) {
            return false;
        }
        if ((flagsMask & 2) != 0 && !fasterentity$slotAllows(locked[1], candidate)) {
            return false;
        }
        if ((flagsMask & 4) != 0 && !fasterentity$slotAllows(locked[2], candidate)) {
            return false;
        }
        if ((flagsMask & 8) != 0 && !fasterentity$slotAllows(locked[3], candidate)) {
            return false;
        }
        return true;
    }

    @Unique
    private static boolean fasterentity$slotAllows(WrappedGoal current, WrappedGoal candidate) {
        return current == null ? candidate.getPriority() < Integer.MAX_VALUE : current.canBeReplacedBy(candidate);
    }

    @Unique
    private void fasterentity$tickRunningGoals(boolean all) {
        ProfilerFiller profilerFiller = this.profiler.get();
        profilerFiller.push("goalTick");
        WrappedGoal[] goals = this.fasterentity$goals();
        for (int i = 0; i < goals.length; i++) {
            WrappedGoal goal = goals[i];
            if (goal.isRunning() && (all || goal.requiresUpdateEveryTick())) {
                goal.tick();
            }
        }
        profilerFiller.pop();
    }

    @Inject(method = "addGoal(ILnet/minecraft/world/entity/ai/goal/Goal;)V", at = @At("TAIL"))
    private void fasterentity$afterAddGoal(int priority, Goal goal, CallbackInfo ci) {
        this.fasterentity$cacheDirty = true;
    }

    @Inject(method = "removeGoal(Lnet/minecraft/world/entity/ai/goal/Goal;)V", at = @At("TAIL"))
    private void fasterentity$afterRemoveGoal(Goal goal, CallbackInfo ci) {
        this.fasterentity$cacheDirty = true;
    }

    @Inject(method = "removeAllGoals(Ljava/util/function/Predicate;)V", at = @At("TAIL"))
    private void fasterentity$afterRemoveAllGoals(Predicate<Goal> predicate, CallbackInfo ci) {
        this.fasterentity$cacheDirty = true;
    }

    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true)
    private void fasterentity$tick(CallbackInfo ci) {
        if (!FeatureFlags.goalSelectorOptimization) {
            return;
        }
        ProfilerFiller profilerFiller = this.profiler.get();
        profilerFiller.push("goalCleanup");

        WrappedGoal[] goals = this.fasterentity$goals();
        int disabledMask = GoalFlagsDuck.computeMask(this.disabledFlags);
        for (int i = 0; i < goals.length; i++) {
            WrappedGoal goal = goals[i];
            if (goal.isRunning()
                && ((fasterentity$flagsMask(goal) & disabledMask) != 0 || !goal.canContinueToUse())) {
                goal.stop();
            }
        }

        WrappedGoal[] locked = this.fasterentity$locked;
        for (int i = 0; i < 4; i++) {
            if (locked[i] != null && !locked[i].isRunning()) {
                locked[i] = null;
            }
        }

        profilerFiller.pop();
        profilerFiller.push("goalUpdate");

        // canContinueToUse / stop 可能增删目标，重新取一次缓存数组
        goals = this.fasterentity$goals();
        for (int i = 0; i < goals.length; i++) {
            WrappedGoal goal = goals[i];
            if (!goal.isRunning()) {
                int flagsMask = fasterentity$flagsMask(goal);
                if ((flagsMask & disabledMask) != 0 || !fasterentity$canReplaceAll(goal, flagsMask)) {
                    continue;
                }
                if (goal.canUse()) {
                    // 只有真正启动时才需要 EnumSet 来写入 locked 槽位
                    for (Goal.Flag flag : goal.getFlags()) {
                        int ordinal = flag.ordinal();
                        WrappedGoal previous = locked[ordinal];
                        if (previous != null) {
                            previous.stop();
                        }
                        locked[ordinal] = goal;
                    }
                    goal.start();
                }
            }
        }

        profilerFiller.pop();
        this.fasterentity$tickRunningGoals(true);
        ci.cancel();
    }

    @Inject(method = "tickRunningGoals(Z)V", at = @At("HEAD"), cancellable = true)
    private void fasterentity$tickRunningGoals(boolean all, CallbackInfo ci) {
        if (!FeatureFlags.goalSelectorOptimization) {
            return;
        }
        this.fasterentity$tickRunningGoals(all);
        ci.cancel();
    }
}
