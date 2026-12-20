package com.lisheng.fasterentity.ai.brain;

import com.lisheng.fasterentity.bridge.PathNavigationDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import com.lisheng.fasterentity.diag.PathStats;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.game.DebugPackets;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.BehaviorUtils;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.npc.VillagerProfession;
import net.minecraft.world.level.pathfinder.Path;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Optional;

/**
 * {@code YieldJobSite} 的异步等待实现（由 {@code YieldJobSiteMixin} 在 {@code asyncPathfinding.brainBehaviors}
 * 开启时替换 {@code YieldJobSite.create} 返回的原版 OneShot）。
 *
 * <p>原版逻辑：职业为 NONE 的村民持有 POTENTIAL_JOB_SITE 时，在附近活体中按顺序找到第一个
 * 「想接手该职业点且能走到」的无职业村民，把自己的 WALK_TARGET/LOOK_TARGET/POTENTIAL_JOB_SITE 擦除，
 * 并把该职业点转交给对方（设置对方的 WALK_TARGET/LOOK_TARGET/POTENTIAL_JOB_SITE 并发出 POI 票据包）。
 * 其中 {@code canReachPos} 的 {@code createPath(pos, validRange)} 改为本控制归属的异步请求：
 * 在途期间 trigger 返回 false（OneShot 不触发、不改任何记忆），下一 tick 用同一村民/同一目标轮询；
 * 完成且 canReach 为真时按原版顺序转交，否则按原版继续尝试下一个候选。其它候选/状态变化会取消旧的挂起请求。
 */
public final class AsyncYieldJobSite extends OneShot<Villager> {

    private final float speed;

    @Nullable
    private Villager pendingCandidate;

    public AsyncYieldJobSite(float speed) {
        this.speed = speed;
    }

    @Override
    public boolean trigger(ServerLevel level, Villager self, long gameTime) {
        Brain<Villager> brain = self.getBrain();
        if (!brain.checkMemory(MemoryModuleType.POTENTIAL_JOB_SITE, MemoryStatus.VALUE_PRESENT)
            || !brain.checkMemory(MemoryModuleType.JOB_SITE, MemoryStatus.VALUE_ABSENT)
            || !brain.checkMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES, MemoryStatus.VALUE_PRESENT)
            || !brain.checkMemory(MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED)
            || !brain.checkMemory(MemoryModuleType.LOOK_TARGET, MemoryStatus.REGISTERED)) {
            this.cancelPendingIfAny();
            return false;
        }
        boolean asyncEnabled = FeatureFlags.asyncPathfinding && FeatureFlags.asyncBrainBehaviors;
        if (!asyncEnabled) {
            this.cancelPendingIfAny();
        }

        if (self.isBaby()) {
            this.cancelPendingIfAny();
            return false;
        }
        if (self.getVillagerData().getProfession() != VillagerProfession.NONE) {
            this.cancelPendingIfAny();
            return false;
        }

        BlockPos pos = brain.getMemory(MemoryModuleType.POTENTIAL_JOB_SITE).orElseThrow().pos();
        Optional<Holder<PoiType>> optionalType = level.getPoiManager().getType(pos);
        if (optionalType.isEmpty()) {
            this.cancelPendingIfAny();
            return true;
        }
        Holder<PoiType> poiType = optionalType.get();
        List<LivingEntity> nearby = brain.getMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES).orElseThrow();

        for (int i = 0, n = nearby.size(); i < n; i++) {
            LivingEntity entity = nearby.get(i);
            if (!(entity instanceof Villager candidate) || candidate == self || !candidate.isAlive()) {
                continue;
            }
            Brain<Villager> candidateBrain = candidate.getBrain();
            if (candidateBrain.hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE)) {
                continue;
            }
            Optional<GlobalPos> jobSite = candidateBrain.getMemory(MemoryModuleType.JOB_SITE);
            VillagerProfession profession = candidate.getVillagerData().getProfession();
            if (!profession.heldJobSite().test(poiType)) {
                continue;
            }

            boolean reachable;
            if (jobSite.isPresent()) {
                reachable = jobSite.get().pos().equals(pos);
            } else {
                if (this.pendingCandidate != null && this.pendingCandidate != candidate) {
                    this.cancelPendingIfAny();
                }
                PathNavigation navigation = candidate.getNavigation();
                Path path;
                if (asyncEnabled) {
                    PathNavigationDuck duck = (PathNavigationDuck) (Object) navigation;
                    duck.fasterentity$markBrainAsync(this);
                    path = navigation.createPath(pos, poiType.value().validRange());
                    if (path == null && duck.fasterentity$isPendingOwnedBy(this)) {
                        if (this.pendingCandidate != candidate) {
                            this.pendingCandidate = candidate;
                            PathStats.brainYieldJobSiteAsync.incrementAndGet();
                        }
                        return false; // 等待可达性结果，保持候选顺序语义
                    }
                    if (this.pendingCandidate == candidate) {
                        this.pendingCandidate = null;
                    }
                } else {
                    path = navigation.createPath(pos, poiType.value().validRange());
                }
                reachable = path != null && path.canReach();
            }
            if (!reachable) {
                continue;
            }

            this.cancelPendingIfAny();
            brain.eraseMemory(MemoryModuleType.WALK_TARGET);
            brain.eraseMemory(MemoryModuleType.LOOK_TARGET);
            brain.eraseMemory(MemoryModuleType.POTENTIAL_JOB_SITE);
            if (!candidateBrain.hasMemoryValue(MemoryModuleType.JOB_SITE)) {
                BehaviorUtils.setWalkAndLookTargetMemories(candidate, pos, this.speed, 1);
                candidateBrain.setMemory(MemoryModuleType.POTENTIAL_JOB_SITE, GlobalPos.of(level.dimension(), pos));
                DebugPackets.sendPoiTicketCountPacket(level, pos);
            }
            return true;
        }

        this.cancelPendingIfAny();
        return true;
    }

    private void cancelPendingIfAny() {
        Villager candidate = this.pendingCandidate;
        if (candidate == null) {
            return;
        }
        this.pendingCandidate = null;
        PathNavigationDuck duck = (PathNavigationDuck) (Object) candidate.getNavigation();
        if (duck.fasterentity$isPendingOwnedBy(this)) {
            duck.fasterentity$cancelPending();
        }
    }

    @Override
    public String debugString() {
        return "AsyncYieldJobSite";
    }
}
