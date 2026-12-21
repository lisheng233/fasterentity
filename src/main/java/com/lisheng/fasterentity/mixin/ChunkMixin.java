package com.lisheng.fasterentity.mixin;

import com.google.common.base.Predicate;
import com.lisheng.fasterentity.ai.BroadphaseScratch;
import com.lisheng.fasterentity.ai.ChunkSectionIndex;
import com.lisheng.fasterentity.ai.EntityBroadphase;
import com.lisheng.fasterentity.ai.EntityBroadphaseState;
import com.lisheng.fasterentity.bridge.ChunkBlockAccessDuck;
import com.lisheng.fasterentity.bridge.ClassInheritanceMultiMapDuck;
import com.lisheng.fasterentity.bridge.EntityIndexDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.init.Blocks;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;

/**
 * 1.12.2 Chunk entity query fast path + per-section broadphase index.
 *
 * <p>Vanilla {@code Chunk.getEntitiesWithinAABBForEntity / getEntitiesOfTypeWithinAABB} iterate
 * {@code ClassInheritanceMultiMap} through Guava unmodifiable/filter iterators and hash lookups. This mixin
 * iterates the raw backing lists directly and, for dense sections (&gt; 8 entities), maintains a 2-block
 * broadphase grid mirroring the 1.20/1.21 EntitySection index. Result order is preserved exactly
 * (section order, then insertion order).
 */
@Mixin(value = Chunk.class, priority = 1100)
public abstract class ChunkMixin implements ChunkBlockAccessDuck {

    @Unique private ChunkSectionIndex[] fasterentity$sections = new ChunkSectionIndex[16];
    @Shadow @Final private ExtendedBlockStorage[] storageArrays;
    @Shadow @Final private World world;
    @Shadow public boolean unloadQueued;
    @Unique private byte fasterentity$debugWorldState;
    @Unique private static final IBlockState fasterentity$AIR = Blocks.AIR.getDefaultState();

    @Override
    public void fasterentity$markAccessed() {
        this.unloadQueued = false;
    }

    @Override
    public ExtendedBlockStorage fasterentity$getStorageForScan(int sectionY) {
        ExtendedBlockStorage[] storages = this.storageArrays;
        if (sectionY >= 0 && sectionY < storages.length) {
            ExtendedBlockStorage storage = storages[sectionY];
            if (storage != null && storage != Chunk.NULL_BLOCK_STORAGE) {
                return storage;
            }
        }
        return null;
    }

    /** Fast block state read: cached debug-world flag + direct ExtendedBlockStorage access (no getWorldType/try-catch). */
    @Inject(method = "getBlockState(III)Lnet/minecraft/block/state/IBlockState;", at = @At("HEAD"), cancellable = true)
    private void fasterentity$getBlockStateFast(int x, int y, int z, CallbackInfoReturnable<IBlockState> cir) {
        if (!FeatureFlags.chunkLookupOptimization) {
            return;
        }
        byte debug = this.fasterentity$debugWorldState;
        if (debug == 0) {
            debug = (byte) (this.world.getWorldType() == WorldType.DEBUG_ALL_BLOCK_STATES ? 2 : 1);
            this.fasterentity$debugWorldState = debug;
        }
        if (debug == 2) {
            return;
        }
        if (y >= 0) {
            int sectionY = y >> 4;
            ExtendedBlockStorage[] storages = this.storageArrays;
            if (sectionY < storages.length) {
                ExtendedBlockStorage storage = storages[sectionY];
                if (storage != null && storage != Chunk.NULL_BLOCK_STORAGE) {
                    cir.setReturnValue(storage.get(x & 15, y & 15, z & 15));
                    return;
                }
            }
        }
        cir.setReturnValue(fasterentity$AIR);
    }

    @Unique
    private static ChunkSectionIndex fasterentity$ensureSection(ChunkSectionIndex[] sections, Chunk chunk, int k) {
        ChunkSectionIndex idx = sections[k];
        if (idx == null) {
            idx = new ChunkSectionIndex(chunk, k);
            sections[k] = idx;
        }
        return idx;
    }

    @Unique
    private ChunkSectionIndex fasterentity$indexForQuery(Chunk chunk, int k, int rawSize) {
        if (rawSize <= EntityBroadphase.INDEX_THRESHOLD) {
            return null;
        }
        ChunkSectionIndex idx = this.fasterentity$ensureSection(this.fasterentity$sections, chunk, k);
        if (!idx.built || idx.indexedCount != rawSize) {
            idx.rebuildFromRaw();
        }
        return idx;
    }

    @Inject(method = "addEntity", at = @At("TAIL"))
    private void fasterentity$afterAddEntity(Entity entity, CallbackInfo ci) {
        Chunk chunk = (Chunk) (Object) this;
        int k = MathHelper.clamp(entity.chunkCoordY, 0, chunk.getEntityLists().length - 1);
        this.fasterentity$sections[k] = this.fasterentity$ensureSection(this.fasterentity$sections, chunk, k);
        ChunkSectionIndex idx = this.fasterentity$sections[k];
        idx.add(entity);
    }

    @Inject(method = "removeEntityAtIndex", at = @At("TAIL"))
    private void fasterentity$afterRemoveEntityAtIndex(Entity entity, int index, CallbackInfo ci) {
        Chunk chunk = (Chunk) (Object) this;
        int k = MathHelper.clamp(index, 0, chunk.getEntityLists().length - 1);
        ChunkSectionIndex idx = this.fasterentity$sections[k];
        if (idx != null) {
            idx.remove(entity);
        }
    }

    @Inject(method = "onUnload", at = @At("TAIL"))
    private void fasterentity$onUnload(CallbackInfo ci) {
        Chunk chunk = (Chunk) (Object) this;
        ClassInheritanceMultiMap<Entity>[] lists = chunk.getEntityLists();
        for (int k = 0; k < lists.length; k++) {
            ClassInheritanceMultiMap<Entity> map = lists[k];
            if (map == null || map.isEmpty()) {
                continue;
            }
            List<Object> raw = ((ClassInheritanceMultiMapDuck) map).fasterentity$rawValues();
            for (int i = 0, n = raw.size(); i < n; i++) {
                EntityBroadphaseState state = ((EntityIndexDuck) raw.get(i)).fasterentity$bpGetState();
                if (state != null && state.section != null && state.section.chunk == chunk) {
                    state.entity = null;
                    state.box = null;
                    state.section = null;
                    state.order = 0L;
                    state.cells = -2;
                }
            }
            this.fasterentity$sections[k] = null;
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "getEntitiesWithinAABBForEntity", at = @At("HEAD"), cancellable = true)
    private void fasterentity$getEntitiesWithinAABBForEntity(Entity exclude, AxisAlignedBB box, List<Entity> out,
                                                             Predicate<? super Entity> predicate, CallbackInfo ci) {
        if (!FeatureFlags.entityQueryOptimization) {
            return;
        }
        Chunk chunk = (Chunk) (Object) this;
        ClassInheritanceMultiMap<Entity>[] lists = chunk.getEntityLists();
        int y0 = MathHelper.clamp(MathHelper.floor((box.minY - World.MAX_ENTITY_RADIUS) / 16.0D), 0, lists.length - 1);
        int y1 = MathHelper.clamp(MathHelper.floor((box.maxY + World.MAX_ENTITY_RADIUS) / 16.0D), 0, lists.length - 1);
        int startSize = out.size();
        boolean broadphase = FeatureFlags.entityBroadphase;
        for (int k = y0; k <= y1; k++) {
            ClassInheritanceMultiMap<Entity> map = lists[k];
            if (map.isEmpty()) {
                continue;
            }
            if (broadphase) {
                ChunkSectionIndex idx = this.fasterentity$indexForQuery(chunk, k, map.size());
                if (idx != null) {
                    BroadphaseScratch scratch = idx.borrowScratch();
                    int n;
                    try {
                        n = idx.collect(box, scratch);
                    } finally {
                        scratch.inUse = false;
                    }
                    if (n >= 0) {
                        for (int i = 0; i < n; i++) {
                            EntityBroadphaseState state = (EntityBroadphaseState) scratch.entities[i];
                            Entity entity = state.entity;
                            // collect() already verified state.box intersects the query box.
                            if (entity == exclude) {
                                continue;
                            }
                            if (predicate == null || predicate.apply(entity)) {
                                out.add(entity);
                            }
                            Entity[] parts = entity.getParts();
                            if (parts != null) {
                                for (Entity part : parts) {
                                    if (part != exclude && part.getEntityBoundingBox().intersects(box)
                                        && (predicate == null || predicate.apply(part))) {
                                        out.add(part);
                                    }
                                }
                            }
                        }
                        continue;
                    }
                }
            }
            List<Object> raw = ((ClassInheritanceMultiMapDuck) map).fasterentity$rawValues();
            for (int i = 0, n = raw.size(); i < n; i++) {
                Entity entity = (Entity) raw.get(i);
                if (!entity.getEntityBoundingBox().intersects(box) || entity == exclude) {
                    continue;
                }
                if (predicate == null || predicate.apply(entity)) {
                    out.add(entity);
                }
                Entity[] parts = entity.getParts();
                if (parts != null) {
                    for (Entity part : parts) {
                        if (part != exclude && part.getEntityBoundingBox().intersects(box)
                            && (predicate == null || predicate.apply(part))) {
                            out.add(part);
                        }
                    }
                }
            }
        }
        if (FeatureFlags.verifyMode || EntityBroadphase.VERIFY) {
            List<Entity> expected = new ArrayList<Entity>();
            this.fasterentity$vanillaEntityQuery(chunk, exclude, box, expected, predicate);
            this.fasterentity$verifyResult(out, startSize, expected, "entityQuery");
        }
        ci.cancel();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "getEntitiesOfTypeWithinAABB", at = @At("HEAD"), cancellable = true)
    private void fasterentity$getEntitiesOfTypeWithinAABB(Class<? extends Entity> clazz, AxisAlignedBB box, List out,
                                                           Predicate<? super Entity> predicate, CallbackInfo ci) {
        if (!FeatureFlags.entityQueryOptimization) {
            return;
        }
        Chunk chunk = (Chunk) (Object) this;
        ClassInheritanceMultiMap<Entity>[] lists = chunk.getEntityLists();
        int y0 = MathHelper.clamp(MathHelper.floor((box.minY - World.MAX_ENTITY_RADIUS) / 16.0D), 0, lists.length - 1);
        int y1 = MathHelper.clamp(MathHelper.floor((box.maxY + World.MAX_ENTITY_RADIUS) / 16.0D), 0, lists.length - 1);
        int startSize = out.size();
        boolean broadphase = FeatureFlags.entityBroadphase;
        for (int k = y0; k <= y1; k++) {
            ClassInheritanceMultiMap<Entity> map = lists[k];
            if (map.isEmpty()) {
                continue;
            }
            if (broadphase) {
                ChunkSectionIndex idx = this.fasterentity$indexForQuery(chunk, k, map.size());
                if (idx != null) {
                    BroadphaseScratch scratch = idx.borrowScratch();
                    int n;
                    try {
                        n = idx.collect(box, scratch);
                    } finally {
                        scratch.inUse = false;
                    }
                    if (n >= 0) {
                        for (int i = 0; i < n; i++) {
                            EntityBroadphaseState state = (EntityBroadphaseState) scratch.entities[i];
                            Entity entity = state.entity;
                            // collect() already verified state.box intersects the query box.
                            if (clazz.isInstance(entity) && (predicate == null || predicate.apply(entity))) {
                                out.add(entity);
                            }
                        }
                        continue;
                    }
                }
            }
            List<Object> raw = ((ClassInheritanceMultiMapDuck) map).fasterentity$rawListFor(clazz);
            if (raw == null) {
                continue;
            }
            for (int i = 0, n = raw.size(); i < n; i++) {
                Entity entity = (Entity) raw.get(i);
                if (entity.getEntityBoundingBox().intersects(box)
                    && (predicate == null || predicate.apply(entity))) {
                    out.add(entity);
                }
            }
        }
        if (FeatureFlags.verifyMode || EntityBroadphase.VERIFY) {
            List<Entity> expected = new ArrayList<Entity>();
            this.fasterentity$vanillaTypedQuery(chunk, clazz, box, expected, predicate);
            this.fasterentity$verifyResult(out, startSize, expected, "typedEntityQuery");
        }
        ci.cancel();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Unique
    private void fasterentity$vanillaEntityQuery(Chunk chunk, Entity exclude, AxisAlignedBB box,
                                                 List<Entity> out, Predicate predicate) {
        ClassInheritanceMultiMap<Entity>[] lists = chunk.getEntityLists();
        int y0 = MathHelper.clamp(MathHelper.floor((box.minY - World.MAX_ENTITY_RADIUS) / 16.0D), 0, lists.length - 1);
        int y1 = MathHelper.clamp(MathHelper.floor((box.maxY + World.MAX_ENTITY_RADIUS) / 16.0D), 0, lists.length - 1);
        for (int k = y0; k <= y1; k++) {
            if (lists[k].isEmpty()) {
                continue;
            }
            for (Entity entity : lists[k]) {
                if (!entity.getEntityBoundingBox().intersects(box) || entity == exclude) {
                    continue;
                }
                if (predicate == null || predicate.apply(entity)) {
                    out.add(entity);
                }
                Entity[] parts = entity.getParts();
                if (parts != null) {
                    for (Entity part : parts) {
                        if (part != exclude && part.getEntityBoundingBox().intersects(box)
                            && (predicate == null || predicate.apply(part))) {
                            out.add(part);
                        }
                    }
                }
            }
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Unique
    private void fasterentity$vanillaTypedQuery(Chunk chunk, Class clazz, AxisAlignedBB box,
                                                List<Entity> out, Predicate predicate) {
        ClassInheritanceMultiMap<Entity>[] lists = chunk.getEntityLists();
        int y0 = MathHelper.clamp(MathHelper.floor((box.minY - World.MAX_ENTITY_RADIUS) / 16.0D), 0, lists.length - 1);
        int y1 = MathHelper.clamp(MathHelper.floor((box.maxY + World.MAX_ENTITY_RADIUS) / 16.0D), 0, lists.length - 1);
        for (int k = y0; k <= y1; k++) {
            for (Object rawEntity : (Iterable<?>) lists[k].getByClass(clazz)) {
                Entity entity = (Entity) rawEntity;
                if (entity.getEntityBoundingBox().intersects(box)
                    && (predicate == null || predicate.apply(entity))) {
                    out.add(entity);
                }
            }
        }
    }

    @Unique
    private void fasterentity$verifyResult(List<Entity> actual, int startSize, List<Entity> expected, String kind) {
        int actualCount = actual.size() - startSize;
        boolean ok = actualCount == expected.size();
        if (ok) {
            for (int i = 0; i < actualCount; i++) {
                if (actual.get(startSize + i) != expected.get(i)) {
                    ok = false;
                    break;
                }
            }
        }
        EntityBroadphase.recordVerify(ok, ok ? null
            : (kind + " actual=" + actualCount + " expected=" + expected.size()
                + " chunk=" + ((Chunk) (Object) this).x + "," + ((Chunk) (Object) this).z));
    }
}
