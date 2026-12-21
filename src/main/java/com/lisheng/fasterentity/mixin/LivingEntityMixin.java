package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.common.CommonHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * {@code LivingEntity.onClimbable()} 同 tick 结果缓存：
 * NeoForge 的 {@code CommonHooks.isLivingOnLadder} 默认开启 {@code fullBoundingBoxLadders}，每次调用都会遍历实体碰撞箱
 * 覆盖的所有方块，逐个 {@code level.getBlockState} 并做 {@code BlockTags.CLIMBABLE} 标签查询（Holder.Reference → SetN.contains）；
 * 而 {@code onClimbable()} 会被 {@code isPushable()}（密集挤压时每对相邻实体都会调用）、{@code aiStep} 等处每 tick 多次触发。
 * spark 显示 ladder 标签查询占服务器线程约 2.4%，并贡献了明显的 getBlockState 开销。
 *
 * <p>这里按 {@code tickCount + blockPosition 引用 + AABB 引用} 缓存同 tick 结果：
 * 原版 {@link AABB} 所有字段均为 final、{@code Entity.setBoundingBox} 总是替换引用，{@code BlockPos} 不可变且
 * {@code Entity.blockPosition} 只在跨方块时换新对象，因此两个引用比较就能代表当前碰撞箱/方块位置，避免每次命中都做
 * 6 次 {@code Mth.floor/ceil} 与 9 个整数字段比较。命中时直接返回布尔值并在有梯子时恢复 {@code lastClimbablePos}
 * （与原版副作用一致）；未命中时才调用原版 {@code CommonHooks.isLivingOnLadder} 并更新 {@code lastClimbablePos}。
 * 旁观者直接交回原版返回 false。由 {@code ai.fastLadderCheck}（toggle ladder）控制，关闭时原版方法照常执行。
 */
@Mixin(value = LivingEntity.class, priority = 1100)
public abstract class LivingEntityMixin {

    @Shadow private Optional<BlockPos> lastClimbablePos;

    @Unique private int fasterentity$climbTick = Integer.MIN_VALUE;
    @Unique private BlockPos fasterentity$climbBp;
    @Unique private AABB fasterentity$climbBb;
    @Unique private boolean fasterentity$climbResult;
    @Unique private Optional<BlockPos> fasterentity$climbFound = Optional.empty();

    @Inject(method = "onClimbable", at = @At("HEAD"), cancellable = true)
    private void fasterentity$onClimbableCached(CallbackInfoReturnable<Boolean> cir) {
        if (!FeatureFlags.fastLadderCheck) {
            return;
        }
        LivingEntity self = (LivingEntity) (Object) this;
        if (self.isSpectator()) {
            return; // 原版返回 false
        }
        int tick = self.tickCount;
        BlockPos bp = self.blockPosition();
        AABB bb = self.getBoundingBox();
        if (this.fasterentity$climbTick == tick && this.fasterentity$climbBp == bp && this.fasterentity$climbBb == bb) {
            if (this.fasterentity$climbResult) {
                this.lastClimbablePos = this.fasterentity$climbFound;
            }
            cir.setReturnValue(this.fasterentity$climbResult);
            return;
        }
        Optional<BlockPos> ladderPos = CommonHooks.isLivingOnLadder(self.getInBlockState(), self.level(), bp, self);
        boolean result = ladderPos.isPresent();
        if (result) {
            this.lastClimbablePos = ladderPos;
        }
        this.fasterentity$climbTick = tick;
        this.fasterentity$climbBp = bp;
        this.fasterentity$climbBb = bb;
        this.fasterentity$climbResult = result;
        this.fasterentity$climbFound = ladderPos;
        cir.setReturnValue(result);
    }
}
