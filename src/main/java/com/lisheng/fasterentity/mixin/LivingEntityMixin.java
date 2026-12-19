package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.common.ForgeHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * {@code LivingEntity.onClimbable()} 同 tick 结果缓存：
 * Forge 的 {@code ForgeHooks.isLivingOnLadder} 默认开启 {@code fullBoundingBoxLadders}，每次调用都会遍历实体碰撞箱
 * 覆盖的所有方块，逐个 {@code level.getBlockState} 并做 {@code BlockTags.CLIMBABLE} 标签查询（Holder.Reference → SetN.contains）；
 * 而 {@code onClimbable()} 会被 {@code isPushable()}（密集挤压时每对相邻实体都会调用）、{@code aiStep} 等处每 tick 多次触发。
 * spark 显示 ladder 标签查询占服务器线程约 2.4%，并贡献了明显的 getBlockState 开销。
 *
 * <p>这里按 {@code tickCount + blockPosition + 碰撞箱覆盖的方块范围} 缓存同 tick 结果：
 * 命中时直接返回布尔值并在有梯子时恢复 {@code lastClimbablePos}（与原版副作用一致）；
 * 未命中时才调用原版 {@code ForgeHooks.isLivingOnLadder} 并更新 {@code lastClimbablePos}。
 * 旁观者直接交回原版返回 false。由 {@code ai.fastLadderCheck}（toggle ladder）控制，关闭时原版方法照常执行。
 */
@Mixin(value = LivingEntity.class, priority = 1100)
public abstract class LivingEntityMixin {

    @Shadow private Optional<BlockPos> lastClimbablePos;

    @Unique private int fasterai$climbTick = Integer.MIN_VALUE;
    @Unique private int fasterai$climbBpX;
    @Unique private int fasterai$climbBpY;
    @Unique private int fasterai$climbBpZ;
    @Unique private int fasterai$climbX0;
    @Unique private int fasterai$climbY0;
    @Unique private int fasterai$climbZ0;
    @Unique private int fasterai$climbX1;
    @Unique private int fasterai$climbY1;
    @Unique private int fasterai$climbZ1;
    @Unique private boolean fasterai$climbResult;
    @Unique private Optional<BlockPos> fasterai$climbFound = Optional.empty();

    @Inject(method = "onClimbable", at = @At("HEAD"), cancellable = true)
    private void fasterai$onClimbableCached(CallbackInfoReturnable<Boolean> cir) {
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
        int x0 = Mth.floor(bb.minX);
        int y0 = Mth.floor(bb.minY);
        int z0 = Mth.floor(bb.minZ);
        int x1 = Mth.ceil(bb.maxX) - 1;
        int y1 = Mth.ceil(bb.maxY) - 1;
        int z1 = Mth.ceil(bb.maxZ) - 1;
        if (this.fasterai$climbTick == tick
            && this.fasterai$climbBpX == bp.getX() && this.fasterai$climbBpY == bp.getY() && this.fasterai$climbBpZ == bp.getZ()
            && this.fasterai$climbX0 == x0 && this.fasterai$climbY0 == y0 && this.fasterai$climbZ0 == z0
            && this.fasterai$climbX1 == x1 && this.fasterai$climbY1 == y1 && this.fasterai$climbZ1 == z1) {
            if (this.fasterai$climbFound.isPresent()) {
                this.lastClimbablePos = this.fasterai$climbFound;
            }
            cir.setReturnValue(this.fasterai$climbResult);
            return;
        }
        Optional<BlockPos> ladderPos = ForgeHooks.isLivingOnLadder(self.getFeetBlockState(), self.level(), bp, self);
        boolean result = ladderPos.isPresent();
        if (result) {
            this.lastClimbablePos = ladderPos;
        }
        this.fasterai$climbTick = tick;
        this.fasterai$climbBpX = bp.getX();
        this.fasterai$climbBpY = bp.getY();
        this.fasterai$climbBpZ = bp.getZ();
        this.fasterai$climbX0 = x0;
        this.fasterai$climbY0 = y0;
        this.fasterai$climbZ0 = z0;
        this.fasterai$climbX1 = x1;
        this.fasterai$climbY1 = y1;
        this.fasterai$climbZ1 = z1;
        this.fasterai$climbResult = result;
        this.fasterai$climbFound = ladderPos;
        cir.setReturnValue(result);
    }
}
