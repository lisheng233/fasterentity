package com.lisheng.fasterentity.ai;

import net.minecraft.world.entity.Entity;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 按到原点的距离平方对实体列表做稳定排序（Brain 传感器用）。
 *
 * <p>原版 {@code list.sort(Comparator.comparingDouble(origin::distanceToSqr))} 每次比较都会调用一次
 * {@code distanceToSqr}，n 个实体约需 n·log n 次距离计算；这里先一次性算出 n 个距离平方并转成
 * 非负 double 的原始位模式（long，按有符号 long 比较等价于 Double.compare 对非负数的顺序），
 * 再对 n &gt; 64 使用稳定的 LSD 基数排序（8 位一趟，仅对存在差异的字节执行，跳过全同字节），
 * 对 n ≤ 64 使用稳定插入排序；小列表（n≤16）直接用原版排序。结果与 {@code List.sort} 完全一致
 * （含等距时的原顺序）。
 */
public final class EntityDistanceSorter {

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);
    private static final int INSERTION_THRESHOLD = 64;

    private EntityDistanceSorter() {
    }

    public static <T extends Entity> void sortByDistanceSquared(List<T> list, Entity origin) {
        int n = list.size();
        if (n <= 1) {
            return;
        }
        if (n <= 16) {
            list.sort(Comparator.comparingDouble(origin::distanceToSqr));
            return;
        }

        Scratch scratch = SCRATCH.get();
        scratch.ensureCapacity(n);
        Object[] entities = scratch.entities;
        long[] keys = scratch.keys;
        for (int i = 0; i < n; i++) {
            T entity = list.get(i);
            entities[i] = entity;
            // distanceToSqr 恒为非负（平方和）；非负 double 的原始位模式升序 == 数值升序
            keys[i] = Double.doubleToLongBits(origin.distanceToSqr(entity));
        }

        if (n <= INSERTION_THRESHOLD) {
            insertionSort(entities, keys, 0, n);
        } else {
            radixSort(entities, keys, scratch.tempEntities, scratch.tempKeys, n, scratch.counts);
        }

        for (int i = 0; i < n; i++) {
            @SuppressWarnings("unchecked")
            T typed = (T) entities[i];
            list.set(i, typed);
        }
    }

    /** 包内可见：供单元测试直接验证稳定插入排序。 */
    static void insertionSort(Object[] entities, long[] keys, int lo, int hi) {
        for (int i = lo + 1; i < hi; i++) {
            Object entity = entities[i];
            long key = keys[i];
            int j = i - 1;
            while (j >= lo && keys[j] > key) {
                entities[j + 1] = entities[j];
                keys[j + 1] = keys[j];
                j--;
            }
            entities[j + 1] = entity;
            keys[j + 1] = key;
        }
    }

    /**
     * 稳定的 LSD 基数排序（8 位一趟）。先计算所有键相对首键的差异位，全同字节直接跳过，
     * 每趟按原顺序计数分配保证稳定性；排序结束若结果在 temp 数组则拷回 entities。
     * 包内可见：供单元测试直接验证稳定基数排序。
     */
    static void radixSort(Object[] entities, long[] keys, Object[] tempEntities, long[] tempKeys,
                          int n, int[] counts) {
        long diff = 0L;
        long first = keys[0];
        for (int i = 1; i < n; i++) {
            diff |= keys[i] ^ first;
        }
        if (diff == 0L) {
            return;
        }
        Object[] srcE = entities;
        Object[] dstE = tempEntities;
        long[] srcK = keys;
        long[] dstK = tempKeys;
        for (int shift = 0; shift < 64; shift += 8) {
            if (((diff >>> shift) & 0xFFL) == 0L) {
                continue;
            }
            Arrays.fill(counts, 0);
            for (int i = 0; i < n; i++) {
                counts[(int) ((srcK[i] >>> shift) & 0xFFL)]++;
            }
            int sum = 0;
            for (int b = 0; b < 256; b++) {
                int c = counts[b];
                counts[b] = sum;
                sum += c;
            }
            for (int i = 0; i < n; i++) {
                long key = srcK[i];
                int bucket = (int) ((key >>> shift) & 0xFFL);
                int pos = counts[bucket]++;
                dstE[pos] = srcE[i];
                dstK[pos] = key;
            }
            Object[] swapE = srcE;
            srcE = dstE;
            dstE = swapE;
            long[] swapK = srcK;
            srcK = dstK;
            dstK = swapK;
        }
        if (srcE != entities) {
            System.arraycopy(srcE, 0, entities, 0, n);
        }
    }

    private static final class Scratch {
        Object[] entities = new Object[64];
        Object[] tempEntities = new Object[64];
        long[] keys = new long[64];
        long[] tempKeys = new long[64];
        final int[] counts = new int[256];

        void ensureCapacity(int n) {
            if (entities.length >= n) {
                return;
            }
            int cap = entities.length;
            while (cap < n) {
                cap <<= 1;
            }
            entities = new Object[cap];
            tempEntities = new Object[cap];
            keys = new long[cap];
            tempKeys = new long[cap];
        }
    }
}
