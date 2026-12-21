package com.lisheng.fasterentity.ai;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.extensions.IBlockExtension;

/**
 * NeoForge {@code IBlockExtension.collisionExtendsVertically} 默认实现只取决于方块状态：
 * {@code state.is(BlockTags.FENCES) || state.is(BlockTags.WALLS) || block instanceof FenceGateBlock}。
 * 该标签检查每次经 {@code Holder.Reference.is(TagKey)} 做不可变集合探测，在 {@code Entity.getOnPos} 热路径里每个实体每 tick 都会调用。
 *
 * <p>这里按方块类判断是否采用默认实现（未被子类覆写）：是则可按 BlockState 身份安全缓存结果；
 * 覆写了该方法的模组方块不做缓存，始终调用原方法。
 */
public final class CollisionExtendsCache {

    private static final ClassValue<Boolean> STATE_ONLY = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("collisionExtendsVertically", BlockState.class, BlockGetter.class,
                    BlockPos.class, Entity.class).getDeclaringClass() == IBlockExtension.class;
            } catch (NoSuchMethodException e) {
                return Boolean.FALSE;
            }
        }
    };

    private CollisionExtendsCache() {
    }

    public static boolean isStateOnly(Block block) {
        return STATE_ONLY.get(block.getClass());
    }
}
