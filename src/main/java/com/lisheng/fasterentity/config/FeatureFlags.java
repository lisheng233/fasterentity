package com.lisheng.fasterentity.config;

import com.lisheng.fasterentity.async.AsyncPathExecutor;

/**
 * 运行期生效开关（volatile，供 Mixin 热路径无锁读取）。
 *
 * <p>启动/配置重载时由 {@link #applyConfig()} 从 {@link FasterEntityConfig} 同步；
 * 命令 {@code /fasterentity toggle ...} 可以直接修改这些值做 A/B 对比，重启或重载配置后恢复为配置文件的值。
 */
public final class FeatureFlags {

    public static volatile boolean logStartupStatus = true;

    public static volatile boolean goalSelectorOptimization = true;
    public static volatile boolean brainOptimization = true;
    public static volatile boolean fastEntityDataAccess = true;
    public static volatile boolean fastEntityLookup = true;
    public static volatile boolean fastEntityBroadphase = true;
    public static volatile boolean fastChunkLookup = true;
    public static volatile boolean fastEntityBlockCache = true;
    public static volatile boolean fastBlockCollisions = true;
    public static volatile boolean fastBlockRaycast = true;
    public static volatile boolean fastFluidCheck = true;
    public static volatile boolean fastLadderCheck = true;
    public static volatile boolean fastUnobservedTracking = true;
    public static volatile int lineOfSightCacheTicks = 1;

    public static volatile boolean asyncPathfinding = true;
    public static volatile boolean asyncBrainMoveTo = true;
    public static volatile boolean asyncBrainBehaviors = true;
    public static volatile int asyncThreadsConfigured = 0;
    public static volatile int asyncMaxRadius = 64;
    public static volatile int asyncMaxStaleTicks = 40;
    public static volatile int asyncMaxPendingTasks = 512;
    public static volatile int asyncMaxSnapshotSections = 256;
    public static volatile boolean asyncVerifyAlways = false;

    private FeatureFlags() {
    }

    /** 把配置文件的值同步到运行期开关，并按新配置调整线程池。 */
    public static void applyConfig() {
        logStartupStatus = FasterEntityConfig.logStartupStatus();

        goalSelectorOptimization = FasterEntityConfig.goalSelectorOptimization();
        brainOptimization = FasterEntityConfig.brainOptimization();
        fastEntityDataAccess = FasterEntityConfig.fastEntityDataAccess();
        fastEntityLookup = FasterEntityConfig.fastEntityLookup();
        fastEntityBroadphase = FasterEntityConfig.fastEntityBroadphase();
        fastChunkLookup = FasterEntityConfig.fastChunkLookup();
        fastEntityBlockCache = FasterEntityConfig.fastEntityBlockCache();
        fastBlockCollisions = FasterEntityConfig.fastBlockCollisions();
        fastBlockRaycast = FasterEntityConfig.fastBlockRaycast();
        fastFluidCheck = FasterEntityConfig.fastFluidCheck();
        fastLadderCheck = FasterEntityConfig.fastLadderCheck();
        fastUnobservedTracking = FasterEntityConfig.fastUnobservedTracking();
        lineOfSightCacheTicks = FasterEntityConfig.lineOfSightCacheTicks();

        asyncPathfinding = FasterEntityConfig.asyncPathfinding();
        asyncBrainMoveTo = FasterEntityConfig.asyncBrainMoveTo();
        asyncBrainBehaviors = FasterEntityConfig.asyncBrainBehaviors();
        asyncThreadsConfigured = FasterEntityConfig.asyncThreads();
        asyncMaxRadius = FasterEntityConfig.asyncMaxRadius();
        asyncMaxStaleTicks = FasterEntityConfig.asyncMaxStaleTicks();
        asyncMaxPendingTasks = FasterEntityConfig.asyncMaxPendingTasks();
        asyncMaxSnapshotSections = FasterEntityConfig.asyncMaxSnapshotSections();
        asyncVerifyAlways = FasterEntityConfig.asyncVerify();

        AsyncPathExecutor.reconfigure();
    }

    public static int resolveWorkerThreads() {
        int configured = asyncThreadsConfigured;
        if (configured > 0) {
            return Math.min(configured, 32);
        }
        int auto = Math.max(1, Math.min(16, Runtime.getRuntime().availableProcessors() / 2));
        return auto;
    }

    public static int effectiveLosCacheTicks() {
        int v = lineOfSightCacheTicks;
        return v < 1 ? 1 : Math.min(v, 20);
    }
}
