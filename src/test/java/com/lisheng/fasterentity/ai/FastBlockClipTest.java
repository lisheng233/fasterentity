package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FastBlockClip} 的纯逻辑测试：用内存假 {@link BlockGetter} + 原版方块状态（不启动游戏服务端）
 * 覆盖空气短路、空碰撞形状跳过、三轴命中方向、起点在方块内、零长度射线、对角线 DDA 与开关回退。
 *
 * <p>方块状态需要内置注册表已完成引导，因此 @BeforeAll 调用一次原版 {@code Bootstrap.bootStrap()}。
 */
class FastBlockClipTest {

    private static BlockState AIR;
    private static BlockState STONE;
    private static BlockState TORCH;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        AIR = Blocks.AIR.defaultBlockState();
        STONE = Blocks.STONE.defaultBlockState();
        TORCH = Blocks.TORCH.defaultBlockState();
    }

    private static final class FakeBlockGetter implements BlockGetter {
        final Map<Long, BlockState> states = new HashMap<>();

        void put(int x, int y, int z, BlockState state) {
            this.states.put(BlockPos.asLong(x, y, z), state);
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            BlockState state = this.states.get(BlockPos.asLong(pos.getX(), pos.getY(), pos.getZ()));
            return state != null ? state : AIR;
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return this.getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight() {
            return 384;
        }

        @Override
        public int getMinBuildHeight() {
            return -64;
        }
    }

    private static ClipContext context(Vec3 from, Vec3 to, ClipContext.Block blockMode) {
        return new ClipContext(from, to, blockMode, ClipContext.Fluid.NONE, net.minecraft.world.phys.shapes.CollisionContext.empty());
    }

    @Test
    void airCellsAreSkippedAndLaterSolidBlockIsHit() {
        FakeBlockGetter level = new FakeBlockGetter();
        level.put(4, 5, 0, STONE);

        BlockHitResult hit = FastBlockClip.clip(level,
            context(new Vec3(0.5, 5.5, 0.5), new Vec3(6.5, 5.5, 0.5), ClipContext.Block.COLLIDER));

        assertNotNull(hit);
        assertEquals(HitResult.Type.BLOCK, hit.getType());
        assertEquals(new BlockPos(4, 5, 0), hit.getBlockPos());
        assertEquals(Direction.WEST, hit.getDirection());
        assertEquals(4.0D, hit.getLocation().x, 1.0E-9D);
        assertEquals(5.5D, hit.getLocation().y, 1.0E-9D);
        assertEquals(0.5D, hit.getLocation().z, 1.0E-9D);
        assertFalse(hit.isInside());
    }

    @Test
    void allAirRayReturnsMiss() {
        FakeBlockGetter level = new FakeBlockGetter();
        Vec3 from = new Vec3(0.5, 5.5, 0.5);
        Vec3 to = new Vec3(6.5, 5.5, 0.5);

        BlockHitResult hit = FastBlockClip.clip(level, context(from, to, ClipContext.Block.COLLIDER));

        assertNotNull(hit);
        assertEquals(HitResult.Type.MISS, hit.getType());
        assertEquals(BlockPos.containing(to), hit.getBlockPos());
        assertEquals(to, hit.getLocation());
    }

    @Test
    void emptyCollisionShapeIsSkippedButOutlineModeStillHits() {
        // 火把：碰撞形状为空，线框形状为 0.375..0.625 / 0..0.625 / 0.375..0.625
        FakeBlockGetter level = new FakeBlockGetter();
        level.put(2, 5, 0, TORCH);
        Vec3 from = new Vec3(0.5, 5.2, 0.5);
        Vec3 to = new Vec3(4.5, 5.2, 0.5);

        BlockHitResult colliderHit = FastBlockClip.clip(level, context(from, to, ClipContext.Block.COLLIDER));
        assertEquals(HitResult.Type.MISS, colliderHit.getType());

        BlockHitResult outlineHit = FastBlockClip.clip(level, context(from, to, ClipContext.Block.OUTLINE));
        assertEquals(HitResult.Type.BLOCK, outlineHit.getType());
        assertEquals(new BlockPos(2, 5, 0), outlineHit.getBlockPos());
        assertEquals(Direction.WEST, outlineHit.getDirection());
        assertEquals(2.375D, outlineHit.getLocation().x, 1.0E-9D);
    }

    @Test
    void rayHitsTopFaceWhenMovingDown() {
        FakeBlockGetter level = new FakeBlockGetter();
        level.put(0, 3, 0, STONE);

        BlockHitResult hit = FastBlockClip.clip(level,
            context(new Vec3(0.5, 5.5, 0.5), new Vec3(0.5, 1.5, 0.5), ClipContext.Block.COLLIDER));

        assertEquals(HitResult.Type.BLOCK, hit.getType());
        assertEquals(new BlockPos(0, 3, 0), hit.getBlockPos());
        assertEquals(Direction.UP, hit.getDirection());
        assertEquals(4.0D, hit.getLocation().y, 1.0E-9D);
        assertFalse(hit.isInside());
    }

    @Test
    void startingInsideSolidBlockReportsInsideHit() {
        FakeBlockGetter level = new FakeBlockGetter();
        level.put(0, 5, 0, STONE);
        Vec3 from = new Vec3(0.5, 5.5, 0.5);
        Vec3 to = new Vec3(3.5, 5.5, 0.5);

        BlockHitResult hit = FastBlockClip.clip(level, context(from, to, ClipContext.Block.COLLIDER));

        assertEquals(HitResult.Type.BLOCK, hit.getType());
        assertEquals(new BlockPos(0, 5, 0), hit.getBlockPos());
        assertTrue(hit.isInside());
        // 原版起点在实心方块内时命中点 = from + dir * 0.001
        assertEquals(0.503D, hit.getLocation().x, 1.0E-9D);
        assertEquals(5.5D, hit.getLocation().y, 1.0E-9D);
        assertEquals(0.5D, hit.getLocation().z, 1.0E-9D);
    }

    @Test
    void zeroLengthRayReturnsMiss() {
        FakeBlockGetter level = new FakeBlockGetter();
        level.put(0, 5, 0, STONE);
        Vec3 p = new Vec3(0.5, 5.5, 0.5);

        BlockHitResult hit = FastBlockClip.clip(level, context(p, p, ClipContext.Block.COLLIDER));

        assertEquals(HitResult.Type.MISS, hit.getType());
        assertEquals(BlockPos.containing(p), hit.getBlockPos());
    }

    @Test
    void diagonalDdaStepsThroughAirAndHitsTarget() {
        FakeBlockGetter level = new FakeBlockGetter();
        level.put(2, 5, 2, STONE);

        BlockHitResult hit = FastBlockClip.clip(level,
            context(new Vec3(0.1, 5.5, 0.1), new Vec3(4.9, 5.5, 4.9), ClipContext.Block.COLLIDER));

        assertEquals(HitResult.Type.BLOCK, hit.getType());
        assertEquals(new BlockPos(2, 5, 2), hit.getBlockPos());
        // 命中点在 x=z 的 45° 对角线上，位于方块西/北面（2.0）
        double lx = hit.getLocation().x;
        double lz = hit.getLocation().z;
        assertEquals(0.0D, lx - lz, 1.0E-6D);
        assertEquals(2.0D, lx, 1.0E-6D);
    }

    @Test
    void rayBeyondSolidBlockHitsNearestAlongMinusX() {
        FakeBlockGetter level = new FakeBlockGetter();
        level.put(4, 5, 0, STONE);
        level.put(1, 5, 0, STONE);

        BlockHitResult hit = FastBlockClip.clip(level,
            context(new Vec3(6.5, 5.5, 0.5), new Vec3(0.5, 5.5, 0.5), ClipContext.Block.COLLIDER));

        assertEquals(HitResult.Type.BLOCK, hit.getType());
        assertEquals(new BlockPos(4, 5, 0), hit.getBlockPos());
        assertEquals(Direction.EAST, hit.getDirection());
        assertEquals(5.0D, hit.getLocation().x, 1.0E-9D);
    }

    @Test
    void featureFlagOffFallsBackToEquivalentVanillaLogic() {
        FakeBlockGetter level = new FakeBlockGetter();
        level.put(4, 5, 0, STONE);
        Vec3 from = new Vec3(0.5, 5.5, 0.5);
        Vec3 to = new Vec3(6.5, 5.5, 0.5);

        boolean previous = FeatureFlags.fastBlockRaycast;
        try {
            FeatureFlags.fastBlockRaycast = true;
            BlockHitResult fast = FastBlockClip.clip(level, context(from, to, ClipContext.Block.COLLIDER));
            FeatureFlags.fastBlockRaycast = false;
            BlockHitResult fallback = FastBlockClip.clip(level, context(from, to, ClipContext.Block.COLLIDER));

            assertEquals(fast.getType(), fallback.getType());
            assertEquals(fast.getBlockPos(), fallback.getBlockPos());
            assertEquals(fast.getDirection(), fallback.getDirection());
            assertEquals(fast.isInside(), fallback.isInside());
            assertEquals(fast.getLocation(), fallback.getLocation());
        } finally {
            FeatureFlags.fastBlockRaycast = previous;
        }
    }
}
