package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.CollisionExtendsCache;
import com.lisheng.fasterentity.ai.EntityBroadphaseState;
import com.lisheng.fasterentity.bridge.EntityIndexDuck;
import com.lisheng.fasterentity.bridge.EntitySectionIndexDuck;
import com.lisheng.fasterentity.bridge.LevelChunkSectionFluidDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Predicate;

/**
 * 实体侧优化：
 * <ol>
 *   <li><b>碰撞箱变化通知</b>：原版 {@code Entity.bb} 是 private，所有更新都会经过 final 的
 *       {@link Entity#setBoundingBox(AABB)}（{@code setPos/move/refreshDimensions} 均调用它）。
 *       这里在 TAIL 通知所在 {@code EntitySection} 的宽相索引；实体尚未进入 section 时不做事。</li>
 *   <li><b>无流体区域跳过流体扫描</b>（{@code ai.fastFluidCheck}）：{@code updateFluidHeightAndDoFluidPushing(Predicate)}
 *       每 tick 对实体 AABB 内所有方块调用 {@code level.getFluidState}。若 AABB 覆盖的所有区块段经
 *       {@link LevelChunkSectionFluidDuck#fasterentity$hasFluid()} 判定都不含流体方块，原版循环不会产生任何
 *       interimCalcs 更新、也不会改变任何状态（等价于空循环），可直接返回。遇到未加载/非 LevelChunk getter 时保守回退原版。</li>
 * </ol>
 */
@Mixin(value = Entity.class, priority = 1100)
public abstract class EntityMixin implements EntityIndexDuck {

    @Unique private EntityBroadphaseState fasterentity$bpState;

    // ---- 同 tick 方块状态缓存（供 getOnPos / getBlockStateOnLegacy / getBlockStateOn 复用）----
    @Unique private BlockPos fasterentity$cachedStatePos;
    @Unique private BlockState fasterentity$cachedState;
    @Unique private int fasterentity$cachedStateTick = Integer.MIN_VALUE;
    // ---- collisionExtendsVertically 状态缓存（仅默认实现的状态无关方块）----
    @Unique private BlockState fasterentity$extendsState;
    @Unique private boolean fasterentity$extendsValue;
    @Unique private boolean fasterentity$extendsCacheable;

    @Override
    public EntityBroadphaseState fasterentity$bpGetState() {
        return this.fasterentity$bpState;
    }

    @Override
    public EntityBroadphaseState fasterentity$bpGetOrCreateState() {
        EntityBroadphaseState state = this.fasterentity$bpState;
        if (state == null) {
            state = new EntityBroadphaseState();
            this.fasterentity$bpState = state;
        }
        return state;
    }

    @Inject(method = "setBoundingBox", at = @At("TAIL"))
    private void fasterentity$afterSetBoundingBox(AABB box, CallbackInfo ci) {
        EntityBroadphaseState state = this.fasterentity$bpState;
        if (state != null && state.section != null) {
            ((EntitySectionIndexDuck) state.section).fasterentity$indexUpdate((Entity) (Object) this);
        }
    }

    @Inject(method = "updateFluidHeightAndDoFluidPushing(Ljava/util/function/Predicate;)V",
        at = @At("HEAD"), cancellable = true, remap = false)
    private void fasterentity$skipFluidScanWhenDry(Predicate<?> shouldUpdate, CallbackInfo ci) {
        if (!FeatureFlags.fastFluidCheck) {
            return;
        }
        if (this.fasterentity$hasNoFluidInAABB()) {
            ci.cancel();
        }
    }

    @Unique
    private BlockState fasterentity$getCachedBlockState(BlockPos pos) {
        Entity self = (Entity) (Object) this;
        int tick = self.tickCount;
        if (this.fasterentity$cachedStateTick == tick && this.fasterentity$cachedStatePos != null
            && this.fasterentity$cachedStatePos.equals(pos)) {
            return this.fasterentity$cachedState;
        }
        BlockState state = self.level().getBlockState(pos);
        this.fasterentity$cachedStatePos = pos;
        this.fasterentity$cachedState = state;
        this.fasterentity$cachedStateTick = tick;
        return state;
    }

    @Unique
    private boolean fasterentity$collisionExtendsVertically(BlockState state, BlockPos pos) {
        if (state == this.fasterentity$extendsState && this.fasterentity$extendsCacheable) {
            return this.fasterentity$extendsValue;
        }
        Entity self = (Entity) (Object) this;
        boolean value = state.collisionExtendsVertically(self.level(), pos, self);
        boolean cacheable = CollisionExtendsCache.isStateOnly(state.getBlock());
        this.fasterentity$extendsCacheable = cacheable;
        this.fasterentity$extendsState = cacheable ? state : null;
        this.fasterentity$extendsValue = value;
        return value;
    }

    @Inject(method = "getOnPos(F)Lnet/minecraft/core/BlockPos;", at = @At("HEAD"), cancellable = true)
    private void fasterentity$getOnPosCached(float offset, CallbackInfoReturnable<BlockPos> cir) {
        if (!FeatureFlags.fastEntityBlockCache) {
            return;
        }
        Entity self = (Entity) (Object) this;
        if (self.mainSupportingBlockPos.isPresent()) {
            BlockPos blockpos = self.mainSupportingBlockPos.get();
            if (!(offset > 1.0E-5F)) {
                cir.setReturnValue(blockpos);
                return;
            }
            BlockState state = this.fasterentity$getCachedBlockState(blockpos);
            if (!((double) offset <= 0.5D) || !this.fasterentity$collisionExtendsVertically(state, blockpos)) {
                cir.setReturnValue(blockpos.atY(Mth.floor(self.position().y - (double) offset)));
            } else {
                cir.setReturnValue(blockpos);
            }
            return;
        }
        int x = Mth.floor(self.position().x);
        int y = Mth.floor(self.position().y - (double) offset);
        int z = Mth.floor(self.position().z);
        cir.setReturnValue(new BlockPos(x, y, z));
    }

    @Inject(method = "getBlockStateOnLegacy", at = @At("HEAD"), cancellable = true)
    private void fasterentity$getBlockStateOnLegacyCached(CallbackInfoReturnable<BlockState> cir) {
        if (!FeatureFlags.fastEntityBlockCache) {
            return;
        }
        Entity self = (Entity) (Object) this;
        cir.setReturnValue(this.fasterentity$getCachedBlockState(self.getOnPosLegacy()));
    }

    @Inject(method = "getBlockStateOn", at = @At("HEAD"), cancellable = true)
    private void fasterentity$getBlockStateOnCached(CallbackInfoReturnable<BlockState> cir) {
        if (!FeatureFlags.fastEntityBlockCache) {
            return;
        }
        Entity self = (Entity) (Object) this;
        cir.setReturnValue(this.fasterentity$getCachedBlockState(self.getOnPos()));
    }

    /**
     * 判断实体碰撞箱（deflate 0.001，与原版流体扫描一致）覆盖的所有方块都处于不含流体方块的区块段。
     * 任一所涉 chunk 不是已加载的 LevelChunk 时返回 false（回退原版处理未加载/特殊 getter）。
     */
    @Unique
    private boolean fasterentity$hasNoFluidInAABB() {
        Entity self = (Entity) (Object) this;
        AABB bb = self.getBoundingBox();
        // 等价于 getBoundingBox().deflate(0.001D) 后再 floor/ceil，但不分配 AABB 对象
        int x0 = Mth.floor(bb.minX + 0.001D);
        int x1 = Mth.ceil(bb.maxX - 0.001D);
        int y0 = Mth.floor(bb.minY + 0.001D);
        int y1 = Mth.ceil(bb.maxY - 0.001D);
        int z0 = Mth.floor(bb.minZ + 0.001D);
        int z1 = Mth.ceil(bb.maxZ - 0.001D);
        if (x0 >= x1 || z0 >= z1) {
            return true;
        }
        Level level = self.level();
        int minSection = level.getMinSection();
        int sx0 = x0 >> 4;
        int sx1 = (x1 - 1) >> 4;
        int sz0 = z0 >> 4;
        int sz1 = (z1 - 1) >> 4;
        int sy0 = (y0 >> 4) - minSection;
        int sy1 = ((y1 - 1) >> 4) - minSection;
        for (int cx = sx0; cx <= sx1; cx++) {
            for (int cz = sz0; cz <= sz1; cz++) {
                BlockGetter getter = level.getChunkForCollisions(cx, cz);
                if (!(getter instanceof LevelChunk chunk)) {
                    return false;
                }
                LevelChunkSection[] sections = chunk.getSections();
                int a = Math.max(0, sy0);
                int b = Math.min(sections.length - 1, sy1);
                for (int sy = a; sy <= b; sy++) {
                    LevelChunkSection section = sections[sy];
                    if (section == null || section.hasOnlyAir()) {
                        continue;
                    }
                    if (((LevelChunkSectionFluidDuck) (Object) section).fasterentity$hasFluid()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }
}