package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.HazardBlockCache;
import com.lisheng.fasterentity.ai.PathBlockCache;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.block.Block;
import net.minecraft.block.BlockDoor;
import net.minecraft.block.BlockFence;
import net.minecraft.block.BlockFenceGate;
import net.minecraft.block.BlockRailBase;
import net.minecraft.block.BlockWall;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.EntityLiving;
import net.minecraft.init.Blocks;
import net.minecraft.pathfinding.PathNodeType;
import net.minecraft.pathfinding.WalkNodeProcessor;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 1.12.2 WalkNodeProcessor fast paths (FeatureFlags.pathOptimization):
 * <ul>
 *   <li>init/postProcess open/close a per-search PathBlockCache so repeated block-state reads (neighbor scans,
 *       multi-cell node-type queries) hit a small direct-mapped table;</li>
 *   <li>getPathNodeTypeRaw: cached state, skip the Forge getAiPathNodeType virtual call for blocks that cannot
 *       return a path type, avoid per-call BlockPos allocation for the default isPassable check;</li>
 *   <li>checkNeighborBlocks: cached states, hazard-block fast classification, only build a position for hazard calls;</li>
 *   <li>getBlockState reads in findPathOptions / getSafePoint / getPathNodeType overloads go through the cache.</li>
 * </ul>
 */
@Mixin(value = WalkNodeProcessor.class, priority = 1100)
public abstract class WalkNodeProcessorMixin {

    @Shadow(remap = false) protected EntityLiving currentEntity;
    @Unique private BlockPos.MutableBlockPos fasterentity$pos;

    @Inject(method = "init", at = @At("HEAD"))
    private void fasterentity$beginPathCache(IBlockAccess access, EntityLiving entity, CallbackInfo ci) {
        if (FeatureFlags.pathOptimization) {
            PathBlockCache.begin(access);
        }
    }

    @Inject(method = "postProcess", at = @At("RETURN"))
    private void fasterentity$endPathCache(CallbackInfo ci) {
        PathBlockCache.end();
    }

    @Unique
    private BlockPos.MutableBlockPos fasterentity$pos() {
        BlockPos.MutableBlockPos pos = this.fasterentity$pos;
        if (pos == null) {
            pos = new BlockPos.MutableBlockPos();
            this.fasterentity$pos = pos;
        }
        return pos;
    }

    @Unique
    private static IBlockState fasterentity$cachedState(IBlockAccess access, BlockPos pos) {
        if (!FeatureFlags.pathOptimization) {
            return access.getBlockState(pos);
        }
        return PathBlockCache.get(access, pos);
    }

    @Redirect(method = "getPathNodeType(Lnet/minecraft/world/IBlockAccess;III)Lnet/minecraft/pathfinding/PathNodeType;",
        at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/IBlockAccess;getBlockState(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/state/IBlockState;"))
    private IBlockState fasterentity$cachedStateInNodeType(IBlockAccess access, BlockPos pos) {
        return fasterentity$cachedState(access, pos);
    }

    @Inject(method = "getPathNodeType(Lnet/minecraft/world/IBlockAccess;III)Lnet/minecraft/pathfinding/PathNodeType;",
        at = @At("HEAD"), cancellable = true)
    private void fasterentity$getCachedNodeType(IBlockAccess access, int x, int y, int z,
                                                CallbackInfoReturnable<PathNodeType> cir) {
        if (!FeatureFlags.pathOptimization) {
            return;
        }
        PathNodeType cached = PathBlockCache.getNodeType(access, x, y, z);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "getPathNodeType(Lnet/minecraft/world/IBlockAccess;III)Lnet/minecraft/pathfinding/PathNodeType;",
        at = @At("RETURN"))
    private void fasterentity$storeNodeType(IBlockAccess access, int x, int y, int z,
                                            CallbackInfoReturnable<PathNodeType> cir) {
        if (!FeatureFlags.pathOptimization) {
            return;
        }
        PathBlockCache.putNodeType(access, x, y, z, cir.getReturnValue());
    }

    @Redirect(method = "findPathOptions",
        at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/IBlockAccess;getBlockState(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/state/IBlockState;"))
    private IBlockState fasterentity$cachedStateInFindOptions(IBlockAccess access, BlockPos pos) {
        return fasterentity$cachedState(access, pos);
    }

    @Redirect(method = "getSafePoint",
        at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/IBlockAccess;getBlockState(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/state/IBlockState;"))
    private IBlockState fasterentity$cachedStateInSafePoint(IBlockAccess access, BlockPos pos) {
        return fasterentity$cachedState(access, pos);
    }

    @Redirect(method = "getPathNodeType(Lnet/minecraft/world/IBlockAccess;IIIIIIZZLjava/util/EnumSet;Lnet/minecraft/pathfinding/PathNodeType;Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/pathfinding/PathNodeType;",
        at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/IBlockAccess;getBlockState(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/state/IBlockState;"))
    private IBlockState fasterentity$cachedStateInMultiNodeType(IBlockAccess access, BlockPos pos) {
        return fasterentity$cachedState(access, pos);
    }

    @Inject(method = "checkNeighborBlocks", at = @At("HEAD"), cancellable = true)
    private void fasterentity$checkNeighborBlocks(IBlockAccess access, int x, int y, int z, PathNodeType nodeType,
                                                   CallbackInfoReturnable<PathNodeType> cir) {
        if (!FeatureFlags.pathOptimization) {
            return;
        }
        if (nodeType != PathNodeType.WALKABLE) {
            cir.setReturnValue(nodeType);
            return;
        }
        PathNodeType result = nodeType;
        for (int i = -1; i <= 1; i++) {
            for (int j = -1; j <= 1; j++) {
                if (i == 0 && j == 0) {
                    continue;
                }
                int nx = x + i;
                int nz = z + j;
                IBlockState state = PathBlockCache.get(access, nx, y, nz);
                Block block = state.getBlock();
                if (block == Blocks.AIR) {
                    continue;
                }
                if (block == Blocks.CACTUS) {
                    result = PathNodeType.DANGER_CACTUS;
                    continue;
                }
                if (block == Blocks.FIRE) {
                    result = PathNodeType.DANGER_FIRE;
                    continue;
                }
                if (!HazardBlockCache.mayHaveHazard(block)) {
                    continue;
                }
                BlockPos.MutableBlockPos pos = this.fasterentity$pos();
                pos.setPos(nx, y, nz);
                PathNodeType type = block.getAiPathNodeType(state, access, pos, this.currentEntity);
                if (type == PathNodeType.DAMAGE_CACTUS) {
                    result = PathNodeType.DANGER_CACTUS;
                } else if (type == PathNodeType.DAMAGE_FIRE) {
                    result = PathNodeType.DANGER_FIRE;
                } else if (type == PathNodeType.DAMAGE_OTHER) {
                    result = PathNodeType.DANGER_OTHER;
                }
            }
        }
        cir.setReturnValue(result);
    }

    @Inject(method = "getPathNodeTypeRaw", at = @At("HEAD"), cancellable = true)
    private void fasterentity$getPathNodeTypeRaw(IBlockAccess access, int x, int y, int z,
                                                  CallbackInfoReturnable<PathNodeType> cir) {
        if (!FeatureFlags.pathOptimization) {
            return;
        }
        IBlockState state = PathBlockCache.get(access, x, y, z);
        Block block = state.getBlock();
        if (block == Blocks.AIR) {
            // Blocks.AIR overrides none of the Forge hazard hooks (getAiPathNodeType would return null).
            cir.setReturnValue(PathNodeType.OPEN);
            return;
        }
        Material material = state.getMaterial();
        if (HazardBlockCache.mayHaveHazard(block)) {
            BlockPos pos = new BlockPos(x, y, z);
            PathNodeType type = block.getAiPathNodeType(state, access, pos, this.currentEntity);
            if (type != null) {
                cir.setReturnValue(type);
                return;
            }
        }
        if (material == Material.AIR) {
            cir.setReturnValue(PathNodeType.OPEN);
            return;
        }
        if (block == Blocks.TRAPDOOR || block == Blocks.IRON_TRAPDOOR || block == Blocks.WATERLILY) {
            cir.setReturnValue(PathNodeType.TRAPDOOR);
            return;
        }
        if (block == Blocks.FIRE) {
            cir.setReturnValue(PathNodeType.DAMAGE_FIRE);
            return;
        }
        if (block == Blocks.CACTUS) {
            cir.setReturnValue(PathNodeType.DAMAGE_CACTUS);
            return;
        }
        if (block instanceof BlockDoor) {
            boolean open = ((Boolean) state.getValue(BlockDoor.OPEN)).booleanValue();
            if (!open && material == Material.WOOD) {
                cir.setReturnValue(PathNodeType.DOOR_WOOD_CLOSED);
                return;
            }
            if (!open && material == Material.IRON) {
                cir.setReturnValue(PathNodeType.DOOR_IRON_CLOSED);
                return;
            }
            if (open) {
                cir.setReturnValue(PathNodeType.DOOR_OPEN);
                return;
            }
        }
        if (block instanceof BlockRailBase) {
            cir.setReturnValue(PathNodeType.RAIL);
            return;
        }
        if (block instanceof BlockFence || block instanceof BlockWall
            || (block instanceof BlockFenceGate && !((Boolean) state.getValue(BlockFenceGate.OPEN)).booleanValue())) {
            cir.setReturnValue(PathNodeType.FENCE);
            return;
        }
        if (material == Material.WATER) {
            cir.setReturnValue(PathNodeType.WATER);
            return;
        }
        if (material == Material.LAVA) {
            cir.setReturnValue(PathNodeType.LAVA);
            return;
        }
        cir.setReturnValue(PathBlockCache.isPassable(block, access, x, y, z)
            ? PathNodeType.OPEN : PathNodeType.BLOCKED);
    }
}
