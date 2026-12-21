package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.bridge.BlockCacheDuck;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;

import java.util.List;

/**
 * Plain full-cube block classification for 1.12.2: blocks that do not override addCollisionBoxToList,
 * getCollisionBoundingBox or getBoundingBox inherit Block's fixed FULL_BLOCK_AABB collision box, independent
 * of world/position/state. Other blocks (air, slabs, fences, torches, modded shapes...) fall back to vanilla.
 *
 * <p>The classification is cached per Block instance (BlockMixin) as well as per class.
 */
public final class PlainBlockCache {

    private static final int KNOWN = 1;
    private static final int PLAIN = 2;

    private static final ClassValue<Boolean> PLAIN_BY_CLASS = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null && c != Block.class; c = c.getSuperclass()) {
                if (MethodOverrides.declares(c, "addCollisionBoxToList", "func_185477_a",
                        IBlockState.class, World.class, BlockPos.class, AxisAlignedBB.class, List.class,
                        Entity.class, boolean.class)
                    || MethodOverrides.declares(c, "getCollisionBoundingBox", "func_180646_a",
                        IBlockState.class, IBlockAccess.class, BlockPos.class)
                    || MethodOverrides.declares(c, "getBoundingBox", "func_185496_a",
                        IBlockState.class, IBlockAccess.class, BlockPos.class)) {
                    return Boolean.FALSE;
                }
            }
            return Boolean.TRUE;
        }
    };

    private PlainBlockCache() {
    }

    public static boolean isPlain(Block block) {
        BlockCacheDuck duck = (BlockCacheDuck) block;
        int flags = duck.fasterentity$getPlainFlags();
        if ((flags & KNOWN) != 0) {
            return (flags & PLAIN) != 0;
        }
        boolean plain = PLAIN_BY_CLASS.get(block.getClass()).booleanValue();
        duck.fasterentity$setPlainFlags(KNOWN | (plain ? PLAIN : 0));
        return plain;
    }
}
