package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * {@link NearestVisibleLivingEntities} 的构造器会按整个附近实体列表大小预分配 LOS 结果缓存
 * （{@code new Object2BooleanOpenHashMap<>(list.size())}），但大多数实例在一次扫描里只会查询
 * 其中极少数目标（VillagerHostilesSensor / VillagerBabiesSensor 等）。把初始容量压到至多 16，
 * 哈希表语义不变、按需自动扩容，避免每次扫描都清零数百/上千槽位。
 */
@Mixin(value = NearestVisibleLivingEntities.class, priority = 1100)
public abstract class NearestVisibleLivingEntitiesMixin {

    @ModifyArg(
        method = "<init>(Lnet/minecraft/world/entity/LivingEntity;Ljava/util/List;)V",
        at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/Object2BooleanOpenHashMap;<init>(I)V", remap = false),
        index = 0)
    private int fasterentity$capInitialCapacity(int expectedSize) {
        if (!FeatureFlags.brainOptimization) {
            return expectedSize;
        }
        return Math.min(expectedSize, 16);
    }
}
