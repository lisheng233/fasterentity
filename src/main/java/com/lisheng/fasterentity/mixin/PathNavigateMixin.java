package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.PathNavigateDuck;
import net.minecraft.pathfinding.PathNavigate;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Exposes the protected {@code world} field of PathNavigate for the ground-navigation path cache scope. */
@Mixin(value = PathNavigate.class, priority = 1100)
public abstract class PathNavigateMixin implements PathNavigateDuck {

    @Shadow protected World world;

    @Override
    public World fasterentity$getWorld() {
        return this.world;
    }
}
