package com.lisheng.fasterentity.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link FeatureFlags#resolveWorkerThreads()} 自动线程数 clamp(核心数/2, 1, 16) 与手动配置解析测试。 */
class ThreadPoolConfigTest {

    @Test
    void autoThreadsClampTo1Through16() {
        int previous = FeatureFlags.asyncThreadsConfigured;
        try {
            FeatureFlags.asyncThreadsConfigured = 0;
            int expected = Math.max(1, Math.min(16, Runtime.getRuntime().availableProcessors() / 2));
            assertEquals(expected, FeatureFlags.resolveWorkerThreads());
            assertTrue(FeatureFlags.resolveWorkerThreads() >= 1 && FeatureFlags.resolveWorkerThreads() <= 16);
        } finally {
            FeatureFlags.asyncThreadsConfigured = previous;
        }
    }

    @Test
    void configuredThreadsOverrideAutoWithCap32() {
        int previous = FeatureFlags.asyncThreadsConfigured;
        try {
            FeatureFlags.asyncThreadsConfigured = 1;
            assertEquals(1, FeatureFlags.resolveWorkerThreads());
            FeatureFlags.asyncThreadsConfigured = 7;
            assertEquals(7, FeatureFlags.resolveWorkerThreads());
            FeatureFlags.asyncThreadsConfigured = 16;
            assertEquals(16, FeatureFlags.resolveWorkerThreads());
            FeatureFlags.asyncThreadsConfigured = 99;
            assertEquals(32, FeatureFlags.resolveWorkerThreads());
        } finally {
            FeatureFlags.asyncThreadsConfigured = previous;
        }
    }
}
