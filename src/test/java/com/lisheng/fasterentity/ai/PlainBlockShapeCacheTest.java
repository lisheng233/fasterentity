package com.lisheng.fasterentity.ai;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlainBlockShapeCacheTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void stoneAndGrassArePlainFull() {
        assertEquals(PlainBlockShapeCache.FULL, PlainBlockShapeCache.kind(Blocks.STONE.defaultBlockState()));
        assertEquals(PlainBlockShapeCache.FULL, PlainBlockShapeCache.kind(Blocks.GRASS_BLOCK.defaultBlockState()));
        assertEquals(PlainBlockShapeCache.FULL, PlainBlockShapeCache.kind(Blocks.DIRT.defaultBlockState()));
    }

    @Test
    void overriddenShapeBlocksAreNotCachedAsPlain() {
        // 火把/栅栏/台阶等覆写了形状或碰撞形状，应返回 OTHER 走原版路径
        assertEquals(PlainBlockShapeCache.OTHER, PlainBlockShapeCache.kind(Blocks.TORCH.defaultBlockState()));
        assertEquals(PlainBlockShapeCache.OTHER, PlainBlockShapeCache.kind(Blocks.OAK_FENCE.defaultBlockState()));
        assertEquals(PlainBlockShapeCache.OTHER, PlainBlockShapeCache.kind(Blocks.OAK_SLAB.defaultBlockState()));
    }

    @Test
    void cacheIsStableAcrossRepeatedLookups() {
        var state = Blocks.DIRT.defaultBlockState();
        byte first = PlainBlockShapeCache.kind(state);
        for (int i = 0; i < 1000; i++) {
            assertEquals(first, PlainBlockShapeCache.kind(state));
        }
        assertTrue(first == PlainBlockShapeCache.FULL || first == PlainBlockShapeCache.OTHER);
    }
}
