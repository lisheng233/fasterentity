package com.lisheng.fasterentity.diag;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步寻路与校验计数器（全部无锁原子类型，只在统计/命令时读取）。
 */
public final class PathStats {

    private PathStats() {
    }

    // ---- 异步请求生命周期 ----
    public static final AtomicLong submitted = new AtomicLong();
    public static final AtomicLong completedPath = new AtomicLong();
    public static final AtomicLong completedNull = new AtomicLong();
    public static final AtomicLong workerExceptions = new AtomicLong();

    public static final AtomicLong superseded = new AtomicLong();
    public static final AtomicLong cancelledByStop = new AtomicLong();
    public static final AtomicLong autoApplied = new AtomicLong();
    public static final AtomicLong consumedExact = new AtomicLong();
    public static final AtomicLong consumedStale = new AtomicLong();

    // ---- 回退同步寻路原因 ----
    public static final AtomicLong fallbackNonVanilla = new AtomicLong();
    public static final AtomicLong fallbackBrainMob = new AtomicLong();
    /** 同一导航上已被其它 Brain 行为挂起请求占用（不抢占，回退同步）。 */
    public static final AtomicLong fallbackBrainBusy = new AtomicLong();
    public static final AtomicLong fallbackNotServerThread = new AtomicLong();
    public static final AtomicLong fallbackRadius = new AtomicLong();
    public static final AtomicLong fallbackBorder = new AtomicLong();
    public static final AtomicLong fallbackSections = new AtomicLong();
    public static final AtomicLong fallbackQueue = new AtomicLong();
    public static final AtomicLong fallbackOther = new AtomicLong();

    // ---- 快照/计算耗时 ----
    public static final AtomicLong snapshotNanos = new AtomicLong();
    public static final AtomicLong snapshotSections = new AtomicLong();
    public static final AtomicLong snapshotRequests = new AtomicLong();
    public static final AtomicLong computeNanos = new AtomicLong();
    public static final AtomicLong computeCount = new AtomicLong();
    public static final AtomicLong computeMaxNanos = new AtomicLong();

    // ---- 其它已适配 Brain 行为的异步请求数 ----
    public static final AtomicLong brainAcquirePoiAsync = new AtomicLong();
    public static final AtomicLong brainYieldJobSiteAsync = new AtomicLong();

    // ---- 按寻路器分类的异步提交数 ----
    public static final AtomicLong asyncWalk = new AtomicLong();
    public static final AtomicLong asyncFly = new AtomicLong();
    public static final AtomicLong asyncSwim = new AtomicLong();
    public static final AtomicLong asyncAmphibious = new AtomicLong();

    // ---- 校验模式 ----
    public static final AtomicLong verifyChecked = new AtomicLong();
    public static final AtomicLong verifyMismatches = new AtomicLong();
    public static final AtomicInteger verifyRemaining = new AtomicInteger();
    public static final AtomicInteger verifyLogBudget = new AtomicInteger(6);

    public static void recordCompute(long nanos) {
        computeNanos.addAndGet(nanos);
        computeCount.incrementAndGet();
        computeMaxNanos.accumulateAndGet(nanos, Math::max);
    }

    public static double avgSnapshotMicros() {
        long n = snapshotRequests.get();
        return n == 0 ? 0.0D : (double) snapshotNanos.get() / (double) n / 1000.0D;
    }

    public static double avgComputeMicros() {
        long n = computeCount.get();
        return n == 0 ? 0.0D : (double) computeNanos.get() / (double) n / 1000.0D;
    }

    public static double maxComputeMicros() {
        return (double) computeMaxNanos.get() / 1000.0D;
    }

    /** 单行摘要，日志与命令共用。 */
    public static String summaryLine() {
        return String.format(Locale.ROOT,
            "async{submitted=%d, path=%d, null=%d, autoApplied=%d, consumedExact=%d, consumedStale=%d, superseded=%d, cancelled=%d, workerErrors=%d}"
                + " fallback{nonVanilla=%d, brainMob=%d, brainBusy=%d, offThread=%d, radius=%d, border=%d, sections=%d, queue=%d, other=%d}"
                + " brainBehavior{acquirePoi=%d, yieldJobSite=%d}"
                + " timing{avgSnapshot=%.1fus, avgCompute=%.1fus, maxCompute=%.1fus, avgSections=%.1f}"
                + " verify{checked=%d, mismatches=%d}",
            submitted.get(), completedPath.get(), completedNull.get(), autoApplied.get(),
            consumedExact.get(), consumedStale.get(), superseded.get(), cancelledByStop.get(), workerExceptions.get(),
            fallbackNonVanilla.get(), fallbackBrainMob.get(), fallbackBrainBusy.get(), fallbackNotServerThread.get(),
            fallbackRadius.get(), fallbackBorder.get(), fallbackSections.get(), fallbackQueue.get(), fallbackOther.get(),
            brainAcquirePoiAsync.get(), brainYieldJobSiteAsync.get(),
            avgSnapshotMicros(), avgComputeMicros(), maxComputeMicros(),
            snapshotRequests.get() == 0 ? 0.0D : (double) snapshotSections.get() / (double) snapshotRequests.get(),
            verifyChecked.get(), verifyMismatches.get());
    }

    public static void reset() {
        submitted.set(0);
        completedPath.set(0);
        completedNull.set(0);
        workerExceptions.set(0);
        superseded.set(0);
        cancelledByStop.set(0);
        autoApplied.set(0);
        consumedExact.set(0);
        consumedStale.set(0);
        fallbackNonVanilla.set(0);
        fallbackBrainMob.set(0);
        fallbackBrainBusy.set(0);
        brainAcquirePoiAsync.set(0);
        brainYieldJobSiteAsync.set(0);
        asyncWalk.set(0);
        asyncFly.set(0);
        asyncSwim.set(0);
        asyncAmphibious.set(0);
        fallbackNotServerThread.set(0);
        fallbackRadius.set(0);
        fallbackBorder.set(0);
        fallbackSections.set(0);
        fallbackQueue.set(0);
        fallbackOther.set(0);
        snapshotNanos.set(0);
        snapshotSections.set(0);
        snapshotRequests.set(0);
        computeNanos.set(0);
        computeCount.set(0);
        computeMaxNanos.set(0);
        verifyChecked.set(0);
        verifyMismatches.set(0);
        verifyLogBudget.set(6);
    }
}
