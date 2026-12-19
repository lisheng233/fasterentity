package com.lisheng.fasterentity.async;

import com.lisheng.fasterentity.FasterEntity;
import com.lisheng.fasterentity.config.FeatureFlags;
import com.lisheng.fasterentity.diag.PathStats;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步寻路工作线程池：有界队列 + 背压（排队任务数超过上限时提交方回退主线程同步计算）。
 * 线程为守护线程、优先级略低于主线程，空闲 30 秒后自动回收。
 */
public final class AsyncPathExecutor {

    private static final Object LOCK = new Object();
    private static final int QUEUE_CAPACITY = 4096;
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);
    private static final AtomicInteger IN_FLIGHT = new AtomicInteger();
    private static final AtomicLong ERROR_LOGS = new AtomicLong();

    private static volatile ThreadPoolExecutor pool;
    private static int poolThreads = -1;

    private AsyncPathExecutor() {
    }

    private static ThreadPoolExecutor newPool(int threads) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
            threads, threads, 30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(QUEUE_CAPACITY),
            runnable -> {
                Thread thread = new Thread(runnable, "FasterEntity-Path-" + THREAD_SEQ.getAndIncrement());
                thread.setDaemon(true);
                thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static ThreadPoolExecutor ensurePool() {
        ThreadPoolExecutor current = pool;
        if (current != null && !current.isShutdown()) {
            return current;
        }
        synchronized (LOCK) {
            current = pool;
            int desired = FeatureFlags.resolveWorkerThreads();
            if (current == null || current.isShutdown() || poolThreads != desired) {
                ThreadPoolExecutor old = current;
                pool = newPool(desired);
                poolThreads = desired;
                if (old != null) {
                    old.shutdown();
                }
            }
            return pool;
        }
    }

    /** 配置重载后按新线程数重建线程池；旧线程池里已提交的任务继续跑完。 */
    public static void reconfigure() {
        synchronized (LOCK) {
            ThreadPoolExecutor old = pool;
            if (old == null || old.isShutdown()) {
                return;
            }
            int desired = FeatureFlags.resolveWorkerThreads();
            if (desired == poolThreads) {
                return;
            }
            pool = newPool(desired);
            poolThreads = desired;
            old.shutdown();
        }
    }

    /** 服务器停止时关闭线程池；下次提交会自动重建。 */
    public static void shutdown() {
        synchronized (LOCK) {
            ThreadPoolExecutor old = pool;
            pool = null;
            poolThreads = -1;
            if (old != null) {
                old.shutdown();
            }
        }
    }

    /**
     * 提交寻路任务。调用方保证在主线程；容量不足时返回 false（调用方回退同步寻路）。
     */
    public static boolean submit(AsyncPathRequest request, PathSnapshot snapshot, MobPathProfile profile,
                                 Node start, int maxVisitedNodes) {
        int queued = IN_FLIGHT.incrementAndGet();
        if (queued > FeatureFlags.asyncMaxPendingTasks) {
            IN_FLIGHT.decrementAndGet();
            return false;
        }
        ThreadPoolExecutor executor;
        try {
            executor = ensurePool();
            executor.execute(() -> runTask(request, snapshot, profile, start, maxVisitedNodes));
            return true;
        } catch (RejectedExecutionException | OutOfMemoryError e) {
            IN_FLIGHT.decrementAndGet();
            return false;
        }
    }

    private static void runTask(AsyncPathRequest request, PathSnapshot snapshot, MobPathProfile profile,
                                Node start, int maxVisitedNodes) {
        try {
            if (request.cancelled) {
                return;
            }
            long begin = System.nanoTime();
            Path result;
            try {
                FastPathFinder finder = new FastPathFinder(maxVisitedNodes);
                result = finder.findPath(snapshot, profile, start, request.targetPositions,
                    request.followRange, request.reachRange, request.maxVisitedMultiplier);
            } catch (Throwable t) {
                PathStats.workerExceptions.incrementAndGet();
                logWorkerError(t);
                result = null;
            }
            long elapsed = System.nanoTime() - begin;
            PathStats.recordCompute(elapsed);
            request.complete(result);
            if (request.done && !request.cancelled) {
                if (request.result != null) {
                    PathStats.completedPath.incrementAndGet();
                } else {
                    PathStats.completedNull.incrementAndGet();
                }
            }
        } finally {
            IN_FLIGHT.decrementAndGet();
        }
    }

    private static void logWorkerError(Throwable t) {
        long n = ERROR_LOGS.incrementAndGet();
        if (n <= 3 || n % 100 == 0) {
            FasterEntity.LOGGER.error("[fasterentity] 异步寻路任务异常（累计 {} 次，本次按无路径处理并回退可重试）", n, t);
        }
    }

    public static int inFlightTasks() {
        return Math.max(0, IN_FLIGHT.get());
    }

    @Nullable
    public static ThreadPoolExecutor poolOrNull() {
        return pool;
    }

    public static int workerThreads() {
        ThreadPoolExecutor current = pool;
        return current == null ? 0 : current.getPoolSize();
    }

    public static int activeWorkers() {
        ThreadPoolExecutor current = pool;
        return current == null ? 0 : current.getActiveCount();
    }

    public static int queueSize() {
        ThreadPoolExecutor current = pool;
        return current == null ? 0 : current.getQueue().size();
    }
}
