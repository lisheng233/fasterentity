package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.ChunkBlockAccessDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.block.BlockDoor;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.village.VillageCollection;
import net.minecraft.village.VillageDoorInfo;
import net.minecraft.world.World;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 1.12.2 {@code VillageCollection.addDoorsAround} scans a 32×8×32 box around a villager and calls
 * {@code World.getBlockState} for every one of its 8192 positions. With many villagers this becomes a top tick
 * cost. This fast path preserves the original iteration order (x outer, y middle, z inner) and door handling,
 * but fetches the 2-3 chunk columns per x once and reads {@code ExtendedBlockStorage} directly through
 * ChunkMixin's duck accessor. Unloaded chunks / debug worlds fall back to the vanilla logic.
 */
@Mixin(value = VillageCollection.class, priority = 1100)
public abstract class VillageCollectionMixin {

    @Shadow private World world;
    @Shadow private int tickCounter;

    @Shadow protected abstract VillageDoorInfo checkDoorExistence(BlockPos pos);

    @Shadow protected abstract void addToNewDoorsList(BlockPos pos);

    @Unique
    private static boolean fasterentity$isWoodDoorState(IBlockState state) {
        return state.getBlock() instanceof BlockDoor && state.getMaterial() == Material.WOOD;
    }

    @Inject(method = "addDoorsAround", at = @At("HEAD"), cancellable = true)
    private void fasterentity$addDoorsAroundFast(BlockPos center, CallbackInfo ci) {
        if (!FeatureFlags.villageScanOptimization) {
            return;
        }
        World world = this.world;
        if (world == null || world.isRemote || world.getWorldType() == WorldType.DEBUG_ALL_BLOCK_STATES) {
            return;
        }
        int minX = center.getX() - 16;
        int maxX = center.getX() + 16;
        int minZ = center.getZ() - 16;
        int maxZ = center.getZ() + 16;
        int minY = Math.max(0, center.getY() - 4);
        int maxY = Math.min(255, center.getY() + 3);
        if (minY > maxY) {
            ci.cancel();
            return;
        }
        IChunkProvider provider = world.getChunkProvider();
        int zChunkMin = minZ >> 4;
        int zChunkMax = (maxZ - 1) >> 4;
        Chunk[] chunks = new Chunk[zChunkMax - zChunkMin + 1];
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int x = minX; x < maxX; x++) {
            int cx = x >> 4;
            int lx = x & 15;
            for (int i = 0; i < chunks.length; i++) {
                chunks[i] = provider.getLoadedChunk(cx, zChunkMin + i);
            }
            for (int y = minY; y <= maxY; y++) {
                int sy = y >> 4;
                int ly = y & 15;
                for (int z = minZ; z < maxZ; z++) {
                    int zi = (z >> 4) - zChunkMin;
                    Chunk chunk = chunks[zi];
                    boolean woodDoor;
                    if (chunk == null) {
                        mpos.setPos(x, y, z);
                        IBlockState state = world.getBlockState(mpos);
                        woodDoor = fasterentity$isWoodDoorState(state);
                        if (!woodDoor) {
                            Chunk loaded = provider.getLoadedChunk(cx, zChunkMin + zi);
                            if (loaded != null) {
                                chunks[zi] = loaded;
                            }
                        }
                    } else {
                        ExtendedBlockStorage storage =
                            ((ChunkBlockAccessDuck) chunk).fasterentity$getStorageForScan(sy);
                        if (storage == null) {
                            continue;
                        }
                        IBlockState state = storage.get(lx, ly, z & 15);
                        woodDoor = fasterentity$isWoodDoorState(state);
                    }
                    if (woodDoor) {
                        BlockPos pos = new BlockPos(x, y, z);
                        VillageDoorInfo info = this.checkDoorExistence(pos);
                        if (info == null) {
                            this.addToNewDoorsList(pos);
                        } else {
                            info.setLastActivityTimestamp(this.tickCounter);
                        }
                    }
                }
            }
        }
        ci.cancel();
    }
}
