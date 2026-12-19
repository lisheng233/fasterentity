package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.GoalFlagsDuck;
import net.minecraft.world.entity.ai.goal.Goal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.EnumSet;

/**
 * {@link Goal} 标志位掩码缓存：
 * {@code GoalSelectorMixin} 每 tick 在 goalCleanup / goalUpdate 中检查每个 Goal 的标志位，
 * 原先每次调用 {@code WrappedGoal.getFlags()} 返回 EnumSet 后再做 4 次 {@code EnumSet.contains}。
 * 这里在 Goal 首次查询时通过 {@code getFlags()} 计算 4 位掩码并缓存（尊重子类覆盖），
 * {@code setFlags} 时标脏（Goal 的标志位修改入口）。
 */
@Mixin(value = Goal.class, priority = 1100)
public abstract class GoalMixin implements GoalFlagsDuck {

    @Unique private int fasterentity$flagsMask;
    @Unique private boolean fasterentity$flagsMaskDirty = true;

    @Override
    public int fasterentity$flagsMask() {
        if (this.fasterentity$flagsMaskDirty) {
            this.fasterentity$flagsMask = GoalFlagsDuck.computeMask(((Goal) (Object) this).getFlags());
            this.fasterentity$flagsMaskDirty = false;
        }
        return this.fasterentity$flagsMask;
    }

    @Inject(method = "setFlags", at = @At("TAIL"))
    private void fasterentity$afterSetFlags(EnumSet<Goal.Flag> flags, CallbackInfo ci) {
        this.fasterentity$flagsMaskDirty = true;
    }
}
