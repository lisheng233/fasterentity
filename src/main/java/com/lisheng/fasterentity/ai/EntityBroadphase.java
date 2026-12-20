package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.FasterEntity;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实体宽相索引常量与诊断入口。
 *
 * <p>网格（第 10 轮起按 2 格一格细化）：每个 16³ 区块段内部划分为 8×8×8 个 2 格见方的子格，
 * 四周各加 1 格 padding（覆盖普通实体碰撞箱跨出属主区块段边界的情况），共 10×10×10 = 1000 个子格；
 * 原先 4 格一格（216 桶）在 1000 僵尸围场中平均每次查询扫描 1.76 个格、18.1 个候选实体，却只有 1.36 个命中，
 * 细化后候选数约 10.9（−40%）。桶数组只在区块段实体数首次超过 8（索引真正启用）时才分配，稀疏区块段不额外占内存。
 * 碰撞箱超出 padding 的超大实体（如末影龙）进入独立 oversized 列表，每次查询按顺序检查。
 */
public final class EntityBroadphase {

    public static final int CELL_SHIFT = 1;
    public static final int CELL_SIZE = 1 << CELL_SHIFT;
    public static final int PAD = 1;
    /** 每 16³ 区块段每轴的子格数（16 / 2 = 8）。 */
    public static final int SECTION_CELLS_SHIFT = 4 - CELL_SHIFT;
    public static final int GRID = (1 << SECTION_CELLS_SHIFT) + PAD * 2;
    public static final int BUCKET_COUNT = GRID * GRID * GRID;
    /** 打包的 6 个局部子格坐标范围每个占 4 bit（GRID=10 <= 16）。 */
    public static final int CELL_BITS = 4;
    public static final int CELL_MASK = (1 << CELL_BITS) - 1;
    /** 查询 AABB 覆盖的子格数超过该值时回退原始列表顺序遍历（大范围查询如传感器用原列表更省）。 */
    public static final int QUERY_CELL_LIMIT = 32;

    /** 诊断开关：-Dfasterentity.bpVerify=true 时每次宽相查询都与原始 allInstances 顺序遍历结果逐一对比。 */
    public static final boolean VERIFY = Boolean.getBoolean("fasterentity.bpVerify");
    private static final AtomicLong VERIFY_CHECKS = new AtomicLong();
    private static final AtomicLong VERIFY_MISMATCHES = new AtomicLong();
    private static final AtomicLong VERIFY_LOGS = new AtomicLong();

    private static final AtomicInteger QUERY_STAMP = new AtomicInteger();

    private EntityBroadphase() {
    }

    /** 区块段坐标 → 宽相网格局部原点（含四周 1 格 padding），例如 section 0 → -1。 */
    public static int baseCoord(int sectionCoord) {
        return (sectionCoord << SECTION_CELLS_SHIFT) - PAD;
    }

    /**
     * 计算碰撞箱覆盖的局部子格范围并打包为 6 个 4 bit 字段（lx0,lx1,ly0,ly1,lz0,lz1）；
     * 碰撞箱超出 padding 网格（超大实体）时返回 -1。
     */
    public static int computeCells(int baseX, int baseY, int baseZ, AABB box) {
        int lx0 = (Mth.floor(box.minX) >> CELL_SHIFT) - baseX;
        int lx1 = (Mth.floor(box.maxX) >> CELL_SHIFT) - baseX;
        int ly0 = (Mth.floor(box.minY) >> CELL_SHIFT) - baseY;
        int ly1 = (Mth.floor(box.maxY) >> CELL_SHIFT) - baseY;
        int lz0 = (Mth.floor(box.minZ) >> CELL_SHIFT) - baseZ;
        int lz1 = (Mth.floor(box.maxZ) >> CELL_SHIFT) - baseZ;
        if (lx0 < 0 || ly0 < 0 || lz0 < 0 || lx1 >= GRID || ly1 >= GRID || lz1 >= GRID) {
            return -1;
        }
        return lx0 | (lx1 << CELL_BITS)
            | (ly0 << (CELL_BITS * 2)) | (ly1 << (CELL_BITS * 3))
            | (lz0 << (CELL_BITS * 4)) | (lz1 << (CELL_BITS * 5));
    }

    public static int nextStamp() {
        int stamp = QUERY_STAMP.getAndIncrement();
        if (stamp == 0) {
            stamp = QUERY_STAMP.getAndIncrement();
        }
        return stamp;
    }

    public static void recordVerify(boolean ok, String detail) {
        if (!VERIFY) {
            return;
        }
        long checks = VERIFY_CHECKS.incrementAndGet();
        if (!ok) {
            long mismatches = VERIFY_MISMATCHES.incrementAndGet();
            if (VERIFY_LOGS.getAndIncrement() < 5L) {
                FasterEntity.LOGGER.error("[fasterentity] 宽相索引校验不一致: {} (checks={}, mismatches={})", detail, checks, mismatches);
            }
        } else if (checks % 200000L == 0L) {
            FasterEntity.LOGGER.info("[fasterentity] 宽相索引校验中: checks={}, mismatches={}", checks, VERIFY_MISMATCHES.get());
        }
    }
}
