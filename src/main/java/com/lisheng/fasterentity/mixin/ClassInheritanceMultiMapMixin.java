package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.ClassInheritanceMultiMapDuck;
import net.minecraft.util.ClassInheritanceMultiMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Exposes raw backing lists of 1.12.2 ClassInheritanceMultiMap without Guava iterator/filter wrappers. */
@Mixin(value = ClassInheritanceMultiMap.class, priority = 1100)
public abstract class ClassInheritanceMultiMapMixin implements ClassInheritanceMultiMapDuck {

    @Shadow @Final private Map<Class<?>, List<Object>> map;
    @Shadow @Final private Set<Class<?>> knownKeys;
    @Shadow @Final private Class<?> baseClass;
    @Shadow @Final private List<Object> values;

    @Shadow
    protected abstract void createLookup(Class<?> clazz);

    @Override
    public List<Object> fasterentity$rawValues() {
        return this.values;
    }

    @Override
    public List<Object> fasterentity$rawListFor(Class<?> clazz) {
        if (!this.baseClass.isAssignableFrom(clazz)) {
            throw new IllegalArgumentException("Don't know how to search for " + clazz);
        }
        if (!this.knownKeys.contains(clazz)) {
            this.createLookup(clazz);
        }
        return this.map.get(clazz);
    }
}
