package com.lisheng.fasterentity.ai;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.extensions.IBlockExtension;

/**
 * NeoForge {@code IBlockExtension.isLadder} 默认实现（{@code state.is(BlockTags.CLIMBABLE)}）的状态缓存。
 *
 * <p>1.21.1 的 {@code CommonHooks.isLivingOnLadder} 在开启 {@code fullBoundingBoxLadders} 时会遍历实体碰撞箱内
 * 每个方块并调用 {@code state.isLadder(...)}；默认实现仅做标签查询。这里按方块类判断是否采用默认实现，
 * 未覆写时对 BlockState 身份缓存结果；覆写了 {@code isLadder} 的模组方块仍走原方法。
 */
public final class LadderStateCache {

    private static final ClassValue<Boolean> STATE_ONLY = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("isLadder", BlockState.class, net.minecraft.world.level.LevelReader.class,
                    net.minecraft.core.BlockPos.class, net.minecraft.world.entity.LivingEntity.class)
                    .getDeclaringClass() == IBlockExtension.class;
            } catch (NoSuchMethodException e) {
                return Boolean.FALSE;
            }
        }
    };

    private static final int SIZE = 128;
    private static final int MASK = SIZE - 1;
    private static final ThreadLocal<Cache> CACHE = ThreadLocal.withInitial(Cache::new);

    private LadderStateCache() {
    }

    public static boolean isStateOnly(Block block) {
        return STATE_ONLY.get(block.getClass());
    }

    public static boolean isClimbable(BlockState state) {
        Cache cache = CACHE.get();
        int slot = (System.identityHashCode(state) * 0x9E3779B9) >>> 25 & MASK;
        if (cache.keys[slot] == state) {
            return cache.values[slot];
        }
        boolean value = state.is(BlockTags.CLIMBABLE);
        cache.keys[slot] = state;
        cache.values[slot] = value;
        return value;
    }

    private static final class Cache {
        final BlockState[] keys = new BlockState[SIZE];
        final boolean[] values = new boolean[SIZE];
    }
}
