package com.lisheng.fasterentity.ai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EntityDistanceSorter} 的纯排序内核测试（不涉及 Minecraft 实体类）：
 * 验证插入排序（n ≤ 64）与 LSD 基数排序（n > 64）与稳定的 {@code Comparator.comparingLong} 参考实现完全一致，
 * 包括重复键的原始顺序保持、全等键早退、多字节差异与偶数趟拷贝回写。
 */
class EntityDistanceSorterTest {

    private static long[] keysOf(double... values) {
        long[] keys = new long[values.length];
        for (int i = 0; i < values.length; i++) {
            keys[i] = Double.doubleToLongBits(values[i]);
        }
        return keys;
    }

    private static Object[] items(int n) {
        Object[] items = new Object[n];
        for (int i = 0; i < n; i++) {
            items[i] = "e" + i;
        }
        return items;
    }

    /** 参考实现：稳定排序索引，按 keys 升序（keys 全部来自非负 double 的位模式）。 */
    private static Object[] reference(long[] keys) {
        int n = keys.length;
        List<Integer> order = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingLong(i -> keys[i]));
        Object[] out = new Object[n];
        for (int i = 0; i < n; i++) {
            out[i] = "e" + order.get(i);
        }
        return out;
    }

    private static void assertSortedNonDecreasing(long[] keys, int n) {
        for (int i = 1; i < n; i++) {
            assertTrue(keys[i - 1] <= keys[i], "keys not sorted at " + i);
        }
    }

    @Test
    void insertionSortEmptyAndSingle() {
        Object[] items = items(1);
        long[] keys = keysOf(4.2);
        Object[] before = items.clone();
        long[] keysBefore = keys.clone();
        EntityDistanceSorter.insertionSort(items, keys, 0, 0);
        assertArrayEquals(before, items);
        assertArrayEquals(keysBefore, keys);
        EntityDistanceSorter.insertionSort(items, keys, 0, 1);
        assertArrayEquals(before, items);
        assertArrayEquals(keysBefore, keys);
    }

    @Test
    void insertionSortPreservesOrderOfEqualKeys() {
        long[] keys = keysOf(5.0, 1.0, 5.0, 3.0, 1.0, 5.0);
        Object[] expected = reference(keys);
        Object[] items = items(keys.length);
        EntityDistanceSorter.insertionSort(items, keys, 0, keys.length);
        assertArrayEquals(expected, items);
        assertArrayEquals(keysOf(1.0, 1.0, 3.0, 5.0, 5.0, 5.0), keys);
    }

    @Test
    void insertionSortMatchesStableReferenceOnRandomInputs() {
        Random rng = new Random(20261220L);
        for (int n : new int[]{2, 3, 16, 17, 33, 64}) {
            for (int trial = 0; trial < 20; trial++) {
                // 大量并列键 + 少量不同键，专门压稳定性
                double[] values = new double[n];
                for (int i = 0; i < n; i++) {
                    values[i] = rng.nextInt(8);
                }
                long[] keys = keysOf(values);
                Object[] expected = reference(keys);
                Object[] items = items(n);
                EntityDistanceSorter.insertionSort(items, keys, 0, n);
                assertArrayEquals(expected, items, "n=" + n + " trial=" + trial);
                assertSortedNonDecreasing(keys, n);
            }
        }
    }

    @Test
    void radixSortEmptyAndSingleAndAllEqual() {
        int[] counts = new int[256];
        // n = 0 / 1：radixSort 约定由调用方只对 n > 64 调用，但内核本身也应安全
        Object[] one = items(1);
        long[] oneKeys = keysOf(9.0);
        EntityDistanceSorter.radixSort(one, oneKeys, new Object[1], new long[1], 1, counts);
        assertArrayEquals(new Object[]{"e0"}, one);

        // 全等键：diff == 0 早退，顺序与键数组原样保留
        int n = 80;
        long[] keys = new long[n];
        for (int i = 0; i < n; i++) {
            keys[i] = Double.doubleToLongBits(12.5);
        }
        Object[] items = items(n);
        Object[] expected = items.clone();
        long[] keysBefore = keys.clone();
        EntityDistanceSorter.radixSort(items, keys, new Object[n], new long[n], n, counts);
        assertArrayEquals(expected, items);
        assertArrayEquals(keysBefore, keys);
    }

    @Test
    void radixSortPreservesOrderOfEqualKeys() {
        int n = 65;
        double[] values = new double[n];
        for (int i = 0; i < n; i++) {
            values[i] = i % 5 == 0 ? 3.0 : i % 7 == 0 ? 1.0 : (i % 11) * 2.5;
        }
        long[] keys = keysOf(values);
        Object[] expected = reference(keys);
        Object[] items = items(n);
        EntityDistanceSorter.radixSort(items, keys, new Object[n], new long[n], n, new int[256]);
        assertArrayEquals(expected, items);
    }

    @Test
    void radixSortMatchesStableReferenceOnRandomNonNegativeDoubles() {
        Random rng = new Random(20261221L);
        for (int n : new int[]{65, 66, 100, 257, 1000, 2049}) {
            for (int trial = 0; trial < 10; trial++) {
                double[] values = new double[n];
                for (int i = 0; i < n; i++) {
                    int mode = rng.nextInt(10);
                    if (mode == 0) {
                        values[i] = 0.0D;
                    } else if (mode == 1) {
                        values[i] = Double.POSITIVE_INFINITY;
                    } else if (mode == 2) {
                        values[i] = Double.MIN_VALUE;
                    } else if (mode < 5) {
                        // 重复值
                        values[i] = rng.nextInt(16) / 4.0D;
                    } else {
                        values[i] = rng.nextDouble() * Math.pow(2.0D, rng.nextInt(30));
                    }
                }
                long[] keys = keysOf(values);
                Object[] expected = reference(keys.clone());
                Object[] items = items(n);
                EntityDistanceSorter.radixSort(items, keys, new Object[n], new long[n], n, new int[256]);
                assertArrayEquals(expected, items, "n=" + n + " trial=" + trial);
            }
        }
    }

    @Test
    void radixSortLeavesTrailingCapacityUntouched() {
        int n = 70;
        int cap = 100;
        double[] values = new double[n];
        Random rng = new Random(7L);
        for (int i = 0; i < n; i++) {
            values[i] = rng.nextInt(20);
        }
        long[] keys = keysOf(values);
        Object[] expected = reference(keys.clone());
        Object[] items = new Object[cap];
        for (int i = 0; i < n; i++) {
            items[i] = "e" + i;
        }
        for (int i = n; i < cap; i++) {
            items[i] = "slot" + i;
        }
        Object[] temp = new Object[cap];
        long[] tempKeys = new long[cap];
        EntityDistanceSorter.radixSort(items, keys, temp, tempKeys, n, new int[256]);
        for (int i = 0; i < n; i++) {
            assertEquals(expected[i], items[i]);
        }
        for (int i = n; i < cap; i++) {
            assertEquals("slot" + i, items[i], "slot beyond n modified");
        }
    }
}
