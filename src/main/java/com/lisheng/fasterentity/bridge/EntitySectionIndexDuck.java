package com.lisheng.fasterentity.bridge;

import net.minecraft.world.entity.Entity;

/** 由 {@code EntitySectionMixin} 实现：设置区块段 key、维护实体宽相索引。 */
public interface EntitySectionIndexDuck {

    void fasterentity$setSectionKey(long sectionKey);

    /** 实体碰撞箱变化后调用（同 section 内移动子格时增删桶）。 */
    void fasterentity$indexUpdate(Entity entity);

    /** 实体离开本区块段时调用（EntitySection.remove TAIL / 跨段移动）。 */
    void fasterentity$indexRemoveEntity(Entity entity);
}
