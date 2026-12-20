package com.lisheng.fasterentity.mixin;

import net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取两栖寻路器的 prefersShallowSwimming，异步快照评估器需要与主线程原版评估器一致。 */
@Mixin(AmphibiousNodeEvaluator.class)
public interface AmphibiousNodeEvaluatorAccessor {

    @Accessor("prefersShallowSwimming")
    boolean fasterentity$prefersShallowSwimming();
}
