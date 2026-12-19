package com.lisheng.fasterentity.bridge;

/** 由 {@code ServerEntityMixin} 实现：判断该实体当前是否需要发送同步包（有观察者，或实体本身是 ServerPlayer）。 */
public interface ServerEntityDuck {

    boolean fasterentity$shouldSync();
}
