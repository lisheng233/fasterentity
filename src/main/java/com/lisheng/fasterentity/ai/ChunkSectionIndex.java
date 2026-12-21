package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.bridge.ClassInheritanceMultiMapDuck;
import com.lisheng.fasterentity.bridge.EntityIndexDuck;
import net.minecraft.entity.Entity;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.world.chunk.Chunk;

import java.util.ArrayList;
import java.util.List;

/**
 * Broadphase index for one 16^3 chunk section (1.12.2 Chunk.entityLists[i]).
 * Mirrors EntitySectionMixin from the 1.20/1.21 branches for the 1.12.2 entity storage layout.
 */
public final class ChunkSectionIndex {

    public final Chunk chunk;
    public final int sectionIndex;
    public final int baseX;
    public final int baseY;
    public final int baseZ;

    public Object[] buckets;
    public List<Object> oversized;
    public boolean built;
    public long nextOrder;
    public int indexedCount;
    private BroadphaseScratch scratch;

    public ChunkSectionIndex(Chunk chunk, int sectionIndex) {
        this.chunk = chunk;
        this.sectionIndex = sectionIndex;
        this.baseX = EntityBroadphase.baseCoord(chunk.x);
        this.baseY = EntityBroadphase.baseCoord(sectionIndex);
        this.baseZ = EntityBroadphase.baseCoord(chunk.z);
    }

    @SuppressWarnings("unchecked")
    private ClassInheritanceMultiMap<Entity> map() {
        return this.chunk.getEntityLists()[this.sectionIndex];
    }

    public void rebuildFromRaw() {
        ClassInheritanceMultiMap<Entity> map = this.map();
        List<Object> raw = ((ClassInheritanceMultiMapDuck) map).fasterentity$rawValues();
        int n = raw.size();
        this.buckets = n > EntityBroadphase.INDEX_THRESHOLD ? new Object[EntityBroadphase.BUCKET_COUNT] : null;
        this.oversized = null;
        this.nextOrder = 0L;
        this.indexedCount = 0;
        for (int i = 0; i < n; i++) {
            Entity entity = (Entity) raw.get(i);
            EntityBroadphaseState state = ((EntityIndexDuck) entity).fasterentity$bpGetOrCreateState();
            if (state.section != null && state.section != this) {
                state.section.removeState(state);
            }
            AxisAlignedBB box = entity.getEntityBoundingBox();
            int cells = EntityBroadphase.computeCells(this.baseX, this.baseY, this.baseZ, box);
            state.entity = entity;
            state.box = box;
            state.section = this;
            state.order = ++this.nextOrder;
            state.cells = cells;
            state.stamp = 0;
            this.indexedCount++;
            if (this.buckets != null) {
                this.insert(state, cells);
            }
        }
        this.built = true;
    }

    public void add(Entity entity) {
        ClassInheritanceMultiMap<Entity> map = this.map();
        int rawSize = map.size();
        if (!this.built) {
            if (rawSize > EntityBroadphase.INDEX_THRESHOLD) {
                this.rebuildFromRaw();
            }
            return;
        }
        EntityIndexDuck duck = (EntityIndexDuck) entity;
        EntityBroadphaseState state = duck.fasterentity$bpGetOrCreateState();
        if (state.section != null) {
            if (state.section == this) {
                this.removeState(state);
            } else {
                state.section.removeState(state);
            }
        }
        AxisAlignedBB box = entity.getEntityBoundingBox();
        int cells = EntityBroadphase.computeCells(this.baseX, this.baseY, this.baseZ, box);
        state.entity = entity;
        state.box = box;
        state.section = this;
        state.order = ++this.nextOrder;
        state.cells = cells;
        state.stamp = 0;
        this.indexedCount++;
        this.insert(state, cells);
        if (this.indexedCount != rawSize) {
            this.rebuildFromRaw();
        }
    }

    public void remove(Entity entity) {
        EntityIndexDuck duck = (EntityIndexDuck) entity;
        EntityBroadphaseState state = duck.fasterentity$bpGetState();
        if (state != null && state.section == this) {
            this.removeState(state);
        }
        if (this.built && this.indexedCount != this.map().size()) {
            this.rebuildFromRaw();
        }
    }

    public void update(EntityBroadphaseState state, AxisAlignedBB box) {
        if (state.section != this) {
            return;
        }
        state.box = box;
        int cells = EntityBroadphase.computeCells(this.baseX, this.baseY, this.baseZ, box);
        if (cells == state.cells) {
            return;
        }
        if (this.built) {
            this.removeFromBuckets(state, state.cells);
            state.cells = cells;
            this.insert(state, cells);
        } else {
            state.cells = cells;
        }
    }

    public void removeState(EntityBroadphaseState state) {
        if (this.built) {
            this.removeFromBuckets(state, state.cells);
            if (this.indexedCount > 0) {
                this.indexedCount--;
            }
        }
        state.entity = null;
        state.box = null;
        state.section = null;
        state.order = 0L;
        state.cells = -2;
    }

    @SuppressWarnings("unchecked")
    private void insert(EntityBroadphaseState state, int cells) {
        if (cells == -1) {
            if (this.oversized == null) {
                this.oversized = new ArrayList<Object>();
            }
            this.oversized.add(state);
            return;
        }
        Object[] buckets = this.buckets;
        if (buckets == null) {
            return;
        }
        int bits = EntityBroadphase.CELL_BITS;
        int mask = EntityBroadphase.CELL_MASK;
        int lx0 = cells & mask;
        int lx1 = (cells >>> bits) & mask;
        int ly0 = (cells >>> (bits * 2)) & mask;
        int ly1 = (cells >>> (bits * 3)) & mask;
        int lz0 = (cells >>> (bits * 4)) & mask;
        int lz1 = (cells >>> (bits * 5)) & mask;
        int grid = EntityBroadphase.GRID;
        for (int lx = lx0; lx <= lx1; lx++) {
            for (int ly = ly0; ly <= ly1; ly++) {
                int row = (lx * grid + ly) * grid;
                for (int lz = lz0; lz <= lz1; lz++) {
                    int idx = row + lz;
                    List<Object> list = (List<Object>) buckets[idx];
                    if (list == null) {
                        list = new ArrayList<Object>(2);
                        buckets[idx] = list;
                    }
                    list.add(state);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void removeFromBuckets(EntityBroadphaseState state, int cells) {
        if (cells == -1) {
            if (this.oversized != null) {
                this.oversized.remove(state);
            }
            return;
        }
        if (cells < 0 || this.buckets == null) {
            return;
        }
        int bits = EntityBroadphase.CELL_BITS;
        int mask = EntityBroadphase.CELL_MASK;
        int lx0 = cells & mask;
        int lx1 = (cells >>> bits) & mask;
        int ly0 = (cells >>> (bits * 2)) & mask;
        int ly1 = (cells >>> (bits * 3)) & mask;
        int lz0 = (cells >>> (bits * 4)) & mask;
        int lz1 = (cells >>> (bits * 5)) & mask;
        int grid = EntityBroadphase.GRID;
        for (int lx = lx0; lx <= lx1; lx++) {
            for (int ly = ly0; ly <= ly1; ly++) {
                int row = (lx * grid + ly) * grid;
                for (int lz = lz0; lz <= lz1; lz++) {
                    int idx = row + lz;
                    List<Object> list = (List<Object>) this.buckets[idx];
                    if (list != null) {
                        list.remove(state);
                        if (list.isEmpty()) {
                            this.buckets[idx] = null;
                        }
                    }
                }
            }
        }
    }

    /**
     * Collect candidate states intersecting {@code box}, sorted by insertion order.
     * Returns -1 if the query covers too many cells and the caller should fall back to the raw list.
     */
    @SuppressWarnings("unchecked")
    public int collect(AxisAlignedBB box, BroadphaseScratch out) {
        double qMinX = box.minX;
        double qMinY = box.minY;
        double qMinZ = box.minZ;
        double qMaxX = box.maxX;
        double qMaxY = box.maxY;
        double qMaxZ = box.maxZ;
        int lx0 = Math.max(0, (net.minecraft.util.math.MathHelper.floor(qMinX) >> EntityBroadphase.CELL_SHIFT) - this.baseX);
        int lx1 = Math.min(EntityBroadphase.GRID - 1, (net.minecraft.util.math.MathHelper.floor(qMaxX) >> EntityBroadphase.CELL_SHIFT) - this.baseX);
        int ly0 = Math.max(0, (net.minecraft.util.math.MathHelper.floor(qMinY) >> EntityBroadphase.CELL_SHIFT) - this.baseY);
        int ly1 = Math.min(EntityBroadphase.GRID - 1, (net.minecraft.util.math.MathHelper.floor(qMaxY) >> EntityBroadphase.CELL_SHIFT) - this.baseY);
        int lz0 = Math.max(0, (net.minecraft.util.math.MathHelper.floor(qMinZ) >> EntityBroadphase.CELL_SHIFT) - this.baseZ);
        int lz1 = Math.min(EntityBroadphase.GRID - 1, (net.minecraft.util.math.MathHelper.floor(qMaxZ) >> EntityBroadphase.CELL_SHIFT) - this.baseZ);
        if (lx0 > lx1 || ly0 > ly1 || lz0 > lz1) {
            return 0;
        }
        int scanned = (lx1 - lx0 + 1) * (ly1 - ly0 + 1) * (lz1 - lz0 + 1);
        if (scanned > EntityBroadphase.QUERY_CELL_LIMIT) {
            return -1;
        }
        int n = 0;
        long stamp = EntityBroadphase.nextStamp();
        if (this.buckets != null) {
            int grid = EntityBroadphase.GRID;
            for (int lx = lx0; lx <= lx1; lx++) {
                for (int ly = ly0; ly <= ly1; ly++) {
                    int rowBase = (lx * grid + ly) * grid;
                    for (int lz = lz0; lz <= lz1; lz++) {
                        List<Object> list = (List<Object>) this.buckets[rowBase + lz];
                        if (list == null) {
                            continue;
                        }
                        for (int i = 0, size = list.size(); i < size; i++) {
                            EntityBroadphaseState state = (EntityBroadphaseState) list.get(i);
                            if (state.stamp == stamp) {
                                continue;
                            }
                            state.stamp = stamp;
                            AxisAlignedBB sb = state.box;
                            if (sb.minX < qMaxX && sb.maxX > qMinX
                                && sb.minY < qMaxY && sb.maxY > qMinY
                                && sb.minZ < qMaxZ && sb.maxZ > qMinZ) {
                                if (n == out.entities.length) {
                                    out.ensureCapacity(n + 1);
                                }
                                out.entities[n] = state;
                                out.orders[n] = state.order;
                                n++;
                            }
                        }
                    }
                }
            }
        }
        if (this.oversized != null) {
            for (int i = 0, size = this.oversized.size(); i < size; i++) {
                EntityBroadphaseState state = (EntityBroadphaseState) this.oversized.get(i);
                AxisAlignedBB sb = state.box;
                if (sb.minX < qMaxX && sb.maxX > qMinX
                    && sb.minY < qMaxY && sb.maxY > qMinY
                    && sb.minZ < qMaxZ && sb.maxZ > qMinZ) {
                    if (n == out.entities.length) {
                        out.ensureCapacity(n + 1);
                    }
                    out.entities[n] = state;
                    out.orders[n] = state.order;
                    n++;
                }
            }
        }
        if (n > 1) {
            sortByOrder(out.entities, out.orders, 0, n - 1);
        }
        return n;
    }

    public BroadphaseScratch borrowScratch() {
        BroadphaseScratch s = this.scratch;
        if (s == null) {
            s = new BroadphaseScratch();
            this.scratch = s;
            s.inUse = true;
            return s;
        }
        if (s.inUse) {
            s = new BroadphaseScratch();
            s.inUse = true;
            return s;
        }
        s.inUse = true;
        return s;
    }

    public static void sortByOrder(Object[] entities, long[] orders, int lo, int hi) {
        while (hi - lo > 16) {
            int mid = (lo + hi) >>> 1;
            if (orders[mid] < orders[lo]) {
                swap(entities, orders, lo, mid);
            }
            if (orders[hi] < orders[lo]) {
                swap(entities, orders, lo, hi);
            }
            if (orders[hi] < orders[mid]) {
                swap(entities, orders, mid, hi);
            }
            long pivot = orders[mid];
            int i = lo;
            int j = hi;
            while (i <= j) {
                while (orders[i] < pivot) {
                    i++;
                }
                while (orders[j] > pivot) {
                    j--;
                }
                if (i <= j) {
                    swap(entities, orders, i, j);
                    i++;
                    j--;
                }
            }
            if (j - lo < hi - i) {
                if (lo < j) {
                    sortByOrder(entities, orders, lo, j);
                }
                lo = i;
            } else {
                if (i < hi) {
                    sortByOrder(entities, orders, i, hi);
                }
                hi = j;
            }
        }
        for (int i = lo + 1; i <= hi; i++) {
            Object ent = entities[i];
            long ord = orders[i];
            int j = i - 1;
            while (j >= lo && orders[j] > ord) {
                entities[j + 1] = entities[j];
                orders[j + 1] = orders[j];
                j--;
            }
            entities[j + 1] = ent;
            orders[j + 1] = ord;
        }
    }

    private static void swap(Object[] entities, long[] orders, int a, int b) {
        Object ent = entities[a];
        entities[a] = entities[b];
        entities[b] = ent;
        long ord = orders[a];
        orders[a] = orders[b];
        orders[b] = ord;
    }
}
