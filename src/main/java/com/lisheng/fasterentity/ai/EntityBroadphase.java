package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.FasterEntity;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.MathHelper;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 1.12.2 per-chunk-section broadphase constants: each 16^3 section is split into 8x8x8 cells of 2 blocks,
 * with 1 cell padding on every side (10x10x10 = 1000 buckets). Bucket arrays are allocated only when a section
 * holds more than 8 entities; oversized entities go into a separate list.
 */
public final class EntityBroadphase {

    public static final int CELL_SHIFT = 1;
    public static final int CELL_SIZE = 1 << CELL_SHIFT;
    public static final int PAD = 1;
    public static final int SECTION_CELLS_SHIFT = 4 - CELL_SHIFT;
    public static final int GRID = (1 << SECTION_CELLS_SHIFT) + PAD * 2;
    public static final int BUCKET_COUNT = GRID * GRID * GRID;
    public static final int CELL_BITS = 4;
    public static final int CELL_MASK = (1 << CELL_BITS) - 1;
    public static final int QUERY_CELL_LIMIT = 32;
    public static final int INDEX_THRESHOLD = 8;

    public static final boolean VERIFY = Boolean.getBoolean("fasterentity.bpVerify");
    private static final AtomicLong VERIFY_CHECKS = new AtomicLong();
    private static final AtomicLong VERIFY_MISMATCHES = new AtomicLong();
    private static final AtomicLong VERIFY_LOGS = new AtomicLong();
    private static final AtomicLong QUERY_STAMP = new AtomicLong(1L);

    private EntityBroadphase() {
    }

    public static int baseCoord(int sectionCoord) {
        return (sectionCoord << SECTION_CELLS_SHIFT) - PAD;
    }

    public static int computeCells(int baseX, int baseY, int baseZ, AxisAlignedBB box) {
        int lx0 = (MathHelper.floor(box.minX) >> CELL_SHIFT) - baseX;
        int lx1 = (MathHelper.floor(box.maxX) >> CELL_SHIFT) - baseX;
        int ly0 = (MathHelper.floor(box.minY) >> CELL_SHIFT) - baseY;
        int ly1 = (MathHelper.floor(box.maxY) >> CELL_SHIFT) - baseY;
        int lz0 = (MathHelper.floor(box.minZ) >> CELL_SHIFT) - baseZ;
        int lz1 = (MathHelper.floor(box.maxZ) >> CELL_SHIFT) - baseZ;
        if (lx0 < 0 || ly0 < 0 || lz0 < 0 || lx1 >= GRID || ly1 >= GRID || lz1 >= GRID) {
            return -1;
        }
        return lx0 | (lx1 << CELL_BITS)
            | (ly0 << (CELL_BITS * 2)) | (ly1 << (CELL_BITS * 3))
            | (lz0 << (CELL_BITS * 4)) | (lz1 << (CELL_BITS * 5));
    }

    public static long nextStamp() {
        return QUERY_STAMP.getAndIncrement();
    }

    public static void recordVerify(boolean ok, String detail) {
        if (!VERIFY) {
            return;
        }
        long checks = VERIFY_CHECKS.incrementAndGet();
        if (!ok) {
            long mismatches = VERIFY_MISMATCHES.incrementAndGet();
            if (VERIFY_LOGS.getAndIncrement() < 5L) {
                FasterEntity.LOGGER.error("[fasterentity] broadphase verify mismatch: {} (checks={}, mismatches={})",
                    detail, checks, mismatches);
            }
        } else if (checks % 200000L == 0L) {
            FasterEntity.LOGGER.info("[fasterentity] broadphase verify: checks={}, mismatches={}",
                checks, VERIFY_MISMATCHES.get());
        }
    }
}
