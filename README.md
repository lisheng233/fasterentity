**English** | [简体中文](README_zh.md)

# FasterAI

**Mob AI acceleration for Minecraft 1.20.1 / Forge 47.x — multithreaded async pathfinding plus pathfinding/scheduling algorithm optimizations.**

- Package: `com.lisheng.fasterentity`
- Mod ID: `fasterai`
- Authors: **lisheng233, deepseek**
- License: [GPL-3.0-or-later](LICENSE)
- Target: Minecraft 1.20.1 · Forge 47.x · Java 17

> FasterAI does not change mob goals or gameplay rules. It makes the most expensive parts of mob AI cheaper and moves what it safely can off the server thread.

---

## Features

| Module | Approach | Default |
| --- | --- | --- |
| **Multithreaded async pathfinding** | Capture a 16³ chunk-section snapshot on the server thread → run A* on a worker pool with a Mob-free evaluator → apply the result on the server thread. Any unsupported case falls back to vanilla synchronous pathfinding. | On |
| **Fast A* evaluator** | `SnapshotWalkEvaluator` reuses a `boolean[]` instead of allocating an `EnumSet` per `getBlockPathType` call and replaces lambda-based cache lookups. `FastPathFinder` mirrors vanilla search rules with O(n) path reconstruction. | With async pathfinding |
| **GoalSelector scheduling** | Cached array iteration instead of `LinkedHashSet` iterators; 4-slot lock array + bitmasks instead of `EnumMap`/`EnumSet` lookups; semantics match vanilla. | On |
| **Brain behaviour & sensor optimizations** | Flattened behaviour-table cache with zero-allocation iteration; expiring-memory tracking (only TTL memories are ticked); nearest-living sensor precomputed distances + stable merge sort; per-chunk POI section bitmask cache; async pathfinding for `MoveToTargetSink`. | On |
| **Entity lookup & entity data** | Per-section 2-block broadphase grid (lazy bucket build) + raw-list `EntitySection` iteration; direct coordinate lookup in `EntitySectionStorage`; lock-free `SynchedEntityData` reads; fast `BlockCollisions`; skip `ServerEntity.sendChanges` without observers. | On |
| **Optional cross-tick line-of-sight cache** | Optionally clear `Sensing`'s seen/unseen cache only every N ticks. | Off (`1` = vanilla) |

Every feature can be toggled independently in `config/fasterai-common.toml`; disabled features execute the vanilla implementation.

---

## 1. Multithreaded Async Pathfinding

### 1.1 Lifecycle of an async request

1. **Entry point**: `PathNavigationMixin` calls `AsyncPathManager.tryCreatePath` at the `HEAD` of `PathNavigation#createPath(Set<BlockPos>, int, boolean, int, float)`.
2. **Vanilla early-outs mirrored**: empty targets, `mob.getY() < minBuildHeight`, `!canUpdatePath()`, and "existing unfinished path already targets this position" return in the same order as vanilla.
3. **Pending request handling**: one request per navigator at a time (shape = `reachRange / above / followRange / maxVisitedMultiplier`):
   - While running: `moveTo(...)` / `recomputePath()` requests wait for completion; probe requests are not cancelled just because the caller refreshed its random target.
   - When done: the result is consumed if the target set is identical or the result is still fresh within `maxStaleTicks`; auto-apply requests also install the path into the navigator.
   - Moving targets (e.g. a mob chasing an entity) therefore do not starve callers that retry every tick.
4. **Eligibility check**: requests that do not qualify fall back to vanilla synchronous pathfinding and are counted by reason (see 1.3).
5. **Server-thread preparation**:
   - Build the same `PathNavigationRegion` as vanilla.
   - Capture a `PathSnapshot`: deep-copy only **non-empty 16³ chunk sections** in the region (`LevelChunkSection#getStates().copy()` copies palette and bit storage), yielding a thread-safe read-only snapshot.
   - While `prepare(region, mob)` is active, call vanilla `WalkNodeEvaluator` / `FlyNodeEvaluator` `getStart()` for the start node and capture `MobPathProfile` (dimensions, step height, max fall distance, pathfinding malus for every `BlockPathTypes`, door/fence/float flags, …) and `SnapshotCollisionContext` (entity bottom Y, descending flag, main-hand item, water/lava `canStandOnFluid`).
6. **Submit to workers**: an `AsyncPathRequest` goes to a bounded `ThreadPoolExecutor` of daemon `FasterAI-Path-N` threads (slightly below normal priority, core threads time out after 30 s). The caller receives `null` for this call.
7. **Worker computation**: `FastPathFinder` + `SnapshotWalkEvaluator` (ground) / `SnapshotFlyEvaluator` (flying) read only the snapshot and immutable parameter copies. They never touch `Level`, `ChunkAccess`, `Entity` or `BlockEntity`.
8. **Back on the server thread**:
   - Requests created by `moveTo(double,double,double,double)`, `moveTo(Entity,double)` or `recomputePath()` carry `autoApply`; once done they are installed at the `HEAD` of `tick()` / `isDone()` / `getPath()`. `stop()` or an explicit `moveTo(non-null Path)` cancels a pending request.
   - Callers of plain `createPath(...)` (e.g. `MeleeAttackGoal.canUse`) pick up the completed result on a subsequent call.

### 1.2 Trade-offs

- **Snapshot cost is paid on the server thread**: copying non-empty sections costs roughly 7.6–15.6 µs on the 9-node benchmark and 20–27 µs per path (after warm-up; 56 µs in a short window) for the zombie radius-36 stress scene, while worker computation costs 125–183 µs per path. The server thread saves ~100–160 µs per path and avoids long single-tick spikes from expensive searches.
- **Async pathfinding for Brain mobs**: villagers, piglins, etc. use `MoveToTargetSink`, which erases `WALK_TARGET` immediately when `createPath` returns `null`. With `asyncPathfinding.brainMoveTo=true` (default), `MoveToTargetSinkMixin` adds a waiting protocol for these requests: while a request is in flight it keeps `WALK_TARGET`, does not start the behaviour, does not write the unreachable memory, and does not run the random fallback; on a later tick `createPath` picks up the finished result and the vanilla success/failure paths proceed unchanged. Other Brain behaviours that call `createPath`/`moveTo` directly still fall back to vanilla synchronous pathfinding because they may treat `null` as a permanent failure; disabling `brainMoveTo` makes all Brain mobs synchronous again.
- **Fallback over guesswork**: anything uncertain runs the vanilla code path.

### 1.3 Fallback conditions

| Condition | Counter |
| --- | --- |
| Client side or not the server thread | `offThread` |
| `PathFinder` / `NodeEvaluator` is not exactly vanilla `PathFinder` / `WalkNodeEvaluator` / `FlyNodeEvaluator` (modded pathfinders) | `nonVanilla` |
| Mob's Brain has behaviour tables or sensors (detected via `BrainDuck`) and this is not an async-adapted `MoveToTargetSink` request (`brainMoveTo=false` includes it) | `brainMob` |
| Horizontal radius `(int)(followRange + reachRange)` exceeds `asyncPathfinding.maxRadius`, or more than 64 targets | `radius` / `other` |
| Closer than `searchRadius + 8` blocks to the world border | `border` |
| More non-empty sections than `maxSnapshotSections` | `sections` |
| More than `maxPendingTasks` queued or pool rejected | `queue` |
| Exception during snapshot/profile capture (logged once, falls back) | `other` |

---

## 2. Algorithm Optimizations

### 2.1 Zero-allocation A* evaluator

- **No EnumSet allocation**: vanilla `WalkNodeEvaluator#getBlockPathType` creates and iterates an `EnumSet` for every evaluated block. `SnapshotWalkEvaluator` scans a reusable `boolean[]` in ordinal order, preserving every selection rule (FENCE / UNPASSABLE_RAIL first, then negative/max malus, then `OPEN && malus == 0 && entityWidth <= 1`) and still supporting Forge-extended `BlockPathTypes`. `SnapshotFlyEvaluator` ports the Fly rules (26 neighbors, WALKABLE +1, Fly 3-arg block path type, no UNPASSABLE_RAIL special case in aggregation, OPEN rule without entityWidth<=1).
- **Manual cache lookups**: node map, block-type cache and collision cache use `get` + explicit `put` instead of `computeIfAbsent` lambdas; static block-path-type logic reuses vanilla `WalkNodeEvaluator.getBlockPathTypeStatic(snapshot, pos)`.
- **Collision parity**: `PathSnapshot.noCollision` reproduces the vanilla `BlockCollisions` Cursor3D expanded scan but uses the captured `SnapshotCollisionContext` instead of `CollisionContext.empty()`, so scaffolding, powder snow, liquids and other context-sensitive shapes match vanilla.
- **O(n) reconstruction**: `FastPathFinder` appends nodes and reverses instead of vanilla's repeated `list.add(0, node)`.
- **Search rules 1:1**: multi-target selection, 1.5× heuristic fudge, Manhattan arrival test, visit cap, target `HashMap` construction and tie-breaking mirror vanilla `PathFinder` (`/fasterai pathbench` compares every node on real snapshots).

### 2.2 GoalSelector scheduling

- `availableGoals` remains the original `LinkedHashSet` (so `getAvailableGoals()` is unchanged), but `tick()` / `tickRunningGoals()` iterate a lazily rebuilt `WrappedGoal[]` cache: no `LinkedHashSet` iterator per tick and no `EnumMap.entrySet().iterator()` in cleanup.
- Locks for `MOVE/LOOK/JUMP/TARGET` live in a 4-slot array; an empty slot behaves like vanilla's `NO_GOAL` (`priority < Integer.MAX_VALUE` can replace).
- Flag checks use a cached 4-bit mask: `GoalMixin` computes the mask once from `getFlags()` and invalidates it in `setFlags`; `GoalSelectorMixin` no longer calls `WrappedGoal.getFlags()` + four `EnumSet.contains` calls per goal per tick. `goal.getFlags()` is only iterated when a goal actually starts.
- Profiler names (`goalCleanup`, `goalUpdate`, `goalTick`) and ordering are preserved; `addGoal/removeGoal/removeAllGoals` TAIL hooks only mark the cache dirty.

### 2.3 Brain behaviour, memory & sensor optimizations

- **Flattened behaviour-table cache + running-behaviour bitmap**: `BrainMixin` flattens `availableBehaviorsByPriority` in original iteration order into `Activity[] + BehaviorControl[][] + BehaviorControl[]` caches (invalidated on `addActivity*` / `removeAllBehaviors` / Forge `copyFromBuilder`) and builds a per-activity group-index map (ascending group indices = original iteration order). `startEachNonRunningBehavior` only touches groups of active activities and merges multiple active activities in ascending group-index order, preserving vanilla order exactly. A `long[]` running-behaviour bitmap marks behaviours whose `tryStart` succeeded (bit index = index in `allBehaviors`); `tickEachRunningBehavior` calls `tickOrStop` only for set bits in ascending order (identical to vanilla `getRunningBehaviors()` order), clearing bits when a behaviour stops and on `stopAll`/cache rebuild. Diagnostic property `-Dfasterai.brainVerify=true` compares the bitmap with a full scan every tick (>600k Brain ticks, 0 mismatches).
- **Behaviour memory-condition cache** (`BehaviorMixin` + `BrainMixin` memory version): every `Behavior#hasRequiredMemories` call walks `entryCondition` and calls `Brain#checkMemory`. `BrainMixin` keeps a memory version counter incremented on `setMemoryInternal` TAIL, `clearMemories` TAIL and expiry erasure (exposed via `BrainDuck#fasterai$getMemoryVersion()`); `BehaviorMixin` caches the boolean result keyed by entity identity + Brain memory version and only re-evaluates when the version changes. Diagnostic property `-Dfasterai.behaviorVerify=true` recomputes the vanilla condition on every cache hit and compares (>2,000,000 hits, 0 mismatches).
- **IdentityHashMap memories + expiring-memory tracking** (inspired by 26.3 `MemorySlot`, without changing vanilla `memories` semantics): after `Brain` construction, `memories` is replaced with an `IdentityHashMap` (keys are `MemoryModuleType` singletons; same Map semantics, cheaper lookups). `BrainMixin` keeps an `IdentityHashMap` of only memories where `canExpire()` is true. `forgetOutdatedMemories` iterates only those entries and skips permanent memories entirely; `setMemoryInternal` TAIL syncs the tracker and checks that the current value is still the same `ExpirableValue` instance so external direct writes cannot cause a wrong erase; `clearMemories` clears the tracker.
- **Nearest-living sensor sorting**: `NearestLivingEntitySensorMixin` computes each `distanceToSqr` once and converts it to the raw bit pattern of a non-negative double (long), then sorts with `EntityDistanceSorter`: stable LSD radix sort for n > 64 (8-bit passes, only for bytes that actually differ; thread-local scratch), insertion sort for n ≤ 64, vanilla `list.sort` for n ≤ 16. The resulting order matches vanilla TimSort exactly (including equal-distance ties) while avoiding `n·log n` virtual `distanceToSqr` calls and comparison overhead. Microbenchmark (n=1000 random distances): radix ~12.7 µs/sort vs previous merge sort ~112.7 µs/sort (~8.9×).
- **Visibility-cache initial capacity cap**: `NearestVisibleLivingEntitiesMixin` caps the initial map capacity to `min(expectedSize, 16)` instead of pre-sizing a large hash map equal to the whole neighbour list for every villager sensor.
- **POI per-chunk section bitmask cache**: vanilla `PoiManager#getInChunk` walks all 24 y-sections for every queried chunk (boxing + `getOrLoad` + `Optional` + nested `Stream`). `PoiManagerMixin` caches a per-chunk bitmask of y-sections that contain a `PoiSection`: a chunk without POIs costs one hash lookup and returns an empty stream; a chunk with POIs visits only those sections and still calls vanilla `PoiSection#getRecords` (identical filtering/order/laziness). Any POI add/remove/ticket change goes through `PoiManager#setDirty(sectionKey)`, which clears that chunk's cache entry; dimensions with more than 64 sections fall back to vanilla.
- **Empty secondary-POI short-circuit** (`SecondaryPoiSensorMixin`): vanilla villager `SecondaryPoiSensor#doTick` calls `level.getBlockState` for all 9×5×9 = 405 blocks every 40 ticks and then checks whether each block belongs to the current profession's `secondaryPoi()` set; for jobless villagers (empty set) all 405 lookups are guaranteed to fail. The fast path directly runs vanilla `brain.eraseMemory(SECONDARY_JOB_SITE)` and returns when `secondaryPoi().isEmpty()` (exactly equivalent); the sensor disappears from the 1000-villager profile.
- **Async pathfinding for `MoveToTargetSink`**: see 1.1/1.2. `MoveToTargetSink` is the shared Behaviour that executes `WALK_TARGET` for villagers/piglins/etc. Its `tryComputePath` treats a `null` from `createPath` as unreachable and erases `WALK_TARGET`. With `asyncPathfinding.brainMoveTo=true`, `MoveToTargetSinkMixin` marks its `createPath` calls as "Brain async allowed":
  - while the request is in flight, `checkExtraStartConditions` returns `false` but keeps `WALK_TARGET`, does not start the behaviour, does not write `CANT_REACH_WALK_TARGET_SINCE`, and does not run the random fallback; a later tick calls `createPath` again and consumes the finished result;
  - on success the behaviour starts through vanilla `start()`; on failure (no path) the vanilla failure and random-position fallback logic runs unchanged;
  - `AsyncPathManager` requires exact target equality for these requests (a changed target or shape immediately replaces the pending request) so an old target's path is never used for a new target;
  - other Brain behaviours that call `createPath` / `moveTo` directly still fall back to vanilla synchronous pathfinding.

### 2.4 Entity lookup, collision & entity tracking optimizations

- **Raw-list `EntitySection` iteration** (`EntitySectionMixin` + `ClassInstanceMultiMapAccessor`, `ai.fastEntityLookup`): vanilla `EntitySection#getEntities` (both the AABB overload and the `EntityTypeTest` overload) iterates through Guava `Iterators.unmodifiableIterator` or `Collections.unmodifiableCollection` wrappers. Spark profiles of 1000 villagers / 1000 villagers + 50 zombies showed those wrapper iterators costing ~8–11% server-thread self time. The mixin iterates the internal `allInstances` / `byClass` lists directly in the same order with identical conditions (AABB intersection, `EntityTypeTest.tryCast`, `consumer.accept().shouldAbort()`). For anonymous tests returned by `EntityTypeTest.forClass(...)`, `tryCast` is only `baseClass.isInstance`, while the per-class cached list already contains only instances of `baseClass`, so the per-entity `tryCast` is skipped (custom tests such as `EntityType` still cast each entity).
- **Per-section 2-block broadphase index** (`EntitySectionMixin` + `EntityMixin` + `ai.EntityBroadphase*`, `ai.fastEntityBroadphase`, toggle `broadphase`):
  - each 16³ section is split into 8×8×8 grid cells of 2 blocks, padded by 1 cell on every side to cover normal bounding boxes extending past the owning section boundary → 10×10×10 = 1000 buckets (packed local cell range in 6×4 bits; the bucket array is only allocated when a section first exceeds 8 entities, so sparse sections pay no memory, and only non-empty cells allocate a small `ArrayList`);
  - entities are indexed on `EntitySection.add/remove`; moves/size changes are propagated from `Entity.setBoundingBox` TAIL (a packed local cell range is compared first, returning immediately when unchanged); oversized entities (e.g. ender dragon) go into a separate `oversized` list checked in order on every query; buckets and `oversized` store `EntityBroadphaseState` objects with `entity` and current `box` back-references, so queries avoid per-candidate interface casts/state lookups and test `state.box.intersects(box)` before touching the entity;
  - each section caches its 3 padded base cell coordinates and a per-section reusable `BroadphaseScratch` (no per-query ThreadLocal lookup);
  - small queries (entity collision/push/small AABBs covering ≤32 cells) scan only overlapping buckets, deduplicate entities spanning multiple cells with a query stamp, restore `allInstances` / `byClass` order by `order` using a hybrid sort (insertion sort for n ≤ 17, median-of-three quicksort above), then invoke the consumer in vanilla order (early `shouldAbort` semantics preserved); `BroadphaseScratch` is reused per section instead of a per-query ThreadLocal lookup. Round 13 promotes the query AABB's six bounds into locals and inlines the strict `<`/`>` intersection test (saving six `box` field loads per candidate), replaces the per-query `storage.size()` virtual call with a maintained `foreignAccessCount`, and skips dedup stamps for the unique, bucket-disjoint `oversized` list;
  - large queries (e.g. 32×32 `NearestLivingEntitySensor` boxes), sparse sections (checks `indexedCount <= 8` first, before reading the volatile flag or calling `storage.size()`), or sections whose `indexedCount != storage.size()` (e.g. non-`Entity` `EntityAccess`, directly constructed `EntitySection`) fall back to the original list-order scan;
  - diagnostic property `-Dfasterai.bpVerify=true` compares every indexed query with the original list-order result; round-10 stress validation ran >1.8M checks with 0 mismatches (round 8 >1.6M, earlier >2.8M, 0 mismatches).
- **Direct coordinate lookup + large-query fast path in `EntitySectionStorage`** (`EntitySectionStorageMixin` + `EntitySectionStorageAccessor`, `ai.fastEntityLookup`): vanilla `forEachAccessibleNonEmptySection` builds a `LongAVLTreeSet.subSet(...).iterator()` per x column of the query AABB and scans every section in that column before filtering y/z; entity collision/pushing calls this thousands of times per tick. Small queries loop directly over the section coordinate range and look up the `sections` hash map, touching only sections inside the AABB; a single-section AABB does one direct `sections.get(SectionPos.asLong(x,y,z))`, and an empty map returns immediately. Iteration order matches vanilla exactly (signed ascending x; within an x, ascending sectionKey = z then y bit-pattern order). Large queries (e.g. a mod scanning entities with a whole-dimension ±3e7 box) iterate the already-loaded sections, filter them and visit them in ascending sectionKey order — cost scales with loaded sections instead of an O(nx*ny*nz) coordinate cube, and avoids the 100–200 ms periodic vanilla per-column `subSet` spikes (see 5.14).
- **Lock-free `SynchedEntityData` reads** (`SynchedEntityDataMixin`, `ai.fastEntityDataAccess`): vanilla `get(accessor)` → `getItem(accessor)` acquires and releases a `ReentrantReadWriteLock` read lock on every call even though it only does an int lookup in `itemsById`. Spark showed lock/unlock costing ~11% of server-thread time in the old Brain scenario. Server entity data is only read/written on the server thread; following Lithium's `data_tracker.no_locks` idea, the read-lock is skipped on this hot path while `packDirty`/`assignValues` keep their locks. Disabling the option restores the vanilla locking path.
- **Fast `BlockCollisions` iteration** (`BlockCollisionsMixin` + `Cursor3DAccessor`, `ai.fastBlockCollisions`): entity movement collision walks the movement AABB inflated by 1 block every tick for every mob. While keeping vanilla traversal order (x fastest, then y, then z — same as `Cursor3D`'s index formula) and check priority:
  - a direct incremental x/y/z coordinate loop replaces `Cursor3D.advance()`'s div/mod arithmetic, and cell type (inside/face/edge/corner) is computed by boundary comparisons; when exhausted, `Cursor3DAccessor` sets the vanilla cursor index to `end` so vanilla `computeNext` returns `endOfData()`;
  - whole air sections/chunks are skipped: when the chunk getter is null or the 16³ section is null / `hasOnlyAir`, all remaining x cells of that chunk for the current y/z are air, so the loop jumps `curX` to the chunk's last x; non-air sections still skip individual air blocks via `state.isAir()`;
  - the last chunk and its `LevelChunkSection[]` (non-debug worlds) are cached, and the current section is cached per y, calling `section.getBlockState(x&15,y&15,z&15)` directly instead of per-cell `LevelChunk.getBlockState`;
  - **type-2 (edge) cell skip** (round 12): vanilla type-2 cells only accept `MOVING_PISTON`; `LevelChunkSectionMixin` caches `fasterai$hasMovingPiston()` on the section palette (`maybeHas(state -> state.is(Blocks.MOVING_PISTON))`, invalidated on `setBlockState` / network `read`). When the current section palette has no `MOVING_PISTON`, type-2 cells are skipped without reading block state (arena stats: ~7.4M non-air type-2 rejections out of 35M non-corner cells);
  - **deferred `pos.set`**: type/shape fast rejections happen before updating the `MutableBlockPos`; it is only set for blocks that actually call `isSuffocating` / `getCollisionShape` / the result provider;
  - **full-block moved-shape cache** (`FullBlockShapeCache`): when `shape == Shapes.block()`, avoid allocating a new `ArrayVoxelShape` + three `OffsetDoubleList` via `shape.move(x,y,z)` every time and reuse an immutable world-space cube from a 64-slot thread-local direct-mapped cache keyed by block position (~1.55M hits per 15 s in the arena stats);
  - non-full blocks check `isEmpty()` before `move()`.
  Controlled by `ai.fastBlockCollisions` (toggle `collision`); disabling it runs vanilla `computeNext`.
- **Skip fluid scanning in dry areas** (`EntityMixin` + `LevelChunkSectionMixin`, `ai.fastFluidCheck`, toggle `fluid`): Forge's `Entity.updateFluidHeightAndDoFluidPushing(Predicate)` calls `level.getFluidState` for every block in the entity AABB each tick. `LevelChunkSectionMixin` caches whether the section palette may contain a non-empty fluid state (`maybeHas(state -> !state.getFluidState().isEmpty())`, palette-only; invalidated on `setBlockState` and network `read`). `EntityMixin` checks at the HEAD of that method whether every section covered by the entity AABB has no fluid (and all involved chunks are loaded `LevelChunk`s): the vanilla loop would produce no `interimCalcs` updates and change no state, so it returns immediately; if any section may contain fluid or a chunk getter is not a loaded `LevelChunk`, it conservatively falls back to the full vanilla scan. Round 15: no deflated `AABB` allocation (equivalent `min + 0.001` / `max - 0.001` bounds), and checking is deduplicated to the chunk × section range (typically 1–2 sections instead of ~36 per-block section checks per entity tick); self time dropped from 145 ms to 115 ms per 20 s profile.
- **Skip `ServerEntity.sendChanges` without tracking observers** (`ServerEntityMixin`, `ai.fastUnobservedTracking`): vanilla `ChunkMap.tick` calls `sendChanges()` on every entity in entity-ticking range even when `TrackedEntity.seenBy` is empty, still building position/rotation/velocity/entity-data packets and broadcasting to an empty set. Spark showed `sendChanges/sendDirtyEntityData` costing ~7–11% server-thread time in the no-player stress scene. The mixin maintains an observer count through `addPairing/removePairing`; when it is 0 and the entity is not a `ServerPlayer`, `sendChanges()` is skipped; before the first observer is added `trackedDataValues` is refreshed and the next `sendChanges` sends position/rotation/dirty data through the vanilla path. Disabling the option restores vanilla behaviour.
- **Allocation-free `ChunkMap.tick` entity tracking loop** (`ChunkMapMixin` + `ChunkMapAccessor` + `TrackedEntityMixin`, same `ai.fastUnobservedTracking` switch): vanilla `ChunkMap.tick` allocates a new `SectionPos` via `SectionPos.of(entity)` and a new `ChunkPos` via `sectionPos.chunk().toLong()` for every tracked entity every tick, plus compares with `SectionPos.equals` and calls `DistanceManager.inEntityTickingRange`. The rewrite compares `entity.blockPosition()` section coordinates against `lastSectionPos` x/y/z (allocating a new `SectionPos` and calling `updatePlayers` only when the section actually changes), builds chunk keys with `ChunkPos.asLong(sx, sz)`, and caches `inEntityTickingRange` results for the tick in a 16-slot direct-mapped table. Before calling `sendChanges()` the loop checks `TrackedEntityDuck#fasterai$shouldSendChanges()` (delegating to `ServerEntityDuck#fasterai$shouldSync()`: observers > 0 or entity is a `ServerPlayer`) and skips the method call entirely when no observer tracks the entity. Logic and ordering match vanilla.
- **Per-tick `Level` / `ServerChunkCache` FULL-chunk cache** (`LevelMixin` + `ServerChunkCacheMixin`, `ai.fastChunkLookup`, toggle `chunk`): vanilla only keeps a 4-slot `lastChunk` buffer, while AI/pathfinding/collision code queries the same set of chunks tens of thousands of times per tick (`Level.getBlockState`/`getChunkForCollisions`, `PathNavigationRegion` construction walking ~64 chunks per mob, etc.), so the 4-slot buffer misses almost every time and falls into `getChunkFutureMainThread` and map lookups. Round-11 stats on the 1000-zombie arena showed ~50–80k FULL queries per tick with 99.97% same-tick hit rate, but only 8–21 distinct chunks touched per tick. Now:
  - `LevelMixin` puts a **128-slot direct-mapped cache** in front of `Level.getChunk(int,int,ChunkStatus,boolean)` (slot `(x*31+z*17)&127`, storing key, tick and `ChunkAccess`): server main thread only (`ServerLevel.getServer().isSameThread()`), `ChunkStatus.FULL` only, non-null results only. A hit returns immediately, skipping the `getChunkSource().getChunk(...)` virtual call, the `ServerChunkCacheMixin` callback and the hash-map lookup; entries expire automatically when the tick differs (no table clear); misses run the normal path and fill the slot at RETURN.
  - `ServerChunkCacheMixin` keeps the per-`gameTime` `Long2ObjectOpenHashMap<ChunkAccess>` cache as a fallback (covering direct `chunkSource.getChunk` callers): HEAD hits return directly, misses run vanilla and store the result at RETURN, and the whole map is cleared whenever `gameTime` changes (auto-invalidated every tick; chunk objects are unchanged, so mid-tick block updates remain visible).
- **Per-tick entity block-state cache** (`EntityMixin`, `ai.fastEntityBlockCache`, toggle `blockcache`): `getOnPos(float)` / `getBlockStateOnLegacy()` / `getBlockStateOn()` cache `level.getBlockState` by `tickCount + BlockPos`, avoiding repeated chunk lookups for the supporting block within the same tick; invalidated automatically when `tickCount` changes.
- **Per-tick `LivingEntity.onClimbable()` cache** (`LivingEntityMixin`, `ai.fastLadderCheck`, toggle `ladder`): with Forge's default `fullBoundingBoxLadders=true`, every `onClimbable()` call scans all blocks of the entity bounding box, calls `level.getBlockState` and checks the `CLIMBABLE` block tag (`Holder.Reference → SetN.contains`), while `onClimbable()` is called many times per tick via `isPushable()` (dense pushing) and `aiStep`. The mixin caches the result per tick keyed by `tickCount + blockPosition reference + AABB reference` (`AABB` fields are all `final` and `setBoundingBox` always replaces the reference; `BlockPos` is immutable and `blockPosition()` only changes object on block crossing, so two reference comparisons represent the current bounding box/block position and skip 6 `floor/ceil` ops and 9 int comparisons on hits); cache hits return the cached boolean and restore `lastClimbablePos` when present (same side effect), misses call vanilla `ForgeHooks.isLivingOnLadder`; spectators use vanilla. In spark, `SetN.probe` drops 815 ms → 325 ms (−60%) and `onClimbable` inclusive 970 ms → 315 ms (−67%); after the round-9 reference-key change, the 1000-zombie 20 s profile drops `LivingEntity.onClimbable` self time from 295 ms to 225 ms (−24%).

### 2.5 Optional line-of-sight cache

- Vanilla `Sensing#tick` clears seen/unseen every tick, so the same pair of entities repeats its raycast each tick.
- `ai.lineOfSightCacheTicks=N` (2..20) clears only every N ticks and reuses results for up to `(N-1)` extra ticks. **Default is 1 (vanilla behaviour).**
- In the 396-zombie stress scenario, N=2 vs N=1 showed no difference outside noise while adding up to 1 tick of visibility delay, so it is opt-in; try it only if spark shows `hasLineOfSight` as a hotspot.

---

## 3. Configuration

`config/fasterai-common.toml` (COMMON config; reloads sync immediately to `FeatureFlags` and the worker pool):

| Key | Default | Description |
| --- | --- | --- |
| `general.logStartupStatus` | `true` | Log effective settings on load/reload |
| `ai.goalSelectorOptimization` | `true` | GoalSelector scheduling optimization |
| `ai.brainOptimization` | `true` | Brain flattened behaviour cache / expiring-memory tracking / nearest-living sort / visibility-cache cap / POI section bitmask cache |
| `ai.fastEntityDataAccess` | `true` | Lock-free `SynchedEntityData.getItem` reads |
| `ai.fastEntityLookup` | `true` | Raw-list `EntitySection` iteration + direct coordinate lookup in `EntitySectionStorage` + skip redundant `tryCast` for `forClass` tests |
| `ai.fastEntityBroadphase` | `true` | Per-section 2-block broadphase grid (small AABB queries use buckets; large queries or count mismatch fall back to raw list order) |
| `ai.fastChunkLookup` | `true` | 128-slot direct-mapped cache in `Level.getChunk` + per-tick `ServerChunkCache.getChunk` map fallback (invalidated by gameTime) |
| `ai.fastEntityBlockCache` | `true` | Per-tick block-state cache for `getOnPos` / `getBlockStateOnLegacy` / `getBlockStateOn` |
| `ai.fastBlockCollisions` | `true` | `BlockCollisions` explicit coordinate loop + air-section jumping + direct `LevelChunkSection` reads |
| `ai.fastFluidCheck` | `true` | Skip entity fluid scan when every section in the AABB has no fluid (per-section fluid-presence cache) |
| `ai.fastLadderCheck` | `true` | Per-tick `LivingEntity.onClimbable()` result cache keyed by tick + blockPosition reference + AABB reference |
| `ai.fastUnobservedTracking` | `true` | Entity tracking/sync: allocation-free `ChunkMap.tick` section checks + ticking-range cache; skip `ServerEntity.sendChanges` packet building when no player tracks the entity (never for `ServerPlayer`) |
| `ai.lineOfSightCacheTicks` | `1` | 1 = vanilla; 2..20 = reuse LOS results across N ticks (minor behaviour change) |
| `asyncPathfinding.enabled` | `true` | Master switch for async pathfinding |
| `asyncPathfinding.brainMoveTo` | `true` | Let Brain mobs' `MoveToTargetSink` wait for async path results (other Brain behaviours still fall back to sync) |
| `asyncPathfinding.threads` | `0` | 0 = auto `clamp(cores/2, 1, 4)`; 1..32 manual |
| `asyncPathfinding.maxRadius` | `64` | Max horizontal search radius for async (zombie entity target 35+16=51; villager `MoveToTargetSink` 48+8=56) |
| `asyncPathfinding.maxStaleTicks` | `40` | How long a completed result may be reused for a later same-shape request; 0 = exact target set only |
| `asyncPathfinding.maxPendingTasks` | `512` | Queue/backpressure limit; beyond it new requests fall back to sync |
| `asyncPathfinding.maxSnapshotSections` | `256` | Max non-empty 16³ sections copied per request; beyond it falls back to sync |
| `asyncPathfinding.verify` | `false` | Verification mode: also compute the vanilla path synchronously on submission and compare node by node (diagnostic, adds server-thread cost) |

---

## 4. Commands (permission level 2 / OP)

| Command | Description |
| --- | --- |
| `/fasterai status` | Flags, worker pool, request/fallback/timing/verify counters |
| `/fasterai stats` / `stats reset` | Show / reset counters |
| `/fasterai verify <count>` | Verify the next N async paths (0 disables); check `checked / mismatches` afterwards |
| `/fasterai pathbench [iterations]` | Pick a nearby eligible ground or flying mob and compare vanilla `PathFinder+WalkNodeEvaluator/FlyNodeEvaluator` vs `FastPathFinder+Snapshot` on the same real-world snapshot, including node-by-node equality (briefly blocks the server thread) |
| `/fasterai perf` | Last 100 ticks: avg / p50 / p95 / max and estimated TPS |
| `/fasterai toggle async\|brainMoveTo\|goal\|brain\|data\|lookup\|broadphase\|chunk\|blockcache\|collision\|fluid\|ladder\|tracking <true\|false>`, `toggle los <1..20>` | Runtime A/B toggles; `resetflags` restores config-file values |

---

## 5. Correctness & Measurements

Test environment: Windows 11 · Intel Core Ultra 9 275HX · JDK 17 · Forge 47.3.0 dedicated dev server (`runServer`) · superflat preset (bedrock + 2 dirt + grass, ground y=-61) · no players online, `forceload` keeps entity ticking · 4 worker threads (auto).

### 5.1 Node-by-node path equality

`/fasterai verify` computes the vanilla `PathFinder` path on the server thread for the same targets at submission time and compares `canReach`, `target`, node count and every node's `(x,y,z)` once the worker finishes; mismatches log a WARN and increment a counter.

- The stress save accumulated **1269 verified requests** (four segments: 61 + 34 + 382 + 792) with **0 mismatches**. 382 came from a 24-zombie / 8-Regeneration-V-villager chase scene; 792 came from the 396-zombie + 24-Regeneration-V-villager stress scene.
- A fresh launch with default config (`lineOfSightCacheTicks=1`) plus `/fasterai verify 500` produced **496 completed comparisons** (4 requests were superseded before completion, `superseded=4`) with **0 mismatches** and `workerErrors = 0`.
- Total: **1765 async path verifications, 0 mismatches**; `null = 0` in the open flat world.
- Both `pathbench` A/B runs (40 cold-start + 60 warm iterations) matched vanilla node for node on **100/100** iterations.

> Limitation: the original verification ran on a superflat world. Aquatic mobs and modded pathfinders still fall back to sync; flying mobs are now supported (`FlyNodeEvaluator`, see 5.15 — 39-command obstacle-field pathbench and real-fight verify with 0 mismatches). Other scenes can be sampled with `/fasterai verify`.

### 5.2 Same-snapshot A/B benchmark (`/fasterai pathbench`, flat terrain, 10 targets, 9-node paths)

| Scene | Vanilla `PathFinder + WalkNodeEvaluator` | FasterAI `FastPathFinder + Snapshot` | Pure-compute speedup | Server-thread snapshot capture | Output equality |
| --- | --- | --- | --- | --- | --- |
| Cold JIT (first benchmark, 40 iters, cow) | 249.27 µs/path | 149.66 µs/path | **1.67×** | 15.6 µs (9 sections) | 40/40 identical |
| Warm JIT (after stress, 60 iters, zombie) | 47.12 µs/path | 40.34 µs/path | **1.17×** | 7.6 µs (9 sections) | 60/60 identical |

- Short paths on flat terrain show a **1.17–1.67×** pure-compute speedup (JIT state and terrain complexity matter; complex terrain hits the vanilla `EnumSet` allocation on every `getBlockPathType` call and should benefit more).
- Steady-state worker stats from the 396-zombie stress scene (verification disabled, A/B script):
  - `avgSnapshot = 20–27 µs` after warm-up (56 µs in a short cold-ish window), `avgCompute = 125–183 µs`, `avgSections = 40–41`; `maxCompute` occasionally 1–3.6 ms (JIT / large-search tail).
  - The main win of async pathfinding is not only the compute speedup: each 40–250 µs search moves to 4 worker threads, leaving only an 8–56 µs snapshot copy and result application on the server thread.
- Most requests are `autoApplied`; `consumedExact`/`consumedStale` confirm probe pickup; `superseded` is rare.

### 5.3 End-to-end MSPT (396 zombies chasing 24 Regeneration-V villagers; zombies re-spread before each phase)

> Note: the early stress scripts used `ActiveEffects Id:10b`, which in 1.20.1 is **Regeneration V**, not Resistance (Resistance's numeric Id is 11). The newer 48×48 stress test in section 5.4 uses real **Resistance V (Id 11, Amplifier 4)**.

Interleaved A/B (reset zombie spread, clear stats, warm up 5 s, 3 `/fasterai perf` samples per phase):

| Phase | Avg tick | p95 tick | Async requests in phase |
| --- | --- | --- | --- |
| Async ON #1 | 4.99 ms | 6.80 ms | 807 |
| Async OFF #1 | 5.55 ms | 7.43 ms | 0 (all vanilla sync) |
| Async ON #2 | 5.32 ms | 6.94 ms | 434 |
| Async OFF #2 | 5.73 ms | 7.32 ms | 0 |
| Async ON #3 | 4.92 ms | 6.93 ms | 491 |
| Async OFF #3 | 5.70 ms | 7.39 ms | 0 |

- Async ON averages **5.08 ms/tick**, OFF averages **5.66 ms/tick**: about **−0.58 ms/tick (~−10%)** in this scene; p95 drops from ~7.38 ms to ~6.89 ms.
- Other individual toggles (same script, two interleaved pairs):
  - **GoalSelector optimization**: ON 5.35 / 4.97 ms (avg 5.16), OFF 5.45 / 5.39 ms (avg 5.42). Positive direction (~5%) but close to run-to-run noise; pathfinding dominates this scene.
  - **LOS cache 2 vs 1**: ON 5.29 / 5.04 ms vs OFF 5.03 / 5.31 ms — **no significant difference**, hence default changed to 1 (off).
  - **Brain optimization**: with only 24 villagers its share is too small to isolate in MSPT; it deterministically removes one `ArrayList` allocation per Brain mob per tick. Use spark on villager/piglin-heavy scenes to evaluate.
- Caveat: single-machine superflat synthetic scene, no players online, dev JVM. Absolute numbers depend on terrain, mods, player count and JIT state; use `/fasterai toggle` for A/B on your own server.

### 5.4 48×48 high-density arena stress test (1000 zombies + 50 Resistance-V villagers, 16 threads; v1.0.0 data)

Full arena layout, ASCII map, methodology, per-trial data and raw logs: [`_test/stress_48x48_result.md`](_test/stress_48x48_result.md); reproduction scripts: `_test/arena_layout.py` + `_test/stress_48x48.py`.

- **World**: bedrock-only superflat (`y=-64`), structures disabled, natural spawning disabled (`doMobSpawning=false`, `spawn-monsters/animals=false`, `spawn-npcs=true`). Inner 48×48 (x,z=0..47) bounded by a 10-high stone-brick wall. Base grass floor at `y=-63`; four plains-like hill/terrace complexes 1–3 blocks high, a 2×15 trench exposing bedrock, a 5×5 shallow pond, 5 oak-fence lines, 4 two-high cobblestone wall stubs and 4 2×2×3 stone-brick pillars; 2182 free spawn cells.
- **Mobs**: 1000 zombies + 50 villagers with **Resistance V** (`Id:11b, Amplifier:4b`; verified via `data get` as `minecraft:resistance`), placed on free cells with a deterministic seed (villagers at least 6 blocks apart; 377 zombies and 12 villagers start on raised terrain); `maxEntityCramming=0`.
- **Config**: `asyncPathfinding.threads = 16`; ON = all optimizations on + 16 threads; OFF = `async=false, goal=false, brain=false, los=1` (all vanilla). Each trial respawns all 1050 mobs, warms up 160 game ticks, then takes 6 samples 2.5 s apart (100-tick rolling window); three interleaved pairs (plus one unmeasured OFF warm-up).

| Pair | Config | Avg MSPT | p50 | p95 | Worst tick | Real TPS |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | **ON 16 threads** | **16.88 ms** | 16.39 ms | 19.04 ms | 21.93 ms | 20.00 |
| 1 | OFF | 25.37 ms | 24.69 ms | 33.34 ms | 38.17 ms | 20.00 |
| 2 | **ON 16 threads** | **16.47 ms** | 16.21 ms | 19.20 ms | 24.16 ms | 20.05 |
| 2 | OFF | 23.09 ms | 22.25 ms | 28.41 ms | 37.78 ms | 19.97 |
| 3 | **ON 16 threads** | **15.90 ms** | 15.66 ms | 18.19 ms | 19.88 ms | 19.98 |
| 3 | OFF | 23.18 ms | 23.30 ms | 29.75 ms | 39.54 ms | 19.97 |
| Mean | **ON 16 threads** | **16.42 ms** | 16.09 ms | **18.81 ms** | 21.99 ms | 20.01 |
| Mean | **OFF** | **23.88 ms** | 23.41 ms | **30.50 ms** | 38.50 ms | 19.98 |

- **Gap**: average tick −7.46 ms (−31.2%), p95 −11.69 ms (−38.3%), OFF/ON average-tick speedup **1.45×**; worst single tick 39.54 ms → 24.16 ms. Both hold 20 TPS; ON increases headroom under the 50 ms budget from ~26.1 ms to ~33.6 ms.
- **Stability**: every trial starts and ends with 1000 zombies / 50 villagers; ON trials report `workerErrors=0`, `null=0`, `poolThreads=16`, and ~750 async requests/s (17,994 / 17,597 / 18,581 submissions per ~23.5–24 s trial). The 50 Brain villagers account for all synchronous fallbacks (`brainMob` 463–504 per trial); every other fallback counter is 0.
- **Async timing**: `avgSnapshot = 12.8–13.4 µs`, `avgCompute = 81.0–93.7 µs`, `avgSections = 40.3–40.8`; occasional `maxCompute` 4.1–8.6 ms (first-call/GC tail).

### 5.5 Same-arena comparison with Radium and Where's My Brain (48×48, standalone production server; v1.0.0 data)

Full data, jar versions/hashes and mechanism notes: [`_test/prod_matrix_result.md`](_test/prod_matrix_result.md). This round ran a **standalone production Forge 1.20.1-47.3.0 server** with the built `fasterai-1.0.0.jar` plus Radium Reforged `0.12.3+git.e2cf570`, WMB `1.2-SNAPSHOT` + Architectury `9.2.14+forge`, also validating the production jar.

**Paired within-JVM A/B (260-tick warm-up, 5 samples)**:

| Session | Config | Avg MSPT | p95 | Result |
| --- | --- | ---: | ---: | --- |
| FasterAI only | OFF (vanilla) | 29.22 ms | 36.53 ms | — |
| FasterAI only | **ON 16T** | **18.28 ms** | **20.85 ms** | **−10.94 ms (−37.4%), 1.60×**; ~20k async requests/trial, `workerErrors=0` |
| FasterAI + Radium | Radium only | 13.13 ms | 15.72 ms | fast in this session, but cross-launch variance is large (22.97–33.37 ms in other runs) |
| FasterAI + Radium | **Radium + FasterAI** | **12.76 ms** | **15.04 ms** | only −0.37 ms more (−2.8%); compatible, no errors |

**Warmed cross matrix (260–300 ticks warm-up, representative values)**:

| Config | Avg MSPT | p95 | Notes |
| --- | ---: | ---: | --- |
| Vanilla (FA OFF) | 24.5–25.7 ms | 32.5–32.8 | other runs 23.6–29.5; a 36.9 ms run2 outlier (host contention) excluded |
| FasterAI 16T | 17.9–20.0 ms | 20.8–38.3 | paired 18.0–18.5; dev server 16.4–16.9 |
| Radium 0.12.3 | 12.8–33.4 ms | 14.7–70.1 | huge cross-launch variance; pure Radium without FasterAI mixins also hit 31.56 ms |
| WMB default | 28.1–30.0 ms | 62.6–74.1 | three consistent runs; low p50 20–24 but 8-tick synchronized bursts |
| WMB fair (DAB+regionalTPS off) | 25.9–36.3 ms | 36.3–66.5 | no gain alone |
| Radium + WMB default | 8.4–9.3 ms* | 14.8–16.3 | *two well-warmed runs; earlier 18.4–20.5 |
| FasterAI + Radium | 11.5–13.0 ms | 12.7–15.4 | best stable cadence-preserving combo |
| FasterAI + WMB default | 12.46 ms* | 22.34 | *warmed; WMB cut async requests 22.8k → 5.3k (−77%) |
| FasterAI + WMB fair | 18.0–19.6 ms | 21.6–23.1 | same as FasterAI alone; compatible, no extra gain |
| **ALL3 (FasterAI + Radium + WMB default)** | **7.8–8.0 ms*** | **14.3–14.5** | *warmed 7.99/7.76; run1 (160-tick warmup) 12.19; lowest overall |

- **WMB default is a "do less" optimization**: with no players online, DAB puts all 1000 zombies in the `distant` bucket (×8), and spawning them all in one tick aligns their 8-tick counters into synchronized AI bursts. That is why WMB alone has a lower median but worse average/p95 here (reproduced with pure WMB, no FasterAI mixins). On a real server, mobs within 32 blocks of a player use the `near` multiplier (×1) and spawn phases are staggered, so this artificial result does not generalize.
- **ALL3's 7.8–8.0 ms combines three effects** (WMB AI throttling + Radium optimizations + FasterAI 16-thread offload). FasterAI + Radium keeps vanilla AI cadence and still reaches 11.5–13.0 ms (~2× faster than vanilla, ~35% faster than FasterAI alone).
- All runs kept 1000 zombies / 50 villagers alive; FasterAI-enabled variants had `workerErrors=0`, `null=0`, ~20 TPS. GC pauses were small (~0.3–0.4 s per ~40 s, max single 15–55 ms) and not the source of the 60–120 ms spikes.
- Single machine, synthetic no-player arena; test other Radium/WMB forks and real modpacks with `/fasterai toggle` + `/fasterai perf`.

### 5.6 Brain optimizations with spark (FasterAI + spark only, standalone production server)

Full notes, profile comparison tables, per-toggle A/B and verification details: [`_test/spark_brain_result.md`](_test/spark_brain_result.md) (Chinese); representative `.sparkprofile` files are in `_test/spark_profiles/`.

- **Setup**: standalone Forge 1.20.1-47.3.0 production server with only `fasterai-1.1.0.jar` + `spark-1.10.53-forge.jar`; spark's built-in Java engine (`--interval 5 --thread *`, ~36 s; async-profiler is unavailable on Windows); 1000 villagers (calm), 1000 villagers + 50 zombies (hostile), and 1000 zombies + 50 villagers (original 48×48 arena); `threads=16`.
- **Hotspot changes (hostile, server-thread shares from spark)**:
  - Old build (old BrainMixin only): `SynchedEntityData` read-lock lock+unlock **10.94%**, Guava `Iterators$1.hasNext` **7.16%**, `PoiManager.lambda$getInChunk$5` self **6.78%** (`AcquirePoi` incl 13.24%), `WalkNodeEvaluator` incl 24.22% (`MoveToTargetSink` incl 53.17%).
  - After Brain algorithm / entity lookup / entity data optimizations: lock and Guava wrapper hotspots disappear, `PoiManager` incl drops to **0.28%**, `AcquirePoi` to **0.85%**; the main remaining cost is `MoveToTargetSink` synchronous pathfinding (`WalkNodeEvaluator` 30.45%, `PathNavigation` 32.50%).
  - After adding Brain `MoveToTargetSink` async pathfinding and `maxRadius=64`: `WalkNodeEvaluator` drops to **0.78%**, `PathNavigation` 3.89%, `MoveToTargetSink` 7.25% (mostly `AsyncPathManager` 3.86% + `PathSnapshot.capture` 2.15%); the largest active self hotspot is now `EntitySection.getEntitiesFast` 11.79% (real cost of entity collision/push AABB scanning in a 1000-mob crowd once the wrapper iterators are gone).
- **Same-JVM toggle A/B (final build, hostile, 2 runs × 9 s, `/fasterai perf` rolling average)**:

| Mode | Avg MSPT (2 runs) | vs all-on | Notes |
| --- | ---: | ---: | --- |
| All on (ON) | **35.98 ms** (36.11 / 35.85) | — | TPS≈20, `submitted≈5700/9 s`, `workerErrors=0` |
| `brainMoveTo=false` | 50.92 ms (49.08 / 52.77) | **+41.5%** | villagers' MTT returns to sync pathfinding (`brainMob≈5400`) |
| `brain=false` | 47.41 ms (49.07 / 45.76) | **+31.8%** | disables flattened cache / memory tracking / sensor sort / POI mask cache |
| `lookup=false` | 38.00 ms (37.19 / 38.81) | +5.6% | disables fast `EntitySection` iteration |
| `data=false` | 37.44 ms (35.38 / 39.49) | +4.1% | disables lock-free `SynchedEntityData` reads |

- **Calm (1000 villagers)**: final spark profile has no POI/lock/Guava-iterator hotspots; active hotspots are `EntitySection.getEntitiesFast` 12.38%, Brain `startEach` handler 5.99%, `BlockCollisions` 5.51%, `EntityDistanceSorter.mergeSort` 5.06%, `getEntitiesTypedFast` 4.14%, `tickEach` 3.26%; `PoiManager` incl is only 0.51%. Same-instance A/B: `brain=false` +15.0%, `lookup=false` +7.6%; `brainMoveTo=false` is neutral within noise (few villager path requests here). During capture: avg≈30.9 ms, p50≈29.8 ms, TPS=20.0.
- **Original 48×48 (1000 zombies + 50 villagers)**: final-build same-session A/B, `async=true` ~27.5–31.3 ms vs `async=false` 40.71 ms (~−28%), TPS≈20; spark shows ~64% idle `Unsafe.park` on the server thread, with active hotspots `EntitySection.getEntitiesFast` 6.17%, `BlockCollisions` 3.47%, `Level.getChunk` 2.97%, `PathSnapshot.capture` 1.38%.
- **Correctness & stability**: final hostile build `/fasterai verify 300` → `checked=288, mismatches=0` (including villager `MoveToTargetSink` async paths); POI functional test: before placing a composter the 5 test villagers had no job-site memory, after placing it all 5 acquired `potential_job_site [24,-62,24]` (verifies mask cache invalidation/discovery); every stress run kept stable mob counts, `workerErrors=0`, `null=0`, no Mixin/runtime errors.
- **Notes**: spark's built-in Java sampler and host load introduce noticeable variance (20%+ drift across time for the same scene); the toggle comparisons above were interleaved within one running instance. `Unsafe.park` on the server thread is idle waiting at the 20 TPS cap, not cost. `EntityDistanceSorter`, `BlockCollisions` and entity collision broadphase (`EntitySection` scans) are the main remaining hotspots.

### 5.7 Second optimization round (package renamed to `com.lisheng.fasterentity`)

On top of 5.6 the Java package/group was renamed to `com.lisheng.fasterentity` (`src/main/java/com/lisheng/fasterentity`, mixin `package` updated; modId/command `/fasterai` unchanged). New/strengthened optimizations:

- `BrainMixin`: per-activity group-index map for `startEachNonRunningBehavior` (active groups only; multiple active activities merged in vanilla group-index order).
- `EntityDistanceSorter`: insertion-sorted runs + bottom-up iterative merge with ping-pong arrays.
- `EntitySectionMixin`: skip the redundant `tryCast` for `EntityTypeTest.forClass(...)` (the cached list is already filtered by base class).
- `BlockCollisionsMixin` (`ai.fastBlockCollisions`, toggle `collision`): early air/empty-shape skips; cached `LevelChunkSection[]` direct reads for `LevelChunk` getters instead of per-block `LevelChunk.getBlockState`.
- `ServerEntityMixin` (`ai.fastUnobservedTracking`, toggle `tracking`): skip `sendChanges` packet building when no player is tracking the entity (never for `ServerPlayer`; `trackedDataValues` refreshed before the first observer is added).

**Spark hotspots (hostile 1000 villagers + 50 zombies, server-thread self/incl)**:

| Hotspot | 5.6 final profile (`03_final_hostile`) | Round-2 profile (`07_round2_hostile`) |
| --- | ---: | ---: |
| `ServerEntity.sendDirtyEntityData` + `sendChanges` | 4.11% + 1.81% (~2385 ms) | **0% (not in top list)** |
| `EntityDistanceSorter` self | `mergeSort` 3.74% (1505 ms) | `sortByDistanceSquared` 2.39% + `insertionSort` 0.84% (1310 ms); calm: 5.06% → 1.99% |
| `LevelChunk.getBlockState` from BlockCollisions | included in `BlockCollisions` self | gone after direct `LevelChunkSection` reads |
| `EntitySection` queries | AABB 11.79% + typed 3.58% self | AABB 6.64% + inlined lambda 2.07% + typed 4.45% (~13% total, AABB path −25–30%) |
| `Brain.startEachNonRunningBehavior` handler | 5.42% (2180 ms) | 6.13% (2485 ms; remaining cost is iterating active groups' `getStatus/tryStart`, cross-profile host drift) |
| `BlockCollisions` handler | 4.24% (1705 ms) | 6.75% (2740 ms; attribution/host drift large, see same-instance A/B) |

**Same-instance toggle A/B (host noise is significant; interleaved in one running server)**:

- Hostile (1000 villagers + 50 zombies, 9 s × 2): `tracking=true` **38.78 ms** vs `tracking=false` **46.33 ms** (~−16%); `collision=true` 38.83 ms vs `collision=false` 39.75 ms (~−2.3%); `brain=false` ~59.1 ms.
- Calm (1000 villagers, 9 s × 2): all-on 43.99 ms; `lookup=false` 47.13 ms (+7.1%); `collision=false` 46.35 ms (+5.4%); `brain=false` 69.30 ms (+57.5%); `tracking=false` 42.13 ms (noise; ServerEntity share is small here).
- Original 48×48 (1000 zombies + 50 villagers): all-on ~28–31 ms (TPS 20.0, `workerErrors=0`); `tracking` within noise.

**Correctness/stability**:

- Final hostile build `/fasterai verify 300` → `checked=298, mismatches=0`, `workerErrors=0`, `null=0`, `brainMob=0`, `radius=0`; stable 1000 villagers + 50 zombies.
- POI functional test (all-on vs `brain=false`): after placing a composter at (24,-62,36), 1 of 5 test villagers claims the job site (`potential_job_site`/`job_site`, then becomes a Farmer); a composter has limited tickets so the rest keep retrying, matching vanilla (the 5.6 note claiming all 5 acquired it was wrong — repeated `limit=1` queries returned the same villager).
- No mixin injection failures/runtime exceptions in logs; spark profiles were captured with `--interval 5 --thread *` for ~36 s. `Unsafe.park` is idle waiting at the 20 TPS cap.

### 5.8 Entity broadphase validation & measurements

Implementation: see 2.4; new `ai.fastEntityBroadphase` (runtime toggle `broadphase`) plus diagnostic property `-Dfasterai.bpVerify=true`.

**Correctness verification (`-Dfasterai.bpVerify=true`)**: across hostile (1000 villagers + 50 zombies), calm (1000 villagers) and the original 48×48 zombie arena (~50 s total), every indexed query was compared against the original `allInstances` list-order result (entity set, count and order): logs reported **>2,800,000 checks, 0 mismatches** (no "宽相索引校验不一致" entries).

**Same-instance toggle A/B (9 s × 2, interleaved; host noise is significant)**:

| Scene | `broadphase=true` | `broadphase=false` | Change |
| --- | ---: | ---: | ---: |
| Hostile 1000 villagers + 50 zombies | **39.86 ms** (41.35 / 38.37) | 42.53 ms (43.15 / 41.92) | **−6.3%** |
| Calm 1000 villagers | **41.57 ms** (42.89 / 40.25) | 46.66 ms (53.21 / 40.11) | **−10.9%** |
| Original 48×48 1000 zombies + 50 villagers | **29.86 ms** (33.18 / 26.53) | 33.30 ms (33.11 / 33.49) | **−10.3%** |

All runs: `workerErrors=0`, stable entity counts.

**Spark hotspot comparison (hostile, server thread)**: `10_broadphase_hostile.sparkprofile` (13:22:22, broadphase on) vs `07_round2_hostile.sparkprofile` (broadphase off):

- `EntitySection` AABB small-range queries (collision/push): `getEntitiesFast` 6.64% (2695 ms) + inlined lambda 2.07% (840 ms) ≈ 3535 ms → **1995 ms** after broadphase (`tryQueryIndexed` incl 1365 ms, self 890 ms; handler 635 ms), about **−44%**;
- total `EntitySection` incl drops from ~13.2% to **10.17%** (4095 ms); large sensor queries still use list-order scan (typed path ~4.64%, for order/low overhead);
- `Level.getEntities` matched-entity consumer lambda 4.28% (1725 ms; predicate/list add for truly intersecting neighbours, which broadphase cannot remove), `BlockCollisions` 5.97%, `LevelReader.getChunk` 4.91% and Brain `startEach` 5.39% are now the main remaining hotspots;
- index maintenance (`setBoundingBox` TAIL → `indexUpdate`) is not in the top self list; `EntityBroadphase.scratch()` ThreadLocal access costs ~0.45% (180 ms).

### 5.9 Third optimization round (BlockCollisions rewrite, fluid scan skip, radix sort)

Implemented in 2.3 / 2.4:

- `EntityDistanceSorter`: stable LSD radix sort (8-bit passes, skips identical bytes; insertion sort for n ≤ 64, vanilla sort for n ≤ 16). Microbenchmark (n=1000 random distances): radix **12.7 µs** vs previous merge **112.7 µs** (~8.9×).
- `BlockCollisionsMixin`: explicit incremental x/y/z loop instead of `Cursor3D` div/mod; jumps whole chunks for air/missing sections; caches current `LevelChunkSection` per y; uses `Cursor3DAccessor` to move the vanilla cursor to `end` on exhaustion so vanilla `computeNext` returns `endOfData()`.
- `EntityMixin` + `LevelChunkSectionMixin` (`ai.fastFluidCheck`, toggle `fluid`): `LevelChunkSection` caches whether its palette may contain fluid (invalidated on `setBlockState`/network `read`); when all sections covered by the entity AABB have no fluid, `updateFluidHeightAndDoFluidPushing(Predicate)` returns immediately (equivalent to an empty loop), otherwise the full vanilla scan runs.

**Correctness checks**:

- Block collision functional test: armor stands dropped for 5 s onto flat ground / hill / trench / pond produced identical final coordinates with `collision=true` and `collision=false`: flat `[24.5,-62.0,36.5]`, hill `[9.5,-59.0,9.5]`, trench `[19.5,-63.0,20.5]`, pond `[23.5,-63.0,22.5]`.
- Fluid fast path: pond sections have `maybeHas(fluid) == true` and fall back to vanilla; stress runs showed no entities stuck/passing through water or blocks.
- Final hostile build `/fasterai verify 200` → `checked=200, mismatches=0`, `workerErrors=0`, `null=0`, `brainMob=0`, stable 1000 villagers + 50 zombies; no mixin/runtime errors.

**Spark hotspot comparison (normalized to ms per second of server-thread samples, hostile)**:

| Hotspot | Previous `07_round2_hostile` (~40.6 s) | Round-4 `11_round4_hostile` (~34.3 s) | Normalized change |
| --- | ---: | ---: | ---: |
| `updateFluidHeightAndDoFluidPushing` incl | 1560 ms / 40.6 s = 38.4 ms/s | 880 ms / 34.3 s = 25.6 ms/s | **−33%** |
| `EntityDistanceSorter` incl | 1345 ms / 40.6 s = 33.1 ms/s | 835 ms / 34.3 s = 24.3 ms/s | **−27%** (single-sort microbench 8.9×) |
| `BlockCollisions` incl | 3385 ms / 40.6 s = 83.4 ms/s | 2555 ms / 34.3 s = 74.4 ms/s | **−11%** |
| `EntitySection` incl | 5340 ms / 40.6 s = 131.5 ms/s | 3595 ms / 34.3 s = 104.7 ms/s | **−20%** (broadphase + this round) |

- Main active hotspots in the round-4 hostile profile: Brain `startEach` handler 6.50% (2230 ms), `BlockCollisions` handler 5.20% (1785 ms), `Level.lambda$getEntities$2` 4.49% (1540 ms; matched-entity predicate/list add for typed queries), `EntitySection.fasterai$tryQueryIndexed` 4.21% (1445 ms), `LevelReader.getChunk` 3.98% (1365 ms; `Entity.move`/`getOnPos` block lookups), `ChunkMap.processUnloads` 3.66%, `ChunkMap.tick` 3.00%, `PureMemory.tryTrigger` 2.83%, `tickEachRunningBehavior` 2.80%, `EntityDistanceSorter.radixSort` 1.81%.
- Same-instance toggle A/B is dominated by host noise (9 s × 2): hostile all-on 35.19 ms vs `collision=false` 39.54 ms vs `fluid=false` 45.95 ms; calm all-on 39.67 ms vs `collision=false` 38.02 ms vs `fluid=false` 32.95 ms (the calm ordering contradicts the normalized profile, so profile ms/s and the microbenchmark are the more reliable evidence here). `workerErrors=0`, entity counts always stable.
- Representative profiles: `11_round4_hostile.sparkprofile` (13:51:10), `12_round4_calm.sparkprofile` (13:47:51); raw/mapped text `raw_round4_hostile.txt` / `mapped_round4_hostile.txt`.

### 5.10 Fourth optimization round (Brain bitmap/maps, secondary POI sensor, ChunkMap tracking, ladder cache)

Implemented:

- `BrainMixin`: running-behaviour bitmap (`long[]` ticked in ascending `allBehaviors` order; set on successful `tryStart`, cleared after `tickOrStop` stops a behaviour, on `stopAll`, and rebuilt from current status on cache rebuild); `Brain` construction replaces `memories` with `IdentityHashMap` (singleton keys, same semantics).
- `SecondaryPoiSensorMixin`: when `secondaryPoi()` is empty (jobless villagers), directly `eraseMemory(SECONDARY_JOB_SITE)` instead of 405 `getBlockState` lookups.
- `ChunkMapMixin` + `ChunkMapAccessor` + `TrackedEntityMixin`: rewritten `ChunkMap.tick` tracking loop — coordinate comparison against `lastSectionPos` (allocating `SectionPos`/updating players only on section change), `ChunkPos.asLong` without `ChunkPos` allocation, 8-slot per-tick `inEntityTickingRange` cache.
- `LivingEntityMixin` (`ai.fastLadderCheck`, toggle `ladder`): per-tick `onClimbable()` cache (since round 9 keyed by tickCount + blockPosition reference + AABB reference); cache hits restore `lastClimbablePos` when a ladder is present (same side effect), spectators use vanilla.

**Correctness**:

- `-Dfasterai.brainVerify=true` (bitmap vs full scan every tick): hostile + calm + original 48×48 for ~40 s → **>600,000 checks, 0 mismatches** (`grep 'Brain 运行位图校验不一致'` = 0 lines).
- Final hostile build `/fasterai verify 100` → `checked=100, mismatches=0`, `workerErrors=0`, `null=0`, `brainMob=0`, stable 1000 villagers + 50 zombies; no mixin/runtime errors.

**Spark comparison (hostile, `11_round4_hostile` → `13_round5_hostile`, normalized to ms/s)**:

| Hotspot | Previous `11_round4_hostile` (~34.3 s) | Round-5 `13_round5_hostile` (~34.3 s) | Change |
| --- | ---: | ---: | ---: |
| `SecondaryPoiSensor` incl | 415 ms (1.21%) | **0 (gone from profile)** | 405-cell scan per jobless villager eliminated |
| `SetN.probe` (CLIMBABLE tag lookup) | 815 ms | **325 ms** | **−60%** |
| `LivingEntity.onClimbable` incl | 970 ms | **315 ms** | **−67%** |
| `DistanceManager.inEntityTickingRange` | 940 ms (intermediate r5) / 885 ms | **not in top 24** | 8-slot per-tick cache + allocation-free loop |
| `LevelReader.getChunk` self | 1270 ms | **155 ms** | fewer sensor/ladder/tracking lookups |
| `EntityDistanceSorter` incl | 830 ms | 800 ms | flat (radix already active) |
| `BlockCollisions` incl | 2790 ms | 2810 ms | flat |

- Main active hotspots in round-5 profile: Brain `startEach` handler 6.33% (2170 ms), `BlockCollisions` handler 6.21% (2130 ms), `EntitySection` typed 4.54% (1555 ms), `PureMemory.tryTrigger` 3.30% (1130 ms), `Level.getBlockState` 3.02% (1035 ms), `ChunkMap.tick` 2.95% (1010 ms), `ServerChunkCache.tickChunks` 2.14%, `EntityDistanceSorter.radixSort` 1.71%.
- Same-instance toggle A/B (`ladder`, 9 s × 2) is dominated by host noise: ON 37.97/38.08 ms vs OFF 35.00/37.21 ms (opposite direction to the profile drop in `onClimbable`/`SetN`); profile ms/s is the more reliable evidence.
- Representative profile: `13_round5_hostile.sparkprofile` (14:09:56); raw/mapped text `raw_round5_hostile.txt` / `mapped_round5_hostile.txt`.

### 5.11 Fifth optimization round (behaviour memory-condition cache, tracking call skip)

Implemented:

- `BehaviorMixin` + `BrainMixin` memory version: `Brain` keeps `fasterai$memoryVersion`, incremented on `setMemoryInternal` TAIL, `clearMemories` TAIL and expiry erasure in `forgetOutdatedMemories` (exposed through `BrainDuck#fasterai$getMemoryVersion()`). `Behavior#hasRequiredMemories` HEAD returns the cached boolean when the same entity + memory version is seen, otherwise runs vanilla and records the result at RETURN. The cache depends only on `entryCondition` (immutable after construction) and `checkMemory` (presence/registration state), so a monotonic version is sufficient for invalidation.
- `ChunkMapMixin` + `TrackedEntityMixin` + `ServerEntityMixin`: before calling `sendChanges()` the tracking loop asks `TrackedEntityDuck#fasterai$shouldSendChanges()` (delegating to `ServerEntityDuck#fasterai$shouldSync()`: observers > 0 or a `ServerPlayer`) and skips the call when there is no observer; the `inEntityTickingRange` cache was widened from 8 to 16 slots.

**Correctness**:

- `-Dfasterai.behaviorVerify=true` (recompute the vanilla condition on every cache hit and compare): hostile + calm + original 48×48 for ~40 s → **>2,000,000 checks, 0 mismatches** (`grep '行为记忆条件缓存校验不一致'` = 0 lines).
- Final hostile build `/fasterai verify 100` → `checked=99, mismatches=0` (1 superseded), `workerErrors=0`, `null=0`, `brainMob=0`, stable 1000 villagers + 50 zombies; no mixin/runtime errors.

**Spark comparison (hostile, `13_round5_hostile` → `14_round6_hostile`, both ~34.3 s)**:

| Hotspot | Round-5 | Round-6 | Change |
| --- | ---: | ---: | ---: |
| `Behavior.hasRequiredMemories` self | 320 ms (0.93%) | **not in top 24 (no samples)** | condition cache active |
| `ChunkMap$TrackedEntity.fasterai$sendChanges` self | 380 ms (1.11%) | **not in top 24 (no samples)** | call skipped without observers |
| Brain `startEach` handler self | 2170 ms | **1990 ms** | **−8.3%** |
| `PureMemory.tryTrigger` self | 1130 ms | 1110 ms | flat (core trigger logic) |
| `ChunkMap.tick` self | 1010 ms | 1100 ms | within noise (still visits all tracked entities) |

- Active hotspots in the round-6 profile: `BlockCollisions` handler 6.06% (2080 ms), Brain `startEach` handler 5.80% (1990 ms), `EntitySection` typed 4.97% (1705 ms), `EntitySection.fasterai$tryQueryIndexed` 4.11% (1410 ms), `LevelReader.getChunk` 3.78% (1295 ms), `PureMemory.tryTrigger` 3.24% (1110 ms), `ChunkMap.tick` 3.21% (1100 ms), `ServerChunkCache.tickChunks` 1.72%, `AsyncPathManager.tryCreatePath` 1.66%, `PathNavigationRegion.<init>` 1.36%, `Level.getChunkForCollisions` 1.30%, `EntityDistanceSorter.radixSort` 1.27%.
- Representative profile: `_test/spark_profiles/14_round6_hostile.sparkprofile` (14:18:40); raw/mapped text `raw_round6_hostile.txt` / `mapped_round6_hostile.txt`.

### 5.12 Sixth optimization round (FULL-chunk per-tick cache, entity block-state per-tick cache)

Implemented:

- `ServerChunkCacheMixin` (`ai.fastChunkLookup`, toggle `chunk`): per-`gameTime` `Long2ObjectOpenHashMap<ChunkAccess>` cache on `ServerChunkCache.getChunk(int,int,ChunkStatus,boolean)` for main-thread `ChunkStatus.FULL` non-null results; cleared whenever `gameTime` changes.
- `EntityMixin` (`ai.fastEntityBlockCache`, toggle `blockcache`): single-entry per-tick `BlockPos -> BlockState` cache for `getOnPos(float)` / `getBlockStateOnLegacy` / `getBlockStateOn`, invalidated when `tickCount` changes.
- `ChunkMapMixin`: 16-slot ticking-range cache slot hash changed to `(sx * 5 + sz) & 15` so small-coordinate chunks do not collide in the few `x ^ z` slots.

**Verification & results**:

- Final hostile build `/fasterai verify 100` → `checked=100, mismatches=0`, `workerErrors=0`, `null=0`, `brainMob=0`, stable 1000 villagers + 50 zombies; no mixin/runtime errors.
- Spark comparison (hostile, `14_round6_hostile` → `15_round7_hostile`, both ~34.2 s):
  - `ServerChunkCache.getChunkFutureMainThread`: 380 ms (1.11%) → **not in top 24 (no samples)**;
  - `Level.getChunkForCollisions`: 445 ms (1.30%) → **not in top 24 (no samples)**;
  - `PathNavigationRegion.<init>`: 465 ms → **330 ms (−29%)**;
  - `LevelReader.getChunk` self: 1295 ms → **1180 ms (−8.9%)**;
  - `Level.getBlockState` self ~825 ms (2.41%); `Long2ObjectOpenHashMap.get` 355 → 300 ms.
- Active hotspots in the round-7 profile: `EntitySection` typed 5.75% (1965 ms), Brain `startEach` 5.64% (1930 ms), `BlockCollisions` handler 5.62% (1920 ms), `Level.getChunk` 4.72% (1615 ms incl. the cache-hit path), `ChunkMap.tick` 3.63% (1240 ms), `PureMemory.tryTrigger` 3.61% (1235 ms), `EntitySection.fasterai$tryQueryIndexed` 3.38% (1155 ms), `ServerChunkCache.tickChunks` 2.14%, `EntityDistanceSorter.radixSort` 1.40%, `LivingEntity.onClimbable` 1.13%.
- Same-instance `chunk` toggle A/B (9 s × 2) is host-noise dominated: ON 35.17/39.14 ms vs OFF 33.53/38.18 ms; rely on the profile drop of chunk-query hotspots.
- Representative profile: `_test/spark_profiles/15_round7_hostile.sparkprofile` (14:37:17); raw/mapped text `raw_round7_hostile.txt` / `mapped_round7_hostile.txt`.

### 5.13 v1.1.0 full OFF/ON paired test (end-to-end)

The full same-JVM OFF/ON pairing in 5.5 used v1.0.0; this supplements it with the final `fasterai-1.1.0.jar` on the standalone Forge production server (`mods/` = fasterai only). `OFF` disables all 13 optimization flags (`async/brainMoveTo/goal/brain/data/lookup/broadphase/chunk/blockcache/collision/fluid/ladder/tracking`, `los=1`); `ON` = `resetflags` (config all on, `threads=16`, `maxRadius=64`). Each scenario starts with discarded OFF/ON warm-ups (260 ticks), then 3 pairs in ABBA order `OFF_1, ON_1, ON_2, OFF_2, OFF_3, ON_3`; each trial samples 5 × 2.5 s after a 260-tick warm-up (100-tick rolling window). Both scenarios ran with no players online; all 1050 mobs survived every trial, `workerErrors=0`, `null=0`, `brainMob=0`, and all 13 flag states were checked every trial.

| Scenario | ON trials (ms) | OFF trials (ms) | Mean OFF→ON | Reduction | Speedup | p95 OFF→ON |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| ALL: 1000 zombies + 50 Resistance-V villagers (`stress:spawn_all`, same as 5.4/5.5) | 11.19 / 11.78 / 10.94 (mean 11.30) | 31.55 / 24.88 / 22.78 (mean 26.40) | 26.40 → **11.30 ms** | **−15.10 ms (−57.2%)** | **2.34×** | 37.76 → **12.89 ms (−65.9%)** |
| BRAIN: 1000 Resistance-V villagers + 50 zombies (`stress:spawn_brain`) | 18.42 / 21.59 / 44.01 (mean 28.01) | 52.58 / 66.95 / 82.25 (mean 67.26) | 67.26 → **28.01 ms** | **−39.25 ms (−58.4%)** | **2.40×** | 101.29 → **47.85 ms (−52.8%)** |

- Per-pair reductions: ALL −64.5% / −52.7% / −52.0% (pair mean −56.4%); BRAIN −65.0% / −67.8% / −46.5% (pair mean −59.7%); all 6 pairs show large drops.
- Real TPS in BRAIN: OFF 19.22 / 15.14 / 11.40, ON 20.00 / 19.97 / 19.91 (pair 3 was hit hardest by host contention, yet ON still held ~20 TPS). In ALL both modes held ~20 TPS and ON cut the average tick to ~11 ms (about 39 ms of headroom under the 50 ms budget).
- Async stats: ALL ON ~20.7k requests/trial (`avgSnapshot=12.9 µs`, `avgCompute=87–97 µs`, `avgSections≈41`); BRAIN ON ~15.3–15.8k requests/trial (`avgSnapshot=22–44 µs`, `avgCompute=430–974 µs`, `avgSections≈62.5`).
- Compared with the 5.5 v1.0.0 pairing (OFF 29.22 → ON 18.28 ms, −37.4%, 1.60×): v1.1.0's ON mean of 11.30 ms in the original arena is ~38% below v1.0.0's 18.28 ms (different sessions/host load; indicative only), and the OFF→ON reduction widened to −57.2% (2.34×).
- Noise & caveats: host noise is visible (the first un-preheated 2-pair run fluctuated heavily and is archived as `_test/paired_v110_run1_*`; in the final run `ALL_OFF_1` is high and BRAIN pair 3 saw the heaviest contention). OFF disables every functional flag, but EntitySection broadphase-index maintenance (`add/remove/setBoundingBox` bookkeeping) still runs while all fast query paths are disabled, a tiny bias in favour of ON.
- Records: `_test/paired_v110_result.txt`, `_test/paired_v110_results.jsonl`, `_test/paired_v110_console.log`; scripts `_test/setup_prod_v110.py` (recreates the production server + datapack) and `_test/paired_v110.py`.

### 5.14 Modpack scenario: shengdi sect vs huizai tide (with large-AABB compatibility fix)

> Note: this section was measured before async flying support (`submitted=0`); 5.15 re-measured the scene after adding `FlyNodeEvaluator` async (ON 4.30 ms vs OFF 11.75 ms).

Built the scenario on a standalone Forge 1.20.1-47.4.23 server from the `The Immortal Path Of Yvanchu 1.20.1-1.0pre` modpack (89 server-safe mods + ExFakePlayer) in a bedrock-only superflat world: `/zongmen spawn wild shengdi zhengdao Taixu` creates a 圣地 sect (two cultivators: master realm 41 / elder 39, hushan 60000), the 99×99 perimeter wall is removed, and the two NPCs (which `spawnWildSect` places inside the 3-layer plinth) are lifted onto the floor. `/huizai level set minecraft:overworld 7`; on the south side 256 `yvanchuhuizai:xiesui`, 64 `yvanchuhuizai:huiwang` and 2 `yvanchuhuizai:huizai_node` (`NodeLevel:7`; plain `/summon` defaults to level 3) are summoned. The cultivators fly out and fight; TPS stays ~20.

- **Critical fix — periodic multi-minute freeze caused by a large AABB query**: `yvanchuxiuzhen`'s `LingliOrbManager.scanAndClean` calls `level.getEntitiesOfClass(LingliOrbEntity.class, ±3e7 world box)` every 200 ticks (10 s). The original coordinate-cube loop in `EntitySectionStorageMixin.forEachAccessibleFast` froze the main thread for ~2.5–3 minutes per call (JFR during the freeze: ~93 samples/s all in `forEachAccessibleFast`; reproduced on an idle server ~10 s after startup). The fix iterates the loaded sections map, filters by the query range and sorts keys before visiting — exact vanilla order, O(loaded sections log n). After the fix idle RCON pings stay responsive and four full combat trials ran without freezes; ON spark profile no longer shows `LongAVLTreeSet.subSet`/`Subset.iterator` (3.10%+2.98% before), while OFF (vanilla) still has `subSet` 3.52% plus 150–250 ms periodic spikes. The fixed jar (151909 bytes, sha256 `fbe93f15...c9bf655`) was copied into the modpack's `mods/`.
- **Performance**: the fight has ~170 live mobs after fusion (xiesui 110–125, huiwang 50–56, 2 nodes, 2 cultivators) and `submitted=0` — level-7 xiesui/huiwang and the flying cultivators use `FlyNodeEvaluator`, outside the async pathfinder's current vanilla `WalkNodeEvaluator` scope. Same-fight alternating toggle (creative observer present so `yvanchupatch`'s distance-based AI throttle sees a nearby player): ON three phases mean **8.20 ms** (p95 18.05) vs OFF **8.01 ms** (p95 14.97), **+2.3% (parity within noise)**, both ~20 TPS; fight attrition dominates the phase trend. Per-trial fresh-world pairing varied heavily with host/fight randomness (ON 5.84/23.30, OFF 25.00/22.12; raw only).
- **Hotspots**: final ON spark profile: `LevelChunk.getFluidState` 9.65% (via `PathNavigationRegion.getFluidState`), `PathNavigationRegion.getFluidState` 3.41%, `FluidState.is` 2.47%, `FlyNodeEvaluator`/`WalkNodeEvaluator.checkNeighbourBlocks` etc. Supporting `FlyNodeEvaluator` in the async pathfinder is the natural next step for this kind of fight.
- Full steps, validation, profiles and scripts: [`_test/huizai_sect_result.md`](_test/huizai_sect_result.md); profiles in `_test/hy_profiles/`, mapped texts `mapped_hy_ON.txt` / `mapped_hy_ON_beforeLargePath.txt` / `mapped_hy_OFF_vanilla.txt`.

### 5.15 Flying pathfinding async support (FlyNodeEvaluator)

- **Implementation**: new `SnapshotPathEvaluator`; `SnapshotWalkEvaluator` and the new `SnapshotFlyEvaluator` share `FastPathFinder`; `MobPathProfile.flying` selects Walk vs Fly snapshot evaluator. `SnapshotFlyEvaluator` is a 1:1 port of vanilla 1.20.1 `FlyNodeEvaluator`: 26-neighbor order and `isOpen/hasMalus` gates, `findAcceptedNode` (WALKABLE gets +1 cost), Fly's dedicated block path type (below LAVA/DAMAGE_FIRE→DAMAGE_FIRE, DAMAGE_OTHER/COCOA/FENCE special cases, `checkNeighbourBlocks` for both WALKABLE and OPEN) and footprint aggregation (no UNPASSABLE_RAIL special case; OPEN rule without entityWidth<=1). `AsyncPathManager` accepts exact vanilla `FlyNodeEvaluator` + `PathFinder`; `PathNavigationMixin` clears `autoApplyNext/brainAsyncNext` in `isDone()` so auto-apply works for `FlyingPathNavigation.tick()` (which overrides `tick()` without `super.tick()`); `AiBench` supports flying mobs.
- **Correctness**: Parrot open-terrain `pathbench 40`: **40/40 node-identical**, pure compute 413.19 → 326.65 µs (1.26×). Parrot 39-command obstacle field (water/lava/fire/soul fire/fence/wall/doors/rails/trapdoor/cactus/berry/powder snow/dripstone/wither rose/honey/leaves/fence gate/slab/stairs/lily pad): `pathbench 60`: **60/60 node-identical**, pure compute 607.84 → 438.45 µs (1.39×), snapshot 518.6 µs (9 sections). Real-fight `verify 500` (~36 s): `submitted=2078`, `path=2077`, `null=0`, `workerErrors=0`, `nonVanilla=0`, **`checked=467, mismatches=0`** (33 requests superseded before verification); another 20 s run `submitted=1162` all completed, `verify 200` checked=196 mismatches=0.
- **Real-fight performance (same-fight alternating ON/OFF, creative observer, full run)**: ON **4.71 / 4.41 / 3.77 ms** (mean **4.30 ms**, p95 7.34) vs OFF **14.85 / 9.26 / 11.15 ms** (mean **11.75 ms**, p95 20.83): **−7.46 ms (−63.4%, 2.74×), p95 −64.8%**, TPS≈20; ON submitted 507/1098/626 flying async requests per phase (`pool=16`, `workerErrors=0`). First run archived: ON 5.53/4.44/5.08 (5.02) vs OFF 6.25/22.78/5.94 (11.66): −57.0%, 2.32×. Compared with 5.14 before Fly support (ON 8.20 vs OFF 8.01, `submitted=0`) this is the major win.
- **Spark (ON, 25 s, 1901 submissions)**: `LevelChunk.getFluidState` 9.65% → **0.36%**; `PathNavigationRegion.getFluidState` 3.41%, `FluidState.is` 2.47%, `FlyNodeEvaluator/WalkNodeEvaluator.checkNeighbourBlocks` all left the main-thread top list; idle `Unsafe.park` 68.08%; active self hotspots `ServerChunkCache.tickChunks` 2.66%, `Level.getChunk` 0.94%, `LivingEntity.isAlive` 0.92%, `BlockCollisions` 0.64%, `PathSnapshot.capture` 0.50%.
- **Artifacts**: final jar 158299 bytes (sha256 `6ec158be...22660`) installed in the modpack's `mods/`; profiles `_test/hy_profiles/{hy_ON,hy_ON_beforeFly,hy_OFF_vanilla}.sparkprofile`; details in `_test/huizai_sect_result.md` section 7.

### 5.16 Round 8 micro-optimizations: Goal flag cache and broadphase query/sort

- **Changes**: `GoalMixin` + `GoalFlagsDuck` cache a 4-bit Goal flag mask computed from `getFlags()` (invalidated in `setFlags`), so `GoalSelectorMixin` cleanup/update no longer calls `WrappedGoal.getFlags()` + four `EnumSet.contains` per goal per tick (105 ms / 0.42% wall in the hy profile). Broadphase buckets/oversized lists store `EntityBroadphaseState` with an `entity` back-reference; order restoration uses a hybrid sort (insertion ≤17, median-of-three quicksort above); `tryQueryIndexed` checks `indexedCount <= 8` first; `forEachAccessibleFast` adds an empty-map early return and a single-section direct lookup. An `AttributeMap.getInstance` fast path was tried and reverted (toggle A/B showed no provable gain and it added Mixin callback overhead).
- **Correctness**: `prod-test` server (1000 zombies + 50 Resistance-V villagers, 48×48 arena) with `-Dfasterai.bpVerify=true` for 30 s: >1,600,000 broadphase checks with 0 mismatches; async `submitted=23660, path=23206, workerErrors=0`; entity counts stable. Script: `_test/round8_verify.py`.
- **Spark (20 s, 1000 zombies + 50 villagers, 16 threads all on, `submitted=15864, path=15627, workerErrors=0`)**: `WrappedGoal.getFlags` left the hotspot list; GoalSelector tick 5.94% wall / 9.4% active is all actual goal logic (`canContinueToUse` / `canUse` / `tick` / `requiresUpdateEveryTick`); idle 36.77% (active ~12.6 s); active self hotspots `Level.getChunk` 5.39%, `ChunkMap.tick` 4.96%, `BlockCollisions.computeNext` 4.68%, `EntitySection.fasterai$tryQueryIndexed` 3.98%.
- **Noise note**: MSPT on the 1000-zombie server fluctuated 11–25 ms due to host contention, so no reliable end-to-end paired delta is claimed; evidence is the `bpVerify` run, async stats, stable entity counts and spark hotspot changes. The modpack shengdi scenario result remains 5.15 (ON 4.30 ms vs OFF 11.75 ms).
- **Artifacts**: `_test/round8_result.md`, `_test/round8_arena_ON.sparkprofile`, `_test/round8_arena_ON_analysis.txt`, `_test/round8_spark.py`, `_test/round8_verify.py`; final jar 160711 bytes (sha256 `a5901293...fe16d`) synced to the modpack `mods/` folder.

### 5.17 Round 9: onClimbable cache-hit path

- **Change** (`LivingEntityMixin`): the cache key changes from `tickCount + blockPosition coordinates + 6 floor/ceil bounding-box bounds` to `tickCount + blockPosition reference + AABB reference`. `AABB`'s six coordinate fields are `final` and `Entity.setBoundingBox` always replaces the reference; `BlockPos` is immutable and `Entity.blockPosition()` returns a cached field that is only replaced when crossing a block. A hit therefore needs only two reference comparisons — no 6 `Mth.floor/ceil` calls and no 9 int comparisons — and restoring `lastClimbablePos` uses the cached boolean instead of `Optional.isPresent()`. Semantics (spectators return false, misses call `ForgeHooks.isLivingOnLadder`, hits restore `lastClimbablePos`) are unchanged.
- **Measured** (1000 zombies + 50 Resistance-V villagers, 16 threads all on, 20 s spark profiles): before (`round8_arena_ON.sparkprofile`) `LivingEntity.onClimbable` self time **295 ms** (1.48% wall / 2.34% active); after (`round9_arena_ON.sparkprofile`) **225 ms** (1.13% wall / 1.84% active) — **−70 ms (−24% wall, −0.50 pp active)**; `submitted=16000, path=15736, workerErrors=0`, entity counts stable.
- **Artifacts**: `_test/round9_result.md`, `_test/round9_arena_ON.sparkprofile`, `_test/round9_arena_ON_analysis.txt`; script `_test/round8_spark.py` (accepts an output path); final jar 160219 bytes (sha256 `1e1828a7...93f2`) synced to the modpack `mods/` folder.

### 5.18 Round 10: finer tryQueryIndexed broadphase (2-block grid + lazy buckets + query micro-optimizations)

- **Profiling finding** (`-Dfasterai.bpStats=true`, 1000 zombies + 50 villagers arena): with the 4-block grid (216 buckets) an indexed query scanned on average **1.76 cells / 18.11 candidates / 1.36 hits** (~92% of candidates rejected by AABB), with 35% of queries sorting (mean 2.84 results). The coarse grid caused the waste.
- **Changes**:
  - Grid refined from 4-block cells (6×6×6=216 buckets) to 2-block cells (10×10×10=1000 buckets); the packed local cell range is now 6×4 bits; per-section padded base coordinates are cached in fields (`fasterai$baseX/Y/Z`) instead of recomputed per query.
  - **Lazy bucket build**: sections with ≤8 entities do not allocate the 1000-slot array or maintain buckets; the buckets are built once when a section first exceeds 8 entities (and kept if the count later drops, avoiding threshold churn).
  - `EntityBroadphaseState` now holds the current `box` reference (kept in sync by the `setBoundingBox` TAIL), so candidate filtering does `state.box.intersects(box)` and loads `entity` only on a hit.
  - `BroadphaseScratch` is reused per section instead of a per-query ThreadLocal lookup (re-entrancy still guarded by `inUse`).
- **Stats after (2-block grid)**: >1.57M indexed queries: **2.62 cells / 10.89 candidates (−40%) / 1.48 hits**; sort calls ~35% (mean 2.95 results). Candidate/hit ratio drops from 13.3 to 7.4.
- **Correctness**: `prod-test` 1000 zombies + 50 Resistance-V villagers with `-Dfasterai.bpVerify=true` for 30 s: **>1,800,000 checks, mismatches=0**; `submitted=23701, path=23365, workerErrors=0`, entity counts stable. Script `_test/round8_verify.py`.
- **Profiles** (20 s spark, 1000 zombies + 50 villagers, 16 threads all on; host load varied between runs, absolute values are indicative):
  - Round 9 baseline (4-block grid): `EntitySection.fasterai$tryQueryIndexed` self time **715 ms** (3.58% wall / 5.86% active).
  - Round 10: two independent profiles gave **410 ms** (2.05% wall) and **470 ms** (2.35% wall), about **−34% to −43%** vs baseline. In the final saved profile the server thread was idle 64.14% (active 7.16 s, 13–18 ms/tick in perf); remaining top self hotspots: `Level.getChunk` 720 ms (3.61% wall), `BlockCollisions.computeNext` 705 ms (3.53%), `PathSnapshot.capture` 275 ms (1.38%), `ChunkMap.tick` 250 ms (1.25%).
  - Both final profiles had `submitted` 16058 / 15818, `workerErrors=0`, all 1000 zombies + 50 villagers alive.
- **Artifacts**: `_test/round10_result.md`, `_test/round10_arena_ON.sparkprofile`, `_test/round10_arena_ON_analysis.txt`; scripts `_test/round8_spark.py`, `_test/round8_verify.py`; final jar 160366 bytes (sha256 `b4fdc40f...e4caa`) synced to the modpack `mods/` folder.

### 5.19 Round 11: direct-mapped fast path for Level.getChunk

- **Profiling finding** (temporary stats `-Dfasterai.chunkStats=true`, 1000 zombies + 50 villagers arena): ~21 million FULL `Level/ServerChunkCache.getChunk` calls in about a dozen seconds; the existing per-tick map cache hit rate was **99.97%** (`hits=21,093,140 / calls=21,100,000`), but only **8–21 distinct chunks** were touched per tick (`cacheSize=8..21`) with ~50–80k calls per tick. The remaining cost was the hot call chain through `Level.getChunk` + `ServerChunkCache` callback + `Long2ObjectOpenHashMap.get`.
- **Change** (`LevelMixin` + `ai.fastChunkLookup`):
  - Adds a 128-slot direct-mapped cache at HEAD of `Level.getChunk(int,int,ChunkStatus,boolean)`: slot `(chunkX*31 + chunkZ*17) & 127`, storing key, tick and `ChunkAccess`; server main thread only (`ServerLevel.getServer().isSameThread()`), `ChunkStatus.FULL` only, non-null results only.
  - Hits return immediately, skipping the `getChunkSource().getChunk(...)` virtual call, the `ServerChunkCacheMixin` callback and map lookup; entries expire automatically when the tick differs (no table clear).
  - Misses fall through to the normal path (the `ServerChunkCacheMixin` map cache remains as fallback), and the slot is filled at RETURN. `ServerChunkCacheMixin` is kept unchanged to cover direct `chunkSource.getChunk` callers.
- **Measured** (20 s spark, 1000 zombies + 50 villagers, 16 threads all on; two independent profiles):
  - Before (round 10 `round10_arena_ON.sparkprofile`): `Level.getChunk` self time **720 ms** (3.61% wall / 10.06% active), server thread idle 64.14% (active 7.16 s).
  - After (`round11_arena_ON.sparkprofile`): `Level.getChunk` left the hotspot list (only ~10 ms of sampled frames); server thread idle **71.26%** (active 5.74 s), perf 12–13 ms/tick; `submitted=16094, path=15878, workerErrors=0`, all 1000 zombies + 50 villagers alive.
  - Repeat profile: `Level.getChunk` also absent from the hotspot list; `submitted=15170, path=15014, workerErrors=0`; active 5.89 s.
  - Remaining top self hotspots after: `BlockCollisions.computeNext` 665–740 ms (3.3–3.7% wall), `EntitySection.fasterai$tryQueryIndexed` 430–435 ms (2.15–2.18% wall), `BlockGetter.lambda$clip$2` 210–250 ms (1.05–1.25%), `Entity.skipFluidScanWhenDry` 185 ms (0.93%), `LivingEntity.onClimbable` 160 ms (0.80%).
- **Artifacts**: `_test/round11_result.md`, `_test/round11_arena_ON.sparkprofile`, `_test/round11_arena_ON_analysis.txt`; script `_test/round8_spark.py`; final jar 162221 bytes (sha256 `f06464fc...bfa58`) synced to the modpack `mods/` folder.

### 5.20 Round 12: BlockCollisions.computeNext branch pruning and full-block shape cache

- **Profiling finding** (temporary stats `-Dfasterai.bcStats=true`, 1000 zombies + 50 villagers arena; 15 s: ~35M non-corner cells / 2.25M computeNext calls):
  - Branch counts: air 19.47M (55.6%), non-air 15.51M (44.3%); among non-air, type-1 rejects 6.19M, type-2 rejects 7.40M, and only 1.92M (12.4%) reached `getCollisionShape`; non-empty shapes were 1.74M full blocks (90.9%) and 161k non-full; 1.56M block collision shapes returned.
  - Conclusion: ~87.6% of non-air cells are rejected by type/shape conditions; type-2 (edge) cells only accept `MOVING_PISTON` in vanilla yet still read block state per cell; the full-block result path called `shape.move` ~1.55M times per 15 s.
- **Changes**:
  - `LevelChunkSectionMixin` adds `fasterai$hasMovingPiston()` palette cache (`maybeHas(state -> state.is(Blocks.MOVING_PISTON))`, invalidated on `setBlockState` / `read`); `BlockCollisionsMixin` skips type-2 cells entirely (no `getBlockState` / air check) when the current section has no `MOVING_PISTON` (generic non-`LevelChunk` getters keep the vanilla path).
  - `BlockCollisionsMixin` defers `pos.set(x,y,z)` until after type/shape fast rejections, only for blocks that call `isSuffocating` / `getCollisionShape` / the result provider.
  - New `FullBlockShapeCache`: for full blocks (`shape == Shapes.block()`), reuse an immutable world-space moved cube from a 64-slot thread-local direct-mapped cache keyed by block position instead of allocating `ArrayVoxelShape` + three `OffsetDoubleList` on every hit.
  - `LevelChunkSectionFluidDuck` gains `fasterai$hasMovingPiston()` (implemented by `LevelChunkSectionMixin`).
- **Measured** (20 s spark, 1000 zombies + 50 villagers, 16 threads all on):
  - Before (round 11 `round11_arena_ON.sparkprofile`): `BlockCollisions.handler$...computeNext` self time **665 ms** (3.33% wall / 11.59% active; repeat 740 ms / 3.70% wall), perf 12–13 ms/tick.
  - After (`round12_arena_ON.sparkprofile`, fresh world, same perf range): **530 ms** (2.65% wall / 8.73% active) — **−135 ms (−20% wall, −2.86 pp active share)**; `submitted=16066, path=15800, workerErrors=0`, all 1000 zombies + 50 villagers alive.
  - A separate repeat under slower host load (perf ~22 ms/tick) measured 600 ms; absolute values are host-dependent and indicative only.
  - Remaining top self hotspots after: `EntitySection.fasterai$tryQueryIndexed` 390 ms (1.95% wall), `PalettedContainer.copy` 245 ms (1.23%, PathSnapshot), `BlockStateBase.getCollisionShape` 210 ms (1.05%, mostly ClipContext, ~21% from computeNext), `Unsafe.allocateInstance` 160 ms (0.80%), `VoxelShape.get` 155 ms (0.78%).
- **Artifacts**: `_test/round12_result.md`, `_test/round12_arena_ON.sparkprofile`, `_test/round12_arena_ON_analysis.txt`; script `_test/round8_spark.py`; final jar 164526 bytes (sha256 `11c7c8e5...af3044`) synced to the modpack `mods/` folder.

### 5.21 Round 13: tryQueryIndexed intersection and early-exit tuning

- **Changes**:
  - The query AABB's six `double` bounds are hoisted into locals (`qMinX/qMinY/qMinZ/qMaxX/qMaxY/qMaxZ`) before the scan loops and reused for both `Mth.floor` cell-range computation and each candidate's intersection test; candidates compare the six `state.box` fields directly with the exact strict `<`/`>` semantics of `AABB.intersects`, avoiding six repeated `box` field loads per candidate.
  - The early-exit check `indexedCount != storage.size()` is replaced by a maintained `fasterai$foreignAccessCount` (counting non-`Entity` `EntityAccess` additions/removals in the `add/remove` TAIL hooks), removing one `storage.size()` virtual call per indexed query; when `foreignAccessCount != 0` the original list scan fallback is kept.
  - Each entity appears once in the `oversized` list and never overlaps the normal buckets, so oversized scans no longer write/check dedup stamps.
  - A "sorted bucket insertion + single-cell query skipping sort" experiment was tried and reverted: the single-cell fraction in this scenario is small and it added update cost with no measured gain; demand-driven hybrid sorting remains.
- **Correctness**: `prod-test` 1000 zombies + 50 Resistance-V villagers with `-Dfasterai.bpVerify=true` for 30 s: **>1,800,000 checks, mismatches=0**; `submitted=24136, path=23646, workerErrors=0`, entity counts stable. Script `_test/round8_verify.py`.
- **Measured** (20 s spark, 1000 zombies + 50 villagers, 16 threads all on, fresh world; host load comparable to round 12, perf 12–13 ms/tick):
  - Before (round 12 `round12_arena_ON.sparkprofile`): `EntitySection.fasterai$tryQueryIndexed` self time **390 ms** (1.95% wall / 6.43% active), server thread idle 69.60% (active 6.07 s).
  - After (`round13_arena_ON.sparkprofile`): **265 ms** (1.33% wall / 5.02% active) — **−125 ms (−32% wall, −1.41 pp active share)**; server thread idle 73.59% (active 5.28 s); `submitted=16181, path=15986, workerErrors=0`, all 1000 zombies + 50 villagers alive.
  - Remaining top self hotspots after: `BlockCollisions.computeNext` 425 ms (2.13% wall), `tryQueryIndexed` 265 ms (1.33%), `AsyncPathManager.onNavigationTickOrQuery` 195 ms (0.98%), `BlockGetter.lambda$clip$2` 190 ms (0.95%).
- **Artifacts**: `_test/round13_result.md`, `_test/round13_arena_ON.sparkprofile`, `_test/round13_arena_ON_analysis.txt`; scripts `_test/round8_spark.py`, `_test/round8_verify.py`; final jar 164788 bytes (sha256 `38e6f233...4ffdc3`) synced to the modpack `mods/` folder.

### 5.22 Round 14: fast pending-null check for PathNavigation isDone/tick

- **Profiling finding** (round 13 profile): `AsyncPathManager.onNavigationTickOrQuery` self time was 195 ms (0.98% wall), 97.4% from `PathNavigationMixin.beforeIsDone` (`isDone()` is called very frequently by AI/target logic) and 2.6% from `beforeTick`; almost all calls had no pending async request, yet each one went through the Mixin callback, the `onNavigationTickOrQuery` call, a `PathNavigationDuck` cast and the `getPending()` interface call.
- **Changes** (`PathNavigationMixin`):
  - Merged `autoApplyNext` / `brainAsyncNext` into one int field `fasterai$navFlags` (bit0 / bit1); the `isDone()` / `tick()` HEAD hooks now simply clear `navFlags = 0` and return immediately when `fasterai$pending == null`, bypassing `AsyncPathManager.onNavigationTickOrQuery`; `getPath()` / `stop()` / `moveTo(Path,double)` also check `pending != null` first; `createPath` reads and clears `navFlags` once.
  - Semantics are unchanged: when a pending request exists the original `AsyncPathManager` logic runs (cancel, completed auto-apply, probe retention, etc.); `moveTo`/`recomputePath` markers, `MoveToTargetSink` brainAsync markers and `stop` cleanup use the same bits.
- **Measured** (20 s spark, 1000 zombies + 50 villagers, 16 threads all on; host load was high this round, perf 17–26 ms/tick):
  - Before (`round13_arena_ON.sparkprofile`): `onNavigationTickOrQuery` self time **195 ms** (0.98% wall).
  - After (`round14_arena_ON.sparkprofile`): only **~15 ms** sampled (0.08% wall, about **−92%**) and it left the hotspot list; `submitted=16893, path=16551, workerErrors=0`.
  - Auto-apply regression check (1000 zombies + 50 villagers, 12 s): `submitted=10810, path=10502, autoApplied=8218, consumedExact=444, consumedStale=1376, superseded=476, cancelled=44, workerErrors=0`, 1000/50 alive.
  - Note: the first build attempted to omit Mixin callback parameters and was rejected at runtime (Mixin 0.8.5 requires `CallbackInfo/CallbackInfoReturnable`), so the signatures were restored; the final version keeps callback parameters but most calls no longer enter `AsyncPathManager` or interface calls.
- **Artifacts**: `_test/round14_result.md`, `_test/round14_arena_ON.sparkprofile`, `_test/round14_arena_ON_analysis.txt`; script `_test/round8_spark.py`; final jar 164901 bytes (sha256 `aae77564...a772db`) synced to the modpack `mods/` folder.

### 5.23 Round 15: deduplicating the fluid-scan dry check to sections

- **Problem**: in the round-13 profile `Entity.handler$...skipFluidScanWhenDry` self time was 145 ms (0.73% wall): `hasNoFluidInAABB` allocated a deflated `AABB` (`getBoundingBox().deflate(0.001D)`) on every call and looped over blocks (~3×4×3 = 36 iterations), repeatedly calling `fasterai$hasFluid()`/`getSectionIndex(y)` for the same section.
- **Changes** (`EntityMixin.fasterai$hasNoFluidInAABB`):
  - No deflated `AABB` allocation: compute the equivalent block bounds directly from `min + 0.001` / `max - 0.001` with `Mth.floor/ceil`;
  - Convert the block range to the deduplicated chunk range (`x>>4`, `z>>4`) and section index range (`(y>>4) - level.getMinSection()`); call `getChunkForCollisions` once per chunk and test `hasOnlyAir` / `fasterai$hasFluid()` once per section; out-of-range sections are skipped as before; if the y range is empty the involved chunks are still checked to be loaded `LevelChunk`s, matching the original logic.
  - Equivalent semantics (union of the same sections); dry AABBs still skip the vanilla fluid scan, while fluid-containing sections or non-`LevelChunk` getters fall back conservatively.
- **Measured** (20 s spark, 1000 zombies + 50 villagers, 16 threads all on, fresh world, perf 12–13 ms/tick):
  - Before (`round13_arena_ON.sparkprofile`): `Entity.handler$...skipFluidScanWhenDry` self time **145 ms** (0.73% wall).
  - After (`round15_arena_ON.sparkprofile`): **115 ms** (0.58% wall, ~2.1% active), about **−21% wall / −24% active**; `submitted=16844, path=16597, workerErrors=0`, all 1000 zombies + 50 villagers alive.
  - Remaining hotspots: `BlockCollisions.computeNext` 490 ms (2.45% wall), `EntitySection.fasterai$tryQueryIndexed` 350 ms (1.75%), `BlockGetter.lambda$clip$2` 165 ms (0.83%), `WrappedGoal.canContinueToUse` 145 ms (0.73%), `VoxelShape.get` 130 ms (0.65%), `PathNavigation.tick` 120 ms (0.60%).
- **Artifacts**: `_test/round15_result.md`, `_test/round15_arena_ON.sparkprofile`, `_test/round15_arena_ON_analysis.txt`; script `_test/round8_spark.py`; final jar 164962 bytes (sha256 `e599c41d...6bb745`) synced to the modpack `mods/` folder.

---

## 6. Compatibility & Limitations

- **Server-side only**: only server logic changes; works on dedicated servers and integrated servers (singleplayer). Installing it on a client is harmless — client-side calls return immediately without taking over.
- **Brain mob pathfinding**: `MoveToTargetSink` (the shared Behaviour that executes `WALK_TARGET` for villagers, piglins, etc.) uses async pathfinding when `asyncPathfinding.brainMoveTo=true`, with a waiting protocol that avoids erasing `WALK_TARGET`; results match vanilla node-for-node (`/fasterai verify`). Other Brain behaviours that call `createPath` / `moveTo` directly still fall back to vanilla synchronous pathfinding. Disabling `brainMoveTo` makes all Brain mobs synchronous.
- **Modded pathfinders**: if `PathFinder` or `NodeEvaluator` is not exactly the vanilla class, everything runs synchronously.
- **First-call latency**: async `createPath` returns `null` on the first call and delivers the result on a later tick. `moveTo`/`recomputePath` auto-apply; retrying goal selectors are covered by the fresh-result window. A rare modded goal that calls `createPath` only once and treats `null` as a permanent failure may misbehave — disable `asyncPathfinding.enabled` if you encounter one.
- **Snapshot consistency**: a path sees the world as of submission time (equivalent to vanilla computing it at that instant); block changes between submission and application are seen by the next path request.
- **Collision context**: snapshot collision uses captured entity context (bottom Y, descending, main-hand item, water/lava standing). Requests near the world border fall back. Mobs depending on entity-entity collisions or standing on custom modded fluids may not be suitable for async; verification mode can expose differences.
- **Cost ceiling**: snapshot copying is server-thread work; large radii or many non-empty sections fall back to sync via `maxRadius` / `maxSnapshotSections`. Custom block `getBlockPathType` hooks invoked on workers must be thread-safe (vanilla/Forge defaults are).
- **Thread-safety statement**: workers only read `PathSnapshot` (deep-copied `PalettedContainer`s), `MobPathProfile` and `SnapshotCollisionContext`; they never access `Level`, `ChunkAccess`, `Entity` or `BlockEntity`.

---

## 7. Build

Requires JDK 17 (ForgeGradle 6 on the 1.20.1 line). `org.gradle.java.home` in `gradle.properties` points at a local JDK 17 by default; change or remove it for your environment.

```bash
./gradlew build            # -> build/libs/fasterai-1.1.0.jar (reobfuscated)
./gradlew runServer        # dev server (needs eula=true in run/eula.txt)
./gradlew runClient        # dev client
```

- Both mixin loading paths are configured: `mixin { config "fasterai.mixins.json" }` for dev runs and `MixinConfigs: fasterai.mixins.json` in the jar MANIFEST for production; the refmap is generated by `org.spongepowered:mixin:0.8.5:processor`.
- Test helpers: `_test/rcon.py` (Python RCON batch client), `_test/ab_perf.py` / `_test/ab_pairs.py` (early A/B scripts), `_test/arena_layout.py` + `_test/stress_48x48.py` (48×48 arena, 1000 zombies + 50 Resistance-V villagers, 16 threads, see 5.4), `_test/toggles_ab.py` (per-toggle A/B), `_test/map_spark.py` (spark SRG→Mojmap mapping, see 5.6 and `_test/spark_brain_result.md`), `_test/setup_prod_v110.py` + `_test/paired_v110.py` (recreate the standalone production server and run the v1.1.0 full OFF/ON pairing, see 5.13), `_test/setup_hy_server.py` + `_test/hy_build_base.py` + `_test/hy_paired_trials.py` + `_test/hy_live_toggle.py` + `_test/hy_spark_profile.py` (modpack shengdi sect combat scenario, see 5.14 and `_test/huizai_sect_result.md`), `_test/round8_verify.py` + `_test/round8_spark.py` (round-8 broadphase verification and 1000-zombie spark, see 5.16), `_test/rcon.cjs` (Node RCON client). Test server settings live in `run/server.properties` (RCON port 25576, password `fasterai`, bedrock-only superflat, structures disabled).

---

## 8. Layout

```
src/main/java/com/lisheng/fasterentity/
├── FasterAi.java                 mod entry (config registration, status logging)
├── config/                       FasterAiConfig (ForgeConfigSpec), FeatureFlags (volatile runtime switches)
├── async/
│   ├── PathSnapshot.java         read-only section snapshot + collision scan
│   ├── SnapshotCollisionContext.java  minimal captured collision context
│   ├── MobPathProfile.java       captured mob pathfinding parameters/malus table
│   ├── SnapshotWalkEvaluator.java  Mob-free WalkNodeEvaluator port (no EnumSet allocation)
│   ├── SnapshotFlyEvaluator.java / SnapshotPathEvaluator.java  Mob-free FlyNodeEvaluator port (26 neighbors/fly block types)
│   ├── FastPathFinder.java       fast A* matching vanilla rules
│   ├── AsyncPathRequest.java     request state (worker writes only result/done)
│   ├── AsyncPathExecutor.java    bounded pool + backpressure
│   └── AsyncPathManager.java     server-thread orchestration: mirror/pending/snapshot/submit/apply/verify
├── bridge/                       PathNavigationDuck, GoalFlagsDuck, BrainDuck
├── ai/EntityBroadphase*.java     broadphase constants/state/query scratch + EntityDistanceSorter
├── mixin/                        PathNavigationMixin, GoalMixin, GoalSelectorMixin, BrainMixin,
│                                 NearestLivingEntitySensorMixin, NearestVisibleLivingEntitiesMixin,
│                                 PoiManagerMixin, EntityMixin, EntitySectionMixin, EntitySectionStorageMixin,
│                                 SynchedEntityDataMixin, BlockCollisionsMixin, LevelChunkSectionMixin,
│                                 SecondaryPoiSensorMixin, LivingEntityMixin, ChunkMapMixin, ChunkMapAccessor,
│                                 TrackedEntityMixin, ServerEntityMixin, LevelMixin, ServerChunkCacheMixin, BehaviorMixin,
│                                 MoveToTargetSinkMixin, SensingMixin, Cursor3DAccessor, accessors
├── diag/PathStats.java           atomic counters and summaries
├── bench/AiBench.java            in-game real-snapshot A/B benchmark
├── command/FasterAiCommand.java  /fasterai commands
└── event/                        config sync, worker-pool shutdown on server stop
```

---

## License

Copyright (C) 2026 lisheng233, deepseek.

Released under the **GNU General Public License v3.0 or later**; see [LICENSE](LICENSE) for the full terms.
