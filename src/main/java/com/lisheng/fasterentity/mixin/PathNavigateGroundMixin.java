package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.PathBlockCache;
import com.lisheng.fasterentity.bridge.PathNavigateDuck;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.pathfinding.PathNavigateGround;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 1.12.2 ground navigation fast paths (FeatureFlags.pathOptimization):
 * <ul>
 *   <li>isDirectPathBetweenPoints: bracket the whole direct-path test with a PathBlockCache scope so the many
 *       isPositionClear / isSafeToStandAt block reads against the World hit the small position cache;</li>
 *   <li>isPositionClear: replace BlockPos.getAllInBox (allocates an iterator and a new BlockPos per block) with
 *       nested loops over cached block states, keeping the same iteration order and passability semantics.</li>
 * </ul>
 */
@Mixin(value = PathNavigateGround.class, priority = 1100)
public abstract class PathNavigateGroundMixin {

    @Unique
    private World fasterentity$world() {
        return ((PathNavigateDuck) (Object) this).fasterentity$getWorld();
    }

    @Inject(method = "isDirectPathBetweenPoints", at = @At("HEAD"))
    private void fasterentity$beginDirectPath(Vec3d start, Vec3d end, int x, int y, int z,
                                               CallbackInfoReturnable<Boolean> cir) {
        if (FeatureFlags.pathOptimization) {
            PathBlockCache.begin(this.fasterentity$world());
        }
    }

    @Inject(method = "isDirectPathBetweenPoints", at = @At("RETURN"))
    private void fasterentity$endDirectPath(Vec3d start, Vec3d end, int x, int y, int z,
                                             CallbackInfoReturnable<Boolean> cir) {
        PathBlockCache.end();
    }

    @Inject(method = "isPositionClear", at = @At("HEAD"), cancellable = true)
    private void fasterentity$isPositionClear(int x, int y, int z, int sizeX, int sizeY, int sizeZ,
                                               Vec3d vec, double dx, double dz,
                                               CallbackInfoReturnable<Boolean> cir) {
        if (!FeatureFlags.pathOptimization) {
            return;
        }
        World world = this.fasterentity$world();
        int maxX = x + sizeX;
        int maxY = y + sizeY;
        int maxZ = z + sizeZ;
        for (int zz = z; zz < maxZ; zz++) {
            double d1 = (double) zz + 0.5D - vec.z;
            for (int yy = y; yy < maxY; yy++) {
                for (int xx = x; xx < maxX; xx++) {
                    double d0 = (double) xx + 0.5D - vec.x;
                    if (d0 * dx + d1 * dz >= 0.0D) {
                        IBlockState state = PathBlockCache.get(world, xx, yy, zz);
                        Block block = state.getBlock();
                        if (!PathBlockCache.isPassable(block, world, xx, yy, zz)) {
                            cir.setReturnValue(Boolean.FALSE);
                            return;
                        }
                    }
                }
            }
        }
        cir.setReturnValue(Boolean.TRUE);
    }
}
