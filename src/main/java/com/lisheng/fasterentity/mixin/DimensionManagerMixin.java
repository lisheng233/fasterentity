package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Forge 1.12.2 {@code DimensionManager.getIDs()} boxes every loaded dimension id into a new Integer[] on each call
 * (MinecraftServer asks once per tick). Cache the array and invalidate on setWorld (the only mutator of the loaded
 * world map); the returned array is only read by callers as a snapshot.
 */
@Mixin(value = DimensionManager.class, remap = false, priority = 1100)
public abstract class DimensionManagerMixin {

    @Shadow(remap = false) private static Int2ObjectMap<WorldServer> worlds;
    @Unique private static volatile Integer[] fasterentity$idsCache;
    @Unique private static volatile int fasterentity$idsSize = -1;

    @Inject(method = "getIDs()[Ljava/lang/Integer;", at = @At("HEAD"), cancellable = true)
    private static void fasterentity$getIDsFast(CallbackInfoReturnable<Integer[]> cir) {
        if (!FeatureFlags.tickOptimization) {
            return;
        }
        Int2ObjectMap<WorldServer> map = worlds;
        int size = map.size();
        Integer[] ids = fasterentity$idsCache;
        if (ids != null && fasterentity$idsSize == size) {
            cir.setReturnValue(ids);
            return;
        }
        ids = map.keySet().toArray(new Integer[0]);
        fasterentity$idsCache = ids;
        fasterentity$idsSize = size;
        cir.setReturnValue(ids);
    }

    @Inject(method = "setWorld", at = @At("RETURN"))
    private static void fasterentity$invalidateIds(int id, WorldServer world, MinecraftServer server, CallbackInfo ci) {
        fasterentity$idsCache = null;
        fasterentity$idsSize = -1;
    }
}
