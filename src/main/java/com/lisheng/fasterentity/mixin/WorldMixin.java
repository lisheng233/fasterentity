package com.lisheng.fasterentity.mixin;

import com.google.common.base.Predicate;
import com.lisheng.fasterentity.ai.ChunkLookupCache;
import com.lisheng.fasterentity.ai.PlainBlockCache;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraft.world.WorldType;
import net.minecraft.world.border.WorldBorder;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.GetCollisionBoxesEvent;
import net.minecraftforge.fml.common.eventhandler.EventBus;
import net.minecraftforge.fml.common.eventhandler.ListenerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 1.12.2 {@code World.getCollisionBoxes(Entity, AABB, boolean, List)} fast path:
 * direct chunk storage reads, skip empty sections/air, and inline full-cube collision boxes for blocks
 * that do not override any collision-box method (PlainBlockCache). Non-plain blocks still call the vanilla
 * {@code IBlockState.addCollisionBoxToList}. Falls back to vanilla near world border / gather events / debug worlds.
 */
@Mixin(value = World.class, priority = 1100)
public abstract class WorldMixin {

    @Unique private static final IBlockState fasterentity$AIR_STATE = Blocks.AIR.getDefaultState();
    @Unique private static final ThreadLocal<BlockPos.MutableBlockPos> fasterentity$POS =
        new ThreadLocal<BlockPos.MutableBlockPos>() {
            @Override
            protected BlockPos.MutableBlockPos initialValue() {
                return new BlockPos.MutableBlockPos();
            }
        };
    @Unique private static ListenerList fasterentity$collisionListenerList;
    @Unique private static int fasterentity$eventBusId = Integer.MIN_VALUE;
    @Unique private static boolean fasterentity$collisionListenerInitFailed;
    @Unique private static final boolean fasterentity$COLLISION_VERIFY =
        Boolean.getBoolean("fasterentity.collisionVerify");

    @Unique private static final IBlockState fasterentity$AIR = Blocks.AIR.getDefaultState();

    /** Fast World.getBlockState(BlockPos): inline build-height bounds and avoid getChunkFromBlockCoords. */
    @Inject(method = "getBlockState(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/state/IBlockState;",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$getBlockStateFast(BlockPos pos, CallbackInfoReturnable<IBlockState> cir) {
        if (!FeatureFlags.chunkLookupOptimization) {
            return;
        }
        int y = pos.getY();
        if (y < 0 || y >= 256) {
            cir.setReturnValue(fasterentity$AIR);
            return;
        }
        World self = (World) (Object) this;
        if (self.isRemote) {
            return;
        }
        Chunk chunk = ChunkLookupCache.getLoadedChunk(self, pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return; // match vanilla fallback (provider may load the chunk)
        }
        cir.setReturnValue(chunk.getBlockState(pos.getX(), y, pos.getZ()));
    }

    /** Fast entity query chunk loop: one cached loaded-chunk lookup instead of isChunkLoaded + getChunk pair. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "getEntitiesInAABBexcluding", at = @At("HEAD"), cancellable = true)
    private void fasterentity$getEntitiesInAABBexcludingFast(Entity exclude, AxisAlignedBB box,
                                                              Predicate<? super Entity> predicate,
                                                              CallbackInfoReturnable<List<Entity>> cir) {
        if (!FeatureFlags.entityQueryOptimization) {
            return;
        }
        World self = (World) (Object) this;
        if (self.isRemote) {
            return;
        }
        List<Entity> list = new ArrayList<Entity>();
        int j2 = MathHelper.floor((box.minX - 2.0D) / 16.0D);
        int k2 = MathHelper.floor((box.maxX + 2.0D) / 16.0D);
        int l2 = MathHelper.floor((box.minZ - 2.0D) / 16.0D);
        int i3 = MathHelper.floor((box.maxZ + 2.0D) / 16.0D);
        for (int j3 = j2; j3 <= k2; j3++) {
            for (int k3 = l2; k3 <= i3; k3++) {
                Chunk chunk = ChunkLookupCache.getLoadedChunk(self, j3, k3);
                if (chunk != null) {
                    chunk.getEntitiesWithinAABBForEntity(exclude, box, list, predicate);
                }
            }
        }
        cir.setReturnValue(list);
    }

    /** Skip ArrayList.removeAll when the removal list is empty (vanilla scans the whole list for nothing). */
    @Redirect(method = "updateEntities",
        at = @At(value = "INVOKE", target = "Ljava/util/List;removeAll(Ljava/util/Collection;)Z"))
    private boolean fasterentity$removeAllIfNeeded(List list, java.util.Collection toRemove) {
        if (FeatureFlags.tickOptimization && toRemove.isEmpty()) {
            return false;
        }
        return list.removeAll(toRemove);
    }

    /** True when any mod listens to GetCollisionBoxesEvent (then gatherCollisionBoxes path falls back to vanilla). */
    @Unique
    private static boolean fasterentity$hasCollisionListeners() {
        if (fasterentity$collisionListenerInitFailed) {
            return true;
        }
        if (fasterentity$eventBusId == Integer.MIN_VALUE) {
            try {
                Field busIdField = EventBus.class.getDeclaredField("busID");
                busIdField.setAccessible(true);
                fasterentity$eventBusId = busIdField.getInt(MinecraftForge.EVENT_BUS);
                fasterentity$collisionListenerList = new GetCollisionBoxesEvent(
                    null, null, null, Collections.<AxisAlignedBB>emptyList()).getListenerList();
            } catch (Throwable t) {
                fasterentity$collisionListenerInitFailed = true;
                return true;
            }
        }
        return fasterentity$collisionListenerList != null
            && fasterentity$collisionListenerList.getListeners(fasterentity$eventBusId).length > 0;
    }

    @Inject(method = "getCollisionBoxes(Lnet/minecraft/entity/Entity;Lnet/minecraft/util/math/AxisAlignedBB;ZLjava/util/List;)Z",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$getCollisionBoxes(Entity entity, AxisAlignedBB box, boolean gatherCollisionBoxes,
                                                List<AxisAlignedBB> out, CallbackInfoReturnable<Boolean> cir) {
        if (!FeatureFlags.collisionOptimization) {
            return;
        }
        boolean gather = gatherCollisionBoxes;
        if (gather && fasterentity$hasCollisionListeners()) {
            return; // preserve per-block GetCollisionBoxesEvent semantics when mods listen
        }
        World self = (World) (Object) this;
        if (self.isRemote || self.getWorldType() == WorldType.DEBUG_ALL_BLOCK_STATES || box == null) {
            return;
        }
        if (gather && !out.isEmpty()) {
            cir.setReturnValue(Boolean.TRUE);
            return;
        }
        // Near the world border vanilla substitutes stone outside the border and toggles entity border state;
        // keep the exact vanilla path there.
        if (entity != null) {
            boolean outside = entity.isOutsideBorder();
            boolean inside = self.isInsideWorldBorder(entity);
            if (outside || !inside) {
                return;
            }
        }
        WorldBorder border = self.getWorldBorder();
        if (!border.contains(box.grow(3.0D))) {
            return;
        }

        int minX = MathHelper.floor(box.minX) - 1;
        int maxX = MathHelper.ceil(box.maxX) + 1;
        int minY = MathHelper.floor(box.minY) - 1;
        int maxY = MathHelper.ceil(box.maxY) + 1;
        int minZ = MathHelper.floor(box.minZ) - 1;
        int maxZ = MathHelper.ceil(box.maxZ) + 1;
        double qMinX = box.minX;
        double qMinY = box.minY;
        double qMinZ = box.minZ;
        double qMaxX = box.maxX;
        double qMaxY = box.maxY;
        double qMaxZ = box.maxZ;

        IChunkProvider provider = self.getChunkProvider();
        BlockPos.MutableBlockPos pos = fasterentity$POS.get();
        for (int x = minX; x < maxX; x++) {
            boolean xEdge = x == minX || x == maxX - 1;
            int cx = x >> 4;
            int lx = x & 15;
            for (int z = minZ; z < maxZ; z++) {
                boolean zEdge = z == minZ || z == maxZ - 1;
                if (xEdge && zEdge) {
                    continue;
                }
                Chunk chunk = provider.getLoadedChunk(cx, z >> 4);
                if (chunk == null) {
                    continue;
                }
                ExtendedBlockStorage[] storages = chunk.getBlockStorageArray();
                int lz = z & 15;
                for (int y = minY; y < maxY; y++) {
                    if ((xEdge || zEdge) && y == maxY - 1) {
                        continue;
                    }
                    if (y < 0 || y >= 256) {
                        continue;
                    }
                    int sy = y >> 4;
                    ExtendedBlockStorage storage = storages[sy];
                    if (storage == null) {
                        continue;
                    }
                    IBlockState state = storage.get(lx, y & 15, lz);
                    if (state == fasterentity$AIR_STATE) {
                        continue;
                    }
                    Block block = state.getBlock();
                    if (PlainBlockCache.isPlain(block)) {
                        if (qMinX < x + 1 && qMaxX > x
                            && qMinY < y + 1 && qMaxY > y
                            && qMinZ < z + 1 && qMaxZ > z) {
                            if (gather) {
                                cir.setReturnValue(Boolean.TRUE);
                                return;
                            }
                            out.add(new AxisAlignedBB(x, y, z, x + 1.0D, y + 1.0D, z + 1.0D));
                        }
                    } else {
                        pos.setPos(x, y, z);
                        state.addCollisionBoxToList(self, pos, box, out, entity, false);
                        if (gather && !out.isEmpty()) {
                            cir.setReturnValue(Boolean.TRUE);
                            return;
                        }
                    }
                }
            }
        }
        if (FeatureFlags.verifyMode || fasterentity$COLLISION_VERIFY) {
            List<AxisAlignedBB> expected = new ArrayList<AxisAlignedBB>();
            BlockPos.MutableBlockPos checkPos = new BlockPos.MutableBlockPos();
            for (int x = minX; x < maxX; x++) {
                boolean xEdge = x == minX || x == maxX - 1;
                for (int z = minZ; z < maxZ; z++) {
                    boolean zEdge = z == minZ || z == maxZ - 1;
                    if (xEdge && zEdge) {
                        continue;
                    }
                    for (int y = minY; y < maxY; y++) {
                        if ((xEdge || zEdge) && y == maxY - 1) {
                            continue;
                        }
                        checkPos.setPos(x, y, z);
                        self.getBlockState(checkPos).addCollisionBoxToList(self, checkPos, box, expected, entity, false);
                    }
                }
            }
            boolean ok = expected.size() == out.size();
            if (ok) {
                for (int i = 0; i < expected.size(); i++) {
                    AxisAlignedBB a = expected.get(i);
                    AxisAlignedBB b = out.get(i);
                    if (Double.compare(a.minX, b.minX) != 0 || Double.compare(a.minY, b.minY) != 0
                        || Double.compare(a.minZ, b.minZ) != 0 || Double.compare(a.maxX, b.maxX) != 0
                        || Double.compare(a.maxY, b.maxY) != 0 || Double.compare(a.maxZ, b.maxZ) != 0) {
                        ok = false;
                        break;
                    }
                }
            }
            if (!ok) {
                com.lisheng.fasterentity.FasterEntity.LOGGER.error(
                    "[fasterentity] collision verify mismatch actual={} expected={} box={}",
                    out.size(), expected.size(), box);
            }
        }
        cir.setReturnValue(!out.isEmpty());
    }
}
