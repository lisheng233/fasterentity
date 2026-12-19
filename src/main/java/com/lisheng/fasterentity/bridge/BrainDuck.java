package com.lisheng.fasterentity.bridge;

import com.lisheng.fasterentity.ai.EntityBroadphaseState;

/** 由 {@code BrainMixin} 实现：判断 Brain 是否有行为表/传感器，并暴露记忆版本号。 */
public interface BrainDuck {

    boolean fasterentity$hasAiBehaviorTable();

    /** 记忆内容变化的版本号（setMemoryInternal / clearMemories / 过期擦除时递增），用于行为记忆条件缓存失效。 */
    int fasterentity$getMemoryVersion();
}
