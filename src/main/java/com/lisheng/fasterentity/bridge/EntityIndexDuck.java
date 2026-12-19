package com.lisheng.fasterentity.bridge;

import com.lisheng.fasterentity.ai.EntityBroadphaseState;

/** 由 {@code EntityMixin} 实现：访问实体在宽相索引中的状态。 */
public interface EntityIndexDuck {

    EntityBroadphaseState fasterentity$bpGetState();

    EntityBroadphaseState fasterentity$bpGetOrCreateState();
}
