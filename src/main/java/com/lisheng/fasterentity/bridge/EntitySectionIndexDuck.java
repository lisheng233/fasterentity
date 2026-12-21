package com.lisheng.fasterentity.bridge;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;

import java.util.List;

/** 由 {@code EntitySectionMixin} 实现：设置区块段 key、维护实体宽相索引。 */
public interface EntitySectionIndexDuck {

    void fasterentity$setSectionKey(long sectionKey);

    /** 实体碰撞箱变化后调用（同 section 内移动子格时增删桶）。 */
    void fasterentity$indexUpdate(Entity entity);

    /** 实体离开本区块段时调用（EntitySection.remove TAIL / 跨段移动）。 */
    void fasterentity$indexRemoveEntity(Entity entity);

    /**
     * 直接遍历本区块段按类缓存的 LivingEntity 列表，把 AABB 相交且存活的实体按原顺序加入 out。
     * 等价于原版 {@code EntitySection.getEntities(forClass(LivingEntity.class), box, consumer)} 的过滤结果，
     * 但省去 EntityTypeTest / 消费者 lambda / EntityAccess 接口调用，供 NearestLivingEntitySensor 使用。
     */
    void fasterentity$collectLivingInBox(AABB box, LivingEntity exclude, List<LivingEntity> out);

    /** 按类缓存直接遍历本区块段的 clazz 实例列表，把 AABB 相交的实体按原顺序加入 out（不检查存活等谓词）。 */
    void fasterentity$collectClassInBox(Class<?> clazz, AABB box, List out);
}
