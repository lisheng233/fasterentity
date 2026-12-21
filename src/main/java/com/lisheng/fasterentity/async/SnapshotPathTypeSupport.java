package com.lisheng.fasterentity.async;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;

/**
 * 1.21.1 {@link WalkNodeEvaluator} 路径类型静态规则的快照移植（只在 {@link PathSnapshot} 上读写，不依赖
 * {@code PathfindingContext} / 服务器的 {@code PathTypeCache} / {@code Mob}）。
 *
 * <p>逐条对应 1.21.1 {@code WalkNodeEvaluator.getPathTypeFromState}、{@code getPathTypeStatic}、
 * {@code checkNeighbourBlocks}、{@code FlyNodeEvaluator.getPathType}，并保留 NeoForge 对
 * {@code BlockState/FluidState#getBlockPathType / getAdjacentBlockPathType} 的扩展点（传入快照作为 BlockGetter）。
 */
final class SnapshotPathTypeSupport {

    private SnapshotPathTypeSupport() {
    }

    /** 1.21.1 {@code WalkNodeEvaluator.getPathTypeFromState(BlockGetter, BlockPos)}。 */
    static PathType getPathTypeFromState(BlockGetter level, BlockPos pos) {
        BlockState blockstate = level.getBlockState(pos);
        PathType type = blockstate.getBlockPathType(level, pos, null);
        if (type != null) {
            return type;
        }
        Block block = blockstate.getBlock();
        if (blockstate.isAir()) {
            return PathType.OPEN;
        } else if (blockstate.is(BlockTags.TRAPDOORS) || blockstate.is(Blocks.LILY_PAD) || blockstate.is(Blocks.BIG_DRIPLEAF)) {
            return PathType.TRAPDOOR;
        } else if (blockstate.is(Blocks.POWDER_SNOW)) {
            return PathType.POWDER_SNOW;
        } else if (blockstate.is(Blocks.CACTUS) || blockstate.is(Blocks.SWEET_BERRY_BUSH)) {
            return PathType.DAMAGE_OTHER;
        } else if (blockstate.is(Blocks.HONEY_BLOCK)) {
            return PathType.STICKY_HONEY;
        } else if (blockstate.is(Blocks.COCOA)) {
            return PathType.COCOA;
        } else if (!blockstate.is(Blocks.WITHER_ROSE) && !blockstate.is(Blocks.POINTED_DRIPSTONE)) {
            FluidState fluidstate = blockstate.getFluidState();
            PathType nonLoggableFluidPathType = fluidstate.getBlockPathType(level, pos, null, false);
            if (nonLoggableFluidPathType != null) {
                return nonLoggableFluidPathType;
            }
            if (fluidstate.is(FluidTags.LAVA)) {
                return PathType.LAVA;
            } else if (NodeEvaluator.isBurningBlock(blockstate)) {
                return PathType.DAMAGE_FIRE;
            } else if (block instanceof DoorBlock doorblock) {
                if (blockstate.getValue(DoorBlock.OPEN)) {
                    return PathType.DOOR_OPEN;
                } else {
                    return doorblock.type().canOpenByHand() ? PathType.DOOR_WOOD_CLOSED : PathType.DOOR_IRON_CLOSED;
                }
            } else if (block instanceof BaseRailBlock) {
                return PathType.RAIL;
            } else if (block instanceof LeavesBlock) {
                return PathType.LEAVES;
            } else if (!blockstate.is(BlockTags.FENCES)
                && !blockstate.is(BlockTags.WALLS)
                && (!(block instanceof FenceGateBlock) || blockstate.getValue(FenceGateBlock.OPEN))) {
                if (!blockstate.isPathfindable(PathComputationType.LAND)) {
                    return PathType.BLOCKED;
                } else {
                    PathType loggableFluidPathType = fluidstate.getBlockPathType(level, pos, null, true);
                    if (loggableFluidPathType != null) {
                        return loggableFluidPathType;
                    }
                    return fluidstate.is(FluidTags.WATER) ? PathType.WATER : PathType.OPEN;
                }
            } else {
                return PathType.FENCE;
            }
        } else {
            return PathType.DAMAGE_CAUTIOUS;
        }
    }

    /**
     * 1.21.1 {@code WalkNodeEvaluator.checkNeighbourBlocks(PathfindingContext, x, y, z, fallback)}：
     * 原版在 {@code ctx.getPathTypeFromState} 后使用 {@code ctx.currentEvalPos()} 对应的方块状态调用扩展点，
     * 即相邻格本身（x+i, y+j, z+k）。
     */
    static PathType checkNeighbourBlocks(BlockGetter level, int x, int y, int z, PathType fallback,
                                         BlockPos.MutableBlockPos pos) {
        for (int i = -1; i <= 1; i++) {
            for (int j = -1; j <= 1; j++) {
                for (int k = -1; k <= 1; k++) {
                    if (i != 0 || k != 0) {
                        pos.set(x + i, y + j, z + k);
                        PathType pathtype = getPathTypeFromState(level, pos);
                        BlockState blockState = level.getBlockState(pos);
                        PathType blockPathType = blockState.getAdjacentBlockPathType(level, pos, null, pathtype);
                        if (blockPathType != null) {
                            return blockPathType;
                        }
                        FluidState fluidState = blockState.getFluidState();
                        PathType fluidPathType = fluidState.getAdjacentBlockPathType(level, pos, null, pathtype);
                        if (fluidPathType != null) {
                            return fluidPathType;
                        }
                        if (pathtype == PathType.DAMAGE_OTHER) {
                            return PathType.DANGER_OTHER;
                        }
                        if (pathtype == PathType.DAMAGE_FIRE || pathtype == PathType.LAVA) {
                            return PathType.DANGER_FIRE;
                        }
                        if (pathtype == PathType.WATER) {
                            return PathType.WATER_BORDER;
                        }
                        if (pathtype == PathType.DAMAGE_CAUTIOUS) {
                            return PathType.DAMAGE_CAUTIOUS;
                        }
                    }
                }
            }
        }
        return fallback;
    }

    /** 1.21.1 {@code WalkNodeEvaluator.getPathTypeStatic(PathfindingContext, MutableBlockPos)}。 */
    static PathType walkStatic(BlockGetter level, int x, int y, int z, BlockPos.MutableBlockPos pos) {
        pos.set(x, y, z);
        PathType pathtype = getPathTypeFromState(level, pos);
        if (pathtype == PathType.OPEN && y >= level.getMinBuildHeight() + 1) {
            pos.set(x, y - 1, z);
            return switch (getPathTypeFromState(level, pos)) {
                case OPEN, WATER, LAVA, WALKABLE -> PathType.OPEN;
                case DAMAGE_FIRE -> PathType.DAMAGE_FIRE;
                case DAMAGE_OTHER -> PathType.DAMAGE_OTHER;
                case STICKY_HONEY -> PathType.STICKY_HONEY;
                case POWDER_SNOW -> PathType.DANGER_POWDER_SNOW;
                case DAMAGE_CAUTIOUS -> PathType.DAMAGE_CAUTIOUS;
                case TRAPDOOR -> PathType.DANGER_TRAPDOOR;
                default -> checkNeighbourBlocks(level, x, y, z, PathType.WALKABLE, pos);
            };
        }
        return pathtype;
    }

    /** 1.21.1 {@code FlyNodeEvaluator.getPathType(PathfindingContext, x, y, z)}。 */
    static PathType flyStatic(BlockGetter level, int x, int y, int z, BlockPos mobBlockPos,
                              BlockPos.MutableBlockPos pos) {
        pos.set(x, y, z);
        PathType pathtype = getPathTypeFromState(level, pos);
        if (pathtype == PathType.OPEN && y >= level.getMinBuildHeight() + 1) {
            pos.set(x, y - 1, z);
            PathType below = getPathTypeFromState(level, pos);
            if (below == PathType.DAMAGE_FIRE || below == PathType.LAVA) {
                pathtype = PathType.DAMAGE_FIRE;
            } else if (below == PathType.DAMAGE_OTHER) {
                pathtype = PathType.DAMAGE_OTHER;
            } else if (below == PathType.COCOA) {
                pathtype = PathType.COCOA;
            } else if (below == PathType.FENCE) {
                if (!(x == mobBlockPos.getX() && y - 1 == mobBlockPos.getY() && z == mobBlockPos.getZ())) {
                    pathtype = PathType.FENCE;
                }
            } else {
                pathtype = below != PathType.WALKABLE && below != PathType.OPEN && below != PathType.WATER
                    ? PathType.WALKABLE : PathType.OPEN;
            }
        }
        if (pathtype == PathType.WALKABLE || pathtype == PathType.OPEN) {
            pathtype = checkNeighbourBlocks(level, x, y, z, pathtype, pos);
        }
        return pathtype;
    }

}
