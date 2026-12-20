package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.PathNavigationDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.MoveToTargetSink;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.ai.util.DefaultRandomPos;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 大脑生物的异步寻路接入：{@link MoveToTargetSink} 是村民 / 猪灵等所有 Brain 生物执行 WALK_TARGET 的通用行为，
 * 其 {@code checkExtraStartConditions -> tryComputePath} 会同步调用 {@code navigation.createPath(target, 0)}，
 * 且把返回 null 当作「不可达」并擦除 WALK_TARGET（这就是之前 Brain 生物被排除在异步寻路之外的原因）。
 *
 * <p>异步化做法（仅当 {@code asyncPathfinding.brainMoveTo} 开启时接管）：
 * <ul>
 *   <li>tryComputePath 的 createPath 调用带上「允许 Brain 异步」标记提交到工作线程，返回 null 且存在挂起请求时
 *       只记录等待状态，不写 CANT_REACH、不走随机兜底；</li>
 *   <li>checkExtraStartConditions 在等待期间直接返回 false 但保留 WALK_TARGET，行为不进入 START；</li>
 *   <li>后续 tick 再次检查时，createPath 会取走已完成的结果；成功则完全按原版启动行为，
 *       失败（含随机兜底）也完全走原版逻辑。</li>
 * </ul>
 * 行为运行期间（已有路径）与停止时不做任何改动；关闭配置项时原版代码照常执行。
 */
@Mixin(value = MoveToTargetSink.class, priority = 1100)
public abstract class MoveToTargetSinkMixin {

    @Shadow private int remainingCooldown;
    @Shadow @Nullable private Path path;
    @Shadow @Nullable private BlockPos lastTargetPos;
    @Shadow private float speedModifier;

    /** 当前实例是否有 MoveToTargetSink 专属的异步寻路请求在途。 */
    @Unique private boolean fasterentity$waiting;

    @Unique
    private static boolean fasterentity$reachedTarget(Mob mob, WalkTarget walkTarget) {
        return walkTarget.getTarget().currentBlockPosition().distManhattan(mob.blockPosition()) <= walkTarget.getCloseEnoughDist();
    }

    @Inject(method = "checkExtraStartConditions(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Mob;)Z",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$checkExtraStartConditions(ServerLevel level, Mob mob, CallbackInfoReturnable<Boolean> cir) {
        PathNavigation navigation = mob.getNavigation();
        PathNavigationDuck navDuck = (PathNavigationDuck) (Object) navigation;
        if (!FeatureFlags.asyncBrainMoveTo || !FeatureFlags.asyncPathfinding) {
            this.fasterentity$waiting = false;
            if (navDuck.fasterentity$isPendingOwnedBy(this)) {
                navDuck.fasterentity$cancelPending();
            }
            return; // 原版逻辑
        }
        if (this.remainingCooldown > 0) {
            --this.remainingCooldown;
            cir.setReturnValue(false);
            return;
        }
        Brain<?> brain = mob.getBrain();
        WalkTarget walkTarget = brain.getMemory(MemoryModuleType.WALK_TARGET).get();
        boolean reached = fasterentity$reachedTarget(mob, walkTarget);
        if (!reached && this.fasterentity$tryComputePathAsync(mob, walkTarget, level.getGameTime())) {
            this.lastTargetPos = walkTarget.getTarget().currentBlockPosition();
            cir.setReturnValue(true);
            return;
        }
        if (!reached && this.fasterentity$waiting) {
            // 异步寻路在途：保留 WALK_TARGET，下 tick 再检查（不启动、不擦除）
            cir.setReturnValue(false);
            return;
        }
        if (this.fasterentity$waiting) {
            this.fasterentity$waiting = false;
            if (navDuck.fasterentity$isPendingOwnedBy(this)) {
                navDuck.fasterentity$cancelPending();
            }
        }
        brain.eraseMemory(MemoryModuleType.WALK_TARGET);
        if (reached) {
            brain.eraseMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE);
        }
        cir.setReturnValue(false);
    }

    @Inject(method = "tryComputePath(Lnet/minecraft/world/entity/Mob;Lnet/minecraft/world/entity/ai/memory/WalkTarget;J)Z",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$onTryComputePath(Mob mob, WalkTarget walkTarget, long gameTime,
                                           CallbackInfoReturnable<Boolean> cir) {
        if (!FeatureFlags.asyncBrainMoveTo || !FeatureFlags.asyncPathfinding) {
            return;
        }
        cir.setReturnValue(this.fasterentity$tryComputePathAsync(mob, walkTarget, gameTime));
    }

    @Unique
    private boolean fasterentity$tryComputePathAsync(Mob mob, WalkTarget walkTarget, long gameTime) {
        BlockPos targetPos = walkTarget.getTarget().currentBlockPosition();
        PathNavigation navigation = mob.getNavigation();
        PathNavigationDuck navDuck = (PathNavigationDuck) (Object) navigation;

        navDuck.fasterentity$markBrainAsync(this);
        Path computed = navigation.createPath(targetPos, 0);
        this.path = computed;
        this.speedModifier = walkTarget.getSpeedModifier();
        Brain<?> brain = mob.getBrain();
        if (computed == null && navDuck.fasterentity$isPendingOwnedBy(this)) {
            this.fasterentity$waiting = true;
            return false;
        }
        this.fasterentity$waiting = false;
        if (fasterentity$reachedTarget(mob, walkTarget)) {
            brain.eraseMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE);
        } else {
            boolean canReach = this.path != null && this.path.canReach();
            if (canReach) {
                brain.eraseMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE);
            } else if (!brain.hasMemoryValue(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE)) {
                brain.setMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE, gameTime);
            }
            if (this.path != null) {
                return true;
            }
            Vec3 randomPos = DefaultRandomPos.getPosTowards((PathfinderMob) mob, 10, 7,
                Vec3.atBottomCenterOf(targetPos), (double) ((float) Math.PI / 2F));
            if (randomPos != null) {
                navDuck.fasterentity$markBrainAsync(this);
                computed = navigation.createPath(randomPos.x, randomPos.y, randomPos.z, 0);
                this.path = computed;
                if (computed == null && navDuck.fasterentity$isPendingOwnedBy(this)) {
                    this.fasterentity$waiting = true;
                    return false;
                }
                return computed != null;
            }
        }
        return false;
    }

    @Inject(method = "stop(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Mob;J)V", at = @At("TAIL"))
    private void fasterentity$afterStop(ServerLevel level, Mob mob, long gameTime, CallbackInfo ci) {
        this.fasterentity$waiting = false;
    }
}
