package com.lisheng.fasterentity.ai;

import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EntityBroadphase} 纯逻辑测试：网格常量一致性、局部原点换算与碰撞箱 → 子格范围打包（含 padding 边界与超大实体）。
 */
class EntityBroadphaseTest {

    private static int minCell(int packed, int axis) {
        return (packed >>> (EntityBroadphase.CELL_BITS * axis * 2)) & EntityBroadphase.CELL_MASK;
    }

    private static int maxCell(int packed, int axis) {
        return (packed >>> (EntityBroadphase.CELL_BITS * (axis * 2 + 1))) & EntityBroadphase.CELL_MASK;
    }

    @Test
    void gridConstantsAreConsistent() {
        assertEquals(1, EntityBroadphase.CELL_SHIFT);
        assertEquals(2, EntityBroadphase.CELL_SIZE);
        assertEquals(1, EntityBroadphase.PAD);
        assertEquals(3, EntityBroadphase.SECTION_CELLS_SHIFT);
        assertEquals(10, EntityBroadphase.GRID);
        assertEquals(1000, EntityBroadphase.BUCKET_COUNT);
        assertEquals(EntityBroadphase.GRID * EntityBroadphase.GRID * EntityBroadphase.GRID, EntityBroadphase.BUCKET_COUNT);
        // 4 bit 必须能容纳 0..GRID-1，否则打包会溢出串字段
        assertTrue(EntityBroadphase.CELL_MASK >= EntityBroadphase.GRID - 1);
        assertEquals(32, EntityBroadphase.QUERY_CELL_LIMIT);
    }

    @Test
    void baseCoordIncludesOneCellPaddingOnEachSide() {
        // section s 覆盖 [s*16, s*16+15] 方块，子格覆盖 2 方块，padding 1 子格 = 2 方块
        assertEquals(-1, EntityBroadphase.baseCoord(0));
        assertEquals(7, EntityBroadphase.baseCoord(1));
        assertEquals(-9, EntityBroadphase.baseCoord(-1));
        assertEquals(23, EntityBroadphase.baseCoord(3)); // y 段 3 覆盖 y=48..63
    }

    @Test
    void computeCellsPacksMultiCellRangeExactly() {
        int bx = EntityBroadphase.baseCoord(0);   // -1
        int by = EntityBroadphase.baseCoord(4);   // 31（y 64..79）
        int bz = EntityBroadphase.baseCoord(0);   // -1
        // x: floor(2.2)=2..floor(7.8)=7 → >>1 = 1..3 → - base(-1) = 2..4
        // y: floor(66.1)=66..floor(69.9)=69 → >>1 = 33..34 → - 31 = 2..3
        // z: floor(10.1)=10..floor(12.9)=12 → >>1 = 5..6 → - (-1) = 6..7
        int packed = EntityBroadphase.computeCells(bx, by, bz, new AABB(2.2, 66.1, 10.1, 7.8, 69.9, 12.9));
        assertTrue(packed != -1);
        assertEquals(2, minCell(packed, 0));
        assertEquals(4, maxCell(packed, 0));
        assertEquals(2, minCell(packed, 1));
        assertEquals(3, maxCell(packed, 1));
        assertEquals(6, minCell(packed, 2));
        assertEquals(7, maxCell(packed, 2));
    }

    @Test
    void computeCellsTypicalZombieBoxInsideSection() {
        // 0.6 x 1.95 x 0.6 僵尸，脚在 (8.2, 64.0, 8.2)，位于 section (0,4,0)
        int bx = EntityBroadphase.baseCoord(0);
        int by = EntityBroadphase.baseCoord(4);
        int bz = EntityBroadphase.baseCoord(0);
        AABB box = new AABB(7.9, 64.0, 7.9, 8.5, 65.95, 8.5);
        int packed = EntityBroadphase.computeCells(bx, by, bz, box);
        assertTrue(packed != -1);
        // x: 7..8 >>1 = 3 → 3 - (-1) = 4；y: 64..65 >>1 = 32 → 32 - 31 = 1；
        assertTrue(minCell(packed, 0) >= 0 && maxCell(packed, 0) < EntityBroadphase.GRID);
        assertTrue(minCell(packed, 1) >= 0 && maxCell(packed, 1) < EntityBroadphase.GRID);
        assertTrue(minCell(packed, 2) >= 0 && maxCell(packed, 2) < EntityBroadphase.GRID);
        assertTrue(minCell(packed, 0) <= maxCell(packed, 0));
        assertTrue(minCell(packed, 1) <= maxCell(packed, 1));
        assertTrue(minCell(packed, 2) <= maxCell(packed, 2));
    }

    @Test
    void computeCellsAllowsPaddingCellsAtSectionEdge() {
        int bx = EntityBroadphase.baseCoord(0); // -1
        int by = EntityBroadphase.baseCoord(4); // 31
        int bz = EntityBroadphase.baseCoord(0); // -1
        // 实体碰撞箱从 x=15.6 跨到 x=16.2：floor(maxX)=16 >>1 = 8 → 8+1 = 9，命中最后一列 padding 子格
        int packed = EntityBroadphase.computeCells(bx, by, bz, new AABB(15.6, 64.0, 8.0, 16.2, 65.0, 8.6));
        assertTrue(packed != -1);
        assertEquals(9, maxCell(packed, 0));
        // 反向 padding：x=-1.3..-0.7 → floor(minX)=-2 >>1 = -1 → -1+1 = 0
        int packedNeg = EntityBroadphase.computeCells(bx, by, bz, new AABB(-1.3, 64.0, 8.0, -0.7, 65.0, 8.6));
        assertTrue(packedNeg != -1);
        assertEquals(0, minCell(packedNeg, 0));
        // 顶 padding：y=79..80.2 → floor(maxY)=80 >>1 = 40 → 40-31 = 9
        int packedTop = EntityBroadphase.computeCells(bx, by, bz, new AABB(8.0, 78.5, 8.0, 8.6, 80.2, 8.6));
        assertTrue(packedTop != -1);
        assertEquals(9, maxCell(packedTop, 1));
    }

    @Test
    void computeCellsReturnsMinusOneForOversizedBoxes() {
        int bx = EntityBroadphase.baseCoord(0); // -1
        int by = EntityBroadphase.baseCoord(4); // 31
        int bz = EntityBroadphase.baseCoord(0); // -1
        // 超出右侧 padding：x=20..21 → floor(20)=20 >>1 = 10 → 10+1 = 11 >= GRID(10)
        assertEquals(-1, EntityBroadphase.computeCells(bx, by, bz, new AABB(20.0, 64.0, 8.0, 21.0, 65.0, 9.0)));
        // 超出顶侧 padding：y=79..82 → floor(82)=82 >>1 = 41 → 41-31 = 10 >= GRID
        assertEquals(-1, EntityBroadphase.computeCells(bx, by, bz, new AABB(8.0, 79.0, 8.0, 9.0, 82.0, 9.0)));
        // 超出负侧 padding：x=-20..-19 → floor(-20)=-20 >>1 = -10 → -10+1 = -9 < 0
        assertEquals(-1, EntityBroadphase.computeCells(bx, by, bz, new AABB(-20.0, 64.0, 8.0, -19.0, 65.0, 9.0)));
    }

    @Test
    void computeCellsWorksForNegativeSectionCoordinates() {
        // section (-1, 4, -1)：x/z 基元 = (-1<<3)-1 = -9
        int bx = EntityBroadphase.baseCoord(-1);
        int by = EntityBroadphase.baseCoord(4);
        int bz = EntityBroadphase.baseCoord(-1);
        // x=-16.2..-15.4 → floor(minX)=-17 >>1 = -9 → -9+9 = 0（负侧 padding）
        // floor(maxX)=-16 >>1 = -8 → -8+9 = 1
        int packed = EntityBroadphase.computeCells(bx, by, bz, new AABB(-16.2, 64.0, -16.2, -15.4, 65.0, -15.4));
        assertTrue(packed != -1);
        assertEquals(0, minCell(packed, 0));
        assertEquals(1, maxCell(packed, 0));
        assertEquals(0, minCell(packed, 2));
        assertEquals(1, maxCell(packed, 2));
    }
}
