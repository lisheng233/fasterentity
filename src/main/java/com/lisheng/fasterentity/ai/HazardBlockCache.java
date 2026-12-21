package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.bridge.BlockCacheDuck;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.EntityLiving;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;

/**
 * Classifies block classes that may return a non-null/damage PathNodeType from Forge's
 * {@code Block.getAiPathNodeType} (or override {@code isBurning}). Blocks that override none of these methods
 * always yield null from getAiPathNodeType (default isBurning()==false), so pathfinding can skip the virtual call.
 * Blocks.CACTUS / Blocks.FIRE are handled explicitly before this check.
 *
 * <p>The classification is cached per Block instance (BlockMixin) as well as per class.
 */
public final class HazardBlockCache {

    private static final int KNOWN = 1;
    private static final int HAZARD = 2;

    private static final ClassValue<Boolean> HAZARD_BY_CLASS = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null && c != Block.class; c = c.getSuperclass()) {
                if (MethodOverrides.declares(c, "isBurning", IBlockAccess.class, BlockPos.class)
                    || MethodOverrides.declares(c, "getAiPathNodeType", IBlockState.class, IBlockAccess.class, BlockPos.class)
                    || MethodOverrides.declares(c, "getAiPathNodeType", IBlockState.class, IBlockAccess.class, BlockPos.class,
                        EntityLiving.class)) {
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        }
    };

    private HazardBlockCache() {
    }

    public static boolean mayHaveHazard(Block block) {
        BlockCacheDuck duck = (BlockCacheDuck) block;
        int flags = duck.fasterentity$getHazardFlags();
        if ((flags & KNOWN) != 0) {
            return (flags & HAZARD) != 0;
        }
        boolean hazard = HAZARD_BY_CLASS.get(block.getClass()).booleanValue();
        duck.fasterentity$setHazardFlags(KNOWN | (hazard ? HAZARD : 0));
        return hazard;
    }
}
