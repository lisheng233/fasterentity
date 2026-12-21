package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.BlockCacheDuck;
import net.minecraft.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Adds a few per-Block-instance lazy cache flag bytes to {@code Block} so pathfinding/collision hot paths can read
 * classification bits with a plain field load instead of a ClassValue lookup + method override walk on every call.
 */
@Mixin(value = Block.class, priority = 1100)
public abstract class BlockMixin implements BlockCacheDuck {

    @Unique private byte fasterentity$hazardFlags;
    @Unique private byte fasterentity$plainFlags;
    @Unique private byte fasterentity$passableFlags;

    @Override
    public int fasterentity$getHazardFlags() {
        return this.fasterentity$hazardFlags & 0xFF;
    }

    @Override
    public void fasterentity$setHazardFlags(int flags) {
        this.fasterentity$hazardFlags = (byte) flags;
    }

    @Override
    public int fasterentity$getPlainFlags() {
        return this.fasterentity$plainFlags & 0xFF;
    }

    @Override
    public void fasterentity$setPlainFlags(int flags) {
        this.fasterentity$plainFlags = (byte) flags;
    }

    @Override
    public int fasterentity$getPassableFlags() {
        return this.fasterentity$passableFlags & 0xFF;
    }

    @Override
    public void fasterentity$setPassableFlags(int flags) {
        this.fasterentity$passableFlags = (byte) flags;
    }
}
