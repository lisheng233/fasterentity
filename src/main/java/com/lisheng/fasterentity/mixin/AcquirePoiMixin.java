package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.brain.AsyncAcquirePoiControl;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.AcquirePoi;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;
import java.util.function.Predicate;

/**
 * {@code AcquirePoi.create} 接入异步等待实现：
 * 当 {@code asyncPathfinding.brainBehaviors} 开启时返回 {@link AsyncAcquirePoiControl}（语义与原版 OneShot 对齐，
 * 仅把 findPathToPois 的 createPath 改为异步并在后续 tick 轮询）；关闭时直接返回原版 OneShot。
 */
@Mixin(value = AcquirePoi.class, priority = 1100)
public abstract class AcquirePoiMixin {

    @Inject(
        method = "create(Ljava/util/function/Predicate;Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;ZLjava/util/Optional;)Lnet/minecraft/world/entity/ai/behavior/BehaviorControl;",
        at = @At("HEAD"), cancellable = true)
    private static void fasterentity$useAsyncAcquirePoi(Predicate<Holder<PoiType>> poiType,
                                                        MemoryModuleType<GlobalPos> memory,
                                                        MemoryModuleType<GlobalPos> absentMemory,
                                                        boolean checkBaby, Optional<Byte> eventId,
                                                        CallbackInfoReturnable<BehaviorControl<PathfinderMob>> cir) {
        if (!FeatureFlags.asyncPathfinding || !FeatureFlags.asyncBrainBehaviors) {
            return;
        }
        cir.setReturnValue(new AsyncAcquirePoiControl(poiType, memory, absentMemory, checkBaby, eventId));
    }
}
