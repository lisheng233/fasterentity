package com.lisheng.fasterentity.bridge;

import com.lisheng.fasterentity.ai.EntityBroadphaseState;

/** Entity mixin bridge for per-entity broadphase state. */
public interface EntityIndexDuck {
    EntityBroadphaseState fasterentity$bpGetState();

    EntityBroadphaseState fasterentity$bpGetOrCreateState();
}
