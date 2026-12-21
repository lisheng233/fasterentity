package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.BrainOptDiag;
import com.lisheng.fasterentity.ai.EntityDistanceSorter;
import com.lisheng.fasterentity.bridge.EntitySectionIndexDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.sensing.NearestItemSensor;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * {@link NearestItemSensor} 算法优化：原版每 20 tick 对生物周围 ±32×16×32 的全部 {@link ItemEntity}
 * 做 {@code List.sort(Comparator.comparingDouble(body::distanceToSqr))}（TimSort，n log n 次距离计算与
 * 比较器调用），再按排序结果依次过滤 {@code wantsToPickUp / closerThan(32) / hasLineOfSight} 取第一个。
 *
 * <p>这里保持完全相同的稳定顺序语义：
 * <ul>
 *   <li>查询直接通过区块段按类列表（{@code byClass(ItemEntity.class)}）过滤 AABB，省去
 *       {@code getEntitiesOfClass} 的 EntityTypeTest / 消费者 lambda（顺序与原版一致）；</li>
 *   <li>排序复用 {@link EntityDistanceSorter}（距离平方原始位模式稳定基数/插入排序），只做一次距离计算；</li>
 *   <li>过滤仍保持原版的「按距离升序、遇到第一个满足条件即停」惰性顺序（不提前对所有物品调用
 *       {@code wantsToPickUp}，避免近处有目标时多做无用检查）。</li>
 * </ul>
 * {@code -Dfasterentity.itemSensorVerify=true} 时同时执行原版查询/排序/过滤并比对所选物品身份。
 *
 * <p>由 {@code ai.brainOptimization} 控制；关闭时原版方法照常执行。
 */
@Mixin(value = NearestItemSensor.class, priority = 1100)
public abstract class NearestItemSensorMixin {

    @Unique private int fasterentity$initialCapacity = 32;

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static boolean fasterentity$collectItemsFast(ServerLevel level, AABB area, List<ItemEntity> out) {
        Object getter = level.getEntities();
        if (!(getter instanceof LevelEntityGetterAdapter)) {
            return false;
        }
        EntitySectionStorage storage = ((LevelEntityGetterAdapterAccessor) getter).fasterentity$sectionStorage();
        if (storage == null) {
            return false;
        }
        AbortableIterationConsumer consumer = raw -> {
            EntitySection<?> section = (EntitySection<?>) raw;
            ((EntitySectionIndexDuck) (Object) section).fasterentity$collectClassInBox(ItemEntity.class, area, (List) out);
            return AbortableIterationConsumer.Continuation.CONTINUE;
        };
        storage.forEachAccessibleNonEmptySection(area, consumer);
        return true;
    }

    @Inject(method = "doTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Mob;)V",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$doTick(ServerLevel level, Mob body, CallbackInfo ci) {
        if (!FeatureFlags.brainOptimization) {
            return;
        }
        AABB area = body.getBoundingBox().inflate(32.0D, 16.0D, 32.0D);
        List<ItemEntity> items = null;
        if (FeatureFlags.fastEntityLookup || FeatureFlags.fastEntityBroadphase) {
            items = new ArrayList<>(this.fasterentity$initialCapacity);
            if (!fasterentity$collectItemsFast(level, area, items)) {
                items = null;
            }
        }
        if (items == null) {
            items = level.getEntitiesOfClass(ItemEntity.class, area, item -> true);
        }
        this.fasterentity$initialCapacity = Math.max(16, Math.min(512, items.size() + 8));
        if (items.size() > 1) {
            EntityDistanceSorter.sortByDistanceSquared(items, body);
        }
        ItemEntity chosen = null;
        for (int i = 0, n = items.size(); i < n; i++) {
            ItemEntity item = items.get(i);
            if (body.wantsToPickUp(item.getItem()) && item.closerThan(body, 32.0D) && body.hasLineOfSight(item)) {
                chosen = item;
                break;
            }
        }
        Optional<ItemEntity> result = Optional.ofNullable(chosen);

        if (BrainOptDiag.ITEM_SENSOR_VERIFY) {
            List<ItemEntity> all = level.getEntitiesOfClass(ItemEntity.class, area, item -> true);
            all.sort(Comparator.comparingDouble(body::distanceToSqr));
            ItemEntity expected = all.stream()
                .filter(item -> body.wantsToPickUp(item.getItem()))
                .filter(item -> item.closerThan(body, 32.0D))
                .filter(body::hasLineOfSight)
                .findFirst().orElse(null);
            boolean ok = expected == chosen;
            BrainOptDiag.recordItemSensor(ok, ok ? null
                : ("expected=" + (expected == null ? "null" : expected.getId() + "@" + expected.blockPosition())
                    + " actual=" + (chosen == null ? "null" : chosen.getId() + "@" + chosen.blockPosition())
                    + " body=" + body.getId() + " items=" + all.size()));
        }

        Brain<?> brain = body.getBrain();
        brain.setMemory(MemoryModuleType.NEAREST_VISIBLE_WANTED_ITEM, result);
        ci.cancel();
    }
}
