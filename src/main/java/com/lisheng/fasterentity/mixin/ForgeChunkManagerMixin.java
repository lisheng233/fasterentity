package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.ForgeChunkManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Iterator;

/**
 * Forge 1.12.2 {@code ForgeChunkManager.getPersistentChunksIterableFor} always copies the entire chunk iterator
 * into an ImmutableSet.Builder every tick (hashing every loaded chunk). When the world has no force-loaded chunks
 * (the common case), return the original iterator directly.
 */
@Mixin(value = ForgeChunkManager.class, remap = false, priority = 1100)
public abstract class ForgeChunkManagerMixin {

    @Inject(method = "getPersistentChunksIterableFor", at = @At("HEAD"), cancellable = true)
    private static void fasterentity$emptyPersistentFastPath(World world, Iterator<Chunk> chunkIterator,
                                                             CallbackInfoReturnable<Iterator<Chunk>> cir) {
        if (!FeatureFlags.tickOptimization) {
            return;
        }
        if (ForgeChunkManager.getPersistentChunksFor(world).isEmpty()) {
            cir.setReturnValue(chunkIterator);
        }
    }
}
