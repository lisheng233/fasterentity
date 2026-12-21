[简体中文](README_zh.md) | **English**

# FasterEntity (Minecraft 1.12.2 / Forge)

Entity-AI and world-query optimization mod for **Minecraft 1.12.2 / Forge 14.23.5.2860+**: AI task scheduling, chunk-section entity broadphase, collision / block-state fast paths, lock-free synced entity data and path evaluator optimizations.

- **Mod ID**: `fasterentity`
- **Package**: `com.lisheng.fasterentity`
- **Version**: 1.12.2-1.0.0
- **Authors**: lisheng233, deepseek
- **License**: [GPL-3.0-or-later](LICENSE)
- **Environment**: Minecraft 1.12.2 · Forge 14.23.5.2860+ · Java 8
- **Dependency**: [MixinBooter](https://github.com/CleanroomMC/MixinBooter) (tested with 11.18 and 12.8)

> Minecraft 1.12.2 has no 1.13+ Brain / data-driven sensors or `PathNavigation` async stack. This release targets the actual 1.12.2 hotspots (`EntityAITasks`, `ChunkCache` / `WalkNodeProcessor`, `World` queries and collision) with algorithmic and allocation-free optimizations; every feature has a runtime toggle that restores vanilla behaviour.

---

## Features

| Module | Approach | Toggle |
| --- | --- | --- |
| **AI task scheduling** (`EntityAITasksMixin`) | Array cache of `taskEntries` (invalidated by `addTask/removeTask`, rebuilt if count changes); ordered array mirror of `executingTaskEntries` replaces per-tick `LinkedHashSet` iterators; `canUse` loops over the mirror instead of nested sets | `aiTasks` |
| **Nearest target selection** (3 AI mixins) | `EntityAINearestAttackableTarget` / `EntityAIFindEntityNearest` / `EntityAIFindEntityNearestPlayer` sort the whole candidate list then only take `get(0)`; replaced by an O(n) stable minimum selection (ties keep the original first element) | `aiTasks` |
| **Entity queries** (`ChunkMixin` + `ClassInheritanceMultiMapMixin` + `WorldMixin`) | Skip Guava wrapper/filter iterators and read raw `ClassInheritanceMultiMap` backing lists directly, preserving vanilla section/insertion order and multi-part entity handling; `World.getEntitiesInAABBexcluding` replaces the `isChunkLoaded` + `getChunk` pair with a single cached loaded-chunk lookup | `entityQuery` |
| **Chunk-section entity broadphase** (`ChunkMixin` + `EntityMixin` + `ChunkSectionIndex`) | Each 16³ chunk section has an 8×8×8 grid of 2-block cells (1-cell padding, 10×10×10 buckets); buckets are allocated only when a section holds >8 entities and updated incrementally on `addEntity` / `removeEntityAtIndex` / `setEntityBoundingBox`. Small AABB queries scan nearby cells and restore insertion order; large queries and oversized entities fall back to the raw list. Broadphase candidates are already AABB-filtered, so the caller does not re-test `entity.getEntityBoundingBox().intersects(box)` | `broadphase` |
| **Collision-box fast path** (`WorldMixin` + `BlockMixin`) | `World.getCollisionBoxes` reads `LevelChunk` / `ExtendedBlockStorage` directly; plain full-cube blocks (no collision-method overrides, checked by `PlainBlockCache` with per-Block-instance flags via `BlockMixin`) skip virtual calls, while other blocks still call `IBlockState.addCollisionBoxToList`. The `collidesWithAnyBlock` traversal used by pathfinding uses the same fast path and returns early on a hit; if any mod listens to `GetCollisionBoxesEvent`, the gather path falls back to vanilla to preserve per-block event semantics. Falls back near world borders / debug worlds; debug property lookup is a static final constant instead of allocating a `PropertyPermission` per query | `collision` |
| **Block-state fast paths** (`WorldMixin` + `ChunkMixin` + `ChunkLookupCache`) | `World.getBlockState(BlockPos)` uses a per-thread last-loaded-chunk cache (validated with `isLoaded` + coordinates, preserving the `unloadQueued` reset side effect) and then `Chunk.getBlockState`; `Chunk.getBlockState(int,int,int)` caches the debug-world flag and reads `ExtendedBlockStorage` directly without per-block `getWorldType()` / try-catch | `chunkLookup` |
| **Village door scan** (`VillageCollectionMixin` + `ChunkMixin`) | `VillageCollection.addDoorsAround` originally calls `World.getBlockState` 8192 times for its 32×8×32 box. The fast path preserves the original iteration order (x outer, y middle, z inner) and door handling, fetching only the 2–3 chunk columns per x once and reading `ExtendedBlockStorage` directly; unloaded chunks / debug worlds fall back to vanilla | `villageScan` |
| **Synced entity data** (`EntityDataManagerMixin`) | Same idea as Lithium's `entity.data_tracker.no_locks`: skip the `ReentrantReadWriteLock.readLock()` on the server-thread `getEntry` hot path, replace `HashMap<Integer, DataEntry>` with an id-indexed array (ids 0..254), and inline the array fast path into `get` / `set` / `getEntry` so hot reads/writes do not pay an extra virtual call | `entityData` |
| **Path evaluator** (`WalkNodeProcessorMixin` + `PathNavigateGroundMixin` + `PathBlockCache`) | `WalkNodeProcessor.init/postProcess` and `PathNavigateGround.isDirectPathBetweenPoints` bracket a per-search, per-thread cache: two 4096-slot direct-mapped tables (O(1) generation reset) hold block states and `getPathNodeType(access,x,y,z)` results, eliminating repeated reads across neighbor scans and 3×2×3 node evaluations. `getPathNodeTypeRaw` / `checkNeighborBlocks` use cached states, an early AIR return, and per-Block-instance hazard/plain/passable flags (`BlockMixin`); `isPositionClear` replaces `BlockPos.getAllInBox` iterator and per-block `BlockPos` allocations with nested loops over cached states | `pathOpt` |
| **World / Forge tick fast paths** (`WorldMixin` + `DimensionManagerMixin` + `ForgeChunkManagerMixin`) | Skip `ArrayList.removeAll` when the removal list is empty (avoids scanning the whole entity/tile list each tick); cache the array returned by `DimensionManager.getIDs()` and invalidate it in `setWorld`; when a world has no forced chunks, `ForgeChunkManager.getPersistentChunksIterableFor` returns the original iterator instead of rebuilding an `ImmutableSet` and hashing every loaded chunk every tick | `tickOpt` |

---

## Commands & Config

Config file: `config/fasterentity.cfg` (categories `ai`, `world`, `entity`, `debug`, `general`).

| Command | Description |
| --- | --- |
| `/fasterentity status` | Show version, config path and current runtime flags |
| `/fasterentity perf` | avg / p50 / p95 / max over the last 100 ticks (from `MinecraftServer.tickTimeArray`) |
| `/fasterentity toggle <aiTasks\|entityQuery\|broadphase\|collision\|chunkLookup\|villageScan\|entityData\|pathOpt\|tickOpt\|verify> <true\|false>` | Runtime per-feature toggle for A/B tests |
| `/fasterentity resetflags` | Restore values from config |
| `/fasterentity sample [seconds]` | Diagnostic: background sampling of the server thread, hottest frames logged |
| `/fasterentity devspawn <villagers> <zombies>` | Only when `-Dfasterentity.devtest=true`: clears entities, forces chunks with a ForgeChunkManager ticket and spawns stress mobs on the server thread |

With `verify=true`, `EntityAITasks` checks its ordered mirror against the vanilla set every tick, `Chunk` compares every entity query against the vanilla `ClassInheritanceMultiMap` iteration element-by-element, `World` compares every collision query against the vanilla block-state loop box-by-box, `EntityDataManager` compares the array result with the original `HashMap`, and `PathBlockCache` checks every block-state hit against a fresh `getBlockState` read. Any mismatch is logged at ERROR level.

---

## Verification & Performance

- No standalone JUnit suite (ForgeGradle 3 / Gradle 4.9 on 1.12.2 with no configured test environment); runtime `verify` mode compares optimized paths against vanilla.
- Both the dev server (ForgeGradle `runServer`, MixinBooter 12.8) and a production Forge 14.23.5.2860 server (standalone jar + MixinBooter 11.18) injected all 16 mixins successfully with no injection/exception logs:
  - while `verify=true`, zero `broadphase verify mismatch`, `collision verify mismatch`, `EntityAITasks mirror`, `EntityDataManager cache mismatch` or `path block cache mismatch` errors were logged;
  - 1000 villagers + 50 zombies ran stably (entities stayed on the ground and kept moving/pathfinding), with no crash or exception; dev/prod sampling confirmed the optimized paths (`World.getBlockStateFast`, `Chunk` queries, `VillageCollectionMixin`, `WalkNodeProcessorMixin`, `DimensionManagerMixin`, etc.) were active.

### Performance (production server, 1000 villagers + 50 zombies, same-process alternating OFF/ON ×4 blocks, 80-tick settle + 6×1 s samples per block)

Final round (2026-12-21, including pathfinding caches, direct village door scan, chunk lookup cache and Forge tick fast paths):

| Mode | Avg MSPT | p50 MSPT | p95 MSPT |
| --- | ---: | ---: | ---: |
| All OFF | 21.84 ms | 16.92 ms | 49.68 ms |
| All ON | **11.22 ms** | **8.62 ms** | **25.15 ms** |
| Change | **−48.6% (1.95×)** | **−49.0%** | **−49.4%** |

- Other Minecraft servers/build jobs were running on the host during the test, so wall-clock values drifted strongly (OFF block means 13.15–37.22 ms, ON 7.73–16.38 ms); alternating blocks in one JVM still show ON consistently ahead of OFF (e.g. OFF_1 37.22 ms vs ON_1 16.38 ms, OFF_3 17.33 ms vs ON_3 7.73 ms).
- Round 1 (baseline 7 optimizations) measured OFF 13.52 ms / ON 9.34 ms (−30.9%, 1.45×) under the same alternating protocol; after this round's additions the ON p50 dropped further (absolute values are affected by host load; see `_test/bench112_results*.jsonl`).

### Pre-optimization hotspots (1.12.2 dev server, 1000 villagers + 50 zombies)

The largest costs were the block-state path embedded in `World.getCollisionBoxes` (`World.isOutsideBuildHeight` + `World.getChunkFromBlockCoords` + `Chunk.getBlockState`), `WalkNodeProcessor.checkNeighborBlocks` triggering full block scans through `collidesWithAnyBlock`, plus fixed overhead in `EntityDataManager.get` locks, `ClassInheritanceMultiMap` Guava iterators, `VillageCollection.addDoorsAround` calling `getBlockState` 8192 times and `ForgeChunkManager`'s persistent-chunk iterable construction. After the optimizations the profile is flat (remaining top frames are path cache misses inside `World.getBlockStateFast`, entity collision queries and `EntityDataManager` reads).

---

## Compatibility & Limitations

- **Server-side logic**: works on dedicated and integrated servers; client-side collision/state paths stay vanilla (`World.getBlockState` fast path falls back when `isRemote`).
- **MixinBooter**: required on 1.12.2 to provide Mixin 0.8.x. This mod registers its config after MixinBooter initialization via `@SortingIndex` and does not depend on mods-folder jar name order.
- **Modded blocks**: `PlainBlockCache` / `HazardBlockCache` / `PassableBlockCache` cache override flags per Block instance via `BlockMixin`; custom-shape / custom path-type / custom `isPassable` blocks automatically use vanilla virtual calls.
- **`GetCollisionBoxesEvent`**: if any mod listens to the event, the `collidesWithAnyBlock` gather path falls back to vanilla per-block events; regular collision-box list queries still use the fast path.
- **`EntityDataManager` lock**: assumes synced entity data is read/written on the logical server thread only (as Lithium does); disable `fastEntityData` if a mod accesses entity data cross-thread.
- **Path cache**: `PathBlockCache` only caches block states / node types for the duration of one synchronous path search or direct-path segment; disable `pathOpt` if a mod mutates world block states mid-search outside normal paths.
- **Village scan / tick fast paths**: the `VillageCollection.addDoorsAround` fast path falls back for unloaded chunks/debug worlds; the `DimensionManager.getIDs` cache is invalidated in `setWorld`; the `ForgeChunkManager` fast path only applies when a world has no forced chunks. Toggle individually with `villageScan` / `tickOpt`.
- **Async pathfinding**: 1.12.2 lacks the 1.13+ async `PathNavigation` stack; this release does not include multi-threaded pathfinding. A 1.12.2-specific snapshot + async A* for `PathNavigate` can be added separately.
- **World border / debug worlds**: collision fast path falls back to vanilla near borders, in debug worlds and on clients.

---

## Build

Requires JDK 8 (Gradle 4.9 / ForgeGradle 3.0.197; local path `D:/jdk8`).

```bash
JAVA_HOME=D:/jdk8 ./gradlew build --offline -Dnet.minecraftforge.gradle.test_certs=false
# output: build/libs/fasterentity-1.12.2-1.0.0.jar (reobf, with Mixin refmap and shadow-field SRG remapping)
```

- Dev runs also need `libs/mixinbooter-12.8.jar` (ignored, not distributed) and `./gradlew runServer`; the built mod jar does not bundle MixinBooter or Mixin.
- Production: put `fasterentity-1.12.2-1.0.0.jar` and MixinBooter into `mods/`.
- Test helpers: `_test/stress112.py` (RCON + arena setup) and `_test/bench112.py` (same-process OFF/ON alternating benchmark).
