package com.lisheng.fasterentity.bridge;

import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/** Access to a chunk's section storage for read-only block scans (VillageCollection door scan). */
public interface ChunkBlockAccessDuck {

    ExtendedBlockStorage fasterentity$getStorageForScan(int sectionY);

    /** Clears the unloadQueued flag like ChunkProviderServer.getLoadedChunk does on a load-access. */
    void fasterentity$markAccessed();
}
