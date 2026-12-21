package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.BrainOptDiag;
import com.lisheng.fasterentity.ai.EntityDistanceSorter;
import com.lisheng.fasterentity.bridge.EntitySectionIndexDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import net.minecraft.world.entity.ai.sensing.NearestLivingEntitySensor;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Brain 传感器算法优化：{@link NearestLivingEntitySensor#doTick} 原版会用
 * {@code Comparator.comparingDouble(body::distanceToSqr)} 排序附近活体，n 个实体约产生 n·log n 次
 * 距离计算与虚方法调用。这里改为先算 n 个距离，再交给 {@link EntityDistanceSorter} 做稳定排序
 * （n &gt; 64 用 LSD 基数排序、n ≤ 64 用插入排序，n ≤ 16 仍走原版排序；结果与原版 TimSort 完全一致），
 * 排序临时数组按线程复用。
 *
 * <p>查询部分直接通过 {@link EntitySectionStorage#forEachAccessibleNonEmptySection} 与
 * {@link EntitySectionIndexDuck#fasterentity$collectLivingInBox} 遍历按类缓存的 LivingEntity 列表，
 * 省去原版 {@code getEntitiesOfClass} 的 EntityTypeTest、消费者 lambda 与 EntityAccess 接口调用，
 * 访问顺序与原版一致（同理 2 格宽相与按类缓存过滤都由区块段保证）。
 * {@code -Dfasterentity.sensorVerify=true} 时同时计算原版查询结果并逐元素比对（含顺序）。
 *
 * <p>由 {@code ai.brainOptimization} 控制；关闭时原版方法照常执行。
 */
@Mixin(value = NearestLivingEntitySensor.class, priority = 1100)
public abstract class NearestLivingEntitySensorMixin {

    @Shadow
    protected abstract int radiusXZ();

    @Shadow
    protected abstract int radiusY();

    /** 按上轮结果自适应的结果列表初始容量（每个 Brain 拥有独立 Sensor 实例）。 */
    @org.spongepowered.asm.mixin.Unique private int fasterentity$initialCapacity = 64;

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static boolean fasterentity$collectLivingFast(ServerLevel level, AABB area, LivingEntity body,
                                                          List<LivingEntity> out) {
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
            ((EntitySectionIndexDuck) (Object) section).fasterentity$collectLivingInBox(area, body, out);
            return AbortableIterationConsumer.Continuation.CONTINUE;
        };
        storage.forEachAccessibleNonEmptySection(area, consumer);
        return true;
    }

    @Inject(method = "doTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;)V",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$doTick(ServerLevel level, LivingEntity body, CallbackInfo ci) {
        if (!FeatureFlags.brainOptimization) {
            return;
        }
        int radiusXZ = this.radiusXZ();
        int radiusY = this.radiusY();
        AABB area = body.getBoundingBox().inflate((double) radiusXZ, (double) radiusY, (double) radiusXZ);
        List<LivingEntity> entities = null;
        if (FeatureFlags.fastEntityLookup || FeatureFlags.fastEntityBroadphase) {
            entities = new ArrayList<>(this.fasterentity$initialCapacity);
            if (!fasterentity$collectLivingFast(level, area, body, entities)) {
                entities = null;
            }
        }
        if (entities == null) {
            entities = level.getEntitiesOfClass(LivingEntity.class, area,
                candidate -> candidate != body && candidate.isAlive());
        } else if (BrainOptDiag.SENSOR_VERIFY) {
            List<LivingEntity> expected = level.getEntitiesOfClass(LivingEntity.class, area,
                candidate -> candidate != body && candidate.isAlive());
            boolean ok = expected.size() == entities.size();
            if (ok) {
                for (int i = 0; i < expected.size(); i++) {
                    if (expected.get(i) != entities.get(i)) {
                        ok = false;
                        break;
                    }
                }
            }
            BrainOptDiag.recordSensor(ok, ok ? null
                : ("expectedSize=" + expected.size() + " actualSize=" + entities.size()
                    + " body=" + body.getId() + " area=" + area));
        }
        EntityDistanceSorter.sortByDistanceSquared(entities, body);
        this.fasterentity$initialCapacity = Math.max(32, Math.min(1024, entities.size() + 16));

        Brain<?> brain = body.getBrain();
        brain.setMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES, entities);
        brain.setMemory(MemoryModuleType.NEAREST_VISIBLE_LIVING_ENTITIES, new NearestVisibleLivingEntities(body, entities));
        ci.cancel();
    }
}
