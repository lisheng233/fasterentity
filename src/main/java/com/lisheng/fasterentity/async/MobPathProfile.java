package com.lisheng.fasterentity.async;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;

/**
 * 从生物身上捕获的寻路参数快照：工作线程只读这份不可变数据，不再触碰 {@link Mob}。
 */
public final class MobPathProfile {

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
    /** true = FlyNodeEvaluator（FlyingPathNavigation），工作线程走 SnapshotFlyEvaluator。 */
    public final boolean flying;

    public final BlockPos mobBlockPos;
    public final AABB boundingBox;
    public final double mobX;
    public final double mobY;
    public final double mobZ;

    private final BlockPathTypes[] types;
    private final float[] malusByOrdinal;

    private MobPathProfile(Mob mob, WalkNodeEvaluator evaluator) {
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
        this.flying = evaluator instanceof FlyNodeEvaluator;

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
     * 这样 Forge 的 onPathfindingStart 钩子对寻路代价的临时修改也会被捕获。
     */
    public static MobPathProfile capture(Mob mob, WalkNodeEvaluator evaluator) {
        return new MobPathProfile(mob, evaluator);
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
