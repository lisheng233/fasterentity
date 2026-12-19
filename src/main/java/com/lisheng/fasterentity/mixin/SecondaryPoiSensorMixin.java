package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.sensing.SecondaryPoiSensor;
import net.minecraft.world.entity.npc.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@link SecondaryPoiSensor}（村民次要职业点传感器，每 40 tick 扫描一次）：
 * 原版 {@code doTick} 对以村民为中心的 9×5×9 = 405 个方块逐个调用 {@code level.getBlockState(pos)}，
 * 再判断方块是否属于当前职业的 {@code secondaryPoi()} 集合。
 * 对于无职业村民（{@code VillagerProfession.NONE.secondaryPoi()} 为空集），所有 405 次方块查询都是白做；
 * 1000 村民场景中该传感器占服务器线程约 1%+，并贡献了明显的 {@code Level.getBlockState / LevelReader.getChunk} 开销。
 *
 * <p>快速路径：当 {@code secondaryPoi()} 为空时，扫描结果必然为空列表，直接执行原版的
 * {@code brain.eraseMemory(SECONDARY_JOB_SITE)} 并返回，语义与原版完全一致。
 * 由 {@code ai.brainOptimization} 控制；关闭时原版方法照常执行。
 */
@Mixin(value = SecondaryPoiSensor.class, priority = 1100)
public abstract class SecondaryPoiSensorMixin {

    @Inject(method = "doTick", at = @At("HEAD"), cancellable = true)
    private void fasterentity$skipEmptySecondaryPoi(ServerLevel level, Villager villager, CallbackInfo ci) {
        if (!FeatureFlags.brainOptimization) {
            return;
        }
        if (villager.getVillagerData().getProfession().secondaryPoi().isEmpty()) {
            villager.getBrain().eraseMemory(MemoryModuleType.SECONDARY_JOB_SITE);
            ci.cancel();
        }
    }
}
