package com.lisheng.fasterentity.async;

import net.minecraft.world.level.pathfinder.Node;

/**
 * 工作线程侧的快照节点评估器（按原版节点评估器的语义扩展邻居）。
 * 目前实现：{@link SnapshotWalkEvaluator}（WalkNodeEvaluator）与 {@link SnapshotFlyEvaluator}（FlyNodeEvaluator）。
 */
public interface SnapshotPathEvaluator {

    int getNeighbors(Node[] output, Node node);
}
