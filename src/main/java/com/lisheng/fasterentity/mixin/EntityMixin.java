package com.lisheng.fasterentity.mixin;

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
 *       {@link LevelChunkSectionFluidDuck#fasterai$hasFluid()} 判定都不含流体方块，原版循环不会产生任何
 *       interimCalcs 更新、也不会改变任何状态（等价于空循环），可直接返回。遇到未加载/非 LevelChunk getter 时保守回退原版。</li>
 * </ol>
 */
@Mixin(value = Entity.class, priority = 1100)
public abstract class EntityMixin implements EntityIndexDuck {

    @Unique private EntityBroadphaseState fasterai$bpState;

    // ---- 同 tick 方块状态缓存（供 getOnPos / getBlockStateOnLegacy / getBlockStateOn 复用）----
    @Unique private BlockPos fasterai$cachedStatePos;
    @Unique private BlockState fasterai$cachedState;
    @Unique private int fasterai$cachedStateTick = Integer.MIN_VALUE;

    @Override
    public EntityBroadphaseState fasterai$bpGetState() {
        return this.fasterai$bpState;
    }

    @Override
    public EntityBroadphaseState fasterai$bpGetOrCreateState() {
        EntityBroadphaseState state = this.fasterai$bpState;
        if (state == null) {
            state = new EntityBroadphaseState();
            this.fasterai$bpState = state;
        }
        return state;
    }

    @Inject(method = "setBoundingBox", at = @At("TAIL"))
    private void fasterai$afterSetBoundingBox(AABB box, CallbackInfo ci) {
        EntityBroadphaseState state = this.fasterai$bpState;
        if (state != null && state.section != null) {
            ((EntitySectionIndexDuck) state.section).fasterai$indexUpdate((Entity) (Object) this);
        }
    }

    @Inject(method = "updateFluidHeightAndDoFluidPushing(Ljava/util/function/Predicate;)V",
        at = @At("HEAD"), cancellable = true, remap = false)
    private void fasterai$skipFluidScanWhenDry(Predicate<?> shouldUpdate, CallbackInfo ci) {
        if (!FeatureFlags.fastFluidCheck) {
            return;
        }
        if (this.fasterai$hasNoFluidInAABB()) {
            ci.cancel();
        }
    }

    @Unique
    private BlockState fasterai$getCachedBlockState(BlockPos pos) {
        Entity self = (Entity) (Object) this;
        int tick = self.tickCount;
        if (this.fasterai$cachedStateTick == tick && this.fasterai$cachedStatePos != null
            && this.fasterai$cachedStatePos.equals(pos)) {
            return this.fasterai$cachedState;
        }
        BlockState state = self.level().getBlockState(pos);
        this.fasterai$cachedStatePos = pos;
        this.fasterai$cachedState = state;
        this.fasterai$cachedStateTick = tick;
        return state;
    }

    @Inject(method = "getOnPos(F)Lnet/minecraft/core/BlockPos;", at = @At("HEAD"), cancellable = true)
    private void fasterai$getOnPosCached(float offset, CallbackInfoReturnable<BlockPos> cir) {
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
            BlockState state = this.fasterai$getCachedBlockState(blockpos);
            if (!((double) offset <= 0.5D) || !state.collisionExtendsVertically(self.level(), blockpos, self)) {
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
    private void fasterai$getBlockStateOnLegacyCached(CallbackInfoReturnable<BlockState> cir) {
        if (!FeatureFlags.fastEntityBlockCache) {
            return;
        }
        Entity self = (Entity) (Object) this;
        cir.setReturnValue(this.fasterai$getCachedBlockState(self.getOnPosLegacy()));
    }

    @Inject(method = "getBlockStateOn", at = @At("HEAD"), cancellable = true)
    private void fasterai$getBlockStateOnCached(CallbackInfoReturnable<BlockState> cir) {
        if (!FeatureFlags.fastEntityBlockCache) {
            return;
        }
        Entity self = (Entity) (Object) this;
        cir.setReturnValue(this.fasterai$getCachedBlockState(self.getOnPos()));
    }

    /**
     * 判断实体碰撞箱（deflate 0.001，与原版流体扫描一致）覆盖的所有方块都处于不含流体方块的区块段。
     * 任一所涉 chunk 不是已加载的 LevelChunk 时返回 false（回退原版处理未加载/特殊 getter）。
     */
    @Unique
    private boolean fasterai$hasNoFluidInAABB() {
        Entity self = (Entity) (Object) this;
        AABB aabb = self.getBoundingBox().deflate(0.001D);
        int x0 = Mth.floor(aabb.minX);
        int x1 = Mth.ceil(aabb.maxX);
        int y0 = Mth.floor(aabb.minY);
        int y1 = Mth.ceil(aabb.maxY);
        int z0 = Mth.floor(aabb.minZ);
        int z1 = Mth.ceil(aabb.maxZ);
        Level level = self.level();
        int lastChunkX = Integer.MIN_VALUE;
        int lastChunkZ = Integer.MIN_VALUE;
        LevelChunk chunk = null;
        LevelChunkSection[] sections = null;
        for (int x = x0; x < x1; x++) {
            int chunkX = x >> 4;
            for (int z = z0; z < z1; z++) {
                int chunkZ = z >> 4;
                if (chunkX != lastChunkX || chunkZ != lastChunkZ) {
                    BlockGetter getter = level.getChunkForCollisions(chunkX, chunkZ);
                    if (!(getter instanceof LevelChunk levelChunk)) {
                        return false;
                    }
                    chunk = levelChunk;
                    sections = chunk.getSections();
                    lastChunkX = chunkX;
                    lastChunkZ = chunkZ;
                }
                for (int y = y0; y < y1; y++) {
                    int sectionIndex = chunk.getSectionIndex(y);
                    if (sectionIndex < 0 || sectionIndex >= sections.length) {
                        continue;
                    }
                    LevelChunkSection section = sections[sectionIndex];
                    if (section == null || section.hasOnlyAir()) {
                        continue;
                    }
                    if (((LevelChunkSectionFluidDuck) (Object) section).fasterai$hasFluid()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }
}
