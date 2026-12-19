package com.lisheng.fasterentity.ai;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Arrays;

/**
 * 实心整方块的世界坐标 {@link VoxelShape} 线程本地小缓存（64 槽直接映射）。
 *
 * <p>{@code BlockCollisions.computeNext} 每次返回 {@code Shapes.block()} 的碰撞形状时都会调用
 * {@code shape.move(x, y, z)}，原版会新建 {@code ArrayVoxelShape} + 3 个 {@code OffsetDoubleList}；
 * 1000 僵尸围场统计中该分支每 15 s 触发约 155 万次。实心整方块移动到整数坐标后的几何体只取决于坐标，
 * 因此按 (x,y,z) 做 64 槽线程本地缓存（VoxelShape 不可变，缓存对象只在本线程复用）。
 */
public final class FullBlockShapeCache {

    private static final int MASK = 63;
    private static final ThreadLocal<Cache> CACHE = ThreadLocal.withInitial(Cache::new);

    private FullBlockShapeCache() {
    }

    public static VoxelShape get(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        Cache c = CACHE.get();
        int slot = (x * 31 + y * 17 + z * 43) & MASK;
        if (c.keys[slot] == key) {
            VoxelShape shape = c.shapes[slot];
            if (shape != null) {
                return shape;
            }
        }
        VoxelShape moved = Shapes.block().move((double) x, (double) y, (double) z);
        c.keys[slot] = key;
        c.shapes[slot] = moved;
        return moved;
    }

    private static final class Cache {
        final long[] keys;
        final VoxelShape[] shapes;

        Cache() {
            this.keys = new long[64];
            Arrays.fill(this.keys, Long.MIN_VALUE);
            this.shapes = new VoxelShape[64];
        }
    }
}
