package com.lisheng.fasterentity.ai;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;

/**
 * 实体在宽相索引中的状态（通过 {@code EntityMixin} 字段挂在每个 Entity 上，首次进入区块段索引时创建）。
 * 仅在服务端/客户端主线程维护，查询时仅在主线程读取（客户端渲染线程不直接访问 EntitySection 查询）。
 */
public final class EntityBroadphaseState {

    /** 反向引用：桶/oversized 列表直接存 state，查询时免去接口转换与 entity 取回。 */
    public Entity entity;

    /** 当前碰撞箱引用（AABB 不可变、setBoundingBox 总是替换；由 EntityMixin TAIL 同步），候选过滤时无需先取 entity。 */
    public AABB box;

    /** 当前所属 EntitySection（尚未进入任何 section 时为 null）。 */
    public EntitySection<?> section;

    /** 在当前 EntitySection 内的插入顺序（与 ClassInstanceMultiMap.allInstances 的相对顺序一致），用于还原查询结果顺序。 */
    public long order;

    /** 打包后的局部子格范围；-2 = 未索引，-1 = 超大实体（独立列表，每次扫描）。 */
    public int cells = -2;

    /** 查询去重时间戳（同一实体跨多个子格只收集一次）。 */
    public int stamp;
}
