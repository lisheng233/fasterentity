package com.lisheng.fasterentity.mixin;

import net.minecraft.world.level.pathfinder.SwimNodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取水生寻路器的 allowBreaching（海豚为 true），异步快照评估器需要与主线程原版评估器一致。 */
@Mixin(SwimNodeEvaluator.class)
public interface SwimNodeEvaluatorAccessor {

    @Accessor("allowBreaching")
    boolean fasterentity$allowBreaching();
}
