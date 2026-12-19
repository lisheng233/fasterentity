package com.lisheng.fasterentity.ai;

/** 宽相查询的线程本地暂存（匹配实体 + 排序键），可重入时临时新建。 */
public final class BroadphaseScratch {

    public Object[] entities = new Object[32];
    public long[] orders = new long[32];
    public boolean inUse;

    public void ensureCapacity(int n) {
        if (entities.length >= n) {
            return;
        }
        int cap = entities.length;
        while (cap < n) {
            cap <<= 1;
        }
        Object[] newEntities = new Object[cap];
        System.arraycopy(entities, 0, newEntities, 0, entities.length);
        entities = newEntities;
        long[] newOrders = new long[cap];
        System.arraycopy(orders, 0, newOrders, 0, orders.length);
        orders = newOrders;
    }
}
