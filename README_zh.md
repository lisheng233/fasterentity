[English](README.md) | **简体中文**

# FasterEntity

Minecraft 1.21.1 / NeoForge 21.1.x **生物 AI 加速模组**：多线程异步寻路 + 寻路 / 调度 / 实体查询 / 碰撞 / 追踪优化。

- **Mod ID**：`fasterentity`
- **包名**：`com.lisheng.fasterentity`
- **版本**：1.21.1-1.2.1
- **作者**：lisheng233, deepseek
- **许可证**：[GPL-3.0-or-later](LICENSE)
- **环境**：Minecraft 1.21.1 · NeoForge 21.1.x · Java 21

> FasterEntity 不改变生物的目标与行为规则，只把实体活动里最贵的部分算得更快，并尽量挪到主线程之外。所有优化项都可单独关闭；关闭后退回原版实现。

---

## 功能总览

| 模块 | 做法 | 默认 |
| --- | --- | --- |
| **多线程异步寻路** | 主线程捕获 16³ 区块段快照 → 工作线程池跑无 `Mob` 依赖的 A*（Walk / Fly / Swim / Amphibious）→ 结果回主线程应用；不满足条件一律回退原版同步寻路 | 开 |
| **零分配 A* 评估器** | `SnapshotWalkEvaluator`（地面）、`SnapshotFlyEvaluator`（飞行）、`SnapshotSwimEvaluator`（水生）、`SnapshotAmphibiousEvaluator`（两栖）1:1 对齐原版节点评估语义；`FastPathFinder` 对齐原版搜索规则并 O(n) 重建路径 | 随异步寻路 |
| **导航器快速路径** | `PathNavigationMixin` 合并 `navFlags`；`isDone()` / `tick()` / `getPath()` 先判 `pending == null`，无挂起请求时不进入管理器 | 开 |
| **Goal 调度** | `GoalSelector` 缓存数组替代 `availableGoals` 迭代；4 格锁数组 + 位掩码替代 `EnumMap/EnumSet`；`Goal` 4 位标志掩码缓存（`setFlags` 标脏） | 开 |
| **Brain 行为与传感器** | 行为表扁平缓存 + 运行行为位图；过期记忆追踪（只 tick 带 TTL 记忆）+ `IdentityHashMap` 记忆表；行为记忆条件版本缓存；最近活体传感器距离基数排序；POI 区块段掩码缓存；空次要职业点短路；`MoveToTargetSink` / `AcquirePoi` / `YieldJobSite` 异步寻路（归属标记 + 等待协议） | 开 |
| **实体查询与区块** | `EntitySection` 区块段内 2 格宽相网格（延迟分桶/状态桶/混合排序）+ 原始列表直读；`EntitySectionStorage` 直接坐标查表与大范围 AABB 查询修复；`Level.getChunk` 128 槽直映缓存 + `ServerChunkCache` 同 tick map 兜底 | 开 |
| **移动与碰撞** | `BlockCollisions` 显式坐标遍历、空区块段跳段、`LevelChunkSection` 直读、无 `MOVING_PISTON` 段跳过 type2 格、整方块形状缓存；`BlockGetter.clip` 射线空气短路 + 服务端 `Level` 区块段直读；无流体区域跳过流体扫描；`onClimbable` 同 tick 引用缓存；`getOnPos` / `getBlockStateOn` 同 tick 缓存 | 开 |
| **追踪与同步** | `ChunkMap.tick` 保留在线玩家区块追踪更新 + 实体追踪循环无分配化 + ticking 范围缓存；无追踪玩家时跳过 `ServerEntity.sendChanges` 包构造 | 开 |
| **视线跨 tick 复用** | 可选：每 N tick 才清空 `Sensing` 的 seen/unseen 缓存 | 关（默认 1 = 原版） |

---

## 一、多线程异步寻路

### 1.1 一次异步请求的生命周期

1. **拦截入口**：`PathNavigationMixin` 在 `PathNavigation#createPath(Set<BlockPos>, int, boolean, int, float)` 的 `HEAD` 调用 `AsyncPathManager.tryCreatePath`。
2. **镜像原版提前返回**：空目标、`mob.getY() < minBuildHeight`、`!canUpdatePath()`、已有未完成路径且目标命中缓存时直接返回。
3. **处理挂起请求**：同一导航器同时只挂一个请求（形状 = `reachRange / above / followRange / maxVisitedMultiplier`）；`moveTo` / `recomputePath` 发起的请求完成后自动应用；直接 `createPath` 的调用方在后续重试中取走已完成结果；`maxStaleTicks` 机制避免目标移动导致重试饥饿。
4. **资格判断**：不满足异步条件时回退原版同步寻路并计入对应统计（见 1.3）。
5. **主线程准备**：构建 `PathNavigationRegion`；`PathSnapshot.capture` 只深拷贝区域内的非空 16³ 区块段（`PalettedContainer.copy()`，调色板与位存储独立）；原版 `WalkNodeEvaluator` / `FlyNodeEvaluator` / `SwimNodeEvaluator` / `AmphibiousNodeEvaluator` 的 `prepare/getStart/done` 取得起点并捕获 `MobPathProfile`（评估器类型、碰撞箱、跳跃/坠落、所有 `BlockPathTypes` 代价、能力标记、水生 breaching / 两栖浅水偏好、海平面等）与最小 `SnapshotCollisionContext`。
6. **提交工作线程**：`AsyncPathRequest` 进入有界 `ThreadPoolExecutor`（守护线程 `FasterEntity-Path-N`，空闲回收），调用方本次得到 `null`。
7. **工作线程计算**：`FastPathFinder` 按 `profile.kind` 选择 `SnapshotWalkEvaluator` / `SnapshotFlyEvaluator` / `SnapshotSwimEvaluator` / `SnapshotAmphibiousEvaluator`，只读 `PathSnapshot` 与不可变参数副本，不接触 `Level`、`ChunkAccess`、`Mob`、`BlockEntity`。
8. **回到主线程**：`PathNavigation#tick()` / `isDone()` / `getPath()` 的 HEAD 注入把完成的自动应用请求写入导航；`FlyingPathNavigation` 不调用 `super.tick()`，因此 `isDone()` 钩子同时负责自动应用与清理 `navFlags`（`WaterBoundPathNavigation` / `AmphibiousPathNavigation` 使用基类 `tick()`）。无挂起请求时（绝大多数调用）只做一次字段判空即返回。

### 1.2 支持的寻路器与设计取舍

- **接管范围**：仅服务端主线程、原版精确类型 `PathFinder` + `WalkNodeEvaluator` / `FlyNodeEvaluator` / `SwimNodeEvaluator` / `AmphibiousNodeEvaluator`。`FlyNodeEvaluator` 支持 26 邻域、飞行方块路径类型与实体占位聚合；`SwimNodeEvaluator` 支持 6 方向 + 4 水平对角、`WATER`/`BREACH` 规则、`allowBreaching`（海豚）与无流体 +8 代价；`AmphibiousNodeEvaluator` 支持 `WATER`/`WATER_BORDER` 特殊规则、竖直邻域、`prefersShallowSwimming` 深水代价等（`TurtlePathNavigation` 等使用默认两栖评估器的原版导航生效；青蛙的 `FrogNodeEvaluator` 等自定义子类回退同步）。
- **Brain 生物**：`MoveToTargetSink`（村民、猪灵等执行 `WALK_TARGET` 的通用行为）在 `asyncPathfinding.brainMoveTo=true` 时走异步等待协议：请求在途时保留 `WALK_TARGET`、不启动行为、不写不可达记忆，完成/失败按原版流程处理。`AcquirePoi`（认领 POI）与 `YieldJobSite`（让出职业点）在 `asyncPathfinding.brainBehaviors=true` 时使用各自的自定义等待实现：保留原版触发条件、POI 扫描顺序、记忆写入与重试退避，仅把可达性/候选路径的 `createPath` 改为异步并在后续 tick 轮询。同一导航的挂起请求带归属标记：不同行为共享导航时不抢占、不互相取消，而是回退同步（计入 `brainBusy`）。其它需要同步结果的直接调用行为（`VillagerMakeLove` / `PrepareRamNearestTarget` / `LongJumpToRandomPos`）与未适配模组行为仍回退同步。
- **快照成本与纯计算**：主线程快照复制约十多到几十 µs/次；工作线程 A* 约数十到数百 µs/次（随搜索半径与路径长度变化），同时消除长路径造成的单 tick 尖峰。
- **宁可回退，不做猜测**：任何不确定场景都走原版同步代码。

### 1.3 回退原版同步寻路的条件

| 条件 | 统计字段 |
| --- | --- |
| 客户端或非服务端主线程 | `offThread` |
| `PathFinder` / `NodeEvaluator` 不是原版 `PathFinder` / `WalkNodeEvaluator` / `FlyNodeEvaluator` / `SwimNodeEvaluator` / `AmphibiousNodeEvaluator` 精确类型（模组自定义寻路器、青蛙 `FrogNodeEvaluator` 等） | `nonVanilla` |
| Brain 生物且请求不是已适配行为持有（`MoveToTargetSink` 受 `brainMoveTo` 控制，`AcquirePoi`/`YieldJobSite` 受 `brainBehaviors` 控制；其它行为始终同步） | `brainMob` |
| 同一导航已有其它行为持有的挂起请求（不抢占、不取消，本次回退同步） | `brainBusy` |
| 水平搜索半径超过 `asyncPathfinding.maxRadius` 或目标数 > 64 | `radius` / `other` |
| 距世界边界小于 `搜索半径 + 8` 格 | `border` |
| 需要复制的非空区块段数超过 `maxSnapshotSections` | `sections` |
| 排队任务数超过 `maxPendingTasks` 或线程池拒绝 | `queue` |
| 快照/参数捕获期间异常（记录日志并回退） | `other` |

---

## 二、算法优化

### 2.1 零分配 A* 评估器

- `SnapshotWalkEvaluator` 按 1.21.1 `WalkNodeEvaluator` 实现（`PathType`、`PathfindingContext` 语义），用可复用 `boolean[]` + 升序扫描替代每次分配 `EnumSet`，保持 FENCE / UNPASSABLE_RAIL 优先、负 malus / 最大 malus、`entityWidth <= 1 && best != OPEN && malus == 0 && 单格 getPathType == OPEN` 等规则；`SnapshotPathTypeSupport` 复刻 `getPathTypeFromState` / `getPathTypeStatic` / `checkNeighbourBlocks`（含 NeoForge `getBlockPathType` / `getAdjacentBlockPathType` 扩展点与无缓存等价状态查询），碰撞查询走快照 `noCollision`（边界附近回退同步）。
- `SnapshotFlyEvaluator` 继承 `SnapshotWalkEvaluator`（1.21.1 中 `FlyNodeEvaluator` 继承 `WalkNodeEvaluator`）：26 邻域顺序与 `isOpen/hasMalus` 组合条件、WALKABLE 额外 +1 代价、Fly 专用单格路径类型（`flyStatic`），聚合规则与 Walk 相同（含 UNPASSABLE_RAIL 与 OPEN 还原规则）。
- `SnapshotSwimEvaluator` 1:1 移植 1.21.1 `SwimNodeEvaluator`：`Direction.values()` 6 方向 + `Direction.Plane.HORIZONTAL` 4 对角邻域、`isNodeValid` / `isDiagonalNodeValid`、`WATER`/`BREACH` 接受条件、无流体格 +8 代价；方块路径类型按实体占位逐格检查 `fluidState`、1.21.1 单参 `isPathfindable(WATER)`、`isAir()`，保持循环结束后 mutable pos 落在最后一格的判定语义。
- `SnapshotAmphibiousEvaluator` 继承 `SnapshotWalkEvaluator`，按原版 `AmphibiousNodeEvaluator` 覆盖：`isAmphibious()=true`（WATER 不再下沉展开、水格 floor 为 y+0.5）、`cellBlockPathType` 先取 raw 为 WATER 时检查 6 邻 raw BLOCKED → `WATER_BORDER`、上下竖直邻域（向下跳过 TRAPDOOR）、`prefersShallowSwimming` 时 y &lt; seaLevel-10 的 WATER 邻居 costMalus +1。
- `FastPathFinder` 对齐原版多目标选择、1.5 倍启发式膨胀、曼哈顿到达判定、访问上限、并列取舍顺序，并改为 O(n) 路径重建。

### 2.2 GoalSelector 与 Goal 标志缓存

- `availableGoals` 保持 1.21.1 的 `ObjectLinkedOpenHashSet`（兼容 `getAvailableGoals()`），`tick()` / `tickRunningGoals()` 遍历按需重建的 `WrappedGoal[]` 缓存数组，去掉每 tick 的集合迭代器与 `EnumMap.entrySet().iterator()`。
- 4 格数组保存 `MOVE/LOOK/JUMP/TARGET` 锁，空槽对应 `NO_GOAL`；flag 冲突用位掩码检查。
- `GoalMixin` 在 `Goal` 上缓存由 `getFlags()` 计算的 4 位掩码，`setFlags` 时标脏；`GoalSelectorMixin` 的 cleanup/update 不再每 tick 对每个 Goal 调用 `WrappedGoal.getFlags()` + 4 次 `EnumSet.contains`。

### 2.3 Brain 行为、记忆与传感器

- **行为表扁平缓存 + 运行行为位图**：`BrainMixin` 按活动缓存 `Activity[] + BehaviorControl[][] + BehaviorControl[]` 与分组下标索引；`startEachNonRunningBehavior` 只遍历当前激活活动的分组；`long[]` 运行位图同时作为 `Behavior.Status.RUNNING` 的镜像：起始循环直接读位图跳过已运行行为（省去逐个 `getStatus()` 虚调用），`tickEachRunningBehavior` 只按位图升序调用 `tickOrStop`（顺序与原版 `getRunningBehaviors()` 一致）。关闭 `brain` 或重建缓存时按真实状态重建位图；`-Dfasterentity.brainVerify=true` 会在起始与运行循环逐位校验并修复不一致。
- **行为记忆条件版本缓存**（`BehaviorMixin`）：`BrainMixin` 维护记忆版本号（`setMemoryInternal` / `clearMemories` / 过期擦除时递增），`Behavior#hasRequiredMemories` 按「实体身份 + 记忆版本」缓存布尔结果。
- **IdentityHashMap 记忆表 + 过期记忆追踪**：`Brain` 构造完成后将 `memories` 替换为 `IdentityHashMap`；只追踪 `canExpire()` 的记忆，`forgetOutdatedMemories` 跳过永久记忆。
- **最近活体传感器排序**：`NearestLivingEntitySensorMixin` 先计算 `distanceToSqr` 原始位模式 long，`EntityDistanceSorter` 用稳定 LSD 基数排序（n > 64）/ 插入排序（n ≤ 64），n ≤ 16 走原版，结果与 TimSort 完全一致（含等距顺序）。查询本身改为通过 `LevelEntityGetterAdapter` 的 `EntitySectionStorage` 直接遍历各区块段的 `byClass(LivingEntity.class)` 列表（`EntitySectionIndexDuck.fasterentity$collectLivingInBox`，内联存活/排除/AABB 过滤），省去 `getEntitiesOfClass` 的 `EntityTypeTest`、消费者 lambda 与 `EntityAccess` 接口调用，顺序与原版一致；`-Dfasterentity.sensorVerify=true` 时对照原版查询逐元素校验。
- **物品传感器优化**（`NearestItemSensorMixin`）：直接遍历区块段 `byClass(ItemEntity.class)`（`EntitySectionIndexDuck.fasterentity$collectClassInBox`）收集范围内物品，用 `EntityDistanceSorter` 稳定排序替代 TimSort 比较器排序，过滤仍保持原版按距离升序的惰性 `wantsToPickUp / closerThan / hasLineOfSight` 顺序；`-Dfasterentity.itemSensorVerify=true` 对照原版结果。传感器结果列表按上轮规模自适应预分配，消除密集场景 `ArrayList.grow`。
- **视线缓存容量上限**：`NearestVisibleLivingEntitiesMixin` 将初始容量限制为 `min(expectedSize, 16)`。
- **POI 查询区块段掩码缓存**：`PoiManagerMixin` 按区块缓存非空 `PoiSection` 的 y 段位掩码；无 POI 区块一次哈希即返回空流；`setDirty(sectionKey)` 清缓存。
- **空次要职业点短路**：`SecondaryPoiSensorMixin` 在 `secondaryPoi().isEmpty()` 时直接 `eraseMemory(SECONDARY_JOB_SITE)`。
- **MoveToTargetSink / AcquirePoi / YieldJobSite 异步等待**：见 1.1 / 1.2；后两者由 `AsyncAcquirePoiControl` / `AsyncYieldJobSite` 实现，保留原版 OneShot 语义与全部记忆操作，仅把可达性路径改为异步轮询。

### 2.4 实体查询、区块、移动碰撞与追踪

- **区块段内 2 格宽相索引**（`EntitySectionMixin` + `EntityBroadphaseState`，`ai.fastEntityBroadphase`，toggle `broadphase`）：
  - 每个 16³ 区块段划分为 8×8×8 个 2 格子格 + 四周各 1 个子格 padding（2 格宽），共 10×10×10 = 1000 桶（6×4 bit 打包局部子格范围）；桶数组只在区块段实体数首次超过 8 时分配，稀疏段零额外内存。
  - 桶 / oversized 列表直接存 `EntityBroadphaseState`（带 `entity` 与当前 `box` 引用）；移动/尺寸变化经 `Entity.setBoundingBox` TAIL 同步。
  - 小范围查询（AABB 覆盖 ≤32 个子格）扫描相关子格：查询 AABB 六边界提升局部变量并内联严格 `<` / `>` 相交判定；多子格用查询时间戳去重；按 `order` 用混合排序（n ≤ 17 插入，更大三数取中快排）还原 `allInstances` / `byClass` 顺序；`BroadphaseScratch` 按区块段复用。
  - 大范围查询、稀疏段（`indexedCount <= 8`）或存在非 `Entity` 外部存入（`foreignAccessCount != 0`）回退原始列表；诊断属性 `-Dfasterentity.bpVerify=true` 逐查询对照原版顺序。
- **原始列表直读**（`ai.fastEntityLookup`）：`EntitySection.getEntities` 直接遍历 `ClassInstanceMultiMap` 内部 `allInstances` / `byClass` 列表，绕过 Guava 包装迭代器；`EntityTypeTest.forClass(...)` 跳过逐实体 `tryCast`。
- **`EntitySectionStorage` 直接坐标查表**：小范围 AABB 直接按坐标查 `sections` 哈希表（单 section 查询一次查表，空表直接返回），遍历顺序与原版一致（x 升序、同 x 内 sectionKey 升序）；大范围查询（如整维度 ±3e7 扫描）改为遍历已加载段、筛选并按 sectionKey 排序访问，修复原坐标立方循环导致的分钟级卡死。
- **`Level` 区块直映缓存**（`LevelMixin` + `ServerChunkCacheMixin`，`ai.fastChunkLookup`）：`Level.getChunk(int,int,ChunkStatus,boolean)` HEAD 的 128 槽直接映射缓存（服务端主线程、`ChunkStatus.FULL`、非 null；槽位 `(x*31+z*17)&127`，槽内 key/tick/`ChunkAccess`）；命中跳过 `getChunkSource` 调用与 map 查找，tick 不同自动失效。`ServerChunkCacheMixin` 保留同 tick `Long2ObjectOpenHashMap` 作为兜底。
- **寻路快照深拷贝缓存与小区域起点**（`PathSnapshot` + `AsyncPathManager` + `LevelChunkSectionMixin`）：主线程 256 槽 ThreadLocal 缓存按「区块段身份 + 内容版本（`setBlockState` / `read` 递增）+ gameTime」复用 `PalettedContainer.copy()` 只读副本，并按 tick 缓存区块列查询；`PathSnapshot.capture` 直接读区块列，不再为快照构造完整 `PathNavigationRegion`。`getStart()` 在生物站立且不在水中（或 Swim 评估器）时只用 ±16 小区域，其余回退完整区域；`-Dfasterentity.startVerify=true` 对比两者起点节点与 `MobPathProfile`。异步寻路挂起等待/回退分支也不再构造目标集副本，只在提交时复制。
- **`collisionExtendsVertically` 状态缓存**（`CollisionExtendsCache` + `EntityMixin`）：方块类未覆写 NeoForge 默认实现（仅取决于 BlockState 的 FENCES/WALLS/FenceGateBlock 判定）时，`Entity.getOnPos` 按实体最后一次 BlockState 身份缓存布尔结果；覆写了该方法的模组方块始终调用原方法。
- **`BlockCollisions` 快速遍历**（`BlockCollisionsMixin` + `LevelChunkSectionMixin`，`ai.fastBlockCollisions`）：显式 `x → y → z` 增量循环；空 chunk / 空 section 整段跳段；缓存最近区块与 `LevelChunkSection[]` 直读；type2（两个轴在扫描边界）当前 section 调色板无 `MOVING_PISTON` 时直接跳过；延迟 `pos.set` 到快速拒绝之后；整方块结果复用线程本地 64 槽 `FullBlockShapeCache`；`PlainBlockShapeCache` 对未覆写形状方法的地形类方块直接判定为整方块/空形状（跳过 `getCollisionShape` 虚调用链），结果顺序与判定优先级与原版一致。
- **`BlockGetter.clip` 射线空气短路**（`BlockGetterMixin` + `FastBlockClip`，`ai.fastBlockRaycast`，toggle `raycast`）：`clip` 是接口默认方法且 Mixin 0.8.5 接口 Mixin 不支持 `@Inject`，因此用 `@Overwrite` 委托给 `FastBlockClip`；保持原版 `traverseBlocks` 的 DDA 步进、命中优先级与 miss 结果，空气 + 空流体格直接跳过，空方块/流体形状不再调用 `clip`；对服务端 `Level` 直读 `LevelChunkSection`（缓存当前 chunk/sections、`hasOnlyAir` 段整段跳过、流体状态取同一条目的 `BlockState.getFluidState()`），省去每格两次区块与调色板读取。关闭开关时走与 `BlockGetter.clip` 等价的原版逻辑。
- **无流体区域跳过流体扫描**（`EntityMixin` + `LevelChunkSectionMixin`，`ai.fastFluidCheck`）：区块段调色板缓存 `fasterentity$hasFluid()`（`setBlockState` / `read` 失效）；AABB 不分配 deflate 对象，直接按 `min + 0.001` / `max - 0.001` 换算并去重为 chunk×section 范围检查；全无流体时跳过原版 `updateFluidHeightAndDoFluidPushing` 逐方块扫描。
- **`LivingEntity.onClimbable()` 同 tick 缓存**（`LivingEntityMixin`，`ai.fastLadderCheck`，1.21.1 使用 `getInBlockState()`）：key = `tickCount + blockPosition 引用 + AABB 引用`（`AABB` 字段 final、`setBoundingBox` 总替换引用；`BlockPos` 不可变、跨方块才换对象）；命中直接返回并在有梯子时恢复 `lastClimbablePos`；未命中时按 `LadderStateCache` 对采用 `IBlockExtension.isLadder` 默认实现的方块缓存 `BlockTags.CLIMBABLE` 结果（覆写的模组方块仍走原方法）并复用 MutableBlockPos，等价 `CommonHooks.isLivingOnLadder`（含 `fullBoundingBoxLadders` 开关）；旁观者走原版。
- **实体同 tick 方块缓存**（`EntityMixin`，`ai.fastEntityBlockCache`）：`getOnPos(float)` / `getBlockStateOnLegacy` / `getBlockStateOn` 按 `tickCount + BlockPos` 缓存一次 `level.getBlockState`。
- **追踪与同步**（`ChunkMapMixin` + `ServerEntityMixin` + `TrackedEntityMixin`，`ai.fastUnobservedTracking`）：`ChunkMap.tick` 显式注入 `tick()V` 并保留 1.21.1 的在线玩家 `updateChunkTracking` 循环，无分配地比较 `blockPosition` section 坐标与 `lastSectionPos`，16 槽缓存 `inEntityTickingRange`；无观察者且非 `ServerPlayer` 时跳过 `ServerEntity.sendChanges` 包构造（首个观察者加入前刷新 `trackedDataValues`）。

### 2.5 可选：视线缓存跨 tick 复用

`ai.lineOfSightCacheTicks` 默认 `1`（原版行为）。设为 `2..20` 时 `SensingMixin` 每 N tick 才清空一次 seen/unseen 缓存，减少重复射线检测，但视野判定最多延迟 N-1 tick，属轻微行为变化。

---

## 三、配置

`config/fasterentity-common.toml`（COMMON 配置，支持热重载并即时同步到 `FeatureFlags` / 线程池）：

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `general.logStartupStatus` | `true` | 配置加载/重载时输出一次生效状态 |
| `ai.goalSelectorOptimization` | `true` | GoalSelector 调度优化 + Goal 标志位缓存 |
| `ai.brainOptimization` | `true` | Brain 行为扁平缓存/运行位图/记忆条件缓存/过期记忆追踪/传感器排序/视线容量/POI 掩码 |
| `ai.fastEntityLookup` | `true` | `EntitySection` 原始列表直读、`forClass` 跳过 `tryCast`、`EntitySectionStorage` 直接坐标查表与大范围查询优化 |
| `ai.fastEntityBroadphase` | `true` | 区块段内 2 格宽相网格（延迟分桶/状态桶/混合排序；大范围、稀疏或存在外部存入时回退原始列表） |
| `ai.fastChunkLookup` | `true` | `Level.getChunk` 128 槽直映缓存 + `ServerChunkCache` 同 tick map 兜底 |
| `ai.fastEntityBlockCache` | `true` | 实体 `getOnPos` / `getBlockStateOn*` 同 tick 方块缓存 |
| `ai.fastBlockCollisions` | `true` | `BlockCollisions` 快速遍历 / 空段跳过 / type2 跳过 / 整方块形状缓存 |
| `ai.fastBlockRaycast` | `true` | `BlockGetter.clip` 射线空气短路 + 服务端 `Level` 区块段直读 |
| `ai.fastFluidCheck` | `true` | 无流体区域跳过 `updateFluidHeightAndDoFluidPushing` 扫描 |
| `ai.fastLadderCheck` | `true` | `LivingEntity.onClimbable()` 同 tick 引用缓存 |
| `ai.fastUnobservedTracking` | `true` | ChunkMap 追踪循环优化 + 无观察者跳过 `sendChanges` |
| `ai.lineOfSightCacheTicks` | `1` | 1 = 原版；2..20 = 视线缓存复用 N tick |
| `asyncPathfinding.enabled` | `true` | 异步寻路总开关 |
| `asyncPathfinding.brainMoveTo` | `true` | 允许 Brain `MoveToTargetSink` 等待异步结果 |
| `asyncPathfinding.brainBehaviors` | `true` | 允许已适配 Brain 行为（`AcquirePoi` / `YieldJobSite`）等待异步结果 |
| `asyncPathfinding.threads` | `0` | 0 = 自动 `clamp(核心数/2, 1, 16)`；1..32 手动指定 |
| `asyncPathfinding.maxRadius` | `64` | 允许异步的水平搜索半径上限（方块），超过同步回退 |
| `asyncPathfinding.maxStaleTicks` | `40` | 已完成结果最多保留多少 tick 仍可交给同形状后续请求；0 = 仅完全相同目标 |
| `asyncPathfinding.maxPendingTasks` | `512` | 排队任务上限，超过背压回退同步 |
| `asyncPathfinding.maxSnapshotSections` | `256` | 单次请求最多复制的非空 16³ 区块段数 |
| `asyncPathfinding.verify` | `false` | 校验模式：提交时在主线程同步算一遍原版路径并逐节点比对（诊断用） |

---

## 四、命令（权限等级 2 / OP）

| 命令 | 说明 |
| --- | --- |
| `/fasterentity status` | 开关、线程池、请求/回退/耗时/校验统计 |
| `/fasterentity stats` / `stats reset` | 查看 / 清零统计 |
| `/fasterentity verify <count>` | 接下来 N 次异步寻路逐节点对比原版（0 关闭） |
| `/fasterentity pathbench [iterations]` | 对附近实体做 Walk/Fly 真实快照 A/B 基准 |
| `/fasterentity perf` | 最近 100 tick 的 MSPT / p50 / p95 / max |
| `/fasterentity toggle <async\|brainMoveTo\|brainBehaviors\|goal\|brain\|data\|lookup\|broadphase\|chunk\|blockcache\|collision\|raycast\|fluid\|ladder\|tracking> <true\|false>`、`toggle los <1..20>` | 运行期单项开关做 A/B |
| `/fasterentity resetflags` | 恢复当前配置文件值 |

---

## 五、正确性验证与实测（1.21.1-1.2.1）

### 5.1 正确性

- **单元测试**：`./gradlew test`（NeoForge ModDevGradle `unitTest` 环境）31 项 JUnit 5 测试全部通过（`FastBlockClip` / `PlainBlockShapeCache` / `EntityDistanceSorter` / `EntityBroadphase` / `BroadphaseScratch` / `ThreadPoolConfig`）。
- **1.21.1 运行校验**（`FE_VERIFY_PROPS=fasterentity.raycastVerify,fasterentity.startVerify,fasterentity.sensorVerify` + `/fasterentity verify 30000`）：
  - 1000 抗性 V 村民 + 50 僵尸（Brain 围场）：路径逐节点 `checked=24542, mismatches=0`；射线检测 `checked=118533, mismatches=0`；传感器查询校验 3 万次 0 不一致；起点小区域/完整区域校验 0 不一致；`workerErrors=0`，全程无异常日志。
  - 水池 + 村庄场景（鱼 / 海豚 / 守卫者 / 美西螈 / 海龟 + 无业/2 级农民村民 + 30 堆肥桶）：`checked=1529, mismatches=0, workerErrors=0`；异步提交 `walk=262 / swim=1498 / amphibious=407`，`AcquirePoi=28`，无异常日志。
- 1.20.1 历史验证（round17/round19）见 `_test/round17_result.md`、`_test/round19_result.md`。

### 5.2 端到端性能（1.21.1-1.2.1，NeoForge 开发服，auto 12 线程）

| 场景 | OFF | ON | 变化 | 加速比 |
| --- | ---: | ---: | ---: | ---: |
| 1000 僵尸 + 50 抗性 V 村民（48×48 围场） | 23.92 ms/tick（p50 23.46） | **10.88 ms/tick（p50 10.33）** | **−54.5%** | **2.20×** |
| 1000 抗性 V 村民 Brain 场景（50 僵尸） | 55.59 ms/tick（p50 54.99） | **16.13 ms/tick（p50 15.85）** | **−71.0%** | **3.45×** |

- 同场同批实体交替 OFF/ON 各 3 块，每块 110 tick 稳定 + 4×1.5 s 采样；OFF 关闭全部 14 个运行期开关并设 `los=1`，ON = `resetflags`（`threads=0` 自动 12 线程）；`workerErrors=0`。
- 测试环境：Gradle `runServer`（NeoForge 21.1.249，ModDevGradle 2.0.144，Java 21），`_test/neoforge_stress` datapack（pack_format 48，1.21.1 `active_effects` 格式）；脚本 `_test/neoforge_brain_ab.py` 与 `_test/neoforge_brain_ab.jsonl`。
- 说明：1.21.1 为开发服（Mixin 走 Mojmap 名，无重映射）；绝对 MSPT 受宿主机频率影响，同场 OFF/ON 比例有效。
- 第 20 轮追加：物品传感器场景（1000 村民 + 50 僵尸 + 356 个掉落物）中 `NearestItemSensor` incl 755 → **400 ms**（−47%，物品更多情况下），`SetN.probe` 205 → 105 ms，`ArrayList.grow` 退出热点；`itemSensorVerify` 2 万次检查 0 不一致。
- 第 21 轮追加：`PlainBlockShapeCache` 在 `BlockCollisions` 中对未覆写形状方法的常见地形方块直接判定整方块/空形状，仍走原版 `getCollisionShape` 处理其它方块；新增 3 项单测（合计 31 项）。
- 第 22 轮追加：`BrainMixin` 运行位图兼作 `Behavior.Status.RUNNING` 镜像，起始行为循环直接读位图跳过已运行行为，省去逐个 `getStatus()` 虚调用；同场景 spark 中 `startEachNonRunningBehavior` inclusive 5370 → **4370 ms（−18.6%）**，handler self 1595 → 225 ms；`brainVerify` 20 万次 + `behaviorVerify` 100 万次检查 0 不一致。详见 `_test/neoforge_round20_result.md` / `neoforge_round21_result.md` / `neoforge_round22_result.md`。

---

## 六、兼容性与限制

- **仅服务端逻辑**：单机（集成服务器）与专用服务器生效；客户端安装无害，客户端侧异步入口直接返回。
- **Brain 生物**：异步覆盖 `MoveToTargetSink`（`brainMoveTo`）与 `AcquirePoi` / `YieldJobSite`（`brainBehaviors`）；其它需要同步结果的直接 `createPath` 行为（`VillagerMakeLove`、`PrepareRamNearestTarget`、`LongJumpToRandomPos`）及未适配的模组行为回退同步；关闭对应开关后回到原版同步实现。
- **寻路器范围**：`PathFinder` / `NodeEvaluator` 非上述四种原版精确类型时同步回退；水生 / 两栖原版导航（鱼、海豚、守卫者、溺尸水生导航、美西螈、海龟）走异步，青蛙的 `FrogNodeEvaluator` 等自定义子类及模组自定义寻路器不在异步范围内。
- **首次调用延迟**：异步 `createPath` 首次返回 `null`，结果在后续 tick 到达；`moveTo`/`recomputePath` 自动应用；极端只调用一次且把 `null` 当永久失败的模组 Goal 可能受影响（可关闭 `asyncPathfinding.enabled`）。
- **快照一致性**：一次寻路看到提交瞬间的世界；之后的方块变化由下一次寻路处理；`maxStaleTicks` 允许短时复用已完成结果。
- **碰撞/流体语义**：快照碰撞使用捕获的实体上下文，世界边界附近回退同步；依赖其它实体碰撞或自定义流体的生物可能回退/不适用异步；校验模式可发现差异。
- **性能上限**：快照复制在主线程；搜索半径超过 `maxRadius` 或非空区块段超过 `maxSnapshotSections` 时回退同步。
- **1.21.1 寻路类型**：快照评估器不走服务器 `PathTypeCache`，直接按快照方块状态复刻 1.21.1 规则并调用 NeoForge 方块/流体路径类型扩展点；`SynchedEntityData` 在 1.21.1 已无读写锁，因此移除了 1.20.1 的 `fastEntityDataAccess` mixin。
- **线程安全**：工作线程只读 `PathSnapshot`（深拷贝 `PalettedContainer`）、`MobPathProfile` 与 `SnapshotCollisionContext`，不访问 `Level`/`ChunkAccess`/`Entity`/`BlockEntity`。
- **客户端渲染**：不优化客户端渲染与实体动画/插值。

---

## 七、构建

需要 JDK 21（NeoForge 21.1.x / ModDevGradle 2.0.144，Gradle Wrapper 9.2.1）。`gradle.properties` 中 `org.gradle.java.installations.paths` 指向本机可用 JDK 列表，可按环境调整。

```bash
./gradlew test          # 纯逻辑单元测试（JUnit 5 + NeoForge unitTest 环境）
./gradlew build         # 产物 build/libs/fasterentity-1.21.1-1.2.1.jar
./gradlew runServer     # 开发服务器（首次需 run/eula.txt 写入 eula=true）
./gradlew runClient     # 开发客户端
```

本地验证：`FE_VERIFY_PROPS=fasterentity.raycastVerify,fasterentity.startVerify,fasterentity.sensorVerify ./gradlew runServer` 会把对应系统属性透传给开发服。

CI：`.github/workflows/build.yml` 在 GitHub Actions（Ubuntu + JDK 21）上执行 `./gradlew build`（含单元测试）并上传 jar。

诊断系统属性：`-Dfasterentity.bpVerify=true`（宽相逐查询对照）、`-Dfasterentity.brainVerify=true`（Brain 位图对照）、`-Dfasterentity.behaviorVerify=true`（行为记忆条件对照）、`-Dfasterentity.raycastVerify=true`（射线裁剪逐字段对照）、`-Dfasterentity.startVerify=true`（小区域起点对照）、`-Dfasterentity.sensorVerify=true`（传感器查询对照）、`-Dfasterentity.itemSensorVerify=true`（物品传感器对照）。

---

## 八、目录结构

```
src/main/java/com/lisheng/fasterentity/
├── FasterEntity.java             模组入口（MODID=fasterentity，注册配置/日志）
├── config/
│   ├── FasterEntityConfig.java   ModConfigSpec 定义
│   └── FeatureFlags.java         volatile 运行期开关 + 线程数解析
├── async/
│   ├── PathSnapshot.java         只读区块段快照 + 碰撞扫描
│   ├── SnapshotCollisionContext.java  主线程捕获的最小碰撞上下文
│   ├── MobPathProfile.java       生物寻路参数/代价表快照
│   ├── SnapshotPathEvaluator.java  快照评估器接口
│   ├── SnapshotWalkEvaluator.java  无 Mob 依赖的 WalkNodeEvaluator 移植
│   ├── SnapshotSwimEvaluator.java / SnapshotAmphibiousEvaluator.java
│   ├── SnapshotPathTypeSupport.java 1.21.1 PathType/NeoForge 扩展点快照移植
│   ├── SnapshotFlyEvaluator.java   无 Mob 依赖的 FlyNodeEvaluator 移植（继承 Walk 聚合）
│   ├── FastPathFinder.java       对齐原版规则的快速 A*
│   ├── AsyncPathRequest.java     请求状态
│   ├── AsyncPathExecutor.java    有界线程池 + 背压
│   └── AsyncPathManager.java     主线程调度：镜像/挂起/快照/提交/自动应用/校验
├── ai/
│   ├── EntityBroadphase.java / EntityBroadphaseState.java / BroadphaseScratch.java
│   ├── EntityDistanceSorter.java 最近实体距离稳定基数/插入排序
│   ├── FullBlockShapeCache.java  线程本地整方块世界坐标形状缓存
│   ├── FastBlockClip.java        BlockGetter.clip 快速实现（空气短路 + Level 区块段直读）
│   └── brain/                    AsyncAcquirePoiControl / AsyncYieldJobSite（Brain 行为异步等待实现）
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
├── diag/PathStats.java           原子计数器与摘要
├── bench/AiBench.java            /fasterentity pathbench 基准
├── command/FasterEntityCommand.java  /fasterentity 命令
└── event/                        mod / NeoForge 游戏总线事件（配置同步、停服关池）
```

---

## 许可

Copyright (C) 2026 lisheng233, deepseek。GPL-3.0-or-later，见 [LICENSE](LICENSE)。
