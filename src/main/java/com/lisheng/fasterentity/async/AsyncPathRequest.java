package com.lisheng.fasterentity.async;

import com.lisheng.fasterentity.bridge.PathNavigationDuck;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.Path;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * 一次异步寻路请求的状态。主线程创建/消费；工作线程只写入 {@link #result} 与 {@link #done}。
 */
public final class AsyncPathRequest {

    final PathNavigationDuck nav;
    final List<BlockPos> targetPositions;
    final Set<BlockPos> targetSet;

    final int reachRange;
    final boolean above;
    final float followRange;
    final float maxVisitedMultiplier;
    final boolean autoApply;
    final long submitGameTime;
    /** 已适配 Brain 行为的请求归属（行为实例）；普通请求为 null。同一导航上的挂起请求只有归属者可取走/替换。 */
    @Nullable
    final Object requester;

    /** 校验模式：提交时主线程同步算出的原版路径（可能为 null）。 */
    final boolean verify;
    @Nullable
    final Path expected;

    volatile boolean cancelled;
    volatile boolean done;
    @Nullable
    volatile Path result;
    volatile long completedNanos;

    /** 首次在主线程被观察到完成时的 gameTime（-1 表示尚未被 tick 观察到）。 */
    long completedTick = -1L;
    boolean verifyCounted;

    AsyncPathRequest(PathNavigationDuck nav, List<BlockPos> targetPositions, Set<BlockPos> targetSet,
                     int reachRange, boolean above, float followRange, float maxVisitedMultiplier,
                     boolean autoApply, long submitGameTime, boolean verify, @Nullable Path expected,
                     @Nullable Object requester) {
        this.nav = nav;
        this.targetPositions = targetPositions;
        this.targetSet = targetSet;
        this.reachRange = reachRange;
        this.above = above;
        this.followRange = followRange;
        this.maxVisitedMultiplier = maxVisitedMultiplier;
        this.autoApply = autoApply;
        this.submitGameTime = submitGameTime;
        this.verify = verify;
        this.expected = expected;
        this.requester = requester;
    }

    @Nullable
    public Object requester() {
        return this.requester;
    }

    boolean sameShape(int reachRange, boolean above, float followRange, float maxVisitedMultiplier) {
        return this.reachRange == reachRange
            && this.above == above
            && Float.compare(this.followRange, followRange) == 0
            && Float.compare(this.maxVisitedMultiplier, maxVisitedMultiplier) == 0;
    }

    boolean targetsExactly(Set<BlockPos> targets) {
        return this.targetSet.equals(targets);
    }

    void complete(@Nullable Path result) {
        if (this.cancelled) {
            return;
        }
        this.result = result;
        this.completedNanos = System.nanoTime();
        this.done = true;
    }

    void cancel() {
        this.cancelled = true;
    }
}
