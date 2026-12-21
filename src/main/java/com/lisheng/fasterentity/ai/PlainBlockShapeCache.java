package com.lisheng.fasterentity.ai;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * 1.21.1 普通方块碰撞形状快速判定：
 * {@link BlockBehaviour#getCollisionShape} 与 {@link BlockBehaviour#getShape} 的默认实现分别是
 * {@code hasCollision ? state.getShape(level, pos) : Shapes.empty()} 与 {@code Shapes.block()}，
 * 因此未覆写这两个方法的方块（常见地形方块如石头 / 泥土 / 草方块等）碰撞形状恒为 {@link Shapes#block()} 或空，
 * 与位置 / BlockGetter / CollisionContext 无关。这里按方块类检查继承链是否覆写这两个方法，
 * 按 BlockState 身份缓存判定结果（0=其它，1=普通空，2=普通整方块，3=未计算）。覆写了任一方块的模组/原版方块
 * 不做快速判定，仍调用原版 {@code state.getCollisionShape(level, pos, context)}。
 */
public final class PlainBlockShapeCache {

    public static final byte OTHER = 0;
    public static final byte EMPTY = 1;
    public static final byte FULL = 2;

    private static final int SIZE = 256;
    private static final int MASK = SIZE - 1;
    private static final ThreadLocal<Cache> CACHE = ThreadLocal.withInitial(Cache::new);

    private static final ClassValue<Boolean> PLAIN = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return !declares(type, "getCollisionShape") && !declares(type, "getShape");
        }

        private static boolean declares(Class<?> type, String name) {
            for (Class<?> c = type; c != null && c != BlockBehaviour.class; c = c.getSuperclass()) {
                try {
                    c.getDeclaredMethod(name, BlockState.class, BlockGetter.class, BlockPos.class, CollisionContext.class);
                    return true;
                } catch (NoSuchMethodException ignored) {
                    // 继续检查父类
                }
            }
            return false;
        }
    };

    private PlainBlockShapeCache() {
    }

    public static byte kind(BlockState state) {
        Cache cache = CACHE.get();
        int slot = (System.identityHashCode(state) * 0x9E3779B9) >>> 24 & MASK;
        if (cache.keys[slot] == state) {
            return cache.kinds[slot];
        }
        byte kind;
        if (!PLAIN.get(state.getBlock().getClass())) {
            kind = OTHER;
        } else {
            // 默认实现忽略参数：getCollisionShape = hasCollision ? getShape(...) : empty，getShape = Shapes.block()
            VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, CollisionContext.empty());
            kind = shape == Shapes.block() ? FULL : (shape.isEmpty() ? EMPTY : OTHER);
        }
        cache.keys[slot] = state;
        cache.kinds[slot] = kind;
        return kind;
    }

    private static final class Cache {
        final BlockState[] keys = new BlockState[SIZE];
        final byte[] kinds = new byte[SIZE];
    }
}
