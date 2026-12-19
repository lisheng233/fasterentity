package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.bridge.LevelChunkSectionFluidDuck;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 区块段流体存在性缓存：{@code Entity.updateFluidHeightAndDoFluidPushing} 每 tick 对每个实体的 AABB 逐格调用
 * {@code level.getFluidState}；在绝大多数无水区域完全是浪费。这里在 {@link LevelChunkSection} 上缓存
 * 「调色板中是否存在流体状态非空的方块」（{@link #maybeHas} 只遍历调色板条目，开销很小），
 * 方块变更（{@code setBlockState}）或网络 read 时失效。供 {@code EntityMixin} 的流体扫描快速路径使用。
 */
@Mixin(value = LevelChunkSection.class, priority = 1100)
public abstract class LevelChunkSectionMixin implements LevelChunkSectionFluidDuck {

    /** 0 = 未计算，1 = 无流体，2 = 含流体。 */
    @Unique private byte fasterai$fluidPresence;
    /** 0 = 未计算，1 = 无 MOVING_PISTON，2 = 含 MOVING_PISTON。 */
    @Unique private byte fasterai$movingPistonPresence;

    @Shadow
    public abstract boolean maybeHas(java.util.function.Predicate<BlockState> predicate);

    @Inject(method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;",
        at = @At("HEAD"))
    private void fasterai$invalidateOnSetBlock(int x, int y, int z, BlockState state, boolean moved,
                                               CallbackInfoReturnable<BlockState> cir) {
        this.fasterai$fluidPresence = 0;
        this.fasterai$movingPistonPresence = 0;
    }

    @Inject(method = "read(Lnet/minecraft/network/FriendlyByteBuf;)V", at = @At("HEAD"))
    private void fasterai$invalidateOnRead(FriendlyByteBuf buf, CallbackInfo ci) {
        this.fasterai$fluidPresence = 0;
        this.fasterai$movingPistonPresence = 0;
    }

    @Override
    public boolean fasterai$hasFluid() {
        byte presence = this.fasterai$fluidPresence;
        if (presence == 0) {
            boolean has = this.maybeHas(state -> !state.getFluidState().isEmpty());
            presence = (byte) (has ? 2 : 1);
            this.fasterai$fluidPresence = presence;
        }
        return presence == 2;
    }

    @Override
    public boolean fasterai$hasMovingPiston() {
        byte presence = this.fasterai$movingPistonPresence;
        if (presence == 0) {
            boolean has = this.maybeHas(state -> state.is(Blocks.MOVING_PISTON));
            presence = (byte) (has ? 2 : 1);
            this.fasterai$movingPistonPresence = presence;
        }
        return presence == 2;
    }
}
