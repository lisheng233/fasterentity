package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.BrainOptDiag;
import com.lisheng.fasterentity.bridge.BrainDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

/**
 * {@link Behavior#hasRequiredMemories} 条件缓存：
 * 每次行为 tryStart 都会遍历 entryCondition 并调用 {@code Brain.checkMemory}；同一 tick 内同一 Brain 的
 * 行为条件会对相同记忆版本反复检查。Brain 维护一个记忆版本号（任何 setMemoryInternal/clearMemories/过期擦除递增），
 * 这里按「实体身份 + Brain 记忆版本」缓存上次的布尔结果，版本不变时直接返回。
 *
 * <p>诊断属性 {@code -Dfasterai.behaviorVerify=true} 时每次缓存命中都重新计算结果并比对。
 * 由 {@code ai.brainOptimization} 控制；关闭时原版方法照常执行。
 */
@Mixin(value = Behavior.class, priority = 1100)
public abstract class BehaviorMixin {

    @Shadow @Final protected Map<MemoryModuleType<?>, MemoryStatus> entryCondition;

    @Unique private Object fasterai$memCondEntity;
    @Unique private int fasterai$memCondVersion = Integer.MIN_VALUE;
    @Unique private boolean fasterai$memCondResult;

    @Inject(method = "hasRequiredMemories", at = @At("HEAD"), cancellable = true)
    private void fasterai$beforeHasRequiredMemories(LivingEntity entity, CallbackInfoReturnable<Boolean> cir) {
        if (!FeatureFlags.brainOptimization) {
            return;
        }
        Brain<?> brain = entity.getBrain();
        if (!(brain instanceof BrainDuck duck)) {
            return;
        }
        int version = duck.fasterai$getMemoryVersion();
        if (this.fasterai$memCondEntity == entity && this.fasterai$memCondVersion == version) {
            if (BrainOptDiag.CONDITION_VERIFY) {
                boolean expected = true;
                for (Map.Entry<MemoryModuleType<?>, MemoryStatus> entry : this.entryCondition.entrySet()) {
                    if (!brain.checkMemory(entry.getKey(), entry.getValue())) {
                        expected = false;
                        break;
                    }
                }
                BrainOptDiag.recordCondition(expected == this.fasterai$memCondResult,
                    "cached=" + this.fasterai$memCondResult + " expected=" + expected);
                cir.setReturnValue(expected);
                return;
            }
            cir.setReturnValue(this.fasterai$memCondResult);
        }
    }

    @Inject(method = "hasRequiredMemories", at = @At("RETURN"))
    private void fasterai$afterHasRequiredMemories(LivingEntity entity, CallbackInfoReturnable<Boolean> cir) {
        if (!FeatureFlags.brainOptimization) {
            return;
        }
        Brain<?> brain = entity.getBrain();
        if (brain instanceof BrainDuck duck) {
            this.fasterai$memCondEntity = entity;
            this.fasterai$memCondVersion = duck.fasterai$getMemoryVersion();
            this.fasterai$memCondResult = cir.getReturnValueZ();
        }
    }
}
