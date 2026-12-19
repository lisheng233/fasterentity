package com.lisheng.fasterentity.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 读取 {@link EntitySectionStorage} 的原始区块段表，供 {@link EntitySectionStorageMixin} 直接用坐标查表。
 */
@Mixin(EntitySectionStorage.class)
public interface EntitySectionStorageAccessor {

    @Accessor("sections")
    Long2ObjectMap<EntitySection<?>> fasterentity$sections();
}
