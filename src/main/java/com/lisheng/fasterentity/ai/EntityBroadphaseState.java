package com.lisheng.fasterentity.ai;

import net.minecraft.entity.Entity;
import net.minecraft.util.math.AxisAlignedBB;

/** Per-entity broadphase state stored on Entity via EntityMixin; only touched on the main thread. */
public final class EntityBroadphaseState {

    public Entity entity;
    public AxisAlignedBB box;
    /** Owning section index; null when the entity is not currently indexed. */
    public ChunkSectionIndex section;
    /** Insertion order within the owning chunk section (mirrors ClassInheritanceMultiMap insertion order). */
    public long order;
    /** Packed cell range: -2 unindexed, -1 oversized. */
    public int cells = -2;
    /** Dedup stamp for queries spanning multiple cells. */
    public long stamp;
}
