package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.FullBlockShapeCache;
import com.lisheng.fasterentity.ai.PlainBlockShapeCache;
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
    @Unique private boolean fasterentity$iterStarted;
    @Unique private int fasterentity$minX;
    @Unique private int fasterentity$minY;
    @Unique private int fasterentity$minZ;
    @Unique private int fasterentity$maxX;
    @Unique private int fasterentity$maxY;
    @Unique private int fasterentity$maxZ;
    @Unique private int fasterentity$curX;
    @Unique private int fasterentity$curY;
    @Unique private int fasterentity$curZ;

    // ---- 最近 chunk / section 缓存 ----
    @Unique private int fasterentity$lastChunkX = Integer.MIN_VALUE;
    @Unique private int fasterentity$lastChunkZ = Integer.MIN_VALUE;
    @Unique private BlockGetter fasterentity$lastGetter;
    @Unique private LevelChunk fasterentity$lastLevelChunk;
    @Unique private LevelChunkSection[] fasterentity$lastSections;
    @Unique private boolean fasterentity$lastChunkDirect;
    @Unique private int fasterentity$lastSectionY = Integer.MIN_VALUE;
    /** 0=越界, 1=section==null, 2=hasOnlyAir, 3=可读取的非空 section, -1=非 LevelChunk 回退通用 getBlockState。 */
    @Unique private int fasterentity$lastSectionState;
    @Unique private LevelChunkSection fasterentity$lastSectionObj;
    /** 当前 section 调色板是否含 MOVING_PISTON（edge/type2 格子只可能是 MOVING_PISTON 才参与碰撞）。 */
    @Unique private boolean fasterentity$lastSectionHasPiston;

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "computeNext", at = @At("HEAD"), cancellable = true)
    private void fasterentity$computeNext(CallbackInfoReturnable<Object> cir) {
        if (!FeatureFlags.fastBlockCollisions) {
            return;
        }
        while (true) {
            if (!this.fasterentity$iterStarted) {
                this.fasterentity$iterStarted = true;
                this.fasterentity$minX = Mth.floor(this.box.minX - 1.0E-7D) - 1;
                this.fasterentity$maxX = Mth.floor(this.box.maxX + 1.0E-7D) + 1;
                this.fasterentity$minY = Mth.floor(this.box.minY - 1.0E-7D) - 1;
                this.fasterentity$maxY = Mth.floor(this.box.maxY + 1.0E-7D) + 1;
                this.fasterentity$minZ = Mth.floor(this.box.minZ - 1.0E-7D) - 1;
                this.fasterentity$maxZ = Mth.floor(this.box.maxZ + 1.0E-7D) + 1;
                this.fasterentity$curX = this.fasterentity$minX;
                this.fasterentity$curY = this.fasterentity$minY;
                this.fasterentity$curZ = this.fasterentity$minZ;
            } else {
                if (++this.fasterentity$curX > this.fasterentity$maxX) {
                    this.fasterentity$curX = this.fasterentity$minX;
                    if (++this.fasterentity$curY > this.fasterentity$maxY) {
                        this.fasterentity$curY = this.fasterentity$minY;
                        if (++this.fasterentity$curZ > this.fasterentity$maxZ) {
                            // 区域耗尽：把原版游标也置为耗尽，再交给原版 computeNext 返回 endOfData() 哨兵
                            Cursor3DAccessor accessor = (Cursor3DAccessor) this.cursor;
                            accessor.fasterentity$setIndex(accessor.fasterentity$end());
                            return;
                        }
                    }
                }
            }
            int x = this.fasterentity$curX;
            int y = this.fasterentity$curY;
            int z = this.fasterentity$curZ;

            int type = 0;
            if (x == this.fasterentity$minX || x == this.fasterentity$maxX) {
                type++;
            }
            if (y == this.fasterentity$minY || y == this.fasterentity$maxY) {
                type++;
            }
            if (z == this.fasterentity$minZ || z == this.fasterentity$maxZ) {
                type++;
            }
            if (type == 3) {
                continue;
            }

            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            if (chunkX != this.fasterentity$lastChunkX || chunkZ != this.fasterentity$lastChunkZ) {
                BlockGetter getter = this.getChunk(x, z);
                this.fasterentity$lastChunkX = chunkX;
                this.fasterentity$lastChunkZ = chunkZ;
                this.fasterentity$lastGetter = getter;
                if (getter instanceof LevelChunk levelChunk && !levelChunk.getLevel().isDebug()) {
                    this.fasterentity$lastLevelChunk = levelChunk;
                    this.fasterentity$lastSections = levelChunk.getSections();
                    this.fasterentity$lastChunkDirect = true;
                } else {
                    this.fasterentity$lastLevelChunk = null;
                    this.fasterentity$lastSections = null;
                    this.fasterentity$lastChunkDirect = false;
                }
                this.fasterentity$lastSectionY = Integer.MIN_VALUE;
                this.fasterentity$lastSectionState = -1;
                this.fasterentity$lastSectionObj = null;
                this.fasterentity$lastSectionHasPiston = false;
            }

            BlockGetter getter = this.fasterentity$lastGetter;
            if (getter == null) {
                // 未加载/缺失区块：当前 chunk 内该 y/z 的剩余 x 全部无方块
                int endX = (chunkX << 4) + 15;
                if (endX > this.fasterentity$curX) {
                    this.fasterentity$curX = Math.min(endX, this.fasterentity$maxX);
                }
                continue;
            }

            BlockState state;
            if (this.fasterentity$lastChunkDirect) {
                if (y != this.fasterentity$lastSectionY) {
                    this.fasterentity$lastSectionY = y;
                    int sectionIndex = this.fasterentity$lastLevelChunk.getSectionIndex(y);
                    if (sectionIndex < 0 || sectionIndex >= this.fasterentity$lastSections.length) {
                        this.fasterentity$lastSectionState = 0;
                        this.fasterentity$lastSectionObj = null;
                        this.fasterentity$lastSectionHasPiston = false;
                    } else {
                        LevelChunkSection section = this.fasterentity$lastSections[sectionIndex];
                        if (section == null) {
                            this.fasterentity$lastSectionState = 1;
                            this.fasterentity$lastSectionObj = null;
                            this.fasterentity$lastSectionHasPiston = false;
                        } else if (section.hasOnlyAir()) {
                            this.fasterentity$lastSectionState = 2;
                            this.fasterentity$lastSectionObj = null;
                            this.fasterentity$lastSectionHasPiston = false;
                        } else {
                            this.fasterentity$lastSectionState = 3;
                            this.fasterentity$lastSectionObj = section;
                            this.fasterentity$lastSectionHasPiston =
                                ((LevelChunkSectionFluidDuck) (Object) section).fasterentity$hasMovingPiston();
                        }
                    }
                }
                if (this.fasterentity$lastSectionState != 3) {
                    // 越界/null/全空气 section：跳到该 chunk 末尾
                    int endX = (chunkX << 4) + 15;
                    if (endX > this.fasterentity$curX) {
                        this.fasterentity$curX = Math.min(endX, this.fasterentity$maxX);
                    }
                    continue;
                }
                if (type == 2 && !this.fasterentity$lastSectionHasPiston) {
                    // edge 型格子（两个轴都在扫描边界上）原版只接受 MOVING_PISTON；
                    // 整段调色板都不含 MOVING_PISTON 时无需读取方块状态。
                    continue;
                }
                state = this.fasterentity$lastSectionObj.getBlockState(x & 15, y & 15, z & 15);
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
            byte plainKind = PlainBlockShapeCache.kind(state);
            if (plainKind == PlainBlockShapeCache.EMPTY) {
                continue;
            }
            VoxelShape shape;
            if (plainKind == PlainBlockShapeCache.FULL) {
                shape = Shapes.block();
            } else {
                shape = state.getCollisionShape(this.collisionGetter, this.pos, this.context);
                if (shape.isEmpty()) {
                    continue;
                }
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
