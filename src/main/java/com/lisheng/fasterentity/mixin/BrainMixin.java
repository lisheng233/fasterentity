package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.BrainOptDiag;
import com.lisheng.fasterentity.bridge.BrainDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.ExpirableValue;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.schedule.Activity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Brain（村民 / 猪灵 / 疣猪兽 / 监守者等）算法优化：
 * <ol>
 *   <li><b>行为表扁平化缓存</b>：把 {@code availableBehaviorsByPriority}
 *       （TreeMap&lt;优先级, HashMap&lt;Activity, LinkedHashSet&lt;BehaviorControl&gt;&gt;&gt;）按原有遍历顺序拍平成
 *       {@code Activity[] + BehaviorControl[][]} 与一个全量 {@code BehaviorControl[]}。每 tick 的
 *       {@code startEachNonRunningBehavior} / {@code tickEachRunningBehavior} 不再逐生物创建嵌套
 *       Map/Set 迭代器；{@code startEachNonRunningBehavior} 只遍历当前激活活动的分组。行为表结构变化
 *       （addActivity 系列 / removeAllBehaviors / copyFromBuilder）时标脏重建。</li>
 *   <li><b>运行中行为零分配遍历</b>：原版 {@code tickEachRunningBehavior} 每 tick 调 {@code getRunningBehaviors()}
 *       新建 ObjectArrayList；这里用 {@code long[]} 位图记录 RUNNING 行为，按 allBehaviors 下标升序只对 RUNNING 行为调用 {@code tickOrStop}。</li>
 *   <li><b>IdentityHashMap 记忆表与过期记忆追踪</b>（参考 26.3 的 MemorySlot 思路）：
 *       Brain 构造完成后把 {@code memories} 替换为 {@code IdentityHashMap}（MemoryModuleType 按枚举身份比较）；
 *       原版 {@code forgetOutdatedMemories} 每 tick 遍历整张 memories map 并解包每个 Optional，这里只跟踪带 TTL 的记忆，
 *       永久记忆（TTL=MAX，tick 本为空操作）直接跳过。索引项会校验 memories 当前值仍是同一实例，防止外部直接改写导致误擦除。</li>
 *   <li><b>记忆版本号</b>：任一记忆写入/清空/过期擦除时递增，供 {@link BehaviorMixin} 的 {@code hasRequiredMemories} 条件缓存失效。</li>
 * </ol>
 *
 * <p>同时实现 {@link BrainDuck}：向异步寻路提供「是否有行为表/传感器」判断与记忆版本号。
 * 有行为表/传感器的 Brain 生物中，已适配的 {@code MoveToTargetSink}（{@code asyncPathfinding.brainMoveTo}）与
 * {@code AcquirePoi} / {@code YieldJobSite}（{@code asyncPathfinding.brainBehaviors}）通过归属标记 + 等待协议走异步，
 * 其它 Brain 行为（VillagerMakeLove / PrepareRamNearestTarget / LongJumpToRandomPos 等）回退原版同步寻路。
 */
@Mixin(value = Brain.class, priority = 1100)
public abstract class BrainMixin implements BrainDuck {

    @SuppressWarnings("rawtypes")
    @Shadow @Final private Map availableBehaviorsByPriority;

    @SuppressWarnings("rawtypes")
    @Shadow @Final private Map sensors;

    @Mutable @Shadow @Final private Map<MemoryModuleType<?>, Optional<? extends ExpirableValue<?>>> memories;

    @Shadow @Final private Set<Activity> activeActivities;

    // ---- 行为表扁平缓存（null 表示需要重建）----
    @Unique private Activity[] fasterentity$groupActivities;
    @Unique private BehaviorControl[][] fasterentity$groupBehaviors;
    @Unique private int[] fasterentity$groupOffsets;
    @Unique private BehaviorControl[] fasterentity$allBehaviors;
    /** 运行中行为位图：按 allBehaviors 下标升序 tick，顺序与原版 getRunningBehaviors() 完全一致。 */
    @Unique private long[] fasterentity$runningBits;
    /** 每个 Activity 对应的分组下标数组（下标本身升序 = 原版遍历顺序）；Activity 不是枚举，用 IdentityHashMap。 */
    @Unique private IdentityHashMap<Activity, int[]> fasterentity$groupsByActivity;

    // ---- startEachNonRunningBehavior 的复用暂存（仅服务端主线程）----
    @Unique private int[][] fasterentity$activeLists = new int[4][];
    @Unique private int[] fasterentity$activePtrs = new int[4];

    /** 只记录 timeToLive != Long.MAX_VALUE 的记忆；值为对应的 ExpirableValue 实例，用于校验 map 是否被绕过修改。 */
    @Unique private IdentityHashMap<MemoryModuleType<?>, ExpirableValue<?>> fasterentity$expiring;

    /** 记忆内容版本号：任一记忆写入/清空/过期擦除时递增，供 Behavior.hasRequiredMemories 条件缓存失效。 */
    @Unique private int fasterentity$memoryVersion;

    @Override
    public boolean fasterentity$hasAiBehaviorTable() {
        return !this.availableBehaviorsByPriority.isEmpty() || !this.sensors.isEmpty();
    }

    @Override
    public int fasterentity$getMemoryVersion() {
        return this.fasterentity$memoryVersion;
    }

    // ------------------------------------------------------------------
    // 运行中行为位图（同时作为 Behavior.Status.RUNNING 的快速镜像）
    // ------------------------------------------------------------------

    @Unique
    private long[] fasterentity$ensureRunningBits(BehaviorControl[] all) {
        long[] bits = this.fasterentity$runningBits;
        if (bits == null) {
            bits = new long[(all.length + 63) >>> 6];
            for (int i = 0; i < all.length; i++) {
                if (all[i].getStatus() == Behavior.Status.RUNNING) {
                    bits[i >>> 6] |= 1L << (i & 63);
                }
            }
            this.fasterentity$runningBits = bits;
        }
        return bits;
    }

    /** 校验模式：确认位图与行为真实状态一致，不一致时以真实状态修复位图。 */
    @Unique
    private static boolean fasterentity$verifyStatusBit(long[] bits, int idx, BehaviorControl behavior) {
        long mask = 1L << (idx & 63);
        int w = idx >>> 6;
        boolean actual = behavior.getStatus() == Behavior.Status.RUNNING;
        boolean mirrored = (bits[w] & mask) != 0L;
        if (actual != mirrored) {
            BrainOptDiag.record(false, "行为状态镜像不一致 idx=" + idx + " actual=" + actual + " mirrored=" + mirrored);
            if (actual) {
                bits[w] |= mask;
            } else {
                bits[w] &= ~mask;
            }
        }
        return actual;
    }

    // ------------------------------------------------------------------
    // 行为表扁平缓存
    // ------------------------------------------------------------------

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Unique
    private void fasterentity$rebuildBehaviorCache() {
        ArrayList<Activity> groupActivities = new ArrayList<>();
        ArrayList<BehaviorControl[]> groupBehaviors = new ArrayList<>();
        ArrayList<Integer> groupOffsets = new ArrayList<>();
        ArrayList<BehaviorControl> all = new ArrayList<>();
        // availableBehaviorsByPriority 是 TreeMap：values() 按优先级升序；内层 Map 的 entrySet 顺序与原版 values() 一致
        for (Object priorityEntry : this.availableBehaviorsByPriority.values()) {
            Map<Activity, Set<BehaviorControl>> byActivity = (Map<Activity, Set<BehaviorControl>>) priorityEntry;
            for (Map.Entry<Activity, Set<BehaviorControl>> entry : byActivity.entrySet()) {
                Set<BehaviorControl> set = entry.getValue();
                if (set.isEmpty()) {
                    continue;
                }
                BehaviorControl[] behaviors = set.toArray(new BehaviorControl[0]);
                groupActivities.add(entry.getKey());
                groupOffsets.add(all.size());
                groupBehaviors.add(behaviors);
                for (BehaviorControl behavior : behaviors) {
                    all.add(behavior);
                }
            }
        }
        this.fasterentity$groupActivities = groupActivities.toArray(new Activity[0]);
        this.fasterentity$groupBehaviors = groupBehaviors.toArray(new BehaviorControl[0][]);
        int[] offsets = new int[groupOffsets.size()];
        for (int i = 0; i < offsets.length; i++) {
            offsets[i] = groupOffsets.get(i);
        }
        this.fasterentity$groupOffsets = offsets;
        BehaviorControl[] allArr = all.toArray(new BehaviorControl[0]);
        this.fasterentity$allBehaviors = allArr;
        // 重建运行中行为位图：保留重建前已经 RUNNING 的行为
        long[] bits = new long[(allArr.length + 63) >>> 6];
        for (int i = 0; i < allArr.length; i++) {
            if (allArr[i].getStatus() == Behavior.Status.RUNNING) {
                bits[i >>> 6] |= 1L << (i & 63);
            }
        }
        this.fasterentity$runningBits = bits;

        // 按活动建立「分组下标」索引：每 tick 只访问 activeActivities 对应的分组，且按下标升序
        // 合并后与直接扫描全部分组再 activeActivities.contains 的顺序完全一致。
        Activity[] activities = this.fasterentity$groupActivities;
        IdentityHashMap<Activity, int[]> counts = new IdentityHashMap<>();
        for (Activity activity : activities) {
            int[] c = counts.get(activity);
            if (c == null) {
                counts.put(activity, new int[]{1});
            } else {
                c[0]++;
            }
        }
        IdentityHashMap<Activity, int[]> byActivity = new IdentityHashMap<>();
        for (Map.Entry<Activity, int[]> entry : counts.entrySet()) {
            int[] arr = new int[entry.getValue()[0]];
            entry.getValue()[0] = 0; // 复用计数数组作为写入游标
            byActivity.put(entry.getKey(), arr);
        }
        for (int g = 0, gn = activities.length; g < gn; g++) {
            Activity activity = activities[g];
            int[] fill = counts.get(activity);
            byActivity.get(activity)[fill[0]++] = g;
        }
        this.fasterentity$groupsByActivity = byActivity;
    }

    @Unique
    private void fasterentity$invalidateBehaviorCache() {
        this.fasterentity$groupActivities = null;
        this.fasterentity$groupBehaviors = null;
        this.fasterentity$groupOffsets = null;
        this.fasterentity$allBehaviors = null;
        this.fasterentity$groupsByActivity = null;
        this.fasterentity$runningBits = null;
    }

    @Inject(method = "addActivityAndRemoveMemoriesWhenStopped", at = @At("TAIL"))
    private void fasterentity$afterAddActivity(Activity activity, com.google.common.collect.ImmutableList<?> behaviors,
                                           Set<?> requirements, Set<?> memoriesToErase, CallbackInfo ci) {
        this.fasterentity$invalidateBehaviorCache();
    }

    @Inject(method = "removeAllBehaviors", at = @At("TAIL"))
    private void fasterentity$afterRemoveAllBehaviors(CallbackInfo ci) {
        this.fasterentity$invalidateBehaviorCache();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "tickEachRunningBehavior", at = @At("HEAD"), cancellable = true)
    private void fasterentity$tickEachRunningBehavior(ServerLevel level, LivingEntity entity, CallbackInfo ci) {
        if (!FeatureFlags.brainOptimization) {
            // 关闭期间原版会直接改写行为状态：丢弃镜像位图，重新开启时按真实状态重建
            this.fasterentity$runningBits = null;
            return;
        }
        BehaviorControl[] all = this.fasterentity$allBehaviors;
        if (all == null) {
            this.fasterentity$rebuildBehaviorCache();
            all = this.fasterentity$allBehaviors;
        }
        long[] bits = this.fasterentity$ensureRunningBits(all);
        if (BrainOptDiag.VERIFY) {
            bits = this.fasterentity$verifyRunningBits(all, bits);
            this.fasterentity$runningBits = bits;
        }
        long gameTime = level.getGameTime();
        for (int w = 0, wn = bits.length; w < wn; w++) {
            long mask = bits[w];
            while (mask != 0L) {
                int bit = Long.numberOfTrailingZeros(mask);
                long bitMask = 1L << bit;
                mask &= mask - 1L;
                int idx = (w << 6) + bit;
                if (idx >= all.length) {
                    bits[w] &= ~bitMask;
                    continue;
                }
                BehaviorControl behavior = all[idx];
                if (behavior.getStatus() == Behavior.Status.RUNNING) {
                    behavior.tickOrStop(level, entity, gameTime);
                    if (behavior.getStatus() != Behavior.Status.RUNNING) {
                        bits[w] &= ~bitMask;
                    }
                } else {
                    bits[w] &= ~bitMask;
                }
            }
        }
        ci.cancel();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "startEachNonRunningBehavior", at = @At("HEAD"), cancellable = true)
    private void fasterentity$startEachNonRunningBehavior(ServerLevel level, LivingEntity entity, CallbackInfo ci) {
        if (!FeatureFlags.brainOptimization) {
            this.fasterentity$runningBits = null;
            return;
        }
        BehaviorControl[][] groups = this.fasterentity$groupBehaviors;
        if (groups == null) {
            this.fasterentity$rebuildBehaviorCache();
            groups = this.fasterentity$groupBehaviors;
        }
        // 用运行中位图替代逐个 behavior.getStatus() 的虚调用（位图在 start/tick/stopAll 处同步维护）
        long[] bits = this.fasterentity$ensureRunningBits(this.fasterentity$allBehaviors);
        long gameTime = level.getGameTime();
        IdentityHashMap<Activity, int[]> byActivity = this.fasterentity$groupsByActivity;

        // 收集当前激活活动的分组列表（activeActivities 通常只有 1~2 个）
        int needed = this.activeActivities.size();
        if (needed == 0) {
            ci.cancel();
            return;
        }
        if (this.fasterentity$activeLists.length < needed) {
            int cap = this.fasterentity$activeLists.length;
            while (cap < needed) {
                cap <<= 1;
            }
            this.fasterentity$activeLists = new int[cap][];
            this.fasterentity$activePtrs = new int[cap];
        }
        int[][] activeLists = this.fasterentity$activeLists;
        int[] activePtrs = this.fasterentity$activePtrs;
        int activeCount = 0;
        for (Activity activity : this.activeActivities) {
            int[] list = byActivity.get(activity);
            if (list != null) {
                activeLists[activeCount] = list;
                activePtrs[activeCount] = 0;
                activeCount++;
            }
        }
        if (activeCount == 0) {
            ci.cancel();
            return;
        }
        int[] offsets = this.fasterentity$groupOffsets;
        if (activeCount == 1) {
            int[] list = activeLists[0];
            for (int k = 0, kn = list.length; k < kn; k++) {
                int group = list[k];
                BehaviorControl[] behaviors = groups[group];
                int offset = offsets[group];
                for (int i = 0, n = behaviors.length; i < n; i++) {
                    int idx = offset + i;
                    long mask = 1L << (idx & 63);
                    int word = idx >>> 6;
                    BehaviorControl behavior = behaviors[i];
                    boolean running = (bits[word] & mask) != 0L;
                    if (BrainOptDiag.VERIFY) {
                        running = fasterentity$verifyStatusBit(bits, idx, behavior);
                    }
                    if (!running && behavior.tryStart(level, entity, gameTime)) {
                        bits[word] |= mask;
                    }
                }
            }
            ci.cancel();
            return;
        }
        // 多个活动激活时：按分组下标升序多路归并，严格保持原版遍历顺序
        while (true) {
            int bestK = -1;
            int bestGroup = Integer.MAX_VALUE;
            for (int k = 0; k < activeCount; k++) {
                int[] list = activeLists[k];
                int ptr = activePtrs[k];
                if (ptr < list.length && list[ptr] < bestGroup) {
                    bestGroup = list[ptr];
                    bestK = k;
                }
            }
            if (bestK < 0) {
                break;
            }
            activePtrs[bestK]++;
            BehaviorControl[] behaviors = groups[bestGroup];
            int offset = offsets[bestGroup];
            for (int i = 0, n = behaviors.length; i < n; i++) {
                int idx = offset + i;
                long mask = 1L << (idx & 63);
                int word = idx >>> 6;
                BehaviorControl behavior = behaviors[i];
                boolean running = (bits[word] & mask) != 0L;
                if (BrainOptDiag.VERIFY) {
                    running = fasterentity$verifyStatusBit(bits, idx, behavior);
                }
                if (!running && behavior.tryStart(level, entity, gameTime)) {
                    bits[word] |= mask;
                }
            }
        }
        ci.cancel();
    }

    @Unique
    private long[] fasterentity$verifyRunningBits(BehaviorControl[] all, long[] bits) {
        long[] expected = new long[bits.length];
        for (int i = 0; i < all.length; i++) {
            if (all[i].getStatus() == Behavior.Status.RUNNING) {
                expected[i >>> 6] |= 1L << (i & 63);
            }
        }
        boolean ok = Arrays.equals(bits, expected);
        BrainOptDiag.record(ok, ok ? null : ("bits=" + Arrays.toString(bits) + " expected=" + Arrays.toString(expected)));
        return ok ? bits : expected;
    }

    @Inject(method = "stopAll", at = @At("TAIL"))
    private void fasterentity$afterStopAll(CallbackInfo ci) {
        long[] bits = this.fasterentity$runningBits;
        if (bits != null) {
            Arrays.fill(bits, 0L);
        }
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fasterentity$useIdentityMemories(CallbackInfo ci) {
        if (!FeatureFlags.brainOptimization || this.memories instanceof IdentityHashMap) {
            return;
        }
        IdentityHashMap<MemoryModuleType<?>, Optional<? extends ExpirableValue<?>>> map =
            new IdentityHashMap<>(Math.max(16, this.memories.size() * 2));
        map.putAll(this.memories);
        this.memories = map;
    }

    // ------------------------------------------------------------------
    // 过期记忆追踪（MemorySlot 思路）
    // ------------------------------------------------------------------

    @Inject(method = "clearMemories", at = @At("TAIL"))
    private void fasterentity$clearTrackedMemories(CallbackInfo ci) {
        this.fasterentity$memoryVersion++;
        if (this.fasterentity$expiring != null) {
            this.fasterentity$expiring.clear();
        }
    }

    /**
     * 所有 setMemory / setMemoryWithExpiry / eraseMemory 最终都会走 setMemoryInternal。
     * 在 TAIL 读取 memories 的最终值（而不是入参，因为空集合会被递归擦除），同步追踪表。
     */
    @Inject(method = "setMemoryInternal", at = @At("TAIL"))
    private void fasterentity$trackExpiringMemory(MemoryModuleType<?> type, Optional<? extends ExpirableValue<?>> value,
                                              CallbackInfo ci) {
        this.fasterentity$memoryVersion++;
        IdentityHashMap<MemoryModuleType<?>, ExpirableValue<?>> tracked = this.fasterentity$expiring;
        if (tracked == null) {
            return; // 首次 forgetOutdatedMemories 时从 memories 全量建立
        }
        Optional<? extends ExpirableValue<?>> current = this.memories.get(type);
        if (current != null && current.isPresent()) {
            ExpirableValue<?> expirable = current.get();
            if (expirable.canExpire()) {
                tracked.put(type, expirable);
                return;
            }
        }
        tracked.remove(type);
    }

    @Inject(method = "forgetOutdatedMemories", at = @At("HEAD"), cancellable = true)
    private void fasterentity$forgetOutdatedMemories(CallbackInfo ci) {
        if (!FeatureFlags.brainOptimization) {
            return;
        }
        IdentityHashMap<MemoryModuleType<?>, ExpirableValue<?>> tracked = this.fasterentity$expiring;
        if (tracked == null) {
            tracked = new IdentityHashMap<>();
            this.fasterentity$expiring = tracked;
            for (Map.Entry<MemoryModuleType<?>, Optional<? extends ExpirableValue<?>>> entry : this.memories.entrySet()) {
                Optional<? extends ExpirableValue<?>> optional = entry.getValue();
                if (optional != null && optional.isPresent()) {
                    ExpirableValue<?> expirable = optional.get();
                    if (expirable.canExpire()) {
                        tracked.put(entry.getKey(), expirable);
                    }
                }
            }
        }

        Iterator<Map.Entry<MemoryModuleType<?>, ExpirableValue<?>>> iterator = tracked.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<MemoryModuleType<?>, ExpirableValue<?>> entry = iterator.next();
            MemoryModuleType<?> type = entry.getKey();
            ExpirableValue<?> expirable = entry.getValue();
            Optional<? extends ExpirableValue<?>> current = this.memories.get(type);
            // 追踪项已失效（被直接改写过/被清空）：只丢追踪项，不碰 memories
            if (current == null || current.isEmpty() || current.get() != expirable) {
                iterator.remove();
                continue;
            }
            if (expirable.hasExpired()) {
                // 与原版等价：过期从 memories 擦除（原版还会对已擦除对象 tick 一次，不影响任何可观察状态）
                this.memories.put(type, Optional.empty());
                this.fasterentity$memoryVersion++;
                iterator.remove();
            } else {
                expirable.tick();
            }
        }
        ci.cancel();
    }
}
