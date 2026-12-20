package com.lisheng.fasterentity;

import com.lisheng.fasterentity.async.AsyncPathExecutor;
import com.lisheng.fasterentity.config.FasterEntityConfig;
import com.lisheng.fasterentity.config.FeatureFlags;
import com.lisheng.fasterentity.diag.PathStats;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * FasterEntity —— Minecraft 1.20.1 Forge 生物 AI 加速模组。
 *
 * <p>两条主线：
 * <ul>
 *   <li><b>多线程</b>：区块段快照 + 工作线程池异步寻路（{@code async} 包，支持地面、飞行与 Brain MoveToTargetSink）；</li>
 *   <li><b>算法优化</b>：零分配 A* 评估器、GoalSelector 调度、Brain 行为与传感器、实体宽相索引与查询、
 *       区块缓存、碰撞/流体/梯子检测、实体追踪与同步、可选的视线跨 tick 缓存。</li>
 * </ul>
 *
 * @author lisheng233, deepseek
 */
@Mod(FasterEntity.MODID)
public class FasterEntity {

    public static final String MODID = "fasterentity";
    public static final Logger LOGGER = LoggerFactory.getLogger(MODID);

    public FasterEntity() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, FasterEntityConfig.SPEC);
        // 配置此时尚未加载，applyConfig 会落回默认值；真正的同步发生在 ModEvents 的加载/重载事件里
        FeatureFlags.applyConfig();
    }

    /** 配置加载/重载事件后调用：同步运行期开关并输出一次生效状态。 */
    public static void onConfigChanged(String trigger) {
        FeatureFlags.applyConfig();
        if (!FeatureFlags.logStartupStatus) {
            return;
        }
        LOGGER.info("[fasterentity] 配置已同步（{}）：goalSelector={} brain={} fastEntityData={} fastEntityLookup={} fastEntityBroadphase={} fastChunkLookup={} fastEntityBlockCache={} fastBlockCollisions={} fastBlockRaycast={} fastFluidCheck={} fastLadderCheck={} fastUnobservedTracking={} losCacheTicks={} asyncPath={} brainMoveTo={} brainBehaviors={} threads={} (auto={})"
                + " maxRadius={} maxStaleTicks={} maxSnapshotSections={} maxPending={} verifyAlways={}",
            trigger,
            FeatureFlags.goalSelectorOptimization,
            FeatureFlags.brainOptimization,
            FeatureFlags.fastEntityDataAccess,
            FeatureFlags.fastEntityLookup,
            FeatureFlags.fastEntityBroadphase,
            FeatureFlags.fastChunkLookup,
            FeatureFlags.fastEntityBlockCache,
            FeatureFlags.fastBlockCollisions,
            FeatureFlags.fastBlockRaycast,
            FeatureFlags.fastFluidCheck,
            FeatureFlags.fastLadderCheck,
            FeatureFlags.fastUnobservedTracking,
            FeatureFlags.effectiveLosCacheTicks(),
            FeatureFlags.asyncPathfinding,
            FeatureFlags.asyncBrainMoveTo,
            FeatureFlags.asyncBrainBehaviors,
            FeatureFlags.asyncThreadsConfigured,
            FeatureFlags.resolveWorkerThreads(),
            FeatureFlags.asyncMaxRadius,
            FeatureFlags.asyncMaxStaleTicks,
            FeatureFlags.asyncMaxSnapshotSections,
            FeatureFlags.asyncMaxPendingTasks,
            FeatureFlags.asyncVerifyAlways);
        if (FeatureFlags.asyncPathfinding) {
            LOGGER.info("[fasterentity] 异步寻路已启用：工作线程池 {} 线程；支持 Walk/Fly/Swim/Amphibious 原版寻路器与"
                + " Brain 行为（MoveToTargetSink / AcquirePoi / YieldJobSite）；其它 Brain 行为、非原版寻路器、世界边界附近、"
                + "大半径/大快照/满队列请求自动回退原版同步寻路", FeatureFlags.resolveWorkerThreads());
        } else {
            LOGGER.info("[fasterentity] 异步寻路关闭：全部寻路走原版同步实现；算法优化项仍按上方开关生效");
        }
        LOGGER.info("[fasterentity] 当前统计：{}", PathStats.summaryLine());
    }
}
