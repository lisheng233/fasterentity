package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.FullBlockShapeCache;
import com.lisheng.fasterentity.bridge.LevelChunkSectionFluidDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Cursor3D;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.annotation.Nullable;
import java.util.function.BiFunction;

/**
 * {@link BlockCollisions} 快速遍历：实体移动碰撞（{@code Entity.move -> collideBoundingBox}）每 tick 对每只生物
 * 都会遍历移动 AABB 外扩 1 格后的三维区域。spark 显示 {@code BlockCollisions.computeNext} 占服务器线程约 5%~8%。
 *
 * <p>优化点（结果、遍历顺序与原版完全一致）：
 * <ul>
 *   <li>用显式 {@code x(最快) -> y -> z(最慢)} 增量坐标循环替代 {@code Cursor3D.advance()} 的取模/除法运算，
 *       类型判定（inside/face/edge/corner）直接比较坐标是否在边界上；</li>
 *   <li>空气/空区块段整段跳过：区块 getter 缺失或当前 16³ 区块段为 null/hasOnlyAir 时，同一 chunk 内当前 y/z 下剩余 x 全部是空气，
 *       直接跳到该 chunk 末尾；</li>
 *   <li>缓存最近区块及其 {@code LevelChunkSection[]}（非调试世界），直接 {@code section.getBlockState(x&15,y&15,z&15)}，
 *       并按 y 缓存当前 section，省去逐格 {@code LevelChunk.getBlockState} 与段索引查找；</li>
 *   <li>非满方块在 {@code move()} 前先检查 {@code isEmpty()}，空形状不再构造位移形状。</li>
 * </ul>
 * 由 {@code ai.fastBlockCollisions} 控制；关闭时原版 {@code computeNext} 照常执行。
 */
@Mixin(value = BlockCollisions.class, priority = 1100)
public abstract class BlockCollisionsMixin {

    @Shadow @Final private AABB box;
    @Shadow @Final private CollisionContext context;
    @Shadow @Final private Cursor3D cursor;
    @Shadow @Final private BlockPos.MutableBlockPos pos;
    @Shadow @Final private VoxelShape entityShape;
    @Shadow @Final private CollisionGetter collisionGetter;
    @Shadow @Final private boolean onlySuffocatingBlocks;

    @SuppressWarnings("rawtypes")
    @Shadow @Final private BiFunction resultProvider;

    @Shadow
    @Nullable
    private BlockGetter getChunk(int x, int z) {
        throw new AssertionError("mixin shadow");
    }

    // ---- 显式迭代状态（原版 Cursor3D 顺序：x 最快，y 次之，z 最慢）----
    @Unique private boolean fasterai$iterStarted;
    @Unique private int fasterai$minX;
    @Unique private int fasterai$minY;
    @Unique private int fasterai$minZ;
    @Unique private int fasterai$maxX;
    @Unique private int fasterai$maxY;
    @Unique private int fasterai$maxZ;
    @Unique private int fasterai$curX;
    @Unique private int fasterai$curY;
    @Unique private int fasterai$curZ;

    // ---- 最近 chunk / section 缓存 ----
    @Unique private int fasterai$lastChunkX = Integer.MIN_VALUE;
    @Unique private int fasterai$lastChunkZ = Integer.MIN_VALUE;
    @Unique private BlockGetter fasterai$lastGetter;
    @Unique private LevelChunk fasterai$lastLevelChunk;
    @Unique private LevelChunkSection[] fasterai$lastSections;
    @Unique private boolean fasterai$lastChunkDirect;
    @Unique private int fasterai$lastSectionY = Integer.MIN_VALUE;
    /** 0=越界, 1=section==null, 2=hasOnlyAir, 3=可读取的非空 section, -1=非 LevelChunk 回退通用 getBlockState。 */
    @Unique private int fasterai$lastSectionState;
    @Unique private LevelChunkSection fasterai$lastSectionObj;
    /** 当前 section 调色板是否含 MOVING_PISTON（edge/type2 格子只可能是 MOVING_PISTON 才参与碰撞）。 */
    @Unique private boolean fasterai$lastSectionHasPiston;

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "computeNext", at = @At("HEAD"), cancellable = true)
    private void fasterai$computeNext(CallbackInfoReturnable<Object> cir) {
        if (!FeatureFlags.fastBlockCollisions) {
            return;
        }
        while (true) {
            if (!this.fasterai$iterStarted) {
                this.fasterai$iterStarted = true;
                this.fasterai$minX = Mth.floor(this.box.minX - 1.0E-7D) - 1;
                this.fasterai$maxX = Mth.floor(this.box.maxX + 1.0E-7D) + 1;
                this.fasterai$minY = Mth.floor(this.box.minY - 1.0E-7D) - 1;
                this.fasterai$maxY = Mth.floor(this.box.maxY + 1.0E-7D) + 1;
                this.fasterai$minZ = Mth.floor(this.box.minZ - 1.0E-7D) - 1;
                this.fasterai$maxZ = Mth.floor(this.box.maxZ + 1.0E-7D) + 1;
                this.fasterai$curX = this.fasterai$minX;
                this.fasterai$curY = this.fasterai$minY;
                this.fasterai$curZ = this.fasterai$minZ;
            } else {
                if (++this.fasterai$curX > this.fasterai$maxX) {
                    this.fasterai$curX = this.fasterai$minX;
                    if (++this.fasterai$curY > this.fasterai$maxY) {
                        this.fasterai$curY = this.fasterai$minY;
                        if (++this.fasterai$curZ > this.fasterai$maxZ) {
                            // 区域耗尽：把原版游标也置为耗尽，再交给原版 computeNext 返回 endOfData() 哨兵
                            Cursor3DAccessor accessor = (Cursor3DAccessor) this.cursor;
                            accessor.fasterai$setIndex(accessor.fasterai$end());
                            return;
                        }
                    }
                }
            }
            int x = this.fasterai$curX;
            int y = this.fasterai$curY;
            int z = this.fasterai$curZ;

            int type = 0;
            if (x == this.fasterai$minX || x == this.fasterai$maxX) {
                type++;
            }
            if (y == this.fasterai$minY || y == this.fasterai$maxY) {
                type++;
            }
            if (z == this.fasterai$minZ || z == this.fasterai$maxZ) {
                type++;
            }
            if (type == 3) {
                continue;
            }

            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            if (chunkX != this.fasterai$lastChunkX || chunkZ != this.fasterai$lastChunkZ) {
                BlockGetter getter = this.getChunk(x, z);
                this.fasterai$lastChunkX = chunkX;
                this.fasterai$lastChunkZ = chunkZ;
                this.fasterai$lastGetter = getter;
                if (getter instanceof LevelChunk levelChunk && !levelChunk.getLevel().isDebug()) {
                    this.fasterai$lastLevelChunk = levelChunk;
                    this.fasterai$lastSections = levelChunk.getSections();
                    this.fasterai$lastChunkDirect = true;
                } else {
                    this.fasterai$lastLevelChunk = null;
                    this.fasterai$lastSections = null;
                    this.fasterai$lastChunkDirect = false;
                }
                this.fasterai$lastSectionY = Integer.MIN_VALUE;
                this.fasterai$lastSectionState = -1;
                this.fasterai$lastSectionObj = null;
                this.fasterai$lastSectionHasPiston = false;
            }

            BlockGetter getter = this.fasterai$lastGetter;
            if (getter == null) {
                // 未加载/缺失区块：当前 chunk 内该 y/z 的剩余 x 全部无方块
                int endX = (chunkX << 4) + 15;
                if (endX > this.fasterai$curX) {
                    this.fasterai$curX = Math.min(endX, this.fasterai$maxX);
                }
                continue;
            }

            BlockState state;
            if (this.fasterai$lastChunkDirect) {
                if (y != this.fasterai$lastSectionY) {
                    this.fasterai$lastSectionY = y;
                    int sectionIndex = this.fasterai$lastLevelChunk.getSectionIndex(y);
                    if (sectionIndex < 0 || sectionIndex >= this.fasterai$lastSections.length) {
                        this.fasterai$lastSectionState = 0;
                        this.fasterai$lastSectionObj = null;
                        this.fasterai$lastSectionHasPiston = false;
                    } else {
                        LevelChunkSection section = this.fasterai$lastSections[sectionIndex];
                        if (section == null) {
                            this.fasterai$lastSectionState = 1;
                            this.fasterai$lastSectionObj = null;
                            this.fasterai$lastSectionHasPiston = false;
                        } else if (section.hasOnlyAir()) {
                            this.fasterai$lastSectionState = 2;
                            this.fasterai$lastSectionObj = null;
                            this.fasterai$lastSectionHasPiston = false;
                        } else {
                            this.fasterai$lastSectionState = 3;
                            this.fasterai$lastSectionObj = section;
                            this.fasterai$lastSectionHasPiston =
                                ((LevelChunkSectionFluidDuck) (Object) section).fasterai$hasMovingPiston();
                        }
                    }
                }
                if (this.fasterai$lastSectionState != 3) {
                    // 越界/null/全空气 section：跳到该 chunk 末尾
                    int endX = (chunkX << 4) + 15;
                    if (endX > this.fasterai$curX) {
                        this.fasterai$curX = Math.min(endX, this.fasterai$maxX);
                    }
                    continue;
                }
                if (type == 2 && !this.fasterai$lastSectionHasPiston) {
                    // edge 型格子（两个轴都在扫描边界上）原版只接受 MOVING_PISTON；
                    // 整段调色板都不含 MOVING_PISTON 时无需读取方块状态。
                    continue;
                }
                state = this.fasterai$lastSectionObj.getBlockState(x & 15, y & 15, z & 15);
                if (state.isAir()) {
                    continue;
                }
            } else {
                this.pos.set(x, y, z);
                state = getter.getBlockState(this.pos);
                if (state.isAir()) {
                    continue;
                }
            }
            if (this.onlySuffocatingBlocks) {
                this.pos.set(x, y, z);
                if (!state.isSuffocating(getter, this.pos)) {
                    continue;
                }
            }
            if (type == 1 && !state.hasLargeCollisionShape()) {
                continue;
            }
            if (type == 2 && !state.is(Blocks.MOVING_PISTON)) {
                continue;
            }
            // 大多数非空气格子在上面被类型/形状快速拒绝，pos.set 推迟到这里只给真正调用形状/结果提供器的方块
            this.pos.set(x, y, z);
            VoxelShape shape = state.getCollisionShape(this.collisionGetter, this.pos, this.context);
            if (shape.isEmpty()) {
                continue;
            }
            if (shape == Shapes.block()) {
                if (!this.box.intersects((double) x, (double) y, (double) z,
                    (double) x + 1.0D, (double) y + 1.0D, (double) z + 1.0D)) {
                    continue;
                }
                cir.setReturnValue(this.resultProvider.apply(this.pos, FullBlockShapeCache.get(x, y, z)));
                return;
            }
            VoxelShape moved = shape.move((double) x, (double) y, (double) z);
            if (!Shapes.joinIsNotEmpty(moved, this.entityShape, BooleanOp.AND)) {
                continue;
            }
            cir.setReturnValue(this.resultProvider.apply(this.pos, moved));
            return;
        }
    }
}
