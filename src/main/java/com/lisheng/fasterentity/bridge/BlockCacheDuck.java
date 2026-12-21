package com.lisheng.fasterentity.bridge;

/** Per-block-instance cache flags added to {@code Block} by BlockMixin (cached at first use). */
public interface BlockCacheDuck {

    int fasterentity$getHazardFlags();

    void fasterentity$setHazardFlags(int flags);

    int fasterentity$getPlainFlags();

    void fasterentity$setPlainFlags(int flags);

    int fasterentity$getPassableFlags();

    void fasterentity$setPassableFlags(int flags);
}
