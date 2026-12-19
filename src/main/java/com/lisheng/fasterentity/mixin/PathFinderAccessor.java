package com.lisheng.fasterentity.mixin;

import net.minecraft.world.level.pathfinder.PathFinder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 读取导航器 PathFinder 的最大访问节点数（= floor(FOLLOW_RANGE * 16)），
 * 异步快速寻路必须与原版使用完全相同的上限。
 */
@Mixin(PathFinder.class)
public interface PathFinderAccessor {

    @Accessor("maxVisitedNodes")
    int fasterentity$maxVisitedNodes();
}
