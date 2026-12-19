package com.lisheng.fasterentity.mixin;

import net.minecraft.core.Cursor3D;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取/设置 Cursor3D 的 index/end，供 BlockCollisionsMixin 在自管遍历耗尽时让原版游标也处于耗尽状态。 */
@Mixin(Cursor3D.class)
public interface Cursor3DAccessor {

    @Accessor("index")
    void fasterentity$setIndex(int index);

    @Accessor("end")
    int fasterentity$end();
}
