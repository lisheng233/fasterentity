**English** | [简体中文](README_zh.md)

# FasterEntity

**Mob AI acceleration for Minecraft 1.21.1 / NeoForge 21.1.x** — multithreaded async pathfinding plus pathfinding / scheduling / entity-query / collision / tracking optimizations.

- **Mod ID**: `fasterentity`
- **Package**: `com.lisheng.fasterentity`
- **Version**: 1.21.1-1.2.1
- **Authors**: lisheng233, deepseek
- **License**: [GPL-3.0-or-later](LICENSE)
- **Environment**: Minecraft 1.21.1 · NeoForge 21.1.x · Java 21

> FasterEntity does not change mob goals or behavior rules; it makes the most expensive parts of entity activity faster and moves them off the server thread where possible. Every optimization can be disabled individually and falls back to vanilla behavior.

---

## Feature Overview

| Module | Approach | Default |
| --- | --- | --- |
| **Multithreaded async pathfinding** | Server thread captures a 16³-section snapshot → worker pool runs a `Mob`-free A* (Walk / Fly / Swim / Amphibious) → result applied on the server thread; anything ineligible falls back to vanilla sync pathfinding | On |
| **Zero-allocation A* evaluators** | `SnapshotWalkEvaluator` (ground), `SnapshotFlyEvaluator` (flying), `SnapshotSwimEvaluator` (swimming) and `SnapshotAmphibiousEvaluator` (amphibious) mirror vanilla node-evaluation semantics 1:1; `FastPathFinder` mirrors vanilla search rules with O(n) path reconstruction | With async |
| **Navigation fast path** | `PathNavigationMixin` merges `navFlags`; `isDone()` / `tick()` / `getPath()` check `pending == null` first and bypass the manager when nothing is pending | On |
| **Goal scheduling** | Cached `WrappedGoal[]` replaces the `availableGoals` iterator; 4-slot lock array + bitmask replaces `EnumMap/EnumSet`; cached 4-bit `Goal` flag mask (invalidated in `setFlags`) | On |
| **Brain behaviors & sensors** | Flattened behavior-table cache + running-behavior bitmap; expiring-memory tracking (only TTL memories ticked) + `IdentityHashMap` memories; behavior memory-condition version cache; nearest-living-entity radix sort; per-chunk POI section bitmask; empty secondary-POI shortcut; async `MoveToTargetSink` / `AcquirePoi` / `YieldJobSite` (owner token + waiting protocol) | On |
| **Entity queries & chunks** | Per-section 2-block broadphase grid (lazy buckets/state objects/hybrid sort) + raw-list `EntitySection` iteration; `EntitySectionStorage` direct coordinate lookup and large-AABB query fix; 128-slot direct-mapped `Level.getChunk` cache + per-tick `ServerChunkCache` map fallback | On |
| **Movement & collision** | Fast `BlockCollisions` explicit traversal, empty-section skipping, direct `LevelChunkSection` reads, type-2 cells skipped when the section has no `MOVING_PISTON`, full-block shape cache; `BlockGetter.clip` ray air short-circuit + direct server-`Level` section reads; dry-area fluid-scan skip; per-tick `onClimbable` reference cache; per-tick `getOnPos`/`getBlockStateOn` cache | On |
| **Tracking & sync** | `ChunkMap.tick` keeps the 1.21.1 online-player `updateChunkTracking` loop, runs an allocation-free entity tracking loop + ticking-range cache, and skips `ServerEntity.sendChanges` packet construction without observers | On |
| **Cross-tick line-of-sight reuse** | Optional: clear `Sensing` seen/unseen cache only every N ticks | Off (default 1 = vanilla) |

---

## 1. Multithreaded Async Pathfinding

### 1.1 Lifecycle of an Async Request

1. **Entry hook**: `PathNavigationMixin` calls `AsyncPathManager.tryCreatePath` at the HEAD of `PathNavigation#createPath(Set<BlockPos>, int, boolean, int, float)`.
2. **Mirror vanilla early returns**: empty targets, `mob.getY() < minBuildHeight`, `!canUpdatePath()`, or an unfinished existing path targeting the requested position return immediately as in vanilla.
3. **Pending request handling**: each navigation keeps at most one pending request (shape = `reachRange / above / followRange / maxVisitedMultiplier`); `moveTo` / `recomputePath` requests auto-apply on completion; direct `createPath` callers pick up the finished result on retry; `maxStaleTicks` prevents starvation when moving targets keep changing the target set.
4. **Eligibility**: requests that do not match fall back to vanilla sync pathfinding and are counted by reason (see 1.3).
5. **Server-thread preparation**: builds the `PathNavigationRegion`; `PathSnapshot.capture` deep-copies only non-empty 16³ sections inside the region (`PalettedContainer.copy()`, independent palette and bit storage); vanilla `WalkNodeEvaluator` / `FlyNodeEvaluator` / `SwimNodeEvaluator` / `AmphibiousNodeEvaluator` `prepare/getStart/done` produce the start node, and `MobPathProfile` captures the evaluator kind, mob dimensions, jump/fall limits, all `BlockPathTypes` maluses, capability flags, swim `allowBreaching` / amphibious `prefersShallowSwimming` and sea level, etc., plus a minimal `SnapshotCollisionContext`.
6. **Submit to worker pool**: the `AsyncPathRequest` enters a bounded `ThreadPoolExecutor` (daemon threads `FasterEntity-Path-N`, idle-reclaimed) and the caller receives `null` for this call.
7. **Worker computation**: `FastPathFinder` selects `SnapshotWalkEvaluator` / `SnapshotFlyEvaluator` / `SnapshotSwimEvaluator` / `SnapshotAmphibiousEvaluator` from `profile.kind` and reads only the `PathSnapshot` and immutable parameter copies; they never touch `Level`, `ChunkAccess`, `Mob` or `BlockEntity`.
8. **Back on the server thread**: HEAD hooks on `PathNavigation#tick()` / `isDone()` / `getPath()` apply completed auto-apply requests. `FlyingPathNavigation` overrides `tick()` without calling `super.tick()`, so the `isDone()` hook handles both auto-apply and clearing `navFlags` (`WaterBoundPathNavigation` / `AmphibiousPathNavigation` use the base `tick()`). When nothing is pending (the vast majority of calls) the hook only performs a single field check and returns.

### 1.2 Supported Evaluators & Design Trade-offs

- **Scope**: server main thread only, exact vanilla `PathFinder` + `WalkNodeEvaluator` / `FlyNodeEvaluator` / `SwimNodeEvaluator` / `AmphibiousNodeEvaluator`. `FlyNodeEvaluator` support covers the 26-neighbor order, Fly block path types and footprint aggregation; `SwimNodeEvaluator` covers 6 directions + 4 horizontal diagonals, `WATER`/`BREACH` rules, `allowBreaching` (dolphin) and the +8 dry-cell cost; `AmphibiousNodeEvaluator` covers `WATER`/`WATER_BORDER` rules, vertical neighbors and `prefersShallowSwimming` deep-water cost (vanilla navigations using the default amphibious evaluator such as `TurtlePathNavigation` are covered; custom subclasses such as frog's `FrogNodeEvaluator` fall back to sync).
- **Brain mobs**: `MoveToTargetSink` (the shared behavior that executes `WALK_TARGET` for villagers, piglins, etc.) uses an async waiting protocol when `asyncPathfinding.brainMoveTo=true`: while the request is in flight it keeps `WALK_TARGET`, does not start the behavior and does not write the unreachable memory; success/failure then follows vanilla. `AcquirePoi` (POI claiming) and `YieldJobSite` (job-site yielding) use dedicated waiting controls when `asyncPathfinding.brainBehaviors=true`: original trigger conditions, POI scan order, memory mutations and retry backoff are preserved; only the reachability/candidate `createPath` is async and polled on later ticks. Pending requests carry an owner token: when different behaviors share one navigation they never steal or cancel each other's request and instead fall back to sync (`brainBusy`). Other direct-call behaviors that need a synchronous result (`VillagerMakeLove`, `PrepareRamNearestTarget`, `LongJumpToRandomPos`) and unadapted modded behaviors still fall back to sync.
- **Snapshot cost & pure compute**: server-thread snapshot copying is roughly tens of µs per request; worker A* is roughly tens to hundreds of µs per request depending on radius/path length, while removing single-tick spikes from long paths.
- **Fallback over guessing**: any uncertain case runs the original synchronous code.

### 1.3 Sync Fallback Conditions

| Condition | Stat field |
| --- | --- |
| Client side or not the server thread | `offThread` |
| `PathFinder` / `NodeEvaluator` is not an exact vanilla `PathFinder` / `WalkNodeEvaluator` / `FlyNodeEvaluator` / `SwimNodeEvaluator` / `AmphibiousNodeEvaluator` (modded pathfinders, frog's `FrogNodeEvaluator`, etc.) | `nonVanilla` |
| Brain mob whose request is not owned by an adapted behavior (`MoveToTargetSink` under `brainMoveTo`; `AcquirePoi`/`YieldJobSite` under `brainBehaviors`; other behaviors always sync) | `brainMob` |
| Navigation already has a pending request owned by another behavior (no stealing/cancelling; this call falls back to sync) | `brainBusy` |
| Horizontal search radius exceeds `asyncPathfinding.maxRadius` or target count > 64 | `radius` / `other` |
| Distance to world border < `searchRadius + 8` blocks | `border` |
| Non-empty sections to copy exceed `maxSnapshotSections` | `sections` |
| Queue exceeds `maxPendingTasks` or pool rejects | `queue` |
| Exception during snapshot/profile capture (logged once, then fallback) | `other` |

---

## 2. Algorithm Optimizations

### 2.1 Zero-Allocation A* Evaluators

- `SnapshotWalkEvaluator` follows the 1.21.1 `WalkNodeEvaluator` (`PathType`, `PathfindingContext` semantics), replacing per-cell `EnumSet` allocation with a reusable `boolean[]` + ascending scan while preserving FENCE / UNPASSABLE_RAIL priority, negative/max malus and the `entityWidth <= 1 && best != OPEN && malus == 0 && single-cell getPathType == OPEN` rule; `SnapshotPathTypeSupport` mirrors `getPathTypeFromState` / `getPathTypeStatic` / `checkNeighbourBlocks` (including NeoForge `getBlockPathType` / `getAdjacentBlockPathType` extension hooks) directly on the snapshot; collision queries use snapshot `noCollision` (near-border requests fall back to sync).
- `SnapshotFlyEvaluator` extends `SnapshotWalkEvaluator` (in 1.21.1 `FlyNodeEvaluator` extends `WalkNodeEvaluator`): 26-neighbor order and `isOpen`/`hasMalus` gates, WALKABLE +1 cost, Fly's dedicated single-cell path type (`flyStatic`), and the same Walk footprint aggregation (including UNPASSABLE_RAIL and OPEN restore rule).
- `SnapshotSwimEvaluator` is a 1:1 port of vanilla 1.21.1 `SwimNodeEvaluator`: 6 `Direction.values()` neighbors + 4 `Direction.Plane.HORIZONTAL` diagonals, `isNodeValid`/`isDiagonalNodeValid`, `WATER`/`BREACH` acceptance and +8 dry-cell cost; block path types scan the entity footprint checking `fluidState`, 1.21.1 single-arg `isPathfindable(WATER)` and `isAir()`, preserving the vanilla mutable-pos end-of-loop final check.
- `SnapshotAmphibiousEvaluator` extends `SnapshotWalkEvaluator` per vanilla `AmphibiousNodeEvaluator`: `isAmphibious()=true` (WATER nodes no longer sink/fall, water floor is y+0.5), `cellBlockPathType` turns raw WATER into `WATER_BORDER` when any raw neighbor is BLOCKED, adds up/down vertical neighbors (skipping down on TRAPDOOR), and applies +1 cost to WATER neighbors with y < seaLevel-10 when `prefersShallowSwimming`.
- `FastPathFinder` mirrors vanilla multi-target selection, 1.5× heuristic fudge, Manhattan arrival test, visit cap and tie-breaking, with O(n) path reconstruction.

### 2.2 GoalSelector & Goal Flag Cache

- `availableGoals` keeps the 1.21.1 `ObjectLinkedOpenHashSet` (so `getAvailableGoals()` is unchanged); `tick()` / `tickRunningGoals()` iterate a lazily rebuilt `WrappedGoal[]` cache, removing the per-tick collection iterator and `EnumMap.entrySet().iterator()`.
- A 4-slot array stores `MOVE/LOOK/JUMP/TARGET` locks (empty slot = `NO_GOAL`); flag conflicts use a bitmask.
- `GoalMixin` caches a 4-bit mask computed from `getFlags()` on the `Goal` and invalidates it in `setFlags`; `GoalSelectorMixin` cleanup/update no longer calls `WrappedGoal.getFlags()` + four `EnumSet.contains` per goal per tick.

### 2.3 Brain Behaviors, Memories & Sensors

- **Flattened behavior-table cache + running-behavior bitmap**: `BrainMixin` caches `Activity[] + BehaviorControl[][] + BehaviorControl[]` with per-activity group index ranges; `startEachNonRunningBehavior` only touches groups of active activities; a `long[]` bitmap also mirrors `Behavior.Status.RUNNING`, so the start loop skips already-running behaviors straight from the bitmap (no per-behavior `getStatus()` virtual call) and `tickEachRunningBehavior` calls `tickOrStop` only for set bits in ascending order (same as vanilla `getRunningBehaviors()` order). Disabling `brain` or rebuilding the cache rebuilds the bitmap from real statuses; `-Dfasterentity.brainVerify=true` verifies and repairs the mirror in both loops.
- **Behavior memory-condition version cache** (`BehaviorMixin`): `BrainMixin` maintains a memory version counter (incremented on `setMemoryInternal`, `clearMemories` and expiry erasure); `Behavior#hasRequiredMemories` caches its boolean result keyed by entity identity + memory version.
- **IdentityHashMap memories + expiring-memory tracking**: after `Brain` construction, `memories` is replaced with an `IdentityHashMap`; only `canExpire()` memories are tracked, so `forgetOutdatedMemories` skips permanent memories.
- **Nearest-living-entity sorting**: `NearestLivingEntitySensorMixin` computes each `distanceToSqr` once as a raw non-negative double bit pattern (long); `EntityDistanceSorter` uses stable LSD radix sort (n > 64) / insertion sort (n ≤ 64), with vanilla sort for n ≤ 16; identical to TimSort results including ties. The query itself walks each section's `byClass(LivingEntity.class)` list directly via `LevelEntityGetterAdapter`'s `EntitySectionStorage` (`EntitySectionIndexDuck.fasterentity$collectLivingInBox`, inlining alive/exclude/AABB filtering), avoiding `getEntitiesOfClass`'s `EntityTypeTest`, consumer lambda and `EntityAccess` interface calls while preserving vanilla order; `-Dfasterentity.sensorVerify=true` compares every result against the vanilla query element-by-element.
- **Item sensor optimization** (`NearestItemSensorMixin`): collects items directly from sections' `byClass(ItemEntity.class)` list (`EntitySectionIndexDuck.fasterentity$collectClassInBox`), sorts with `EntityDistanceSorter` stable radix/insertion sort instead of the TimSort comparator, and keeps vanilla lazy `wantsToPickUp / closerThan(32) / hasLineOfSight` order in ascending distance; `-Dfasterentity.itemSensorVerify=true` compares against vanilla. Result lists of both nearest-entity sensors use an adaptive initial capacity, removing `ArrayList.grow` in dense scenes.
- **Visibility-cache capacity cap**: `NearestVisibleLivingEntitiesMixin` caps the initial capacity to `min(expectedSize, 16)`.
- **POI per-chunk section bitmask**: `PoiManagerMixin` caches which y-sections of a chunk contain a `PoiSection`; chunks with no POIs return an empty stream after one hash lookup; `setDirty(sectionKey)` clears the entry.
- **Empty secondary-POI shortcut**: `SecondaryPoiSensorMixin` directly runs `eraseMemory(SECONDARY_JOB_SITE)` when `secondaryPoi().isEmpty()`.
- **MoveToTargetSink / AcquirePoi / YieldJobSite async waiting**: see 1.1 / 1.2; the latter two are implemented by `AsyncAcquirePoiControl` / `AsyncYieldJobSite`, preserving vanilla OneShot semantics and all memory mutations while polling the reachability path asynchronously.

### 2.4 Entity Queries, Chunks, Movement/Collision & Tracking

- **Per-section 2-block broadphase index** (`EntitySectionMixin` + `EntityBroadphaseState`, `ai.fastEntityBroadphase`, toggle `broadphase`):
  - Each 16³ section is divided into 8×8×8 two-block cells padded by one cell (2 blocks wide) on every side → 10×10×10 = 1000 buckets (packed local cell range in 6×4 bits). The bucket array is allocated only when a section first exceeds 8 entities, so sparse sections pay no extra memory.
  - Buckets/oversized list store `EntityBroadphaseState` objects with `entity` and current `box` references; moves/size changes are synced from `Entity.setBoundingBox` TAIL.
  - Small queries (≤32 cells) scan overlapping cells: the query AABB's six bounds are hoisted into locals and the strict `<`/`>` intersection test is inlined; multi-cell queries deduplicate with a query stamp; results are restored to `allInstances`/`byClass` order by `order` via hybrid sort (insertion for n ≤ 17, median-of-three quicksort above); `BroadphaseScratch` is reused per section.
  - Large queries, sparse sections (`indexedCount <= 8`), or sections with foreign non-`Entity` inserts (`foreignAccessCount != 0`) fall back to raw list order; diagnostic property `-Dfasterentity.bpVerify=true` compares every query against vanilla list order.
- **Raw-list reads** (`ai.fastEntityLookup`): `EntitySection.getEntities` iterates `ClassInstanceMultiMap`'s internal `allInstances`/`byClass` lists directly, bypassing Guava wrapper iterators; `EntityTypeTest.forClass(...)` skips per-entity `tryCast`.
- **`EntitySectionStorage` direct coordinate lookup**: small AABBs query the `sections` hash map directly by coordinates (single-section AABB does one lookup, empty map returns immediately) in exact vanilla order (signed ascending x; within x, ascending sectionKey); large queries (e.g. whole-dimension ±3e7 scans) iterate loaded sections, filter and visit them in ascending sectionKey order, fixing the old coordinate-cube freeze.
- **`Level` chunk direct-mapped cache** (`LevelMixin` + `ServerChunkCacheMixin`, `ai.fastChunkLookup`): a 128-slot direct-mapped cache at the HEAD of `Level.getChunk(int,int,ChunkStatus,boolean)` (server main thread, `ChunkStatus.FULL`, non-null; slot `(x*31+z*17)&127`, storing key/tick/`ChunkAccess`); hits skip `getChunkSource` and map lookup; entries expire automatically when the tick differs. `ServerChunkCacheMixin` keeps the per-tick `Long2ObjectOpenHashMap` fallback.
- **Path snapshot copy cache & small-region start** (`PathSnapshot` + `AsyncPathManager` + `LevelChunkSectionMixin`): a 256-slot thread-local cache reuses `PalettedContainer.copy()` read-only copies within the same `gameTime` keyed by `(section identity, contentVersion incremented on setBlockState/read, gameTime)`, plus a per-tick chunk-column lookup cache; `PathSnapshot.capture` reads chunk columns directly instead of constructing a full `PathNavigationRegion` for the snapshot. `getStart()` uses a ±16 small region when the mob is on ground and not in water (or for the Swim evaluator) and falls back to the full region otherwise; `-Dfasterentity.startVerify=true` compares start node and `MobPathProfile` against the full region. Pending/fallback paths in `tryCreatePath` no longer copy the target set until an actual submission.
- **`collisionExtendsVertically` state cache** (`CollisionExtendsCache` + `EntityMixin`): when a block class does not override NeoForge's default implementation (state-only FENCES/WALLS/FenceGateBlock check), `Entity.getOnPos` caches the boolean by the entity's last `BlockState` identity; blocks overriding the method always call the original.
- **Fast `BlockCollisions`** (`BlockCollisionsMixin` + `LevelChunkSectionMixin`, `ai.fastBlockCollisions`): explicit `x → y → z` incremental loop; whole empty chunks/sections skipped; cached last chunk + direct `LevelChunkSection[]` reads; type-2 cells (two axes on the scan boundary) are skipped without reading block state when the current section palette has no `MOVING_PISTON`; `pos.set` deferred until after fast rejections; full-block results reuse a 64-slot thread-local `FullBlockShapeCache`; `PlainBlockShapeCache` classifies blocks that do not override shape methods (typical terrain blocks) directly as full/empty shapes, skipping the `getCollisionShape` virtual chain; order and check priority match vanilla.
- **Fast `BlockGetter.clip` ray casts** (`BlockGetterMixin` + `FastBlockClip`, `ai.fastBlockRaycast`, toggle `raycast`): `clip` is an interface default method and Mixin 0.8.5 interface mixins cannot `@Inject`, so an `@Overwrite` delegates to `FastBlockClip`; it reproduces vanilla `traverseBlocks` DDA stepping, hit priority and miss result, skips air + empty-fluid cells, and avoids calling `clip` on empty block/fluid shapes; for server `Level` it reads `LevelChunkSection` directly (caches the current chunk/sections, skips `hasOnlyAir` sections entirely, and reads fluid state from the same palette entry via `BlockState.getFluidState()`), eliminating two chunk/palette lookups per cell. Disabling the flag falls back to logic equivalent to vanilla `BlockGetter.clip`.
- **Dry-area fluid-scan skip** (`EntityMixin` + `LevelChunkSectionMixin`, `ai.fastFluidCheck`): section palette caches `fasterentity$hasFluid()` (invalidated on `setBlockState` / read); the AABB is not deflated into a new object — equivalent `min + 0.001` / `max - 0.001` bounds are converted to deduplicated chunk×section ranges; dry AABBs skip vanilla `updateFluidHeightAndDoFluidPushing`'s per-block scan.
- **Per-tick `LivingEntity.onClimbable()` cache** (`LivingEntityMixin`, `ai.fastLadderCheck`, 1.21.1 uses `getInBlockState()`): key = `tickCount + blockPosition reference + AABB reference` (`AABB` fields are final and `setBoundingBox` always replaces the reference; `BlockPos` is immutable and replaced only on block crossing); hits return directly and restore `lastClimbablePos` when present; misses use `LadderStateCache` (state-only `IBlockExtension.isLadder` default cached by BlockState; modded overrides still call the original) with a reusable MutableBlockPos, equivalent to `CommonHooks.isLivingOnLadder` including `fullBoundingBoxLadders`; spectators use vanilla.
- **Per-tick entity block-state cache** (`EntityMixin`, `ai.fastEntityBlockCache`): `getOnPos(float)` / `getBlockStateOnLegacy` / `getBlockStateOn` cache one `level.getBlockState` per `tickCount + BlockPos`.
- **Tracking & sync** (`ChunkMapMixin` + `ServerEntityMixin` + `TrackedEntityMixin`, `ai.fastUnobservedTracking`): explicit `tick()V` injection keeps the 1.21.1 online-player `updateChunkTracking` loop; allocation-free comparison of `blockPosition` section coords against `lastSectionPos`; 16-slot `inEntityTickingRange` cache; skip `ServerEntity.sendChanges` packet construction when there are no observers and the entity is not a `ServerPlayer` (refreshes `trackedDataValues` before the first observer is added).

### 2.5 Optional: Cross-tick Line-of-Sight Reuse

`ai.lineOfSightCacheTicks` defaults to `1` (vanilla behavior). Setting `2..20` makes `SensingMixin` clear the seen/unseen cache only every N ticks, reducing repeated ray casts at the cost of up to N−1 ticks of visibility latency (a slight behavior change).

---

## 3. Configuration

`config/fasterentity-common.toml` (COMMON config; hot-reloadable and synced immediately to `FeatureFlags` / the worker pool):

| Key | Default | Meaning |
| --- | --- | --- |
| `general.logStartupStatus` | `true` | Print effective flags once on config load/reload |
| `ai.goalSelectorOptimization` | `true` | GoalSelector scheduling optimizations + Goal flag cache |
| `ai.brainOptimization` | `true` | Brain behavior cache/bitmap/memory-condition cache/expiring tracking/sensor sort/visibility cap/POI bitmask |
| `ai.fastEntityLookup` | `true` | Raw-list `EntitySection` reads, `forClass` skip `tryCast`, `EntitySectionStorage` direct lookup + large-query fix |
| `ai.fastEntityBroadphase` | `true` | Per-section 2-block broadphase grid (lazy buckets/state objects/hybrid sort; large, sparse, or foreign-insert sections fall back to raw list order) |
| `ai.fastChunkLookup` | `true` | 128-slot direct-mapped `Level.getChunk` cache + per-tick `ServerChunkCache` map fallback |
| `ai.fastEntityBlockCache` | `true` | Per-tick `getOnPos` / `getBlockStateOn*` cache |
| `ai.fastBlockCollisions` | `true` | Fast `BlockCollisions` traversal / empty-section skip / type-2 skip / full-block shape cache |
| `ai.fastBlockRaycast` | `true` | Fast `BlockGetter.clip` air short-circuit + direct server-`Level` section reads |
| `ai.fastFluidCheck` | `true` | Skip `updateFluidHeightAndDoFluidPushing` in dry areas |
| `ai.fastLadderCheck` | `true` | Per-tick `LivingEntity.onClimbable()` reference cache |
| `ai.fastUnobservedTracking` | `true` | ChunkMap tracking loop optimization + skip `sendChanges` without observers |
| `ai.lineOfSightCacheTicks` | `1` | 1 = vanilla; 2..20 = reuse line-of-sight cache for N ticks |
| `asyncPathfinding.enabled` | `true` | Async pathfinding master switch |
| `asyncPathfinding.brainMoveTo` | `true` | Allow Brain `MoveToTargetSink` to await async results |
| `asyncPathfinding.brainBehaviors` | `true` | Allow adapted Brain behaviors (`AcquirePoi` / `YieldJobSite`) to await async results |
| `asyncPathfinding.threads` | `0` | 0 = auto `clamp(cores/2, 1, 16)`; 1..32 manual |
| `asyncPathfinding.maxRadius` | `64` | Max horizontal search radius (blocks) eligible for async; larger falls back to sync |
| `asyncPathfinding.maxStaleTicks` | `40` | How many ticks a completed result may still serve same-shape requests; 0 = exact target set only |
| `asyncPathfinding.maxPendingTasks` | `512` | Queued-task cap; backpressure falls back to sync |
| `asyncPathfinding.maxSnapshotSections` | `256` | Max non-empty 16³ sections copied per request |
| `asyncPathfinding.verify` | `false` | Verification mode: also compute vanilla path on server thread and compare node-by-node (diagnostic) |

---

## 4. Commands (permission level 2 / OP)

| Command | Description |
| --- | --- |
| `/fasterentity status` | Flags, worker pool, request/fallback/timing/verification stats |
| `/fasterentity stats` / `stats reset` | Show / reset stats |
| `/fasterentity verify <count>` | Compare the next N async paths node-by-node with vanilla (0 disables) |
| `/fasterentity pathbench [iterations]` | Real-snapshot Walk/Fly A/B benchmark for nearby mobs |
| `/fasterentity perf` | MSPT / p50 / p95 / max over the last 100 ticks |
| `/fasterentity toggle <async\|brainMoveTo\|brainBehaviors\|goal\|brain\|data\|lookup\|broadphase\|chunk\|blockcache\|collision\|raycast\|fluid\|ladder\|tracking> <true\|false>`, `toggle los <1..20>` | Runtime per-feature toggles for A/B |
| `/fasterentity resetflags` | Restore values from the current config file |

---

## 5. Correctness & Performance (1.21.1-1.2.1)

### 5.1 Correctness

- **Unit tests**: `./gradlew test` (NeoForge ModDevGradle `unitTest`) — all 31 JUnit 5 tests pass (`FastBlockClip` / `PlainBlockShapeCache` / `EntityDistanceSorter` / `EntityBroadphase` / `BroadphaseScratch` / `ThreadPoolConfig`).
- **1.21.1 runtime verification** (`FE_VERIFY_PROPS=fasterentity.raycastVerify,fasterentity.startVerify,fasterentity.sensorVerify` + `/fasterentity verify 30000`):
  - 1000 Resistance-V villagers + 50 zombies (Brain arena): path node-by-node `checked=24542, mismatches=0`; ray casts `checked=118533, mismatches=0`; sensor query verification 30k+ checks, 0 mismatches; small-region vs full-region start verification 0 mismatches; `workerErrors=0`, zero error log lines.
  - Water tank + village scene (fish / dolphin / guardian / axolotl / turtle + jobless and level-2 farmer villagers + 30 composters): `checked=1529, mismatches=0, workerErrors=0`; async submissions `walk=262 / swim=1498 / amphibious=407`, `AcquirePoi=28`, zero error log lines.
- Historical 1.20.1 verification (round17/round19) is kept under `_test/round17_result.md`, `_test/round19_result.md`.

### 5.2 End-to-End Performance (1.21.1-1.2.1, NeoForge dev server, auto 12 threads)

| Scenario | OFF | ON | Change | Speedup |
| --- | ---: | ---: | ---: | ---: |
| 1000 zombies + 50 Resistance-V villagers (48×48 arena) | 23.92 ms/tick (p50 23.46) | **10.88 ms/tick (p50 10.33)** | **−54.5%** | **2.20×** |
| 1000 Resistance-V villagers Brain scenario (50 zombies) | 55.59 ms/tick (p50 54.99) | **16.13 ms/tick (p50 15.85)** | **−71.0%** | **3.45×** |

- Same entities alternating OFF/ON for 3 blocks per mode (110-tick settle + 4×1.5 s samples per block); OFF disables all 14 runtime flags with `los=1`, ON = `resetflags` (`threads=0`, auto 12 threads); `workerErrors=0`.
- Environment: Gradle `runServer` (NeoForge 21.1.249, ModDevGradle 2.0.144, Java 21) with `_test/neoforge_stress` datapack (pack_format 48, 1.21.1 `active_effects` format); script `_test/neoforge_brain_ab.py`, raw data `_test/neoforge_brain_ab.jsonl`.
- Note: 1.21.1 numbers are from the ModDevGradle dev server (Mojmap names, no reobf); absolute MSPT depends on host clocks, while same-run OFF/ON ratios are valid.
- Round 20 follow-up in the item-heavy scene (1000 villagers + 50 zombies + 356 dropped items): `NearestItemSensor` incl 755 → **400 ms** (−47% with more items), `SetN.probe` 205 → 105 ms, `ArrayList.grow` dropped out of the hot list; `itemSensorVerify` 20k checks, 0 mismatches.
- Round 21: `PlainBlockShapeCache` fast-classifies unoverridden terrain blocks as full/empty inside `BlockCollisions` while other blocks still use vanilla `getCollisionShape`; 3 new unit tests (31 total).
- Round 22: the running-behavior bitmap in `BrainMixin` also mirrors `Behavior.Status.RUNNING`, so the start loop skips running behaviors directly from the bitmap without per-behavior `getStatus()` virtual calls; same-scene spark `startEachNonRunningBehavior` incl 5370 → **4370 ms (−18.6%)**, handler self 1595 → 225 ms; `brainVerify` 200k + `behaviorVerify` 1M checks, 0 mismatches. See `_test/neoforge_round20_result.md` / `neoforge_round21_result.md` / `neoforge_round22_result.md`.

---

## 6. Compatibility & Limitations

- **Server-side logic only**: works on dedicated servers and integrated servers (singleplayer); client installation is harmless because client-side async entry points return immediately.
- **Brain mobs**: async coverage includes `MoveToTargetSink` (`brainMoveTo`) and `AcquirePoi` / `YieldJobSite` (`brainBehaviors`); other direct-`createPath` behaviors that need a synchronous result (`VillagerMakeLove`, `PrepareRamNearestTarget`, `LongJumpToRandomPos`) and unadapted modded behaviors fall back to sync; disabling the corresponding flag restores vanilla sync behavior.
- **Pathfinder scope**: any non-exact `PathFinder` / `NodeEvaluator` falls back to sync; vanilla water/amphibious navigations (fish, dolphin, guardian, drowned water navigation, axolotl, turtle) are async, while custom subclasses such as frog's `FrogNodeEvaluator` and modded pathfinders remain synchronous.
- **First-call latency**: async `createPath` returns `null` on the first call and delivers the result on a later tick; `moveTo`/`recomputePath` auto-apply; rare modded goals that call `createPath` once and treat `null` as permanent failure may misbehave (disable `asyncPathfinding.enabled` if needed).
- **Snapshot consistency**: a path sees the world at submission time; later block changes are handled by the next request; `maxStaleTicks` allows short-lived reuse of completed results.
- **Collision/fluid semantics**: snapshot collision uses the captured entity context and falls back near the world border; mobs relying on entity-entity collisions or custom fluids may fall back or be unsuitable for async; verification mode can expose differences.
- **Cost ceiling**: snapshot copying runs on the server thread; radii above `maxRadius` or non-empty sections above `maxSnapshotSections` fall back to sync.
- **1.21.1 path types**: snapshot evaluators bypass the server `PathTypeCache` and reproduce 1.21.1 rules directly from snapshot block states, including NeoForge block/fluid path-type extension hooks; `SynchedEntityData` no longer has a read/write lock in 1.21.1, so the 1.20.1 `fastEntityDataAccess` mixin was removed.
- **Thread safety**: workers only read `PathSnapshot` (deep-copied `PalettedContainer`s), `MobPathProfile` and `SnapshotCollisionContext`; they never touch `Level`/`ChunkAccess`/`Entity`/`BlockEntity`.
- **Client rendering**: client rendering and entity animation/interpolation are not optimized.

---

## 7. Build

Requires JDK 21 (NeoForge 21.1.x / ModDevGradle 2.0.144, Gradle Wrapper 9.2.1). `gradle.properties` lists local JDK paths in `org.gradle.java.installations.paths`; adjust as needed.

```bash
./gradlew test          # pure-logic unit tests (JUnit 5 + NeoForge unitTest environment)
./gradlew build         # output: build/libs/fasterentity-1.21.1-1.2.1.jar
./gradlew runServer     # dev server (put eula=true into run/eula.txt on first run)
./gradlew runClient     # dev client
```

Local verification: `FE_VERIFY_PROPS=fasterentity.raycastVerify,fasterentity.startVerify,fasterentity.sensorVerify ./gradlew runServer` forwards those system properties to the dev server.

CI: `.github/workflows/build.yml` runs `./gradlew build` (including unit tests) on GitHub Actions (Ubuntu + JDK 21) and uploads the jar.

Diagnostic system properties: `-Dfasterentity.bpVerify=true` (broadphase query-by-query comparison), `-Dfasterentity.brainVerify=true` (Brain bitmap comparison), `-Dfasterentity.behaviorVerify=true` (behavior memory-condition comparison), `-Dfasterentity.raycastVerify=true` (ray-clip field-by-field comparison), `-Dfasterentity.startVerify=true` (small-region start comparison), `-Dfasterentity.sensorVerify=true` (sensor query comparison), `-Dfasterentity.itemSensorVerify=true` (item sensor comparison).

---

## 8. Project Layout

```
src/main/java/com/lisheng/fasterentity/
├── FasterEntity.java             mod entry (MODID=fasterentity, config/logging)
├── config/
│   ├── FasterEntityConfig.java   ModConfigSpec definition
│   └── FeatureFlags.java         volatile runtime flags + thread resolution
├── async/
│   ├── PathSnapshot.java         read-only section snapshot + collision scanning
│   ├── SnapshotCollisionContext.java  minimal captured collision context
│   ├── MobPathProfile.java       mob pathfinding parameter/cost snapshot
│   ├── SnapshotPathEvaluator.java  snapshot evaluator interface
│   ├── SnapshotWalkEvaluator.java  Mob-free WalkNodeEvaluator port
│   ├── SnapshotPathTypeSupport.java 1.21.1 PathType / NeoForge extension hooks on snapshot
│   ├── SnapshotFlyEvaluator.java   Mob-free FlyNodeEvaluator port (extends Walk aggregation)
│   ├── SnapshotSwimEvaluator.java / SnapshotAmphibiousEvaluator.java
│   ├── FastPathFinder.java       vanilla-compatible fast A*
│   ├── AsyncPathRequest.java     request state
│   ├── AsyncPathExecutor.java    bounded worker pool + backpressure
│   └── AsyncPathManager.java     server-thread orchestration: mirror/pending/snapshot/submit/apply/verify
├── ai/
│   ├── EntityBroadphase.java / EntityBroadphaseState.java / BroadphaseScratch.java
│   ├── EntityDistanceSorter.java stable radix/insertion distance sort
│   ├── FullBlockShapeCache.java  thread-local world-space full-block shape cache
│   ├── FastBlockClip.java        fast BlockGetter.clip (air short-circuit + direct Level section reads)
│   └── brain/                    AsyncAcquirePoiControl / AsyncYieldJobSite (async waiting Brain behaviors)
├── bridge/                       PathNavigationDuck, GoalFlagsDuck, BrainDuck, EntityIndexDuck,
│                                 EntitySectionIndexDuck, LevelChunkSectionFluidDuck, ServerEntityDuck, TrackedEntityDuck
├── mixin/                        PathNavigationMixin, MoveToTargetSinkMixin, AcquirePoiMixin, YieldJobSiteMixin,
│                                 GoalMixin, GoalSelectorMixin, BrainMixin, BehaviorMixin, SensingMixin,
│                                 NearestLivingEntitySensorMixin, NearestVisibleLivingEntitiesMixin, PoiManagerMixin,
│                                 SecondaryPoiSensorMixin, EntityMixin, LivingEntityMixin, LevelMixin,
│                                 ServerChunkCacheMixin, ChunkMapMixin, TrackedEntityMixin, ServerEntityMixin,
│                                 EntitySectionMixin, EntitySectionStorageMixin, BlockCollisionsMixin, BlockGetterMixin,
│                                 LevelChunkSectionMixin, SwimNodeEvaluatorAccessor,
│                                 AmphibiousNodeEvaluatorAccessor + accessors
├── diag/PathStats.java           atomic counters and summaries
├── bench/AiBench.java            /fasterentity pathbench benchmark
├── command/FasterEntityCommand.java  /fasterentity commands
└── event/                        mod / NeoForge game bus events (config sync, pool shutdown on server stop)
```

---

## License

Copyright (C) 2026 lisheng233, deepseek. GPL-3.0-or-later, see [LICENSE](LICENSE).
