package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.world.entity.ai.sensing.Sensing;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 视线缓存跨 tick 复用：原版 {@link Sensing#tick()} 每 tick 清空 seen/unseen 集合，
 * 于是同一对生物每 tick 都要重新做一次射线检测（hasLineOfSight）。
 *
 * <p>配置 {@code ai.lineOfSightCacheTicks = N}：默认 1 完全保持原版每 tick 清空；
 * 设为 N（2..20）时每 N tick 才清空一次，最多复用 (N-1) 个额外 tick 的视线结果（轻微行为变化，默认关闭）。
 */
@Mixin(Sensing.class)
public abstract class SensingMixin {

    @Unique private int fasterentity$age;

    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true)
    private void fasterentity$tick(CallbackInfo ci) {
        int ttl = FeatureFlags.effectiveLosCacheTicks();
        if (ttl <= 1) {
            this.fasterentity$age = 0;
            return;
        }
        if (this.fasterentity$age + 1 < ttl) {
            this.fasterentity$age++;
            ci.cancel();
        } else {
            this.fasterentity$age = 0;
        }
    }
}
