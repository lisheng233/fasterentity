package com.lisheng.fasterentity.config;

/** Runtime feature switches (volatile so mixin hot paths can read them without locks). */
public final class FeatureFlags {

    public static volatile boolean aiTaskOptimization = true;
    public static volatile boolean entityQueryOptimization = true;
    public static volatile boolean entityBroadphase = true;
    public static volatile boolean collisionOptimization = true;
    public static volatile boolean chunkLookupOptimization = true;
    public static volatile boolean villageScanOptimization = true;
    public static volatile boolean fastEntityData = true;
    public static volatile boolean pathOptimization = true;
    public static volatile boolean tickOptimization = true;
    public static volatile boolean logStartupStatus = true;
    public static volatile boolean verifyMode = false;

    private FeatureFlags() {
    }

    public static void applyConfig() {
        aiTaskOptimization = FasterEntityConfig.aiTaskOptimization;
        entityQueryOptimization = FasterEntityConfig.entityQueryOptimization;
        entityBroadphase = FasterEntityConfig.entityBroadphase;
        collisionOptimization = FasterEntityConfig.collisionOptimization;
        chunkLookupOptimization = FasterEntityConfig.chunkLookupOptimization;
        villageScanOptimization = FasterEntityConfig.villageScanOptimization;
        fastEntityData = FasterEntityConfig.fastEntityData;
        pathOptimization = FasterEntityConfig.pathOptimization;
        tickOptimization = FasterEntityConfig.tickOptimization;
        logStartupStatus = FasterEntityConfig.logStartupStatus;
        verifyMode = FasterEntityConfig.verifyMode;
    }

    public static void resetToConfig() {
        applyConfig();
    }

    public static String describe() {
        return "aiTasks=" + aiTaskOptimization
            + " entityQuery=" + entityQueryOptimization
            + " broadphase=" + entityBroadphase
            + " collision=" + collisionOptimization
            + " chunkLookup=" + chunkLookupOptimization
            + " villageScan=" + villageScanOptimization
            + " entityData=" + fastEntityData
            + " pathOpt=" + pathOptimization
            + " tickOpt=" + tickOptimization
            + " verify=" + verifyMode;
    }
}
