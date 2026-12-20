package com.lisheng.fasterentity.async;

import com.lisheng.fasterentity.mixin.AmphibiousNodeEvaluatorAccessor;
import com.lisheng.fasterentity.mixin.SwimNodeEvaluatorAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator;
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.SwimNodeEvaluator;
import net.minecraft.world.phys.AABB;

/**
 * 从生物身上捕获的寻路参数快照：工作线程只读这份不可变数据，不再触碰 {@link Mob}。
 *
 * <p>支持四种原版节点评估器：Walk / Fly / Swim / Amphibious；由 {@link EvaluatorKind} 区分，
 * {@link FastPathFinder} 据此选择对应的快照评估器。
 */
public final class MobPathProfile {

    public enum EvaluatorKind {
        WALK, FLY, SWIM, AMPHIBIOUS;

        public String evaluatorName() {
            return switch (this) {
                case WALK -> "WalkNodeEvaluator";
                case FLY -> "FlyNodeEvaluator";
                case SWIM -> "SwimNodeEvaluator";
                case AMPHIBIOUS -> "AmphibiousNodeEvaluator";
            };
        }
    }

    public final EvaluatorKind kind;

    public final float bbWidth;
    public final float bbHeight;
    public final float stepHeight;
    public final float jumpHeight;
    public final int maxFallDistance;

    public final int entityWidth;
    public final int entityHeight;
    public final int entityDepth;

    public final boolean canFloat;
    public final boolean canOpenDoors;
    public final boolean canPassDoors;
    public final boolean canWalkOverFences;

    /** SwimNodeEvaluator#allowBreaching（海豚为 true）。 */
    public final boolean allowBreaching;
    /** AmphibiousNodeEvaluator#prefersShallowSwimming。 */
    public final boolean prefersShallowSwimming;
    /** 大世界海平面（Amphibious 浅水偏好使用 seaLevel - 10）。 */
    public final int seaLevel;

    public final BlockPos mobBlockPos;
    public final AABB boundingBox;
    public final double mobX;
    public final double mobY;
    public final double mobZ;

    private final BlockPathTypes[] types;
    private final float[] malusByOrdinal;

    private MobPathProfile(Mob mob, NodeEvaluator evaluator) {
        this.bbWidth = mob.getBbWidth();
        this.bbHeight = mob.getBbHeight();
        this.stepHeight = mob.getStepHeight();
        this.jumpHeight = (float) Math.max(1.125D, (double) this.stepHeight);
        this.maxFallDistance = mob.getMaxFallDistance();

        this.entityWidth = Mth.floor(this.bbWidth + 1.0F);
        this.entityHeight = Mth.floor(this.bbHeight + 1.0F);
        this.entityDepth = this.entityWidth;

        this.canFloat = evaluator.canFloat();
        this.canOpenDoors = evaluator.canOpenDoors();
        this.canPassDoors = evaluator.canPassDoors();
        this.canWalkOverFences = evaluator.canWalkOverFences();

        if (evaluator instanceof FlyNodeEvaluator) {
            this.kind = EvaluatorKind.FLY;
        } else if (evaluator instanceof AmphibiousNodeEvaluator) {
            this.kind = EvaluatorKind.AMPHIBIOUS;
        } else if (evaluator instanceof SwimNodeEvaluator) {
            this.kind = EvaluatorKind.SWIM;
        } else {
            this.kind = EvaluatorKind.WALK;
        }

        this.allowBreaching = evaluator instanceof SwimNodeEvaluator
            && ((SwimNodeEvaluatorAccessor) (Object) evaluator).fasterentity$allowBreaching();
        this.prefersShallowSwimming = evaluator instanceof AmphibiousNodeEvaluator
            && ((AmphibiousNodeEvaluatorAccessor) (Object) evaluator).fasterentity$prefersShallowSwimming();
        this.seaLevel = mob.level().getSeaLevel();

        this.mobBlockPos = mob.blockPosition();
        this.boundingBox = mob.getBoundingBox();
        this.mobX = mob.getX();
        this.mobY = mob.getY();
        this.mobZ = mob.getZ();

        this.types = BlockPathTypes.values();
        this.malusByOrdinal = new float[this.types.length];
        for (int i = 0; i < this.types.length; i++) {
            this.malusByOrdinal[i] = mob.getPathfindingMalus(this.types[i]);
        }
    }

    /**
     * 在主线程调用：必须在 {@code evaluator.prepare(region, mob)} 之后、{@code evaluator.done()} 之前，
     * 这样 Forge 的 onPathfindingStart 钩子与 AmphibiousNodeEvaluator.prepare 对寻路代价的临时修改也会被捕获。
     */
    public static MobPathProfile capture(Mob mob, NodeEvaluator evaluator) {
        return new MobPathProfile(mob, evaluator);
    }

    public boolean flying() {
        return this.kind == EvaluatorKind.FLY;
    }

    public float malus(BlockPathTypes type) {
        return this.malusByOrdinal[type.ordinal()];
    }

    public int typeCount() {
        return this.types.length;
    }

    public BlockPathTypes typeAt(int ordinal) {
        return this.types[ordinal];
    }

    public float malusAt(int ordinal) {
        return this.malusByOrdinal[ordinal];
    }
}
