package com.lisheng.fasterentity.bridge;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.List;

/** 由 {@code TrackedEntityMixin}（ChunkMap.TrackedEntity）实现，供 {@code ChunkMapMixin} 重写 tick 循环使用。 */
public interface TrackedEntityDuck {

    Entity fasterentity$entity();

    SectionPos fasterentity$lastSectionPos();

    void fasterentity$setLastSectionPos(SectionPos pos);

    void fasterentity$updatePlayers(List<ServerPlayer> players);

    void fasterentity$sendChanges();

    boolean fasterentity$shouldSendChanges();
}
