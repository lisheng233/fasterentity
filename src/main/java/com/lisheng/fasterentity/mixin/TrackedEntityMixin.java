package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.ServerEntityDuck;
import com.lisheng.fasterentity.bridge.TrackedEntityDuck;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

/** 暴露 {@code ChunkMap.TrackedEntity} 的字段与操作，供 {@code ChunkMapMixin} 的无分配 tick 循环使用。 */
@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity", priority = 1100)
public abstract class TrackedEntityMixin implements TrackedEntityDuck {

    @Shadow @Final private Entity entity;

    @Shadow private SectionPos lastSectionPos;

    @Shadow @Final private ServerEntity serverEntity;

    @Shadow
    public abstract void updatePlayers(List<ServerPlayer> players);

    @Override
    public Entity fasterentity$entity() {
        return this.entity;
    }

    @Override
    public SectionPos fasterentity$lastSectionPos() {
        return this.lastSectionPos;
    }

    @Override
    public void fasterentity$setLastSectionPos(SectionPos pos) {
        this.lastSectionPos = pos;
    }

    @Override
    public void fasterentity$updatePlayers(List<ServerPlayer> players) {
        this.updatePlayers(players);
    }

    @Override
    public void fasterentity$sendChanges() {
        this.serverEntity.sendChanges();
    }

    @Override
    public boolean fasterentity$shouldSendChanges() {
        return ((ServerEntityDuck) this.serverEntity).fasterentity$shouldSync();
    }
}
