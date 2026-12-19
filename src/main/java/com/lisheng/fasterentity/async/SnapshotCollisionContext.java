package com.lisheng.fasterentity.async;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * 主线程捕获的最小碰撞上下文（对应原版 {@code EntityCollisionContext.of(mob)} 的只读快照）。
 *
 * <p>原版寻路在 {@code level.noCollision(mob, box)} 时使用实体上下文计算方块碰撞形状；
 * 脚手架、细雪、液体等方块的形状依赖 isAbove / isDescending / canStandOnFluid。
 * 为了让工作线程的碰撞结果与原版一致，同时不把 Mob 暴露给工作线程，这里只捕获这几个标量/引用：
 * 实体脚底 Y、是否下降、主手物品、对水/岩浆的 canStandOnFluid 结果。
 */
public final class SnapshotCollisionContext implements CollisionContext {

    private final boolean descending;
    private final double entityBottom;
    @Nullable
    private final Item mainHandItem;
    private final boolean canStandWater;
    private final boolean canStandLava;

    private SnapshotCollisionContext(boolean descending, double entityBottom, @Nullable Item mainHandItem,
                                     boolean canStandWater, boolean canStandLava) {
        this.descending = descending;
        this.entityBottom = entityBottom;
        this.mainHandItem = mainHandItem;
        this.canStandWater = canStandWater;
        this.canStandLava = canStandLava;
    }

    public static SnapshotCollisionContext capture(Mob mob) {
        ItemStack stack = mob.getMainHandItem();
        Item item = stack.isEmpty() ? null : stack.getItem();
        boolean water = mob.canStandOnFluid(net.minecraft.world.level.material.Fluids.WATER.defaultFluidState())
            || mob.canStandOnFluid(net.minecraft.world.level.material.Fluids.FLOWING_WATER.defaultFluidState());
        boolean lava = mob.canStandOnFluid(net.minecraft.world.level.material.Fluids.LAVA.defaultFluidState())
            || mob.canStandOnFluid(net.minecraft.world.level.material.Fluids.FLOWING_LAVA.defaultFluidState());
        return new SnapshotCollisionContext(mob.isDescending(), mob.getY(), item, water, lava);
    }

    @Override
    public boolean isDescending() {
        return this.descending;
    }

    @Override
    public boolean isAbove(VoxelShape shape, BlockPos pos, boolean defaultValue) {
        return this.entityBottom > (double) pos.getY() + shape.max(net.minecraft.core.Direction.Axis.Y) - (double) 1.0E-5F;
    }

    @Override
    public boolean isHoldingItem(Item item) {
        return this.mainHandItem != null && this.mainHandItem == item;
    }

    @Override
    public boolean canStandOnFluid(FluidState aboveFluid, FluidState fluid) {
        boolean stands = this.canStandLava && fluid.is(FluidTags.LAVA) || this.canStandWater && fluid.is(FluidTags.WATER);
        return stands && !aboveFluid.getType().isSame(fluid.getType());
    }
}
