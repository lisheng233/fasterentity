package com.lisheng.fasterentity.async;

import com.lisheng.fasterentity.FasterEntity;
import com.lisheng.fasterentity.bridge.BrainDuck;
import com.lisheng.fasterentity.bridge.PathNavigationDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import com.lisheng.fasterentity.diag.PathStats;
import com.lisheng.fasterentity.mixin.PathFinderAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.SwimNodeEvaluator;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步寻路总调度（主线程执行）：
 * <ol>
 *   <li>镜像原版 {@code PathNavigation#createPath} 的提前返回条件；</li>
 *   <li>处理该导航器上已挂起的请求（完成则校验/应用并返回；未完成则等待，必要时替换）；</li>
 *   <li>判断是否满足异步条件，不满足则回退原版同步寻路并记录原因；</li>
 *   <li>构建 PathNavigationRegion → 主线程捕获区块快照与生物参数 → 提交工作线程 → 返回 null；</li>
 *   <li>之后由 {@code tick/isDone/getPath} 的注入自动应用 moveTo/recomputePath 的结果，
 *       或由调用方再次 createPath 时取走已完成的结果。</li>
 * </ol>
 * 所有方法只在服务端主线程调用（提交时已检查 {@code server.isSameThread()}）。
 */
public final class AsyncPathManager {

    /** 哨兵：mixin 收到它时表示「未接管，继续执行原版方法」。 */
    public static final Path NOT_HANDLED = new Path(Collections.emptyList(), BlockPos.ZERO, false);

    private static final int MAX_TARGETS = 64;
    private static final AtomicLong ERROR_LOGS = new AtomicLong();
    /** -Dfasterentity.startVerify=true：对比小区域起点与完整区域起点的节点/参数。 */
    private static final boolean START_VERIFY = Boolean.getBoolean("fasterentity.startVerify");
    private static final AtomicLong START_MISMATCHES = new AtomicLong();

    private AsyncPathManager() {
    }

    // ------------------------------------------------------------------
    // 入口：由 PathNavigationMixin 在 createPath(Set,int,boolean,int,float) HEAD 调用
    // ------------------------------------------------------------------

    @Nullable
    public static Path tryCreatePath(PathNavigation navigation, Set<BlockPos> targets, int radius, boolean above,
                                     int reachRange, float followRange, float maxVisitedMultiplier, boolean autoApply,
                                     boolean brainAsync, @Nullable Object brainOwner) {
        if (!FeatureFlags.asyncPathfinding) {
            return NOT_HANDLED;
        }
        PathNavigationDuck duck = (PathNavigationDuck) (Object) navigation;
        Level level = duck.fasterentity$getLevel();
        if (level.isClientSide()) {
            return NOT_HANDLED;
        }
        Mob mob = duck.fasterentity$getMob();

        // ---- 原版提前返回（逐条镜像）----
        if (targets.isEmpty()) {
            return null;
        }
        if (mob.getY() < (double) level.getMinBuildHeight()) {
            return null;
        }
        if (!duck.fasterentity$canUpdatePath()) {
            return null;
        }
        Path currentPath = duck.fasterentity$getPath();
        if (currentPath != null && !currentPath.isDone() && targets.contains(duck.fasterentity$getTargetPos())) {
            return currentPath;
        }

        long nowGameTime = level.getGameTime();

        // ---- 处理挂起请求 ----
        AsyncPathRequest pending = duck.fasterentity$getPending();
        if (pending != null) {
            if (pending.cancelled) {
                duck.fasterentity$setPending(null);
            } else if (pending.requester != null || brainAsync) {
                if (pending.requester != brainOwner) {
                    // 挂起请求属于其它已适配 Brain 行为（或对方是普通请求）：不抢占、不取消，本次回退同步，
                    // 避免多个行为共享同一导航时互相覆盖挂起请求。
                    PathStats.fallbackBrainBusy.incrementAndGet();
                    return fallbackSync(duck, targets, radius, above, reachRange, followRange, maxVisitedMultiplier);
                }
                // 同一 Brain 行为：静态目标、非自动应用；只接受完全相同目标的已完成结果，
                // 目标或形状变化立即替换请求，避免把旧目标的路径用到新目标上
                if (!pending.sameShape(reachRange, above, followRange, maxVisitedMultiplier)
                    || !pending.targetsExactly(targets)) {
                    pending.cancel();
                    PathStats.superseded.incrementAndGet();
                    duck.fasterentity$setPending(null);
                } else if (!pending.done) {
                    return null;
                } else {
                    if (pending.completedTick < 0L) {
                        pending.completedTick = nowGameTime;
                    }
                    duck.fasterentity$setPending(null);
                    Path result = pending.result;
                    finishVerify(pending);
                    if (result != null) {
                        duck.fasterentity$setTargetAndReach(result.getTarget(), reachRange);
                    }
                    PathStats.consumedExact.incrementAndGet();
                    return result;
                }
            } else if (pending.sameShape(reachRange, above, followRange, maxVisitedMultiplier)) {
                boolean exact = pending.targetsExactly(targets);
                if (!pending.done) {
                    if (pending.autoApply) {
                        if (autoApply && !exact) {
                            // 新的自动应用请求目标不同：替换旧请求
                            pending.cancel();
                            PathStats.superseded.incrementAndGet();
                            duck.fasterentity$setPending(null);
                        } else {
                            // 等它完成；完成时由 tick/isDone 自动应用，或本次调用取走
                            return null;
                        }
                    } else {
                        if (autoApply) {
                            // 探测请求尚未完成，但调用方现在通过 moveTo 明确要结果：替换成自动应用请求
                            pending.cancel();
                            PathStats.superseded.incrementAndGet();
                            duck.fasterentity$setPending(null);
                        } else {
                            // 探测请求未完成：不因目标位置刷新而取消，等下一次调用取结果
                            return null;
                        }
                    }
                } else {
                    if (pending.completedTick < 0L) {
                        pending.completedTick = nowGameTime;
                    }
                    boolean acceptable = exact || fresh(pending, FeatureFlags.asyncMaxStaleTicks, nowGameTime);
                    if (acceptable) {
                        duck.fasterentity$setPending(null);
                        Path result = pending.result;
                        finishVerify(pending);
                        if (result != null) {
                            if (pending.autoApply) {
                                // 之前 moveTo 的自动应用请求在 tick 之前被本次调用取走：路径也要落到导航上
                                duck.fasterentity$applyResolvedPath(result, reachRange);
                            } else {
                                duck.fasterentity$setTargetAndReach(result.getTarget(), reachRange);
                            }
                        } else if (pending.autoApply) {
                            duck.fasterentity$clearPath();
                        }
                        if (exact) {
                            PathStats.consumedExact.incrementAndGet();
                        } else {
                            PathStats.consumedStale.incrementAndGet();
                        }
                        return result;
                    }
                    // 过旧且目标已变：丢弃
                    pending.cancel();
                    duck.fasterentity$setPending(null);
                }
            } else {
                // 形状不同（reachRange/above/followRange/multiplier 变了）：替换
                pending.cancel();
                PathStats.superseded.incrementAndGet();
                duck.fasterentity$setPending(null);
            }
        }

        // ---- 异步资格判断（任一不满足都回退原版同步寻路）----
        if (!(level instanceof ServerLevel serverLevel) || serverLevel.getServer() == null
            || !serverLevel.getServer().isSameThread()) {
            PathStats.fallbackNotServerThread.incrementAndGet();
            return fallbackSync(duck, targets, radius, above, reachRange, followRange, maxVisitedMultiplier);
        }

        PathFinder pathFinder = duck.fasterentity$getPathFinder();
        NodeEvaluator nodeEvaluator = duck.fasterentity$getNodeEvaluator();
        Class<?> evaluatorClass = nodeEvaluator == null ? null : nodeEvaluator.getClass();
        if (pathFinder.getClass() != PathFinder.class
            || (evaluatorClass != WalkNodeEvaluator.class
                && evaluatorClass != FlyNodeEvaluator.class
                && evaluatorClass != SwimNodeEvaluator.class
                && evaluatorClass != AmphibiousNodeEvaluator.class)) {
            PathStats.fallbackNonVanilla.incrementAndGet();
            return fallbackSync(duck, targets, radius, above, reachRange, followRange, maxVisitedMultiplier);
        }

        Brain<?> brain = mob.getBrain();
        if (brain != null && ((BrainDuck) (Object) brain).fasterentity$hasAiBehaviorTable() && !brainAsync) {
            // 未适配的 Brain 行为（或未标记 brainOwner 的调用）走原版同步：
            // 已适配的 MoveToTargetSink / AcquirePoi / YieldJobSite 会通过 markBrainAsync(owner) 走异步等待协议；
            // 其它直接调用 createPath 的 Brain 行为（VillagerMakeLove / PrepareRamNearestTarget / LongJumpToRandomPos）
            // 需要同步结果或对 null 有特殊处理，继续回退原版同步寻路。
            PathStats.fallbackBrainMob.incrementAndGet();
            return fallbackSync(duck, targets, radius, above, reachRange, followRange, maxVisitedMultiplier);
        }

        int searchRadius = (int) (followRange + (float) radius);
        if (searchRadius < 0 || searchRadius > FeatureFlags.asyncMaxRadius) {
            PathStats.fallbackRadius.incrementAndGet();
            return fallbackSync(duck, targets, radius, above, reachRange, followRange, maxVisitedMultiplier);
        }
        if (targets.size() > MAX_TARGETS) {
            PathStats.fallbackOther.incrementAndGet();
            return fallbackSync(duck, targets, radius, above, reachRange, followRange, maxVisitedMultiplier);
        }

        BlockPos mobPos = mob.blockPosition();
        WorldBorder border = serverLevel.getWorldBorder();
        if (border.getDistanceToBorder((double) mobPos.getX() + 0.5D, (double) mobPos.getZ() + 0.5D)
            < (double) searchRadius + 8.0D) {
            PathStats.fallbackBorder.incrementAndGet();
            return fallbackSync(duck, targets, radius, above, reachRange, followRange, maxVisitedMultiplier);
        }

        // ---- 构建区域并捕获快照（主线程）----
        BlockPos center = above ? mob.blockPosition().above() : mob.blockPosition();

        long snapStart = System.nanoTime();
        PathSnapshot snapshot;
        try {
            snapshot = PathSnapshot.capture(level, center, searchRadius, FeatureFlags.asyncMaxSnapshotSections,
                SnapshotCollisionContext.capture(mob));
        } catch (Throwable t) {
            logError("捕获寻路快照", t);
            PathStats.fallbackOther.incrementAndGet();
            return runVanilla(duck, makeRegion(level, center, searchRadius), targets, followRange, reachRange, maxVisitedMultiplier);
        }
        PathStats.snapshotNanos.addAndGet(System.nanoTime() - snapStart);
        PathStats.snapshotRequests.incrementAndGet();
        if (snapshot == null) {
            PathStats.fallbackSections.incrementAndGet();
            return runVanilla(duck, makeRegion(level, center, searchRadius), targets, followRange, reachRange, maxVisitedMultiplier);
        }
        PathStats.snapshotSections.addAndGet(snapshot.copiedSections());

        // ---- 主线程用原版 NodeEvaluator（Walk/Fly/Swim/Amphibious）取起点节点 + 捕获生物参数 ----
        // getStart 只查询生物脚下附近少量方块：站立且不在水中时（或 Swim 评估器不查询方块）用 ±16 的小区域，
        // 避免为起点构造覆盖整个搜索半径的 PathNavigationRegion；其它情况退回完整区域。
        boolean smallStart = evaluatorClass == SwimNodeEvaluator.class
            || (mob.onGround() && !mob.isInWater());
        Node start;
        MobPathProfile profile;
        try {
            if (START_VERIFY && smallStart) {
                Node fullStart;
                MobPathProfile fullProfile = null;
                try {
                    PathNavigationRegion fullRegion = makeRegion(level, center, searchRadius);
                    nodeEvaluator.prepare(fullRegion, mob);
                    try {
                        fullStart = nodeEvaluator.getStart();
                        if (fullStart != null) {
                            fullProfile = MobPathProfile.capture(mob, nodeEvaluator);
                        }
                    } finally {
                        nodeEvaluator.done();
                    }
                } catch (Throwable t) {
                    fullStart = null;
                    logError("起点校验（完整区域）", t);
                }
                PathNavigationRegion startRegion = makeRegion(level, center, Math.min(searchRadius, 16));
                nodeEvaluator.prepare(startRegion, mob);
                try {
                    start = nodeEvaluator.getStart();
                    profile = start == null ? null : MobPathProfile.capture(mob, nodeEvaluator);
                } finally {
                    nodeEvaluator.done();
                }
                verifyStart(fullStart, fullProfile, start, profile, mob);
            } else {
                PathNavigationRegion startRegion = makeRegion(level, center,
                    smallStart ? Math.min(searchRadius, 16) : searchRadius);
                nodeEvaluator.prepare(startRegion, mob);
                try {
                    start = nodeEvaluator.getStart();
                    profile = start == null ? null : MobPathProfile.capture(mob, nodeEvaluator);
                } finally {
                    nodeEvaluator.done();
                }
            }
        } catch (Throwable t) {
            logError("捕获生物寻路参数", t);
            PathStats.fallbackOther.incrementAndGet();
            return runVanilla(duck, makeRegion(level, center, searchRadius), targets, followRange, reachRange, maxVisitedMultiplier);
        }
        if (start == null) {
            // 原版 PathFinder.findPath 在 getStart()==null 时直接返回 null
            return null;
        }

        // 仅在真正提交时才复制目标集（等待/回退路径不再每 tick 分配 LinkedHashSet）
        Set<BlockPos> targetSet = Collections.unmodifiableSet(new LinkedHashSet<>(targets));
        List<BlockPos> targetPositions = new ArrayList<>(targetSet);

        // ---- 校验模式：提交前在主线程同步算一遍原版路径，之后逐节点比对 ----
        boolean verifyThis = shouldVerify();
        Path expected = null;
        if (verifyThis) {
            PathNavigationRegion verifyRegion = makeRegion(level, center, searchRadius);
            expected = pathFinder.findPath(verifyRegion, mob, targetSet, followRange, reachRange, maxVisitedMultiplier);
        }

        // ---- 组请求并提交工作线程 ----
        long submitGameTime = level.getGameTime();
        AsyncPathRequest request = new AsyncPathRequest(duck, targetPositions, targetSet,
            reachRange, above, followRange, maxVisitedMultiplier, autoApply, submitGameTime, verifyThis, expected,
            brainOwner);
        int maxVisitedNodes = ((PathFinderAccessor) pathFinder).fasterentity$maxVisitedNodes();
        boolean submitted = AsyncPathExecutor.submit(request, snapshot, profile, start, maxVisitedNodes);
        if (!submitted) {
            PathStats.fallbackQueue.incrementAndGet();
            return runVanilla(duck, makeRegion(level, center, searchRadius), targets, followRange, reachRange, maxVisitedMultiplier);
        }
        PathStats.submitted.incrementAndGet();
        if (evaluatorClass == SwimNodeEvaluator.class) {
            PathStats.asyncSwim.incrementAndGet();
        } else if (evaluatorClass == AmphibiousNodeEvaluator.class) {
            PathStats.asyncAmphibious.incrementAndGet();
        } else if (evaluatorClass == FlyNodeEvaluator.class) {
            PathStats.asyncFly.incrementAndGet();
        } else {
            PathStats.asyncWalk.incrementAndGet();
        }
        duck.fasterentity$setPending(request);
        return null;
    }

    // ------------------------------------------------------------------
    // 自动应用：由 tick / isDone / getPath 的 HEAD 注入调用
    // ------------------------------------------------------------------

    public static void onNavigationTickOrQuery(PathNavigation navigation) {
        PathNavigationDuck duck = (PathNavigationDuck) (Object) navigation;
        AsyncPathRequest pending = duck.fasterentity$getPending();
        if (pending == null) {
            return;
        }
        if (!FeatureFlags.asyncPathfinding) {
            // 运行期切换关闭：取消尚未自动应用的挂起请求
            pending.cancel();
            duck.fasterentity$setPending(null);
            return;
        }
        if (pending.cancelled) {
            duck.fasterentity$setPending(null);
            return;
        }
        if (!pending.done) {
            return;
        }
        if (pending.completedTick < 0L) {
            pending.completedTick = duck.fasterentity$getLevel().getGameTime();
        }
        if (!pending.autoApply) {
            // 探测请求的结果留给调用方下次 createPath 取走
            return;
        }

        duck.fasterentity$setPending(null);
        Path result = pending.result;
        finishVerify(pending);
        if (result != null) {
            duck.fasterentity$applyResolvedPath(result, pending.reachRange);
        } else {
            duck.fasterentity$clearPath();
        }
        PathStats.autoApplied.incrementAndGet();
    }

    /** stop() / moveTo(非空 Path) 时取消挂起请求。 */
    public static void cancelPending(PathNavigation navigation) {
        PathNavigationDuck duck = (PathNavigationDuck) (Object) navigation;
        AsyncPathRequest pending = duck.fasterentity$getPending();
        if (pending != null) {
            pending.cancel();
            duck.fasterentity$setPending(null);
            if (!pending.done) {
                PathStats.cancelledByStop.incrementAndGet();
            }
        }
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private static PathNavigationRegion makeRegion(Level level, BlockPos center, int radius) {
        return new PathNavigationRegion(level,
            center.offset(-radius, -radius, -radius),
            center.offset(radius, radius, radius));
    }

    private static boolean sameStart(@org.jetbrains.annotations.Nullable Node a,
                                     @org.jetbrains.annotations.Nullable Node b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.x == b.x && a.y == b.y && a.z == b.z && a.type == b.type
            && Float.compare(a.costMalus, b.costMalus) == 0;
    }

    private static boolean sameProfile(@org.jetbrains.annotations.Nullable MobPathProfile a,
                                       @org.jetbrains.annotations.Nullable MobPathProfile b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.kind != b.kind || a.allowBreaching != b.allowBreaching
            || a.prefersShallowSwimming != b.prefersShallowSwimming
            || a.canFloat != b.canFloat || a.canOpenDoors != b.canOpenDoors
            || a.canPassDoors != b.canPassDoors || a.canWalkOverFences != b.canWalkOverFences
            || a.entityWidth != b.entityWidth || a.entityHeight != b.entityHeight
            || a.entityDepth != b.entityDepth || a.maxFallDistance != b.maxFallDistance
            || a.seaLevel != b.seaLevel
            || Float.compare(a.bbWidth, b.bbWidth) != 0 || Float.compare(a.bbHeight, b.bbHeight) != 0
            || Float.compare(a.stepHeight, b.stepHeight) != 0 || Float.compare(a.jumpHeight, b.jumpHeight) != 0) {
            return false;
        }
        int count = a.typeCount();
        if (count != b.typeCount()) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            if (Float.compare(a.malusAt(i), b.malusAt(i)) != 0) {
                return false;
            }
        }
        return true;
    }

    private static void verifyStart(@org.jetbrains.annotations.Nullable Node expectedStart,
                                    @org.jetbrains.annotations.Nullable MobPathProfile expectedProfile,
                                    @org.jetbrains.annotations.Nullable Node actualStart,
                                    @org.jetbrains.annotations.Nullable MobPathProfile actualProfile, Mob mob) {
        if (sameStart(expectedStart, actualStart) && sameProfile(expectedProfile, actualProfile)) {
            return;
        }
        long n = START_MISMATCHES.incrementAndGet();
        if (n <= 5 || n % 100 == 0) {
            FasterEntity.LOGGER.error("[fasterentity] 起点区域校验不一致: mob={} expectedStart={} actualStart={} "
                    + "expectedProfile={} actualProfile={} (累计 {})",
                mob, describeStart(expectedStart), describeStart(actualStart),
                expectedProfile == null ? "null" : expectedProfile.kind, actualProfile == null ? "null" : actualProfile.kind, n);
        }
    }

    private static String describeStart(@org.jetbrains.annotations.Nullable Node node) {
        if (node == null) {
            return "null";
        }
        return "(" + node.x + "," + node.y + "," + node.z + ",type=" + node.type + ",malus=" + node.costMalus + ")";
    }

    @Nullable
    private static Path fallbackSync(PathNavigationDuck duck, Set<BlockPos> targets,
                                     int radius, boolean above, int reachRange, float followRange, float maxVisitedMultiplier) {
        Level level = duck.fasterentity$getLevel();
        Mob mob = duck.fasterentity$getMob();
        int searchRadius = (int) (followRange + (float) radius);
        BlockPos center = above ? mob.blockPosition().above() : mob.blockPosition();
        PathNavigationRegion region = new PathNavigationRegion(level,
            center.offset(-searchRadius, -searchRadius, -searchRadius),
            center.offset(searchRadius, searchRadius, searchRadius));
        return runVanilla(duck, region, targets, followRange, reachRange, maxVisitedMultiplier);
    }

    @Nullable
    private static Path runVanilla(PathNavigationDuck duck, PathNavigationRegion region, Set<BlockPos> targets,
                                   float followRange, int reachRange, float maxVisitedMultiplier) {
        Path path = duck.fasterentity$getPathFinder().findPath(region, duck.fasterentity$getMob(), targets,
            followRange, reachRange, maxVisitedMultiplier);
        if (path != null && path.getTarget() != null) {
            duck.fasterentity$setTargetAndReach(path.getTarget(), reachRange);
        }
        return path;
    }

    private static boolean fresh(AsyncPathRequest pending, int maxStaleTicks, long nowGameTime) {
        if (maxStaleTicks <= 0) {
            return false;
        }
        if (pending.completedTick >= 0L) {
            return nowGameTime - pending.completedTick <= (long) maxStaleTicks;
        }
        return System.nanoTime() - pending.completedNanos <= (long) maxStaleTicks * 50_000_000L;
    }

    private static boolean shouldVerify() {
        if (FeatureFlags.asyncVerifyAlways) {
            return true;
        }
        while (true) {
            int remaining = PathStats.verifyRemaining.get();
            if (remaining <= 0) {
                return false;
            }
            if (PathStats.verifyRemaining.compareAndSet(remaining, remaining - 1)) {
                return true;
            }
        }
    }

    private static void finishVerify(AsyncPathRequest pending) {
        if (!pending.verify || pending.verifyCounted) {
            return;
        }
        pending.verifyCounted = true;
        PathStats.verifyChecked.incrementAndGet();
        String mismatch = comparePaths(pending.expected, pending.result);
        if (mismatch != null) {
            PathStats.verifyMismatches.incrementAndGet();
            if (PathStats.verifyLogBudget.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0) {
                FasterEntity.LOGGER.warn("[fasterentity] 异步寻路与原版不一致: {} | targets={} | 原版={} | 异步={}",
                    mismatch, pending.targetSet, describe(pending.expected), describe(pending.result));
            }
        }
    }

    @Nullable
    public static String comparePaths(@Nullable Path expected, @Nullable Path actual) {
        if (expected == null && actual == null) {
            return null;
        }
        if (expected == null) {
            return "原版 null，异步非 null " + describe(actual);
        }
        if (actual == null) {
            return "原版非 null " + describe(expected) + "，异步 null";
        }
        if (expected.canReach() != actual.canReach()) {
            return "canReach 不同: " + expected.canReach() + " vs " + actual.canReach();
        }
        if (!expected.getTarget().equals(actual.getTarget())) {
            return "target 不同: " + expected.getTarget() + " vs " + actual.getTarget();
        }
        int count = expected.getNodeCount();
        if (count != actual.getNodeCount()) {
            return "节点数不同: " + count + " vs " + actual.getNodeCount();
        }
        for (int i = 0; i < count; i++) {
            Node a = expected.getNode(i);
            Node b = actual.getNode(i);
            if (a.x != b.x || a.y != b.y || a.z != b.z) {
                return "第 " + i + " 个节点不同: (" + a.x + "," + a.y + "," + a.z + ") vs ("
                    + b.x + "," + b.y + "," + b.z + ")";
            }
        }
        return null;
    }

    private static String describe(@Nullable Path path) {
        if (path == null) {
            return "null";
        }
        Node end = path.getEndNode();
        return "Path{nodes=" + path.getNodeCount() + ", reach=" + path.canReach() + ", end="
            + (end == null ? "null" : end.x + "," + end.y + "," + end.z) + ", dist=" + path.getDistToTarget() + "}";
    }

    private static void logError(String what, Throwable t) {
        long n = ERROR_LOGS.incrementAndGet();
        if (n <= 3 || n % 100 == 0) {
            FasterEntity.LOGGER.error("[fasterentity] {} 失败，已回退原版同步寻路（累计 {} 次）", what, n, t);
        }
    }
}
