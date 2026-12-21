package com.lisheng.fasterentity.ai;

/** Scratch buffers for broadphase queries (one per section index; temporary fallback on reentrancy). */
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
