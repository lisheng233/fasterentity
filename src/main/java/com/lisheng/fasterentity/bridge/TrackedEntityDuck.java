package com.lisheng.fasterentity.bridge;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.List;

/** 由 {@code TrackedEntityMixin}（ChunkMap.TrackedEntity）实现，供 {@code ChunkMapMixin} 重写 tick 循环使用。 */
public interface TrackedEntityDuck {

    Entity fasterai$entity();

    SectionPos fasterai$lastSectionPos();

    void fasterai$setLastSectionPos(SectionPos pos);

    void fasterai$updatePlayers(List<ServerPlayer> players);

    void fasterai$sendChanges();

    boolean fasterai$shouldSendChanges();
}
