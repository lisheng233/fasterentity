package com.lisheng.fasterentity.mixin;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 暴露 {@code ChunkMap} 的 entityMap/level/distanceManager，供 {@code ChunkMapMixin} 重写实体追踪 tick。 */
@Mixin(ChunkMap.class)
public interface ChunkMapAccessor {

    @Accessor("entityMap")
    Int2ObjectMap<Object> fasterentity$entityMap();

    @Accessor("level")
    ServerLevel fasterentity$level();
}
