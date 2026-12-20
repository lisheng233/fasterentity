package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.brain.AsyncYieldJobSite;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.YieldJobSite;
import net.minecraft.world.entity.npc.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code YieldJobSite.create} 接入异步等待实现：
 * 当 {@code asyncPathfinding.brainBehaviors} 开启时返回 {@link AsyncYieldJobSite}（把 canReachPos 的 createPath
 * 改为异步并在后续 tick 轮询）；关闭时直接返回原版 OneShot。
 */
@Mixin(value = YieldJobSite.class, priority = 1100)
public abstract class YieldJobSiteMixin {

    @Inject(method = "create(F)Lnet/minecraft/world/entity/ai/behavior/BehaviorControl;", at = @At("HEAD"),
        cancellable = true)
    private static void fasterentity$useAsyncYieldJobSite(float speed,
                                                          CallbackInfoReturnable<BehaviorControl<Villager>> cir) {
        if (!FeatureFlags.asyncPathfinding || !FeatureFlags.asyncBrainBehaviors) {
            return;
        }
        cir.setReturnValue(new AsyncYieldJobSite(speed));
    }
}
