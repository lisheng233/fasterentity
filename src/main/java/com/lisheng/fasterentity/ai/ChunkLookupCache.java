package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.bridge.ChunkBlockAccessDuck;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;

/**
 * Per-thread single-entry cache of the last loaded chunk looked up by {@code World.getBlockState}. Block loops
 * such as entity fluid/fire scans, block-collision reads and village scans read many adjacent positions in the
 * same chunk; caching the last chunk skips a synchronized/hash map lookup per block. The entry is validated with
 * {@code Chunk.isLoaded()} and the chunk's coordinates, and resets the chunk's unloadQueued flag on a hit to keep
 * the same chunk-retention side effect as {@code ChunkProviderServer.getLoadedChunk}.
 */
public final class ChunkLookupCache {

    private static final ThreadLocal<ChunkLookupCache> THREAD_CACHE = new ThreadLocal<ChunkLookupCache>() {
        @Override
        protected ChunkLookupCache initialValue() {
            return new ChunkLookupCache();
        }
    };

    private World world;
    private int cx;
    private int cz;
    private Chunk chunk;

    private ChunkLookupCache() {
    }

    public static Chunk getLoadedChunk(World world, int cx, int cz) {
        ChunkLookupCache cache = THREAD_CACHE.get();
        Chunk chunk = cache.chunk;
        if (chunk != null && cache.world == world && cache.cx == cx && cache.cz == cz
            && chunk.isLoaded() && chunk.x == cx && chunk.z == cz) {
            ((ChunkBlockAccessDuck) chunk).fasterentity$markAccessed();
            return chunk;
        }
        chunk = world.getChunkProvider().getLoadedChunk(cx, cz);
        if (chunk != null) {
            cache.world = world;
            cache.cx = cx;
            cache.cz = cz;
            cache.chunk = chunk;
        } else {
            cache.chunk = null;
        }
        return chunk;
    }
}
