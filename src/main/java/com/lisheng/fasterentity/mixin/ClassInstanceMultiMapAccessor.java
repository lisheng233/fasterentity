package com.lisheng.fasterentity.mixin;

import net.minecraft.util.ClassInstanceMultiMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;
import java.util.Map;

/**
 * 读取 {@link ClassInstanceMultiMap} 内部的原始实例列表与按类缓存表，
 * 供 {@link EntitySectionMixin} 绕过 Guava 不可变迭代器包装直接遍历。
 */
@Mixin(ClassInstanceMultiMap.class)
public interface ClassInstanceMultiMapAccessor {

    @Accessor("allInstances")
    List<Object> fasterentity$allInstances();

    @Accessor("byClass")
    Map<Class<?>, List<Object>> fasterentity$byClass();
}
