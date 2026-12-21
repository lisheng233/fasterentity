package com.lisheng.fasterentity.ai;

import com.lisheng.fasterentity.FasterEntity;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.pathfinding.PathNodeType;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Short-lived per-thread cache for pathfinding. A path search (A* via {@code WalkNodeProcessor.init /
 * postProcess}) or a direct-path segment ({@code PathNavigateGround.isDirectPathBetweenPoints}) performs far more
 * block-state / node-type queries than there are distinct positions, because neighbor scans and multi-cell
 * node-type queries repeatedly touch the same blocks. The cache is valid only within one synchronous search on
 * the server thread: block mutations do not happen mid-search, and the scope is explicitly opened/closed by the
 * mixins.
 *
 * <p>Two direct-mapped 4096-slot tables with a shared generation stamp (O(1) reset) keep block states and
 * {@code WalkNodeProcessor.getPathNodeType(access, x, y, z)} results separate so state lookups do not evict
 * cached node types. If a different {@code IBlockAccess} is queried than the active scope's, reads bypass the
 * cache (keeps ChunkCache vs World snapshots isolated). With verifyMode enabled, every block-state hit is
 * checked against a fresh read and mismatches logged.
 */
public final class PathBlockCache {

    private static final int SIZE = 4096;
    private static final int MASK = SIZE - 1;
    private static final long HASH_MULT = 0x9E3779B97F4A7C15L;

    private static final ThreadLocal<PathBlockCache> THREAD_CACHE = new ThreadLocal<PathBlockCache>() {
        @Override
        protected PathBlockCache initialValue() {
            return new PathBlockCache();
        }
    };

    private static final AtomicLong VERIFY_CHECKS = new AtomicLong();
    private static final AtomicLong VERIFY_MISMATCHES = new AtomicLong();
    private static final AtomicLong VERIFY_LOGS = new AtomicLong();

    private final long[] stateKeys = new long[SIZE];
    private final IBlockState[] states = new IBlockState[SIZE];
    private final int[] stateStamps = new int[SIZE];

    private final long[] typeKeys = new long[SIZE];
    private final PathNodeType[] nodeTypes = new PathNodeType[SIZE];
    private final int[] typeStamps = new int[SIZE];

    private int generation;
    private IBlockAccess activeAccess;
    private boolean active;
    private final BlockPos.MutableBlockPos lookupPos = new BlockPos.MutableBlockPos();

    private PathBlockCache() {
    }

    public static void begin(IBlockAccess access) {
        PathBlockCache cache = THREAD_CACHE.get();
        int next = cache.generation + 1;
        if (next == 0) {
            java.util.Arrays.fill(cache.stateStamps, 0);
            java.util.Arrays.fill(cache.typeStamps, 0);
            next = 1;
        }
        cache.generation = next;
        cache.activeAccess = access;
        cache.active = true;
    }

    public static void end() {
        PathBlockCache cache = THREAD_CACHE.get();
        cache.active = false;
        cache.activeAccess = null;
    }

    public static IBlockState get(IBlockAccess access, BlockPos pos) {
        PathBlockCache cache = THREAD_CACHE.get();
        if (!cache.active || cache.activeAccess != access) {
            return access.getBlockState(pos);
        }
        long key = pos.toLong();
        return cache.lookup(access, pos, key);
    }

    public static IBlockState get(IBlockAccess access, int x, int y, int z) {
        PathBlockCache cache = THREAD_CACHE.get();
        if (!cache.active || cache.activeAccess != access) {
            cache.lookupPos.setPos(x, y, z);
            return access.getBlockState(cache.lookupPos);
        }
        long key = toLong(x, y, z);
        return cache.lookupInt(access, x, y, z, key);
    }

    /** Returns the cached node type for the active scope/access, or null when absent (never computes). */
    public static PathNodeType getNodeType(IBlockAccess access, int x, int y, int z) {
        PathBlockCache cache = THREAD_CACHE.get();
        if (!cache.active || cache.activeAccess != access) {
            return null;
        }
        long key = toLong(x, y, z);
        int slot = slotFor(key);
        if (cache.typeStamps[slot] == cache.generation && cache.typeKeys[slot] == key) {
            return cache.nodeTypes[slot];
        }
        return null;
    }

    public static void putNodeType(IBlockAccess access, int x, int y, int z, PathNodeType type) {
        if (type == null) {
            return;
        }
        PathBlockCache cache = THREAD_CACHE.get();
        if (!cache.active || cache.activeAccess != access) {
            return;
        }
        long key = toLong(x, y, z);
        int slot = slotFor(key);
        cache.typeStamps[slot] = cache.generation;
        cache.typeKeys[slot] = key;
        cache.nodeTypes[slot] = type;
    }

    private static int slotFor(long key) {
        return ((int) ((key * HASH_MULT) >>> 52)) & MASK;
    }

    private IBlockState lookup(IBlockAccess access, BlockPos pos, long key) {
        int slot = slotFor(key);
        if (this.stateStamps[slot] == this.generation && this.stateKeys[slot] == key) {
            IBlockState value = this.states[slot];
            if (value != null) {
                if (FeatureFlags.verifyMode) {
                    verify(access.getBlockState(pos), value, key);
                }
                return value;
            }
        }
        IBlockState value = access.getBlockState(pos);
        this.stateStamps[slot] = this.generation;
        this.stateKeys[slot] = key;
        this.states[slot] = value;
        return value;
    }

    private IBlockState lookupInt(IBlockAccess access, int x, int y, int z, long key) {
        int slot = slotFor(key);
        if (this.stateStamps[slot] == this.generation && this.stateKeys[slot] == key) {
            IBlockState value = this.states[slot];
            if (value != null) {
                if (FeatureFlags.verifyMode) {
                    this.lookupPos.setPos(x, y, z);
                    verify(access.getBlockState(this.lookupPos), value, key);
                }
                return value;
            }
        }
        this.lookupPos.setPos(x, y, z);
        IBlockState value = access.getBlockState(this.lookupPos);
        this.stateStamps[slot] = this.generation;
        this.stateKeys[slot] = key;
        this.states[slot] = value;
        return value;
    }

    private static void verify(IBlockState fresh, IBlockState cached, long key) {
        long checks = VERIFY_CHECKS.incrementAndGet();
        if (fresh != cached) {
            long mismatches = VERIFY_MISMATCHES.incrementAndGet();
            if (VERIFY_LOGS.getAndIncrement() < 5L) {
                FasterEntity.LOGGER.error("[fasterentity] path block cache mismatch key={} cached={} fresh={} (checks={}, mismatches={})",
                    key, cached, fresh, checks, mismatches);
            }
        }
    }

    private static long toLong(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) y & 0xFFFL) << 26 | ((long) z & 0x3FFFFFFL);
    }

    /** Default {@code Block.isPassable} ignores its position; avoid allocating a BlockPos for non-overriding blocks. */
    public static boolean isPassable(Block block, IBlockAccess access, int x, int y, int z) {
        return PassableBlockCache.isPassable(block, access, x, y, z);
    }
}
