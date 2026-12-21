package com.lisheng.fasterentity.mixin;

import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 读取 {@link LevelEntityGetterAdapter} 内部的 {@link EntitySectionStorage}，
 * 供 {@code NearestLivingEntitySensorMixin} 直接遍历区块段按类列表（保持与原版一致的访问顺序）。
 */
@Mixin(LevelEntityGetterAdapter.class)
public interface LevelEntityGetterAdapterAccessor {

    @Accessor("sectionStorage")
    EntitySectionStorage<?> fasterentity$sectionStorage();
}
