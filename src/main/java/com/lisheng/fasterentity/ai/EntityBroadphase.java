package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.FasterAi;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实体宽相索引常量与查询暂存入口。
 *
 * <p>网格：每个 16³ 区块段内部按 4 格一格划分成 4×4×4 个子格，四周各加 1 格 padding
 * （覆盖普通实体碰撞箱跨出属主区块段边界 1~4 格的情况），共 6×6×6 = 216 个子格；
 * 碰撞箱超出 padding 的超大实体（如末影龙）进入独立 oversized 列表，每次查询按顺序检查。
 */
public final class EntityBroadphase {

    public static final int CELL_SHIFT = 2;
    public static final int CELL_SIZE = 1 << CELL_SHIFT;
    public static final int PAD = 1;
    public static final int GRID = 6;
    public static final int BUCKET_COUNT = GRID * GRID * GRID;
    /** 查询 AABB 覆盖的子格数超过该值时回退原始列表顺序遍历（大范围查询如传感器用原列表更省）。 */
    public static final int QUERY_CELL_LIMIT = 32;

    /** 诊断开关：-Dfasterai.bpVerify=true 时每次宽相查询都与原始 allInstances 顺序遍历结果逐一对比。 */
    public static final boolean VERIFY = Boolean.getBoolean("fasterai.bpVerify");
    private static final AtomicLong VERIFY_CHECKS = new AtomicLong();
    private static final AtomicLong VERIFY_MISMATCHES = new AtomicLong();
    private static final AtomicLong VERIFY_LOGS = new AtomicLong();

    private static final AtomicInteger QUERY_STAMP = new AtomicInteger();
    private static final ThreadLocal<BroadphaseScratch> SCRATCH = ThreadLocal.withInitial(BroadphaseScratch::new);

    private EntityBroadphase() {
    }

    public static int nextStamp() {
        int stamp = QUERY_STAMP.getAndIncrement();
        if (stamp == 0) {
            stamp = QUERY_STAMP.getAndIncrement();
        }
        return stamp;
    }

    public static BroadphaseScratch scratch() {
        return SCRATCH.get();
    }

    public static void recordVerify(boolean ok, String detail) {
        if (!VERIFY) {
            return;
        }
        long checks = VERIFY_CHECKS.incrementAndGet();
        if (!ok) {
            long mismatches = VERIFY_MISMATCHES.incrementAndGet();
            if (VERIFY_LOGS.getAndIncrement() < 5L) {
                FasterAi.LOGGER.error("[fasterai] 宽相索引校验不一致: {} (checks={}, mismatches={})", detail, checks, mismatches);
            }
        } else if (checks % 200000L == 0L) {
            FasterAi.LOGGER.info("[fasterai] 宽相索引校验中: checks={}, mismatches={}", checks, VERIFY_MISMATCHES.get());
        }
    }
}
