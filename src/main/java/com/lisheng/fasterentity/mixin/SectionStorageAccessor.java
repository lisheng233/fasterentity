package com.lisheng.fasterentity.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Optional;

/**
 * 暴露 {@link SectionStorage} 的原始区块段表、高度信息与 {@code getOrLoad}，
 * 供 {@link PoiManagerMixin} 构建按区块缓存的非空 POI 区块段位掩码。
 */
@Mixin(SectionStorage.class)
public interface SectionStorageAccessor {

    @Accessor("storage")
    Long2ObjectMap<Optional<Object>> fasterentity$rawStorage();

    @Accessor("levelHeightAccessor")
    LevelHeightAccessor fasterentity$heightAccessor();

    @Invoker("getOrLoad")
    Optional<Object> fasterentity$getOrLoad(long sectionKey);
}
