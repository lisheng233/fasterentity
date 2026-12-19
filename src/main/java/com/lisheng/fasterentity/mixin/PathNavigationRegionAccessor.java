package com.lisheng.fasterentity.mixin;

import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 读取 {@link PathNavigationRegion} 的区块引用与区块中心，供主线程捕获快照使用。
 */
@Mixin(PathNavigationRegion.class)
public interface PathNavigationRegionAccessor {

    @Accessor("chunks")
    ChunkAccess[][] fasterai$chunks();

    @Accessor("centerX")
    int fasterai$centerChunkX();

    @Accessor("centerZ")
    int fasterai$centerChunkZ();
}
