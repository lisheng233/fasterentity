package com.lisheng.fasterentity.bridge;

import com.lisheng.fasterentity.async.AsyncPathRequest;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;

/**
 * 由 {@code PathNavigationMixin} 实现，供异步寻路管理器访问导航器的受保护/私有状态。
 * 方法名带 fasterentity$ 前缀，避免与其它模组的 duck interface 冲突。
 */
public interface PathNavigationDuck {

    boolean fasterentity$canUpdatePath();

    void fasterentity$resetStuckTimeout();

    Level fasterentity$getLevel();

    Mob fasterentity$getMob();

    Path fasterentity$getPath();

    PathFinder fasterentity$getPathFinder();

    NodeEvaluator fasterentity$getNodeEvaluator();

    float fasterentity$getMaxVisitedNodesMultiplier();

    BlockPos fasterentity$getTargetPos();

    void fasterentity$setTargetAndReach(BlockPos target, int reachRange);

    /** 把一条已算好的路径设为当前路径，并按原版 createPath 收尾（targetPos / reachRange / resetStuckTimeout）。 */
    void fasterentity$applyResolvedPath(Path path, int reachRange);

    /** 自动应用请求最终无路径时，与原版 moveTo(null, speed) 一致地清空当前路径。 */
    void fasterentity$clearPath();

    AsyncPathRequest fasterentity$getPending();

    void fasterentity$setPending(AsyncPathRequest request);

    boolean fasterentity$isAutoApplyNext();

    void fasterentity$setAutoApplyNext(boolean value);

    /** MoveToTargetSink / AcquirePoi / YieldJobSite 等已适配 Brain 行为专用：允许本次 createPath 走异步并标记请求归属。 */
    void fasterentity$markBrainAsync(Object owner);

    /** 当前挂起请求是否由指定 Brain 行为持有（避免多个行为共享同一导航时互相取走/取消请求）。 */
    boolean fasterentity$isPendingOwnedBy(Object owner);

    /** 取消并清空当前挂起请求（用于 stop / 显式设置路径）。 */
    void fasterentity$cancelPending();
}
