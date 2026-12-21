package com.lisheng.fasterentity.bridge;

import java.util.List;

/** Raw backing-list access for 1.12.2 ClassInheritanceMultiMap (avoids Guava iterator/filter wrappers). */
public interface ClassInheritanceMultiMapDuck {
    List<Object> fasterentity$rawValues();

    List<Object> fasterentity$rawListFor(Class<?> clazz);
}
