package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.async.AsyncPathManager;
import com.lisheng.fasterentity.async.AsyncPathRequest;
import com.lisheng.fasterentity.bridge.PathNavigationDuck;
import com.lisheng.fasterentity.diag.PathStats;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

/**
 * 异步寻路在 {@link PathNavigation} 上的接入点：
 * <ul>
 *   <li>{@code createPath(Set,int,boolean,int,float)} HEAD：把原版同步寻路替换为异步调度（不满足条件时由管理器回退同步）；</li>
 *   <li>{@code moveTo(double,double,double,double)} / {@code moveTo(Entity,double)} / {@code recomputePath()}：
 *       标记接下来创建的请求完成后自动应用到导航；</li>
 *   <li>{@code tick()} / {@code isDone()} / {@code getPath()} HEAD：把已完成的自动应用请求落盘；</li>
 *   <li>{@code stop()} / {@code moveTo(非空 Path, double)}：取消挂起请求。</li>
 * </ul>
 */
@Mixin(value = PathNavigation.class, priority = 1100)
public abstract class PathNavigationMixin implements PathNavigationDuck {

    @Shadow @Final protected Mob mob;
    @Shadow @Final protected Level level;
    @Shadow @Nullable protected Path path;
    @Shadow protected NodeEvaluator nodeEvaluator;
    @Shadow @Nullable private BlockPos targetPos;
    @Shadow private int reachRange;
    @Shadow private float maxVisitedNodesMultiplier;
    @Shadow @Final private PathFinder pathFinder;

    @Unique @Nullable private AsyncPathRequest fasterentity$pending;
    /** bit0 = autoApplyNext, bit1 = brainAsyncNext（合并成一个 int，isDone/tick 热路径一次清零）。 */
    @Unique private int fasterentity$navFlags;
    @Unique @Nullable private Object fasterentity$brainOwner;

    @Shadow
    protected abstract boolean canUpdatePath();

    @Shadow
    @Nullable
    public abstract Path getPath();

    @Shadow
    @Nullable
    public abstract BlockPos getTargetPos();

    @Shadow
    private void resetStuckTimeout() {
        throw new AssertionError("mixin shadow");
    }

    // ------------------------------------------------------------------
    // PathNavigationDuck
    // ------------------------------------------------------------------

    @Override
    public boolean fasterentity$canUpdatePath() {
        return this.canUpdatePath();
    }

    @Override
    public void fasterentity$resetStuckTimeout() {
        this.resetStuckTimeout();
    }

    @Override
    public Level fasterentity$getLevel() {
        return this.level;
    }

    @Override
    public Mob fasterentity$getMob() {
        return this.mob;
    }

    @Override
    public Path fasterentity$getPath() {
        // 直接读字段，避免触发本 mixin 对 getPath() 的 HEAD 注入
        return this.path;
    }

    @Override
    public PathFinder fasterentity$getPathFinder() {
        return this.pathFinder;
    }

    @Override
    public NodeEvaluator fasterentity$getNodeEvaluator() {
        return this.nodeEvaluator;
    }

    @Override
    public float fasterentity$getMaxVisitedNodesMultiplier() {
        return this.maxVisitedNodesMultiplier;
    }

    @Override
    public BlockPos fasterentity$getTargetPos() {
        return this.targetPos;
    }

    @Override
    public void fasterentity$setTargetAndReach(BlockPos target, int reachRange) {
        if (target != null) {
            this.targetPos = target;
            this.reachRange = reachRange;
            this.resetStuckTimeout();
        }
    }

    @Override
    public void fasterentity$applyResolvedPath(Path path, int reachRange) {
        this.path = path;
        if (path != null && path.getTarget() != null) {
            this.targetPos = path.getTarget();
            this.reachRange = reachRange;
            this.resetStuckTimeout();
        }
    }

    @Override
    public void fasterentity$clearPath() {
        this.path = null;
    }

    @Override
    public AsyncPathRequest fasterentity$getPending() {
        return this.fasterentity$pending;
    }

    @Override
    public void fasterentity$setPending(AsyncPathRequest request) {
        this.fasterentity$pending = request;
    }

    @Override
    public boolean fasterentity$isAutoApplyNext() {
        return (this.fasterentity$navFlags & 1) != 0;
    }

    @Override
    public void fasterentity$setAutoApplyNext(boolean value) {
        if (value) {
            this.fasterentity$navFlags |= 1;
        } else {
            this.fasterentity$navFlags &= ~1;
        }
    }

    @Override
    public void fasterentity$markBrainAsync(Object owner) {
        this.fasterentity$navFlags |= 2;
        this.fasterentity$brainOwner = owner;
    }

    @Override
    public boolean fasterentity$isPendingOwnedBy(Object owner) {
        AsyncPathRequest pending = this.fasterentity$pending;
        return pending != null && pending.requester() == owner;
    }

    @Override
    public void fasterentity$cancelPending() {
        AsyncPathManager.cancelPending((PathNavigation) (Object) this);
    }

    // ------------------------------------------------------------------
    // createPath 接管
    // ------------------------------------------------------------------

    @Inject(method = "createPath(Ljava/util/Set;IZIF)Lnet/minecraft/world/level/pathfinder/Path;",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$beforeCreatePath(Set<BlockPos> targets, int radius, boolean above, int reachRange,
                                           float followRange, CallbackInfoReturnable<Path> cir) {
        int flags = this.fasterentity$navFlags;
        this.fasterentity$navFlags = 0;
        boolean autoApply = (flags & 1) != 0;
        boolean brainAsync = (flags & 2) != 0;
        Object brainOwner = brainAsync ? this.fasterentity$brainOwner : null;
        this.fasterentity$brainOwner = null;
        Path result = AsyncPathManager.tryCreatePath((PathNavigation) (Object) this, targets, radius, above,
            reachRange, followRange, this.maxVisitedNodesMultiplier, autoApply, brainAsync, brainOwner);
        if (result != AsyncPathManager.NOT_HANDLED) {
            cir.setReturnValue(result);
        }
    }

    // ------------------------------------------------------------------
    // 标记「本次寻路结果请自动应用到导航」
    // ------------------------------------------------------------------

    @Inject(method = "moveTo(DDDD)Z", at = @At("HEAD"))
    private void fasterentity$markMoveToPos(double x, double y, double z, double speed, CallbackInfoReturnable<Boolean> cir) {
        this.fasterentity$navFlags |= 1;
    }

    @Inject(method = "moveTo(Lnet/minecraft/world/entity/Entity;D)Z", at = @At("HEAD"))
    private void fasterentity$markMoveToEntity(Entity entity, double speed, CallbackInfoReturnable<Boolean> cir) {
        this.fasterentity$navFlags |= 1;
    }

    /** 1.21.1 新增重载：moveTo(x, y, z, radius, speed)。 */
    @Inject(method = "moveTo(DDDID)Z", at = @At("HEAD"))
    private void fasterentity$markMoveToPosRadius(double x, double y, double z, int radius, double speed,
                                                  CallbackInfoReturnable<Boolean> cir) {
        this.fasterentity$navFlags |= 1;
    }

    @Inject(method = "recomputePath()V", at = @At("HEAD"))
    private void fasterentity$markRecompute(CallbackInfo ci) {
        this.fasterentity$navFlags |= 1;
    }

    // ------------------------------------------------------------------
    // 自动应用 / 取消
    // ------------------------------------------------------------------

    @Inject(method = "tick()V", at = @At("HEAD"))
    private void fasterentity$beforeTick(CallbackInfo ci) {
        // 清理任何未被 createPath 消费的残留标记（例如子类重写了 createPath 未调用 super）
        this.fasterentity$navFlags = 0;
        this.fasterentity$brainOwner = null;
        if (this.fasterentity$pending != null) {
            AsyncPathManager.onNavigationTickOrQuery((PathNavigation) (Object) this);
        }
    }

    @Inject(method = "isDone()Z", at = @At("HEAD"))
    private void fasterentity$beforeIsDone(CallbackInfoReturnable<Boolean> cir) {
        // FlyingPathNavigation 重写了 tick() 且不调用 super.tick()，靠这里的 isDone() 应用结果并清理残留标记；
        // 绝大多数调用没有挂起请求：内联判空后直接返回，避免进入 AsyncPathManager 的虚调用与接口转换。
        this.fasterentity$navFlags = 0;
        this.fasterentity$brainOwner = null;
        if (this.fasterentity$pending != null) {
            AsyncPathManager.onNavigationTickOrQuery((PathNavigation) (Object) this);
        }
    }

    @Inject(method = "getPath()Lnet/minecraft/world/level/pathfinder/Path;", at = @At("HEAD"))
    private void fasterentity$beforeGetPath(CallbackInfoReturnable<Path> cir) {
        if (this.fasterentity$pending != null) {
            AsyncPathManager.onNavigationTickOrQuery((PathNavigation) (Object) this);
        }
    }

    @Inject(method = "stop()V", at = @At("HEAD"))
    private void fasterentity$beforeStop(CallbackInfo ci) {
        this.fasterentity$navFlags = 0;
        this.fasterentity$brainOwner = null;
        if (this.fasterentity$pending != null) {
            AsyncPathManager.cancelPending((PathNavigation) (Object) this);
        }
    }

    @Inject(method = "moveTo(Lnet/minecraft/world/level/pathfinder/Path;D)Z", at = @At("HEAD"))
    private void fasterentity$beforeMoveToPath(@Nullable Path newPath, double speed, CallbackInfoReturnable<Boolean> cir) {
        if (newPath != null && this.fasterentity$pending != null) {
            // 调用方明确拿到了另一条路径：挂起的异步结果不再自动覆盖它
            AsyncPathManager.cancelPending((PathNavigation) (Object) this);
            PathStats.superseded.incrementAndGet();
        }
    }
}
