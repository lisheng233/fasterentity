package com.lisheng.fasterentity.mixin;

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
 *   <li>flag 冲突检查用 4 次 EnumSet.contains 合成位掩码，不分配迭代器；</li>
 *   <li>保留原版 profiler 节点名（goalCleanup / goalUpdate / goalTick）与判断顺序。</li>
 * </ul>
 * 关闭配置项 {@code ai.goalSelectorOptimization} 时原版方法照常执行。
 */
@Mixin(value = GoalSelector.class, priority = 1100)
public abstract class GoalSelectorMixin {

    @Shadow @Final private Set<WrappedGoal> availableGoals;
    @Shadow @Final private Supplier<ProfilerFiller> profiler;
    @Shadow @Final private EnumSet<Goal.Flag> disabledFlags;

    @Unique private WrappedGoal[] fasterai$cache = new WrappedGoal[0];
    @Unique private boolean fasterai$cacheDirty = true;
    @Unique private final WrappedGoal[] fasterai$locked = new WrappedGoal[4];

    @Unique
    private static int fasterai$mask(EnumSet<Goal.Flag> flags) {
        int mask = 0;
        // Goal.Flag 的枚举顺序固定为 MOVE, LOOK, JUMP, TARGET（ordinal 0..3）
        if (flags.contains(Goal.Flag.MOVE)) {
            mask |= 1;
        }
        if (flags.contains(Goal.Flag.LOOK)) {
            mask |= 2;
        }
        if (flags.contains(Goal.Flag.JUMP)) {
            mask |= 4;
        }
        if (flags.contains(Goal.Flag.TARGET)) {
            mask |= 8;
        }
        return mask;
    }

    @Unique
    private WrappedGoal[] fasterai$goals() {
        int size = this.availableGoals.size();
        WrappedGoal[] goals = this.fasterai$cache;
        if (!this.fasterai$cacheDirty && goals.length == size) {
            return goals;
        }
        goals = this.availableGoals.toArray(new WrappedGoal[size]);
        this.fasterai$cache = goals;
        this.fasterai$cacheDirty = false;
        return goals;
    }

    @Unique
    private boolean fasterai$canReplaceAll(WrappedGoal candidate, int flagsMask) {
        WrappedGoal[] locked = this.fasterai$locked;
        // 空槽对应原版 NO_GOAL（priority = Integer.MAX_VALUE、可打断）：candidate.priority < MAX 才可替换
        if ((flagsMask & 1) != 0 && !fasterai$slotAllows(locked[0], candidate)) {
            return false;
        }
        if ((flagsMask & 2) != 0 && !fasterai$slotAllows(locked[1], candidate)) {
            return false;
        }
        if ((flagsMask & 4) != 0 && !fasterai$slotAllows(locked[2], candidate)) {
            return false;
        }
        if ((flagsMask & 8) != 0 && !fasterai$slotAllows(locked[3], candidate)) {
            return false;
        }
        return true;
    }

    @Unique
    private static boolean fasterai$slotAllows(WrappedGoal current, WrappedGoal candidate) {
        return current == null ? candidate.getPriority() < Integer.MAX_VALUE : current.canBeReplacedBy(candidate);
    }

    @Unique
    private void fasterai$tickRunningGoals(boolean all) {
        ProfilerFiller profilerFiller = this.profiler.get();
        profilerFiller.push("goalTick");
        WrappedGoal[] goals = this.fasterai$goals();
        for (int i = 0; i < goals.length; i++) {
            WrappedGoal goal = goals[i];
            if (goal.isRunning() && (all || goal.requiresUpdateEveryTick())) {
                goal.tick();
            }
        }
        profilerFiller.pop();
    }

    @Inject(method = "addGoal(ILnet/minecraft/world/entity/ai/goal/Goal;)V", at = @At("TAIL"))
    private void fasterai$afterAddGoal(int priority, Goal goal, CallbackInfo ci) {
        this.fasterai$cacheDirty = true;
    }

    @Inject(method = "removeGoal(Lnet/minecraft/world/entity/ai/goal/Goal;)V", at = @At("TAIL"))
    private void fasterai$afterRemoveGoal(Goal goal, CallbackInfo ci) {
        this.fasterai$cacheDirty = true;
    }

    @Inject(method = "removeAllGoals(Ljava/util/function/Predicate;)V", at = @At("TAIL"))
    private void fasterai$afterRemoveAllGoals(Predicate<Goal> predicate, CallbackInfo ci) {
        this.fasterai$cacheDirty = true;
    }

    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true)
    private void fasterai$tick(CallbackInfo ci) {
        if (!FeatureFlags.goalSelectorOptimization) {
            return;
        }
        ProfilerFiller profilerFiller = this.profiler.get();
        profilerFiller.push("goalCleanup");

        WrappedGoal[] goals = this.fasterai$goals();
        int disabledMask = fasterai$mask(this.disabledFlags);
        for (int i = 0; i < goals.length; i++) {
            WrappedGoal goal = goals[i];
            if (goal.isRunning()
                && ((fasterai$mask(goal.getFlags()) & disabledMask) != 0 || !goal.canContinueToUse())) {
                goal.stop();
            }
        }

        WrappedGoal[] locked = this.fasterai$locked;
        for (int i = 0; i < 4; i++) {
            if (locked[i] != null && !locked[i].isRunning()) {
                locked[i] = null;
            }
        }

        profilerFiller.pop();
        profilerFiller.push("goalUpdate");

        // canContinueToUse / stop 可能增删目标，重新取一次缓存数组
        goals = this.fasterai$goals();
        for (int i = 0; i < goals.length; i++) {
            WrappedGoal goal = goals[i];
            if (!goal.isRunning()) {
                int flagsMask = fasterai$mask(goal.getFlags());
                if ((flagsMask & disabledMask) != 0 || !fasterai$canReplaceAll(goal, flagsMask)) {
                    continue;
                }
                if (goal.canUse()) {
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
        this.fasterai$tickRunningGoals(true);
        ci.cancel();
    }

    @Inject(method = "tickRunningGoals(Z)V", at = @At("HEAD"), cancellable = true)
    private void fasterai$tickRunningGoals(boolean all, CallbackInfo ci) {
        if (!FeatureFlags.goalSelectorOptimization) {
            return;
        }
        this.fasterai$tickRunningGoals(all);
        ci.cancel();
    }
}
