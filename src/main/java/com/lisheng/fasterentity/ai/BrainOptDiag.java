package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.FasterAi;

import java.util.concurrent.atomic.AtomicLong;

/** 诊断：-Dfasterai.brainVerify=true 时每 tick 对比运行中行为位图与全表扫描结果。 */
public final class BrainOptDiag {

    public static final boolean VERIFY = Boolean.getBoolean("fasterai.brainVerify");
    public static final boolean CONDITION_VERIFY = Boolean.getBoolean("fasterai.behaviorVerify");
    private static final AtomicLong CHECKS = new AtomicLong();
    private static final AtomicLong MISMATCHES = new AtomicLong();
    private static final AtomicLong LOGS = new AtomicLong();
    private static final AtomicLong CONDITION_CHECKS = new AtomicLong();
    private static final AtomicLong CONDITION_MISMATCHES = new AtomicLong();
    private static final AtomicLong CONDITION_LOGS = new AtomicLong();

    private BrainOptDiag() {
    }

    public static void recordCondition(boolean ok, String detail) {
        if (!CONDITION_VERIFY) {
            return;
        }
        long checks = CONDITION_CHECKS.incrementAndGet();
        if (!ok) {
            long mismatches = CONDITION_MISMATCHES.incrementAndGet();
            if (CONDITION_LOGS.getAndIncrement() < 5L) {
                FasterAi.LOGGER.error("[fasterai] 行为记忆条件缓存校验不一致: {} (checks={}, mismatches={})", detail, checks, mismatches);
            }
        } else if (checks % 200000L == 0L) {
            FasterAi.LOGGER.info("[fasterai] 行为记忆条件缓存校验中: checks={}, mismatches={}", checks, CONDITION_MISMATCHES.get());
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
                FasterAi.LOGGER.error("[fasterai] Brain 运行位图校验不一致: {} (checks={}, mismatches={})", detail, checks, mismatches);
            }
        } else if (checks % 200000L == 0L) {
            FasterAi.LOGGER.info("[fasterai] Brain 运行位图校验中: checks={}, mismatches={}", checks, MISMATCHES.get());
        }
    }
}
