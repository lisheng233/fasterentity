package com.lisheng.fasterentity.async;

import com.google.common.collect.Sets;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.Target;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 在 {@link PathSnapshot} 上运行的 A* 寻路器。
 *
 * <p>搜索规则逐条对齐原版 {@code PathFinder}（多目标、1.5 倍启发式膨胀、曼哈顿距离到达判定、
 * 访问上限、路径重建与并列取舍），所以相同的起点/目标/快照下输出应与原版逐节点一致。
 * 与 FindPath 相比主要省在 {@link SnapshotWalkEvaluator}：无 EnumSet 分配、无 lambda 缓存查询、
 * 无流式目标映射；路径重建也从 O(n²) 的头部插入改为尾插 + 反转。
 */
public final class FastPathFinder {

    private static final float FUDGING = 1.5F;

    private final Node[] neighbors = new Node[32];
    private final BinaryHeap openSet = new BinaryHeap();
    private final int maxVisitedNodes;

    public FastPathFinder(int maxVisitedNodes) {
        this.maxVisitedNodes = maxVisitedNodes;
    }

    @Nullable
    public Path findPath(PathSnapshot snapshot, MobPathProfile profile, Node start, List<BlockPos> targetPositions,
                         float maxDistance, int reachRange, float maxVisitedNodesMultiplier) {
        this.openSet.clear();
        SnapshotPathEvaluator evaluator = switch (profile.kind) {
            case FLY -> new SnapshotFlyEvaluator(snapshot, profile, start);
            case SWIM -> new SnapshotSwimEvaluator(snapshot, profile, start);
            case AMPHIBIOUS -> new SnapshotAmphibiousEvaluator(snapshot, profile, start);
            case WALK -> new SnapshotWalkEvaluator(snapshot, profile, start);
        };

        // 与原版 PathFinder#findPath 相同的 HashMap 构造方式（Collectors.toMap 默认 HashMap），
        // 保留多目标并列时的目标迭代顺序，从而让路径选择结果与原版一致。
        Map<Target, BlockPos> targetMap = new HashMap<>();
        for (int i = 0, n = targetPositions.size(); i < n; i++) {
            BlockPos pos = targetPositions.get(i);
            targetMap.put(new Target(pos.getX(), pos.getY(), pos.getZ()), pos);
        }
        return this.findPath(evaluator, start, targetMap, maxDistance, reachRange, maxVisitedNodesMultiplier);
    }

    @Nullable
    private Path findPath(SnapshotPathEvaluator evaluator, Node start, Map<Target, BlockPos> targetMap,
                          float maxDistance, int reachRange, float maxVisitedNodesMultiplier) {
        Set<Target> targets = targetMap.keySet();
        start.g = 0.0F;
        start.h = this.getBestH(start, targets);
        start.f = start.h;
        this.openSet.clear();
        this.openSet.insert(start);

        int visited = 0;
        Set<Target> reached = Sets.newHashSetWithExpectedSize(targets.size());
        int maxVisits = (int) ((float) this.maxVisitedNodes * maxVisitedNodesMultiplier);

        while (!this.openSet.isEmpty()) {
            ++visited;
            if (visited >= maxVisits) {
                break;
            }

            Node node = this.openSet.pop();
            node.closed = true;

            for (Target target : targets) {
                if (node.distanceManhattan(target) <= (float) reachRange) {
                    target.setReached();
                    reached.add(target);
                }
            }

            if (!reached.isEmpty()) {
                break;
            }

            if (node.distanceTo(start) >= maxDistance) {
                continue;
            }

            int count = evaluator.getNeighbors(this.neighbors, node);
            for (int i = 0; i < count; ++i) {
                Node next = this.neighbors[i];
                float step = node.distanceTo(next);
                next.walkedDistance = node.walkedDistance + step;
                float newG = node.g + step + next.costMalus;
                if (next.walkedDistance < maxDistance && (!next.inOpenSet() || newG < next.g)) {
                    next.cameFrom = node;
                    next.g = newG;
                    next.h = this.getBestH(next, targets) * FUDGING;
                    if (next.inOpenSet()) {
                        this.openSet.changeCost(next, next.g + next.h);
                    } else {
                        next.f = next.g + next.h;
                        this.openSet.insert(next);
                    }
                }
            }
        }

        Optional<Path> best;
        if (!reached.isEmpty()) {
            best = reached.stream()
                .map(target -> this.reconstructPath(target.getBestNode(), targetMap.get(target), true))
                .min(Comparator.comparingInt(Path::getNodeCount));
        } else {
            best = targets.stream()
                .map(target -> this.reconstructPath(target.getBestNode(), targetMap.get(target), false))
                .min(Comparator.comparingDouble(Path::getDistToTarget).thenComparingInt(Path::getNodeCount));
        }
        return best.orElse(null);
    }

    private float getBestH(Node node, Set<Target> targets) {
        float best = Float.MAX_VALUE;
        for (Target target : targets) {
            float distance = node.distanceTo(target);
            target.updateBest(distance, node);
            if (distance < best) {
                best = distance;
            }
        }
        return best;
    }

    private Path reconstructPath(Node end, BlockPos targetPos, boolean reached) {
        ArrayList<Node> nodes = new ArrayList<>();
        Node node = end;
        while (node != null) {
            nodes.add(node);
            node = node.cameFrom;
        }
        Collections.reverse(nodes);
        return new Path(nodes, targetPos, reached);
    }
}
