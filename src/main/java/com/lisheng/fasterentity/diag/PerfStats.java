package com.lisheng.fasterentity.diag;

import net.minecraft.server.MinecraftServer;

import java.util.Arrays;
import java.util.Locale;

/** Formats server tick stats using vanilla MinecraftServer.tickTimeArray (nanoseconds per tick, ring of 100). */
public final class PerfStats {

    private PerfStats() {
    }

    public static String summarize(MinecraftServer server) {
        long[] raw = server.tickTimeArray;
        double[] values = new double[raw.length];
        int n = 0;
        for (long v : raw) {
            if (v > 0L) {
                values[n++] = v / 1_000_000.0D;
            }
        }
        if (n == 0) {
            return "perf: no samples yet (tick=" + server.getTickCounter() + ")";
        }
        double[] sorted = Arrays.copyOf(values, n);
        Arrays.sort(sorted);
        double sum = 0.0D;
        for (int i = 0; i < n; i++) {
            sum += sorted[i];
        }
        double avg = sum / n;
        double p50 = sorted[(int) ((n - 1) * 0.50D)];
        double p95 = sorted[(int) ((n - 1) * 0.95D)];
        double max = sorted[n - 1];
        double tpsEst = avg <= 0 ? 20.0D : Math.min(20.0D, 1000.0D / avg);
        return String.format(Locale.ROOT, "tick=%d avg=%.3fms p50=%.3fms p95=%.3fms max=%.3fms tps_est=%.2f (n=%d)",
            server.getTickCounter(), avg, p50, p95, max, tpsEst, n);
    }
}
