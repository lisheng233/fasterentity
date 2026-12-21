package com.lisheng.fasterentity.config;

import net.minecraftforge.common.config.Configuration;

import java.io.File;

/** Forge 1.12.2 configuration (config/fasterentity.cfg). */
public final class FasterEntityConfig {

    public static Configuration config;

    public static boolean aiTaskOptimization = true;
    public static boolean entityQueryOptimization = true;
    public static boolean entityBroadphase = true;
    public static boolean collisionOptimization = true;
    public static boolean chunkLookupOptimization = true;
    public static boolean villageScanOptimization = true;
    public static boolean fastEntityData = true;
    public static boolean pathOptimization = true;
    public static boolean tickOptimization = true;
    public static boolean logStartupStatus = true;
    public static boolean verifyMode = false;

    private FasterEntityConfig() {
    }

    public static void load(File configDir) {
        if (config == null) {
            config = new Configuration(new File(configDir, "fasterentity.cfg"));
        }
        config.load();
        config.setCategoryComment("general", "FasterEntity 1.12.2 runtime switches (all default on)");
        aiTaskOptimization = config.getBoolean("aiTaskOptimization", "ai", true,
            "Cache EntityAITasks arrays/bitsets and avoid per-tick iterator allocations");
        entityQueryOptimization = config.getBoolean("entityQueryOptimization", "world", true,
            "Direct Chunk entity list scans without Guava iterators/filters");
        entityBroadphase = config.getBoolean("entityBroadphase", "world", true,
            "Per-chunk-section 2-block broadphase index for small entity queries");
        collisionOptimization = config.getBoolean("collisionOptimization", "world", true,
            "Fast World.getCollisionBoxes traversal for plain full blocks");
        chunkLookupOptimization = config.getBoolean("chunkLookupOptimization", "world", true,
            "Fast World.getBlockState / Chunk.getBlockState block lookup paths");
        villageScanOptimization = config.getBoolean("villageScanOptimization", "world", true,
            "Fast VillageCollection door scanning via direct chunk storage reads");
        fastEntityData = config.getBoolean("fastEntityData", "entity", true,
            "Skip EntityDataManager read-lock and use an id-indexed array for hot get/set");
        pathOptimization = config.getBoolean("pathOptimization", "ai", true,
            "Pathfinding fast paths: per-search block-state/node-type cache and hazard-block fast classification");
        tickOptimization = config.getBoolean("tickOptimization", "world", true,
            "World/Forge tick fast paths: skip empty entity removal list, cache dimension ID array, empty persistent-chunk iterable");
        logStartupStatus = config.getBoolean("logStartupStatus", "general", true,
            "Log effective flags once on startup");
        verifyMode = config.getBoolean("verifyMode", "debug", false,
            "Enable runtime verification of optimized code paths against vanilla results");
        if (config.hasChanged()) {
            config.save();
        }
    }

    public static File configFile() {
        return config != null ? config.getConfigFile() : new File("config/fasterentity.cfg");
    }
}
