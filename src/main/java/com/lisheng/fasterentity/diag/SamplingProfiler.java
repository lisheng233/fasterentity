package com.lisheng.fasterentity.diag;

import com.lisheng.fasterentity.FasterEntity;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight dev-only sampling profiler for the server thread: a daemon thread periodically snapshots the
 * server thread's Java stack and logs the hottest self frames. Used for 1.12.2 profiling (spark does not
 * support 1.12.2 on Modrinth). Not a gameplay feature.
 */
public final class SamplingProfiler {

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private SamplingProfiler() {
    }

    public static boolean start(MinecraftServer server, int seconds) {
        if (!RUNNING.compareAndSet(false, true)) {
            return false;
        }
        final Thread target = server.getServerThread() != null ? server.getServerThread() : Thread.currentThread();
        final int durationMs = Math.max(1, Math.min(120, seconds)) * 1000;
        Thread sampler = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    sampleLoop(target, durationMs);
                } catch (Throwable t) {
                    FasterEntity.LOGGER.error("[fasterentity] sampler crashed", t);
                } finally {
                    RUNNING.set(false);
                }
            }
        }, "FasterEntity-Sampler");
        sampler.setDaemon(true);
        sampler.start();
        return true;
    }

    private static void sampleLoop(Thread target, int durationMs) {
        Map<String, Integer> self = new HashMap<String, Integer>();
        Map<String, Integer> traces = new HashMap<String, Integer>();
        int samples = 0;
        long deadline = System.nanoTime() + durationMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            StackTraceElement[] stack = target.getStackTrace();
            if (stack.length > 0) {
                StackTraceElement top = stack[0];
                String key = top.getClassName() + "." + top.getMethodName();
                Integer old = self.get(key);
                self.put(key, old == null ? 1 : old + 1);
                StringBuilder sb = new StringBuilder(256);
                int depth = Math.min(stack.length, 7);
                for (int i = 0; i < depth; i++) {
                    if (i > 0) {
                        sb.append(" <- ");
                    }
                    StackTraceElement e = stack[i];
                    sb.append(e.getClassName()).append('.').append(e.getMethodName());
                }
                String traceKey = sb.toString();
                Integer told = traces.get(traceKey);
                traces.put(traceKey, told == null ? 1 : told + 1);
                samples++;
            }
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<Map.Entry<String, Integer>>(self.entrySet());
        java.util.Comparator<Map.Entry<String, Integer>> byCount = new java.util.Comparator<Map.Entry<String, Integer>>() {
            @Override
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                return Integer.compare(b.getValue(), a.getValue());
            }
        };
        entries.sort(byCount);
        FasterEntity.LOGGER.info("[fasterentity] sampler finished: samples={} duration={}s", samples, durationMs / 1000);
        int shown = 0;
        for (Map.Entry<String, Integer> e : entries) {
            if (shown++ >= 45) {
                break;
            }
            FasterEntity.LOGGER.info("[fasterentity] SAMPLE " + String.format(java.util.Locale.ROOT, "%5.2f%% %5d  %s",
                (double) e.getValue() * 100.0D / Math.max(1, samples), e.getValue(), e.getKey()));
        }
        List<Map.Entry<String, Integer>> traceEntries = new ArrayList<Map.Entry<String, Integer>>(traces.entrySet());
        traceEntries.sort(byCount);
        shown = 0;
        for (Map.Entry<String, Integer> e : traceEntries) {
            if (shown++ >= 30) {
                break;
            }
            FasterEntity.LOGGER.info("[fasterentity] TRACE " + String.format(java.util.Locale.ROOT, "%5.2f%% %5d  %s",
                (double) e.getValue() * 100.0D / Math.max(1, samples), e.getValue(), e.getKey()));
        }
    }
}
