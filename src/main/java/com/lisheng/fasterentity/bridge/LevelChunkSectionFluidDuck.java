package com.lisheng.fasterentity.bridge;

/** 由 {@code LevelChunkSectionMixin} 实现：缓存该 16³ 区块段的调色板特征（流体 / 移动活塞）。 */
public interface LevelChunkSectionFluidDuck {

    boolean fasterentity$hasFluid();

    /** 该区块段调色板是否含 {@code MOVING_PISTON}（没有时 BlockCollisions 可直接跳过 edge 型格子）。 */
    boolean fasterentity$hasMovingPiston();

    /** 区块段内容版本号：setBlockState / read 时递增，供寻路快照拷贝缓存判断是否可复用。 */
    int fasterentity$contentVersion();
}
