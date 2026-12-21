package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.FasterEntity;

import java.util.concurrent.atomic.AtomicLong;

/** 诊断：-Dfasterentity.brainVerify=true 时每 tick 对比运行中行为位图与全表扫描结果。 */
public final class BrainOptDiag {

    public static final boolean VERIFY = Boolean.getBoolean("fasterentity.brainVerify");
    public static final boolean CONDITION_VERIFY = Boolean.getBoolean("fasterentity.behaviorVerify");
    /** -Dfasterentity.sensorVerify=true：对比 NearestLivingEntitySensor 直接区块段扫描与原版查询结果（含顺序）。 */
    public static final boolean SENSOR_VERIFY = Boolean.getBoolean("fasterentity.sensorVerify");
    /** -Dfasterentity.itemSensorVerify=true：对比 NearestItemSensor 优化实现与原版排序/过滤结果。 */
    public static final boolean ITEM_SENSOR_VERIFY = Boolean.getBoolean("fasterentity.itemSensorVerify");
    private static final AtomicLong CHECKS = new AtomicLong();
    private static final AtomicLong MISMATCHES = new AtomicLong();
    private static final AtomicLong LOGS = new AtomicLong();
    private static final AtomicLong CONDITION_CHECKS = new AtomicLong();
    private static final AtomicLong CONDITION_MISMATCHES = new AtomicLong();
    private static final AtomicLong CONDITION_LOGS = new AtomicLong();
    private static final AtomicLong SENSOR_CHECKS = new AtomicLong();
    private static final AtomicLong SENSOR_MISMATCHES = new AtomicLong();
    private static final AtomicLong SENSOR_LOGS = new AtomicLong();
    private static final AtomicLong ITEM_SENSOR_CHECKS = new AtomicLong();
    private static final AtomicLong ITEM_SENSOR_MISMATCHES = new AtomicLong();
    private static final AtomicLong ITEM_SENSOR_LOGS = new AtomicLong();

    private BrainOptDiag() {
    }

    public static void recordItemSensor(boolean ok, String detail) {
        if (!ITEM_SENSOR_VERIFY) {
            return;
        }
        long checks = ITEM_SENSOR_CHECKS.incrementAndGet();
        if (!ok) {
            long mismatches = ITEM_SENSOR_MISMATCHES.incrementAndGet();
            if (ITEM_SENSOR_LOGS.getAndIncrement() < 5L) {
                FasterEntity.LOGGER.error("[fasterentity] 物品传感器校验不一致: {} (checks={}, mismatches={})", detail, checks, mismatches);
            }
        } else if (checks == 1L || checks % 10000L == 0L) {
            FasterEntity.LOGGER.info("[fasterentity] 物品传感器校验中: checks={}, mismatches={}", checks, ITEM_SENSOR_MISMATCHES.get());
        }
    }

    public static void recordSensor(boolean ok, String detail) {
        if (!SENSOR_VERIFY) {
            return;
        }
        long checks = SENSOR_CHECKS.incrementAndGet();
        if (!ok) {
            long mismatches = SENSOR_MISMATCHES.incrementAndGet();
            if (SENSOR_LOGS.getAndIncrement() < 5L) {
                FasterEntity.LOGGER.error("[fasterentity] 传感器查询校验不一致: {} (checks={}, mismatches={})", detail, checks, mismatches);
            }
        } else if (checks == 1L || checks % 10000L == 0L) {
            FasterEntity.LOGGER.info("[fasterentity] 传感器查询校验中: checks={}, mismatches={}", checks, SENSOR_MISMATCHES.get());
        }
    }

    public static void recordCondition(boolean ok, String detail) {
        if (!CONDITION_VERIFY) {
            return;
        }
        long checks = CONDITION_CHECKS.incrementAndGet();
        if (!ok) {
            long mismatches = CONDITION_MISMATCHES.incrementAndGet();
            if (CONDITION_LOGS.getAndIncrement() < 5L) {
                FasterEntity.LOGGER.error("[fasterentity] 行为记忆条件缓存校验不一致: {} (checks={}, mismatches={})", detail, checks, mismatches);
            }
        } else if (checks % 200000L == 0L) {
            FasterEntity.LOGGER.info("[fasterentity] 行为记忆条件缓存校验中: checks={}, mismatches={}", checks, CONDITION_MISMATCHES.get());
        }
    }

    public static void record(boolean ok, String detail) {
        if (!VERIFY) {
            return;
        }
        long checks = CHECKS.incrementAndGet();
        if (!ok) {
            long mismatches = MISMATCHES.incrementAndGet();
            if (LOGS.getAndIncrement() < 5L) {
                FasterEntity.LOGGER.error("[fasterentity] Brain 运行位图校验不一致: {} (checks={}, mismatches={})", detail, checks, mismatches);
            }
        } else if (checks % 200000L == 0L) {
            FasterEntity.LOGGER.info("[fasterentity] Brain 运行位图校验中: checks={}, mismatches={}", checks, MISMATCHES.get());
        }
    }
}
