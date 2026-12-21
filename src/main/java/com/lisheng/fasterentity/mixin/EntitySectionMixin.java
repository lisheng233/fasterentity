package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.BroadphaseScratch;
import com.lisheng.fasterentity.ai.EntityBroadphase;
import com.lisheng.fasterentity.ai.EntityBroadphaseState;
import com.lisheng.fasterentity.bridge.EntityIndexDuck;
import com.lisheng.fasterentity.bridge.EntitySectionIndexDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.util.Mth;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 实体区块段查询快速路径 + 区块段内实体宽相索引：
 * <ol>
 *   <li><b>原始列表直读</b>：绕过 {@code ClassInstanceMultiMap.iterator()} 的 Guava 包装迭代器 /
 *       {@code Collections.unmodifiableCollection} 包装，按原顺序遍历内部 {@code allInstances} / {@code byClass} 列表；</li>
 *   <li><b>forClass 测试省去 tryCast</b>：{@code EntityTypeTest.forClass(...)} 的 tryCast 只是 baseClass.isInstance，
 *       按类缓存列表已保证全部是 baseClass 实例；</li>
 *   <li><b>区块段内 2 格宽相网格</b>（{@code ai.fastEntityBroadphase}）：把 16³ 区块段划分为 8×8×8 个 2 格子格 + 四周各 1 个子格 padding
 *       （10×10×10 = 1000 桶，6×4 bit 打包局部子格范围）；桶数组只在区块段实体数超过 8 时延迟分配，稀疏段零额外内存。
 *       实体按碰撞箱覆盖的子格插入桶中（桶内存放带 {@code entity} 与当前 {@code box} 引用的状态对象），
 *       碰撞箱超出 padding 的超大实体进入 oversized 列表。
 *       小范围查询（实体碰撞/挤压/小范围 AABB，AABB 覆盖 ≤32 个子格）只扫描相关子格，用查询时间戳去重并内联 AABB 相交判定，
 *       最后按插入顺序还原结果（与 allInstances / byClass 顺序一致）；大范围查询（如传感器）仍走原始列表顺序遍历。
 *       索引增删挂在 {@code EntitySection.add/remove}，移动/尺寸变化通过 {@code Entity.setBoundingBox} TAIL 更新；
 *       实体数 ≤8、查询范围过大或存在非 Entity 外部存入（foreignAccessCount != 0）时回退原始列表遍历，保证不会漏查。</li>
 * </ol>
 * 由 {@code ai.fastEntityLookup}（原始列表直读）与 {@code ai.fastEntityBroadphase}（宽相索引）控制；关闭时原版方法照常执行。
 */
@Mixin(value = EntitySection.class, priority = 1100)
public abstract class EntitySectionMixin implements EntitySectionIndexDuck {

    @SuppressWarnings("rawtypes")
    @Shadow @Final private ClassInstanceMultiMap storage;

    /** EntityTypeTest.forClass(...) 返回的匿名实现类：其 tryCast 只是 baseClass.isInstance。 */
    @Unique private static Class<?> fasterentity$classTestClass;

    // ---- 宽相索引状态 ----
    @Unique private long fasterentity$sectionKey = Long.MIN_VALUE;
    @Unique private int fasterentity$baseX;
    @Unique private int fasterentity$baseY;
    @Unique private int fasterentity$baseZ;
    @Unique private Object[] fasterentity$buckets;
    @Unique private boolean fasterentity$bucketsBuilt;
    @Unique private List<Object> fasterentity$oversized;
    @Unique private long fasterentity$nextOrder;
    @Unique private int fasterentity$indexedCount;
    @Unique private int fasterentity$foreignAccessCount;
    @Unique private BroadphaseScratch fasterentity$scratch;

    @Unique
    private static Class<?> fasterentity$classTestClass() {
        Class<?> c = fasterentity$classTestClass;
        if (c == null) {
            c = EntityTypeTest.forClass(Object.class).getClass();
            fasterentity$classTestClass = c;
        }
        return c;
    }

    // ------------------------------------------------------------------
    // 宽相索引：增删改
    // ------------------------------------------------------------------

    @Override
    public void fasterentity$setSectionKey(long sectionKey) {
        this.fasterentity$sectionKey = sectionKey;
        this.fasterentity$baseX = EntityBroadphase.baseCoord(SectionPos.x(sectionKey));
        this.fasterentity$baseY = EntityBroadphase.baseCoord(SectionPos.y(sectionKey));
        this.fasterentity$baseZ = EntityBroadphase.baseCoord(SectionPos.z(sectionKey));
    }

    /** 计算碰撞箱覆盖的局部子格范围并打包；超出 padding 范围返回 -1（oversized）。 */
    @Unique
    private int fasterentity$computeCells(AABB bb) {
        return EntityBroadphase.computeCells(this.fasterentity$baseX, this.fasterentity$baseY, this.fasterentity$baseZ, bb);
    }

    @SuppressWarnings("unchecked")
    @Unique
    private void fasterentity$insert(EntityBroadphaseState state, int cells) {
        if (cells == -1) {
            if (this.fasterentity$oversized == null) {
                this.fasterentity$oversized = new ArrayList<>();
            }
            this.fasterentity$oversized.add(state);
            return;
        }
        Object[] buckets = this.fasterentity$buckets;
        if (buckets == null) {
            buckets = new Object[EntityBroadphase.BUCKET_COUNT];
            this.fasterentity$buckets = buckets;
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
                        list = new ArrayList<>(2);
                        buckets[idx] = list;
                    }
                    list.add(state);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Unique
    private void fasterentity$removeFromBuckets(EntityBroadphaseState state, int cells) {
        if (cells == -1) {
            if (this.fasterentity$oversized != null) {
                this.fasterentity$oversized.remove(state);
            }
            return;
        }
        if (cells < 0) {
            return;
        }
        Object[] buckets = this.fasterentity$buckets;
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
                    if (list != null) {
                        list.remove(state);
                        if (list.isEmpty()) {
                            buckets[idx] = null;
                        }
                    }
                }
            }
        }
    }

    @Unique
    private void fasterentity$indexAdd(Entity entity) {
        if (this.fasterentity$sectionKey == Long.MIN_VALUE) {
            return;
        }
        EntityIndexDuck duck = (EntityIndexDuck) (Object) entity;
        EntityBroadphaseState state = duck.fasterentity$bpGetOrCreateState();
        if (state.section != null) {
            if (state.section == (Object) this) {
                this.fasterentity$removeFromBuckets(state, state.cells);
                if (this.fasterentity$indexedCount > 0) {
                    this.fasterentity$indexedCount--;
                }
            } else {
                ((EntitySectionIndexDuck) state.section).fasterentity$indexRemoveEntity(entity);
            }
        }
        AABB box = entity.getBoundingBox();
        int cells = this.fasterentity$computeCells(box);
        state.entity = entity;
        state.box = box;
        state.section = (EntitySection<?>) (Object) this;
        state.order = ++this.fasterentity$nextOrder;
        state.cells = cells;
        state.stamp = 0;
        this.fasterentity$indexedCount++;
        if (this.fasterentity$bucketsBuilt) {
            this.fasterentity$insert(state, cells);
        } else if (this.fasterentity$indexedCount > 8) {
            // 稀疏区块段（<=8 实体）从不分配 1000 桶数组；首次超过阈值时一次性构建
            this.fasterentity$buildBuckets();
        }
    }

    @SuppressWarnings("rawtypes")
    @Unique
    private void fasterentity$buildBuckets() {
        this.fasterentity$bucketsBuilt = true;
        this.fasterentity$buckets = new Object[EntityBroadphase.BUCKET_COUNT];
        this.fasterentity$oversized = null;
        List<Object> all = ((ClassInstanceMultiMapAccessor) this.storage).fasterentity$allInstances();
        for (int i = 0, n = all.size(); i < n; i++) {
            Object raw = all.get(i);
            if (!(raw instanceof Entity e)) {
                continue;
            }
            EntityBroadphaseState state = ((EntityIndexDuck) (Object) e).fasterentity$bpGetState();
            if (state != null && state.section == (Object) this) {
                this.fasterentity$insert(state, state.cells);
            }
        }
    }

    @Override
    public void fasterentity$indexRemoveEntity(Entity entity) {
        EntityIndexDuck duck = (EntityIndexDuck) (Object) entity;
        EntityBroadphaseState state = duck.fasterentity$bpGetState();
        if (state == null || state.section != (Object) this) {
            return;
        }
        if (this.fasterentity$bucketsBuilt) {
            this.fasterentity$removeFromBuckets(state, state.cells);
        }
        state.entity = null;
        state.box = null;
        state.section = null;
        state.order = 0;
        state.cells = -2;
        if (this.fasterentity$indexedCount > 0) {
            this.fasterentity$indexedCount--;
        }
    }

    @Override
    public void fasterentity$indexUpdate(Entity entity) {
        if (this.fasterentity$sectionKey == Long.MIN_VALUE) {
            return;
        }
        EntityIndexDuck duck = (EntityIndexDuck) (Object) entity;
        EntityBroadphaseState state = duck.fasterentity$bpGetState();
        if (state == null || state.section != (Object) this) {
            return;
        }
        AABB box = entity.getBoundingBox();
        state.box = box;
        int cells = this.fasterentity$computeCells(box);
        if (cells == state.cells) {
            return;
        }
        if (this.fasterentity$bucketsBuilt) {
            this.fasterentity$removeFromBuckets(state, state.cells);
            state.cells = cells;
            this.fasterentity$insert(state, cells);
        } else {
            state.cells = cells;
        }
    }

    @Inject(method = "add(Lnet/minecraft/world/level/entity/EntityAccess;)V", at = @At("TAIL"))
    private void fasterentity$afterAdd(EntityAccess entity, CallbackInfo ci) {
        if (entity instanceof Entity e) {
            this.fasterentity$indexAdd(e);
        } else {
            this.fasterentity$foreignAccessCount++;
        }
    }

    @Inject(method = "remove(Lnet/minecraft/world/level/entity/EntityAccess;)Z", at = @At("TAIL"))
    private void fasterentity$afterRemove(EntityAccess entity, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) {
            return;
        }
        if (entity instanceof Entity e) {
            this.fasterentity$indexRemoveEntity(e);
        } else if (this.fasterentity$foreignAccessCount > 0) {
            this.fasterentity$foreignAccessCount--;
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Override
    public void fasterentity$collectLivingInBox(AABB box, net.minecraft.world.entity.LivingEntity exclude,
                                                List<net.minecraft.world.entity.LivingEntity> out) {
        Map<Class<?>, List<Object>> byClass =
            ((ClassInstanceMultiMapAccessor) this.storage).fasterentity$byClass();
        List<Object> list = byClass.get(net.minecraft.world.entity.LivingEntity.class);
        if (list == null) {
            // 与原版 find() 一致：首次按 LivingEntity 查询时构建按类缓存
            Collection<?> ignored = this.storage.find(net.minecraft.world.entity.LivingEntity.class);
            list = byClass.get(net.minecraft.world.entity.LivingEntity.class);
            if (list == null || ignored == null) {
                return;
            }
        }
        double qMinX = box.minX;
        double qMinY = box.minY;
        double qMinZ = box.minZ;
        double qMaxX = box.maxX;
        double qMaxY = box.maxY;
        double qMaxZ = box.maxZ;
        for (int i = 0, n = list.size(); i < n; i++) {
            net.minecraft.world.entity.LivingEntity living = (net.minecraft.world.entity.LivingEntity) list.get(i);
            if (living == exclude || !living.isAlive()) {
                continue;
            }
            AABB bb = living.getBoundingBox();
            if (bb.minX < qMaxX && bb.maxX > qMinX && bb.minY < qMaxY && bb.maxY > qMinY
                && bb.minZ < qMaxZ && bb.maxZ > qMinZ) {
                out.add(living);
            }
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Override
    public void fasterentity$collectClassInBox(Class<?> clazz, AABB box, List out) {
        Map<Class<?>, List<Object>> byClass =
            ((ClassInstanceMultiMapAccessor) this.storage).fasterentity$byClass();
        List<Object> list = byClass.get(clazz);
        if (list == null) {
            Collection<?> ignored = this.storage.find(clazz);
            list = byClass.get(clazz);
            if (list == null || ignored == null) {
                return;
            }
        }
        double qMinX = box.minX;
        double qMinY = box.minY;
        double qMinZ = box.minZ;
        double qMaxX = box.maxX;
        double qMaxY = box.maxY;
        double qMaxZ = box.maxZ;
        for (int i = 0, n = list.size(); i < n; i++) {
            Object raw = list.get(i);
            AABB bb = ((EntityAccess) raw).getBoundingBox();
            if (bb.minX < qMaxX && bb.maxX > qMinX && bb.minY < qMaxY && bb.maxY > qMinY
                && bb.minZ < qMaxZ && bb.maxZ > qMinZ) {
                out.add(raw);
            }
        }
    }

    // ------------------------------------------------------------------
    // 宽相索引查询
    // ------------------------------------------------------------------

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Unique
    private Object fasterentity$filterCandidate(Entity entity, EntityTypeTest typeTest, Class<?> baseClass, boolean classTest) {
        if (typeTest == null) {
            return entity;
        }
        if (classTest) {
            return baseClass.isInstance(entity) ? entity : null;
        }
        return typeTest.tryCast(entity);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Unique
    private boolean fasterentity$tryQueryIndexed(AABB box, EntityTypeTest typeTest, Class<?> baseClass, boolean classTest,
                                             AbortableIterationConsumer consumer,
                                             CallbackInfoReturnable<AbortableIterationConsumer.Continuation> cir) {
        // 先做最便宜的计数判断：多数区块段实体很少（<=8），直接跳过多相索引路径，
        // 不再读取 volatile 开关或调用 storage.size() 虚方法。
        int indexedCount = this.fasterentity$indexedCount;
        if (indexedCount <= 8 || !FeatureFlags.fastEntityBroadphase || !this.fasterentity$bucketsBuilt
            || this.fasterentity$sectionKey == Long.MIN_VALUE || this.fasterentity$foreignAccessCount != 0) {
            return false;
        }
        // 把查询 AABB 的 6 个边界提升到局部变量：6 次 floor 与每个候选的相交判定都复用
        double qMinX = box.minX;
        double qMinY = box.minY;
        double qMinZ = box.minZ;
        double qMaxX = box.maxX;
        double qMaxY = box.maxY;
        double qMaxZ = box.maxZ;
        int baseX = this.fasterentity$baseX;
        int baseY = this.fasterentity$baseY;
        int baseZ = this.fasterentity$baseZ;
        int lx0 = Math.max(0, (Mth.floor(qMinX) >> EntityBroadphase.CELL_SHIFT) - baseX);
        int lx1 = Math.min(EntityBroadphase.GRID - 1, (Mth.floor(qMaxX) >> EntityBroadphase.CELL_SHIFT) - baseX);
        int ly0 = Math.max(0, (Mth.floor(qMinY) >> EntityBroadphase.CELL_SHIFT) - baseY);
        int ly1 = Math.min(EntityBroadphase.GRID - 1, (Mth.floor(qMaxY) >> EntityBroadphase.CELL_SHIFT) - baseY);
        int lz0 = Math.max(0, (Mth.floor(qMinZ) >> EntityBroadphase.CELL_SHIFT) - baseZ);
        int lz1 = Math.min(EntityBroadphase.GRID - 1, (Mth.floor(qMaxZ) >> EntityBroadphase.CELL_SHIFT) - baseZ);
        boolean scanBuckets = lx0 <= lx1 && ly0 <= ly1 && lz0 <= lz1;
        int scanned = scanBuckets ? (lx1 - lx0 + 1) * (ly1 - ly0 + 1) * (lz1 - lz0 + 1) : 0;
        if (scanned > EntityBroadphase.QUERY_CELL_LIMIT) {
            // 大范围查询（传感器等）：原列表顺序遍历更省去去重/排序开销
            return false;
        }
        BroadphaseScratch scratch = this.fasterentity$scratch;
        if (scratch == null) {
            scratch = new BroadphaseScratch();
            this.fasterentity$scratch = scratch;
        } else if (scratch.inUse) {
            scratch = new BroadphaseScratch();
        }
        scratch.inUse = true;
        try {
            int stamp = EntityBroadphase.nextStamp();
            int n = 0;
            if (scanBuckets) {
                Object[] buckets = this.fasterentity$buckets;
                if (buckets != null) {
                    int grid = EntityBroadphase.GRID;
                    for (int lx = lx0; lx <= lx1; lx++) {
                        for (int ly = ly0; ly <= ly1; ly++) {
                            int rowBase = (lx * grid + ly) * grid;
                            for (int lz = lz0; lz <= lz1; lz++) {
                                List<Object> list = (List<Object>) buckets[rowBase + lz];
                                if (list == null) {
                                    continue;
                                }
                                for (int i = 0, size = list.size(); i < size; i++) {
                                    EntityBroadphaseState state = (EntityBroadphaseState) list.get(i);
                                    if (state.stamp == stamp) {
                                        continue;
                                    }
                                    state.stamp = stamp;
                                    AABB sb = state.box;
                                    if (!(sb.minX < qMaxX && sb.maxX > qMinX
                                        && sb.minY < qMaxY && sb.maxY > qMinY
                                        && sb.minZ < qMaxZ && sb.maxZ > qMinZ)) {
                                        continue;
                                    }
                                    Object cast = this.fasterentity$filterCandidate(state.entity, typeTest, baseClass, classTest);
                                    if (cast == null) {
                                        continue;
                                    }
                                    if (n == scratch.entities.length) {
                                        scratch.ensureCapacity(n + 1);
                                    }
                                    scratch.entities[n] = cast;
                                    scratch.orders[n] = state.order;
                                    n++;
                                }
                            }
                        }
                    }
                }
            }
            // oversized 列表内每个实体只出现一次、且不与桶重叠，无需去重时间戳
            List<Object> oversized = this.fasterentity$oversized;
            if (oversized != null) {
                for (int i = 0, size = oversized.size(); i < size; i++) {
                    EntityBroadphaseState state = (EntityBroadphaseState) oversized.get(i);
                    AABB sb = state.box;
                    if (!(sb.minX < qMaxX && sb.maxX > qMinX
                        && sb.minY < qMaxY && sb.maxY > qMinY
                        && sb.minZ < qMaxZ && sb.maxZ > qMinZ)) {
                        continue;
                    }
                    Object cast = this.fasterentity$filterCandidate(state.entity, typeTest, baseClass, classTest);
                    if (cast == null) {
                        continue;
                    }
                    if (n == scratch.entities.length) {
                        scratch.ensureCapacity(n + 1);
                    }
                    scratch.entities[n] = cast;
                    scratch.orders[n] = state.order;
                    n++;
                }
            }

            // 还原为 storage / byClass 中的插入顺序（order 严格递增）
            if (n > 1) {
                fasterentity$sortByOrder(scratch.entities, scratch.orders, 0, n - 1);
            }
            if (EntityBroadphase.VERIFY) {
                this.fasterentity$verifyIndexedResult(box, typeTest, baseClass, classTest, scratch, n);
            }
            for (int i = 0; i < n; i++) {
                if (consumer.accept(scratch.entities[i]).shouldAbort()) {
                    cir.setReturnValue(AbortableIterationConsumer.Continuation.ABORT);
                    return true;
                }
            }
            cir.setReturnValue(AbortableIterationConsumer.Continuation.CONTINUE);
            return true;
        } finally {
            scratch.inUse = false;
        }
    }

    /** 并行数组按 order 升序排序：小数组插入排序，较大数组三数取中快排（n 通常较小，避免 O(n²) 退化）。 */
    @Unique
    private static void fasterentity$sortByOrder(Object[] entities, long[] orders, int lo, int hi) {
        while (hi - lo > 16) {
            int mid = (lo + hi) >>> 1;
            if (orders[mid] < orders[lo]) {
                fasterentity$swap(entities, orders, lo, mid);
            }
            if (orders[hi] < orders[lo]) {
                fasterentity$swap(entities, orders, lo, hi);
            }
            if (orders[hi] < orders[mid]) {
                fasterentity$swap(entities, orders, mid, hi);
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
                    fasterentity$swap(entities, orders, i, j);
                    i++;
                    j--;
                }
            }
            if (j - lo < hi - i) {
                if (lo < j) {
                    fasterentity$sortByOrder(entities, orders, lo, j);
                }
                lo = i;
            } else {
                if (i < hi) {
                    fasterentity$sortByOrder(entities, orders, i, hi);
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

    @Unique
    private static void fasterentity$swap(Object[] entities, long[] orders, int a, int b) {
        Object ent = entities[a];
        entities[a] = entities[b];
        entities[b] = ent;
        long ord = orders[a];
        orders[a] = orders[b];
        orders[b] = ord;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Unique
    private void fasterentity$verifyIndexedResult(AABB box, EntityTypeTest typeTest, Class<?> baseClass,
                                             boolean classTest, BroadphaseScratch scratch, int n) {
        List<Object> all = ((ClassInstanceMultiMapAccessor) this.storage).fasterentity$allInstances();
        int expected = 0;
        boolean ok = true;
        for (int i = 0, size = all.size(); i < size; i++) {
            Object raw = all.get(i);
            EntityAccess entity = (EntityAccess) raw;
            if (!entity.getBoundingBox().intersects(box)) {
                continue;
            }
            Object cast;
            if (raw instanceof Entity e) {
                cast = this.fasterentity$filterCandidate(e, typeTest, baseClass, classTest);
            } else {
                cast = typeTest == null ? raw : typeTest.tryCast(raw);
            }
            if (cast == null) {
                continue;
            }
            if (expected >= n || scratch.entities[expected] != cast) {
                ok = false;
                break;
            }
            expected++;
        }
        if (expected != n) {
            ok = false;
        }
        EntityBroadphase.recordVerify(ok, ok ? null : ("sectionKey=" + this.fasterentity$sectionKey
            + " expected=" + expected + " actual=" + n));
    }

    // ------------------------------------------------------------------
    // EntitySection.getEntities 注入
    // ------------------------------------------------------------------

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "getEntities(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/AbortableIterationConsumer$Continuation;",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$getEntitiesFast(AABB box, AbortableIterationConsumer consumer,
                                          CallbackInfoReturnable<AbortableIterationConsumer.Continuation> cir) {
        if (!FeatureFlags.fastEntityLookup) {
            return;
        }
        if (this.fasterentity$tryQueryIndexed(box, null, null, false, consumer, cir)) {
            return;
        }
        List<Object> all = ((ClassInstanceMultiMapAccessor) this.storage).fasterentity$allInstances();
        for (int i = 0, n = all.size(); i < n; i++) {
            EntityAccess entity = (EntityAccess) all.get(i);
            if (entity.getBoundingBox().intersects(box) && consumer.accept(entity).shouldAbort()) {
                cir.setReturnValue(AbortableIterationConsumer.Continuation.ABORT);
                return;
            }
        }
        cir.setReturnValue(AbortableIterationConsumer.Continuation.CONTINUE);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/AbortableIterationConsumer$Continuation;",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$getEntitiesTypedFast(EntityTypeTest typeTest, AABB box, AbortableIterationConsumer consumer,
                                               CallbackInfoReturnable<AbortableIterationConsumer.Continuation> cir) {
        if (!FeatureFlags.fastEntityLookup) {
            return;
        }
        Class<?> base = typeTest.getBaseClass();
        boolean classTest = typeTest.getClass() == fasterentity$classTestClass();
        if (this.fasterentity$tryQueryIndexed(box, typeTest, base, classTest, consumer, cir)) {
            return;
        }
        Map<Class<?>, List<Object>> byClass = ((ClassInstanceMultiMapAccessor) this.storage).fasterentity$byClass();
        List<Object> list = byClass.get(base);
        if (list == null) {
            // 交由原版 find() 构建按类缓存并完成 baseClass 合法性校验
            Collection<?> ignored = this.storage.find(base);
            list = byClass.get(base);
            if (list == null || ignored == null) {
                return;
            }
        }
        // forClass(...) 测试的 tryCast 仅做 baseClass.isInstance，而 list 本身已按 baseClass 过滤，可直接省去逐实体 tryCast；
        // 其它自定义 EntityTypeTest（例如 EntityType 精确类型匹配）仍逐个 tryCast。
        for (int i = 0, n = list.size(); i < n; i++) {
            Object entity = list.get(i);
            Object cast = classTest ? entity : typeTest.tryCast(entity);
            if (cast != null && ((EntityAccess) entity).getBoundingBox().intersects(box)
                && consumer.accept(cast).shouldAbort()) {
                cir.setReturnValue(AbortableIterationConsumer.Continuation.ABORT);
                return;
            }
        }
        cir.setReturnValue(AbortableIterationConsumer.Continuation.CONTINUE);
    }
}
