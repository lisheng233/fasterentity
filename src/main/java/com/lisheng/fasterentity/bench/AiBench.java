package com.lisheng.fasterentity.bench;

import com.lisheng.fasterentity.async.AsyncPathManager;
import com.lisheng.fasterentity.async.FastPathFinder;
import com.lisheng.fasterentity.async.MobPathProfile;
import com.lisheng.fasterentity.async.PathSnapshot;
import com.lisheng.fasterentity.async.SnapshotCollisionContext;
import com.lisheng.fasterentity.bridge.BrainDuck;
import com.lisheng.fasterentity.bridge.PathNavigationDuck;
import com.lisheng.fasterentity.mixin.PathFinderAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 游戏内基准（仅 OP 命令触发，主线程同步执行）：
 * 在真实世界的同一份区块快照上，对比原版 {@code PathFinder + WalkNodeEvaluator} 与
 * {@link FastPathFinder} + {@code SnapshotWalkEvaluator} 的耗时与输出路径是否逐节点一致。
 */
public final class AiBench {

    private static final double FIND_RADIUS = 64.0D;
    private static final int SEARCH_RADIUS = 16;
    private static final float FOLLOW_RANGE = 16.0F;
    private static final int REACH_RANGE = 0;

    private AiBench() {
    }

    public static List<String> pathBench(ServerLevel level, Vec3 origin, int iterations) {
        List<String> out = new ArrayList<>();
        int iters = Math.max(5, Math.min(iterations, 500));

        Mob mob = findBenchMob(level, origin);
        if (mob == null) {
            out.add("64 格内找不到可用于基准的寻路生物（需要存活的 Mob + 原版 WalkNodeEvaluator/FlyNodeEvaluator/PathFinder）。");
            out.add("提示：先 /summon minecraft:zombie ~ ~ ~ 或 /summon minecraft:pig ~ ~ ~。");
            return out;
        }

        PathNavigation nav = mob.getNavigation();
        PathNavigationDuck duck = (PathNavigationDuck) (Object) nav;
        PathFinder vanillaFinder = duck.fasterentity$getPathFinder();
        NodeEvaluator vanillaEvaluator = duck.fasterentity$getNodeEvaluator();
        int maxVisitedNodes = ((PathFinderAccessor) vanillaFinder).fasterentity$maxVisitedNodes();

        BlockPos center = mob.blockPosition();
        int r = SEARCH_RADIUS;
        PathNavigationRegion region = new PathNavigationRegion(level,
            center.offset(-r, -r, -r), center.offset(r, r, r));

        // 快照捕获耗时（主线程成本，取 3 次平均）
        long snapTotal = 0L;
        PathSnapshot snapshot = null;
        int snaps = 3;
        SnapshotCollisionContext collisionContext = SnapshotCollisionContext.capture(mob);
        for (int i = 0; i < snaps; i++) {
            long t0 = System.nanoTime();
            snapshot = PathSnapshot.capture(level, center, r, 2048, collisionContext);
            snapTotal += System.nanoTime() - t0;
            if (snapshot == null) {
                break;
            }
        }
        if (snapshot == null) {
            out.add("快照捕获失败（非空区块段超过 2048，区域过于复杂）。");
            return out;
        }
        double snapshotMicros = (double) snapTotal / (double) snaps / 1000.0D;

        // 起点与生物参数（捕获后立即克隆起点，基准迭代不会污染模板）
        Node start;
        MobPathProfile profile;
        vanillaEvaluator.prepare(region, mob);
        try {
            Node captured = vanillaEvaluator.getStart();
            if (captured != null) {
                start = new Node(captured.x, captured.y, captured.z);
                start.type = captured.type;
                start.costMalus = captured.costMalus;
                profile = MobPathProfile.capture(mob, vanillaEvaluator);
            } else {
                start = null;
                profile = null;
            }
        } finally {
            vanillaEvaluator.done();
        }
        if (start == null || profile == null) {
            out.add("基准失败：生物当前位置取不到寻路起点。");
            return out;
        }

        // 选取若干真实地表目标
        LinkedHashSet<BlockPos> targets = new LinkedHashSet<>();
        int[][] offsets = {{8, 0}, {0, 8}, {-8, 0}, {0, -8}, {8, 8}, {-8, 8}, {8, -8}, {-8, -8}, {12, 4}, {-4, 12}};
        for (int[] off : offsets) {
            BlockPos col = center.offset(off[0], 0, off[1]);
            BlockPos surface = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, col);
            if (Math.abs(surface.getY() - center.getY()) <= 8) {
                targets.add(surface);
            }
        }
        if (targets.isEmpty()) {
            targets.add(center.offset(6, 0, 4));
            targets.add(center.offset(-6, 0, -4));
        }
        Set<BlockPos> targetSet = Collections.unmodifiableSet(targets);
        List<BlockPos> targetList = new ArrayList<>(targets);

        // 预热
        int warmup = 8;
        for (int i = 0; i < warmup; i++) {
            vanillaFinder.findPath(region, mob, targetSet, FOLLOW_RANGE, REACH_RANGE, 1.0F);
            runFast(snapshot, profile, start, targetList, maxVisitedNodes);
        }

        // 正式计时（同一份快照、同一组目标）
        long vanillaNanos = 0L;
        long fastNanos = 0L;
        int mismatches = 0;
        String firstMismatch = null;
        int nonNull = 0;
        long totalNodes = 0L;
        for (int i = 0; i < iters; i++) {
            long t0 = System.nanoTime();
            Path vanillaPath = vanillaFinder.findPath(region, mob, targetSet, FOLLOW_RANGE, REACH_RANGE, 1.0F);
            long t1 = System.nanoTime();
            Path fastPath = runFast(snapshot, profile, start, targetList, maxVisitedNodes);
            long t2 = System.nanoTime();
            vanillaNanos += t1 - t0;
            fastNanos += t2 - t1;
            if (vanillaPath != null) {
                nonNull++;
                totalNodes += vanillaPath.getNodeCount();
            }
            String mismatch = AsyncPathManager.comparePaths(vanillaPath, fastPath);
            if (mismatch != null) {
                mismatches++;
                if (firstMismatch == null) {
                    firstMismatch = mismatch;
                }
            }
        }

        double vanillaMicros = (double) vanillaNanos / (double) iters / 1000.0D;
        double fastMicros = (double) fastNanos / (double) iters / 1000.0D;
        double speedup = fastMicros <= 0.0D ? 0.0D : vanillaMicros / fastMicros;

        out.add("=== FasterEntity 寻路基准（同快照 A/B）===");
        out.add("生物: " + mob.getType().toShortString() + " @ " + center.getX() + "," + center.getY() + "," + center.getZ()
            + " | 目标数=" + targets.size() + " | 迭代=" + iters + " | maxVisitedNodes=" + maxVisitedNodes);
        out.add(String.format(Locale.ROOT, "原版 PathFinder+%s : %.2f us/次", profile.kind.evaluatorName(), vanillaMicros));
        out.add(String.format(Locale.ROOT, "FasterEntity FastPathFinder+Snapshot : %.2f us/次", fastMicros));
        out.add(String.format(Locale.ROOT, "纯计算加速比: %.2fx | 快照捕获(主线程): %.1f us/次 (%d 个区块段)",
            speedup, snapshotMicros, snapshot.copiedSections()));
        out.add("输出一致性: " + (mismatches == 0 ? "全部逐节点一致 (" + iters + "/" + iters + ")"
            : mismatches + "/" + iters + " 次不一致，首个: " + firstMismatch));
        out.add(String.format(Locale.ROOT, "有效路径 %d/%d 次，平均节点数 %.1f", nonNull, iters,
            nonNull == 0 ? 0.0D : (double) totalNodes / (double) nonNull));
        out.add("提示：纯计算加速比不含主线程快照成本；真实负载请看 /fasterentity status 的 avgSnapshot/avgCompute。");
        return out;
    }

    @Nullable
    private static Path runFast(PathSnapshot snapshot, MobPathProfile profile, Node templateStart,
                                List<BlockPos> targetList, int maxVisitedNodes) {
        Node freshStart = new Node(templateStart.x, templateStart.y, templateStart.z);
        freshStart.type = templateStart.type;
        freshStart.costMalus = templateStart.costMalus;
        return new FastPathFinder(maxVisitedNodes).findPath(snapshot, profile, freshStart, targetList,
            FOLLOW_RANGE, REACH_RANGE, 1.0F);
    }

    @Nullable
    private static Mob findBenchMob(ServerLevel level, Vec3 origin) {
        AABB box = new AABB(origin, origin).inflate(FIND_RADIUS);
        List<Mob> candidates = level.getEntitiesOfClass(Mob.class, box, mob -> mob.isAlive() && isEligible(mob));
        Mob best = null;
        double bestDist = Double.MAX_VALUE;
        for (Mob mob : candidates) {
            double d = mob.distanceToSqr(origin);
            if (d < bestDist) {
                bestDist = d;
                best = mob;
            }
        }
        return best;
    }

    private static boolean isEligible(Mob mob) {
        PathNavigation nav = mob.getNavigation();
        if (nav == null || nav.getNodeEvaluator() == null) {
            return false;
        }
        PathNavigationDuck duck = (PathNavigationDuck) (Object) nav;
        Class<?> evaluatorClass = nav.getNodeEvaluator() == null ? null : nav.getNodeEvaluator().getClass();
        if (duck.fasterentity$getPathFinder().getClass() != PathFinder.class
            || (evaluatorClass != WalkNodeEvaluator.class
                && evaluatorClass != FlyNodeEvaluator.class
                && evaluatorClass != net.minecraft.world.level.pathfinder.SwimNodeEvaluator.class
                && evaluatorClass != net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator.class)) {
            return false;
        }
        Brain<?> brain = mob.getBrain();
        return brain == null || !((BrainDuck) (Object) brain).fasterentity$hasAiBehaviorTable();
    }
}
