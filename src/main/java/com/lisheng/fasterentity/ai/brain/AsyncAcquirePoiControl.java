package com.lisheng.fasterentity.ai.brain;

import com.lisheng.fasterentity.bridge.PathNavigationDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import com.lisheng.fasterentity.diag.PathStats;
import com.mojang.datafixers.util.Pair;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.game.DebugPackets;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.AcquirePoi;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.pathfinder.Path;
import org.jetbrains.annotations.Nullable;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * {@code AcquirePoi} 的异步等待实现（由 {@code AcquirePoiMixin} 在 {@code asyncPathfinding.brainBehaviors} 开启时替换
 * {@code AcquirePoi.create} 返回的原版 OneShot）。
 *
 * <p>语义与原版 OneShot 一致：相同的记忆前提（目标记忆/关联记忆均为空）、相同的首次随机延迟（20 tick 内）、
 * 相同的尝试间隔（20 + rand(20) tick）、相同的 48 格 POI 扫描（最近 5 个 + JitteredLinearRetry 过滤）、
 * 相同的认领与失败重试标记。区别仅在于：
 * <ul>
 *   <li>{@code createPath(set, validRange)} 带上本控制的归属标记走异步；在途期间 {@code tryStart} 返回 false，
 *       OneShot 不触发、不写任何重试标记；</li>
 *   <li>之后每 tick 用同一候选目标集合轮询；完成后按原版分支认领 POI 或写入 {@link JitteredLinearRetry}；</li>
 *   <li>若同一导航被其它 Brain 行为占用/取消，异步管理器自动回退同步或本控制重新提交，不会互相覆盖请求。</li>
 * </ul>
 */
public final class AsyncAcquirePoiControl implements BehaviorControl<PathfinderMob> {

    private final Predicate<Holder<PoiType>> poiType;
    private final MemoryModuleType<GlobalPos> memory;
    private final MemoryModuleType<GlobalPos> absentMemory;
    private final boolean checkBaby;
    private final Optional<Byte> eventId;

    private final Long2ObjectMap<JitteredLinearRetry> retries = new Long2ObjectOpenHashMap<>();
    private long nextAttemptTimestamp;

    private Behavior.Status status = Behavior.Status.STOPPED;

    // 在途异步请求状态（同一控制实例仅服务一个 Brain，与 OneShot 捕获的 mutablelong 假设一致）
    private boolean waiting;
    @Nullable private Set<Pair<Holder<PoiType>, BlockPos>> pendingPairs;
    @Nullable private Set<BlockPos> pendingTargets;
    private int pendingValidRange;
    private long pendingAttemptGameTime;

    public AsyncAcquirePoiControl(Predicate<Holder<PoiType>> poiType, MemoryModuleType<GlobalPos> memory,
                                  MemoryModuleType<GlobalPos> absentMemory, boolean checkBaby,
                                  Optional<Byte> eventId) {
        this.poiType = poiType;
        this.memory = memory;
        this.absentMemory = absentMemory;
        this.checkBaby = checkBaby;
        this.eventId = eventId;
    }

    @Override
    public Behavior.Status getStatus() {
        return this.status;
    }

    @Override
    public boolean tryStart(ServerLevel level, PathfinderMob mob, long gameTime) {
        Brain<?> brain = mob.getBrain();
        boolean conditionsMet = brain.checkMemory(this.memory, MemoryStatus.VALUE_ABSENT)
            && (this.absentMemory == this.memory || brain.checkMemory(this.absentMemory, MemoryStatus.VALUE_ABSENT));
        if (!conditionsMet) {
            if (this.waiting) {
                this.cancelOwnedPending(mob);
                this.clearPending();
            }
            return false;
        }

        boolean asyncEnabled = FeatureFlags.asyncPathfinding && FeatureFlags.asyncBrainBehaviors;
        if (this.waiting && !asyncEnabled) {
            this.cancelOwnedPending(mob);
            this.clearPending();
            return false;
        }

        if (this.waiting) {
            if (this.checkBaby && mob.isBaby()) {
                this.cancelOwnedPending(mob);
                this.clearPending();
                return false;
            }
            PathNavigation navigation = mob.getNavigation();
            PathNavigationDuck duck = (PathNavigationDuck) (Object) navigation;
            duck.fasterentity$markBrainAsync(this);
            Path path = navigation.createPath(this.pendingTargets, this.pendingValidRange);
            if (path == null && duck.fasterentity$isPendingOwnedBy(this)) {
                return false; // 仍在计算，下 tick 继续轮询
            }
            Set<Pair<Holder<PoiType>, BlockPos>> pairs = this.pendingPairs;
            long attemptGameTime = this.pendingAttemptGameTime;
            this.clearPending();
            this.finishAttempt(level, mob, path, pairs, attemptGameTime);
            this.status = Behavior.Status.RUNNING;
            return true;
        }

        if (this.checkBaby && mob.isBaby()) {
            return false;
        }
        if (this.nextAttemptTimestamp == 0L) {
            this.nextAttemptTimestamp = gameTime + (long) level.random.nextInt(20);
            return false;
        }
        if (gameTime < this.nextAttemptTimestamp) {
            return false;
        }
        this.nextAttemptTimestamp = gameTime + 20L + (long) level.random.nextInt(20);

        PoiManager poiManager = level.getPoiManager();
        this.retries.long2ObjectEntrySet().removeIf(entry -> !entry.getValue().isStillValid(gameTime));
        Predicate<BlockPos> posPredicate = pos -> {
            JitteredLinearRetry retry = this.retries.get(pos.asLong());
            if (retry == null) {
                return true;
            } else if (!retry.shouldRetry(gameTime)) {
                return false;
            } else {
                retry.markAttempt(gameTime);
                return true;
            }
        };
        Set<Pair<Holder<PoiType>, BlockPos>> pairs = poiManager
            .findAllClosestFirstWithType(this.poiType, posPredicate, mob.blockPosition(), AcquirePoi.SCAN_RANGE,
                PoiManager.Occupancy.HAS_SPACE)
            .limit(5L)
            .collect(Collectors.toSet());

        if (pairs.isEmpty()) {
            this.finishAttempt(level, mob, null, pairs, gameTime);
            this.status = Behavior.Status.RUNNING;
            return true;
        }

        Set<BlockPos> targets = new HashSet<>();
        int validRange = 1;
        for (Pair<Holder<PoiType>, BlockPos> pair : pairs) {
            validRange = Math.max(validRange, pair.getFirst().value().validRange());
            targets.add(pair.getSecond());
        }

        PathNavigation navigation = mob.getNavigation();
        Path path;
        if (asyncEnabled) {
            PathNavigationDuck duck = (PathNavigationDuck) (Object) navigation;
            duck.fasterentity$markBrainAsync(this);
            path = navigation.createPath(targets, validRange);
            if (path == null && duck.fasterentity$isPendingOwnedBy(this)) {
                this.waiting = true;
                this.pendingPairs = pairs;
                this.pendingTargets = targets;
                this.pendingValidRange = validRange;
                this.pendingAttemptGameTime = gameTime;
                PathStats.brainAcquirePoiAsync.incrementAndGet();
                return false;
            }
        } else {
            path = navigation.createPath(targets, validRange);
        }

        this.finishAttempt(level, mob, path, pairs, gameTime);
        this.status = Behavior.Status.RUNNING;
        return true;
    }

    @Override
    public void tickOrStop(ServerLevel level, PathfinderMob mob, long gameTime) {
        this.status = Behavior.Status.STOPPED;
    }

    @Override
    public void doStop(ServerLevel level, PathfinderMob mob, long gameTime) {
        this.status = Behavior.Status.STOPPED;
    }

    @Override
    public String debugString() {
        return "AsyncAcquirePoi";
    }

    private void finishAttempt(ServerLevel level, PathfinderMob mob, @Nullable Path path,
                               @Nullable Set<Pair<Holder<PoiType>, BlockPos>> pairs, long attemptGameTime) {
        if (path != null && path.canReach()) {
            BlockPos target = path.getTarget();
            PoiManager poiManager = level.getPoiManager();
            poiManager.getType(target).ifPresent(holder -> {
                poiManager.take(this.poiType, (type, pos) -> pos.equals(target), target, 1);
                // 与原版一致：写入的是 BehaviorBuilder.absent(p_260194_) 对应的记忆（4 参重载时即目标记忆；
                // 村民职业点场景中 p_260194_ = POTENTIAL_JOB_SITE）
                mob.getBrain().setMemory(this.absentMemory, GlobalPos.of(level.dimension(), target));
                this.eventId.ifPresent(event -> level.broadcastEntityEvent(mob, event));
                this.retries.clear();
                DebugPackets.sendPoiTicketCountPacket(level, target);
            });
        } else if (pairs != null) {
            RandomSource random = level.random;
            for (Pair<Holder<PoiType>, BlockPos> pair : pairs) {
                BlockPos pos = pair.getSecond();
                this.retries.computeIfAbsent(pos.asLong(), key -> new JitteredLinearRetry(random, attemptGameTime));
            }
        }
    }

    private void cancelOwnedPending(PathfinderMob mob) {
        PathNavigationDuck duck = (PathNavigationDuck) (Object) mob.getNavigation();
        if (duck.fasterentity$isPendingOwnedBy(this)) {
            duck.fasterentity$cancelPending();
        }
    }

    private void clearPending() {
        this.waiting = false;
        this.pendingPairs = null;
        this.pendingTargets = null;
        this.pendingValidRange = 0;
        this.pendingAttemptGameTime = 0L;
    }

    /** 与原版 {@code AcquirePoi.JitteredLinearRetry} 完全相同的线性退避标记。 */
    private static final class JitteredLinearRetry {
        private static final int MIN_INTERVAL_INCREASE = 40;
        private static final int MAX_RETRY_PATHFINDING_INTERVAL = 400;
        private final RandomSource random;
        private long previousAttemptTimestamp;
        private long nextScheduledAttemptTimestamp;
        private int currentDelay;

        JitteredLinearRetry(RandomSource random, long attemptGameTime) {
            this.random = random;
            this.markAttempt(attemptGameTime);
        }

        void markAttempt(long gameTime) {
            this.previousAttemptTimestamp = gameTime;
            int i = this.currentDelay + this.random.nextInt(40) + 40;
            this.currentDelay = Math.min(i, MAX_RETRY_PATHFINDING_INTERVAL);
            this.nextScheduledAttemptTimestamp = gameTime + (long) this.currentDelay;
        }

        boolean isStillValid(long gameTime) {
            return gameTime - this.previousAttemptTimestamp < 400L;
        }

        boolean shouldRetry(long gameTime) {
            return gameTime >= this.nextScheduledAttemptTimestamp;
        }
    }
}
