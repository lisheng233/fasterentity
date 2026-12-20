package com.lisheng.fasterentity.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link BroadphaseScratch} 扩容行为测试：几何扩容、数据保留、不缩容。 */
class BroadphaseScratchTest {

    @Test
    void initialCapacityAndNoOpWhenEnough() {
        BroadphaseScratch scratch = new BroadphaseScratch();
        assertEquals(32, scratch.entities.length);
        assertEquals(32, scratch.orders.length);

        for (int i = 0; i < 32; i++) {
            scratch.entities[i] = "e" + i;
            scratch.orders[i] = i * 3L;
        }
        Object[] beforeEntities = scratch.entities;
        long[] beforeOrders = scratch.orders;

        scratch.ensureCapacity(1);
        scratch.ensureCapacity(32);
        assertSame(beforeEntities, scratch.entities);
        assertSame(beforeOrders, scratch.orders);
    }

    @Test
    void growsGeometricallyAndPreservesData() {
        BroadphaseScratch scratch = new BroadphaseScratch();
        for (int i = 0; i < 32; i++) {
            scratch.entities[i] = "e" + i;
            scratch.orders[i] = i;
        }

        scratch.ensureCapacity(33);
        assertEquals(64, scratch.entities.length);
        assertEquals(64, scratch.orders.length);
        for (int i = 0; i < 32; i++) {
            assertEquals("e" + i, scratch.entities[i]);
            assertEquals(i, scratch.orders[i]);
        }

        for (int i = 0; i < 64; i++) {
            scratch.entities[i] = "f" + i;
            scratch.orders[i] = 1000L + i;
        }
        scratch.ensureCapacity(100);
        assertEquals(128, scratch.entities.length);
        assertEquals(128, scratch.orders.length);
        for (int i = 0; i < 64; i++) {
            assertEquals("f" + i, scratch.entities[i]);
            assertEquals(1000L + i, scratch.orders[i]);
        }
        assertNull(scratch.entities[64]);

        // 再次请求更小容量不应缩容
        scratch.ensureCapacity(65);
        assertEquals(128, scratch.entities.length);
        assertEquals(128, scratch.orders.length);
    }

    @Test
    void largeCapacityGrowthCoversExactBoundaries() {
        BroadphaseScratch scratch = new BroadphaseScratch();
        scratch.ensureCapacity(513);
        assertEquals(1024, scratch.entities.length);
        assertEquals(1024, scratch.orders.length);
        scratch.entities[512] = "last";
        scratch.orders[512] = 512L;
        scratch.ensureCapacity(1024);
        assertEquals(1024, scratch.entities.length);
        assertEquals("last", scratch.entities[512]);
        assertEquals(512L, scratch.orders[512]);
    }
}
