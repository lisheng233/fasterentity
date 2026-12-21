package com.lisheng.fasterentity.bridge;

import net.minecraft.world.World;

/** Exposes PathNavigate.world to PathNavigateGroundMixin without shadowing a superclass field. */
public interface PathNavigateDuck {

    World fasterentity$getWorld();
}
