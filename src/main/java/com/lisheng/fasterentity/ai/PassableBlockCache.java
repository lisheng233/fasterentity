package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.bridge.BlockCacheDuck;
import net.minecraft.block.Block;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;

/**
 * Detects blocks that override {@code Block.isPassable(IBlockAccess, BlockPos)}. The vanilla implementation
 * ignores both arguments and returns {@code !blockMaterial.blocksMovement()}; most blocks never override it, so
 * pathfinding can cache the constant result per Block instance and avoid both a virtual call and a BlockPos
 * allocation for every passability check.
 */
public final class PassableBlockCache {

    private static final int KNOWN = 1;
    private static final int OVERRIDES = 2;
    private static final int PASSABLE = 4;
    private static final BlockPos DUMMY_POS = new BlockPos(0, 0, 0);

    private static final ClassValue<Boolean> OVERRIDES_BY_CLASS = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null && c != Block.class; c = c.getSuperclass()) {
                if (MethodOverrides.declares(c, "isPassable", "func_176205_b", IBlockAccess.class, BlockPos.class)) {
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        }
    };

    private PassableBlockCache() {
    }

    private static int flags(Block block) {
        BlockCacheDuck duck = (BlockCacheDuck) block;
        int flags = duck.fasterentity$getPassableFlags();
        if ((flags & KNOWN) != 0) {
            return flags;
        }
        boolean overrides = OVERRIDES_BY_CLASS.get(block.getClass()).booleanValue();
        int computed;
        if (overrides) {
            computed = KNOWN | OVERRIDES;
        } else {
            // Block.isPassable default ignores both arguments; safe to evaluate once with null world.
            boolean passable = block.isPassable(null, DUMMY_POS);
            computed = KNOWN | (passable ? PASSABLE : 0);
        }
        duck.fasterentity$setPassableFlags(computed);
        return computed;
    }

    public static boolean overridesPassable(Block block) {
        return (flags(block) & OVERRIDES) != 0;
    }

    public static boolean isPassable(Block block, IBlockAccess access, int x, int y, int z) {
        int flags = flags(block);
        if ((flags & OVERRIDES) != 0) {
            return block.isPassable(access, new BlockPos(x, y, z));
        }
        return (flags & PASSABLE) != 0;
    }
}
