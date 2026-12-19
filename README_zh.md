[English](README.md) | **简体中文**

# FasterAI

**Minecraft 1.20.1 / Forge 47.x 生物 AI 加速模组：多线程异步寻路 + 寻路/调度算法优化。**

- 包名：`com.lisheng.fasterentity`
- Mod ID：`fasterai`
- 作者：**lisheng233, deepseek**
- 许可证：[GPL-3.0-or-later](LICENSE)
- 环境：Minecraft 1.20.1 · Forge 47.x · Java 17

> FasterAI 不改变生物的目标与行为规则，只把 AI 中最贵的部分算得更快、并尽量挪到主线程之外。

---

## 功能总览

| 模块 | 做法 | 默认 |
| --- | --- | --- |
| **多线程异步寻路** | 主线程捕获 16³ 区块段快照 → 工作线程池用无 Mob 依赖的评估器跑 A* → 结果在主线程应用；不满足条件一律回退原版同步寻路 | 开 |
| **快速 A* 评估器** | `SnapshotWalkEvaluator` 用可复用 `boolean[]` 消除每次 `getBlockPathType` 的 `EnumSet` 分配与 lambda 缓存查询；`FastPathFinder` 对齐原版搜索规则并改为 O(n) 路径重建 | 随异步寻路 |
| **GoalSelector 调度** | 缓存数组替代 `LinkedHashSet` 迭代器；4 格锁数组 + 位掩码替代 `EnumMap/EnumSet` 查找；语义对齐原版 | 开 |
| **Brain 行为与传感器优化** | 行为表扁平缓存与零分配遍历；过期记忆追踪（只 tick 带 TTL 记忆）；最近活体传感器预计算距离 + 稳定归并排序；POI 查询按区块缓存非空段位掩码；支持 `MoveToTargetSink` 异步寻路 | 开 |
| **实体查询与实体数据** | `EntitySection` 区块段内 2 格宽相网格索引（延迟分桶）+ 原始实体列表直读；`EntitySectionStorage` 按坐标直接查表；`SynchedEntityData` 无锁读取；`BlockCollisions` 快速遍历；无追踪玩家跳过 `ServerEntity.sendChanges` | 开 |
| **视线结果跨 tick 复用** | 可选：每 N tick 才清空 `Sensing` 的 seen/unseen 缓存 | 关（默认 1，保持原版） |

所有功能都可在 `config/fasterai-common.toml` 中单独开关；关闭后对应路径走回原版实现。

---

## 一、多线程异步寻路

### 1.1 一次异步请求的生命周期

1. **拦截入口**：`PathNavigationMixin` 在 `PathNavigation#createPath(Set<BlockPos>, int, boolean, int, float)` 的 `HEAD` 调用 `AsyncPathManager.tryCreatePath`。
2. **镜像原版提前返回**：空目标、`mob.getY() < minBuildHeight`、`!canUpdatePath()`、已有未完成路径且目标命中缓存时直接返回，和原版顺序一致。
3. **处理挂起请求**：同一导航器同一时间只挂一个请求（形状 = `reachRange / above / followRange / maxVisitedMultiplier`）：
   - 未完成：`moveTo(...)` / `recomputePath()` 发起的请求等待完成；探测请求不会因为目标随机刷新而被取消；
   - 已完成：目标坐标完全一致，或结果在 `maxStaleTicks` 内仍新鲜，则取走并返回；自动应用型请求还会把路径写入导航；
   - 目标位置变化（例如追击的生物每 tick 移动）不会让调用方陷入「反复重试却永远拿不到结果」的饥饿。
4. **资格判断**：不满足异步条件的请求回退原版同步寻路，并计入对应原因（见 1.3）。
5. **主线程准备**：
   - 构建与原版相同的 `PathNavigationRegion`；
   - 捕获区块快照：只深拷贝区域内的**非空 16³ 区块段**（`LevelChunkSection#getStates().copy()`，调色板与位存储均独立），得到线程安全的只读 `PathSnapshot`；
   - 在 `prepare(region, mob)` 期间调用原版 `WalkNodeEvaluator` / `FlyNodeEvaluator` 的 `getStart()` 得到起点节点，同时捕获 `MobPathProfile`（碰撞箱尺寸、跳跃高度、最大坠落距离、所有 `BlockPathTypes` 的寻路代价、门/栅栏/浮水能力、主手物品、`isDescending` 等）与 `SnapshotCollisionContext`。
6. **提交工作线程**：`AsyncPathRequest` 进入有界 `ThreadPoolExecutor`（守护线程 `FasterAI-Path-N`，优先级略低于主线程，空闲 30 秒回收）。调用方本次得到 `null`。
7. **工作线程计算**：`FastPathFinder` + `SnapshotWalkEvaluator`（地面）/ `SnapshotFlyEvaluator`（飞行）只读快照与参数副本，完全不接触 `Level` / `ChunkAccess` / `Mob`。
8. **回到主线程**：
   - `moveTo(double,double,double,double)`、`moveTo(Entity,double)`、`recomputePath()` 发起的请求带 `autoApply` 标记；结果完成后在 `tick()` / `isDone()` / `getPath()` 的 `HEAD` 自动落到导航（`stop()` 或显式 `moveTo(非空 Path)` 会取消挂起请求）；
   - 直接调用 `createPath(...)` 的调用方（如 `MeleeAttackGoal.canUse`）在后续调用中取走已完成的结果。

### 1.2 设计取舍

- **快照成本在主线程**：`PathSnapshot.capture` 需要遍历区域内的区块段并复制非空段。9 节点短路径基准约 7.6–15.6 µs；僵尸半径 36 的压力场景约 **20–27 µs/次**（预热后，短时统计 56 µs），纯工作线程计算约 **125–183 µs/次**。主线程净节省约 100–160 µs/次寻路，同时消除了长路径造成的单 tick 尖峰。
- **大脑生物（Brain）的异步寻路**：村民、猪灵等使用 `MoveToTargetSink`，该行为在 `createPath` 返回 `null` 时会直接清除 `WALK_TARGET`。`asyncPathfinding.brainMoveTo=true`（默认）时，`MoveToTargetSinkMixin` 为这类请求单独实现了等待语义（请求在途时保留 `WALK_TARGET`、不启动行为、不写不可达记忆；完成后成功/失败都按原版流程走），因此 `MoveToTargetSink` 的寻路可异步执行。其它直接调用 `createPath/moveTo` 的 Brain 行为仍回退原版同步寻路，避免它们把 `null` 当成永久失败；关闭 `brainMoveTo` 后 Brain 生物全部走原版同步寻路。
- **宁可回退，不做猜测**：任何不确定场景都走原版同步代码，正确性优先于覆盖率。

### 1.3 回退原版同步寻路的条件

| 条件 | 计数器名 |
| --- | --- |
| 客户端或非服务端主线程 | `offThread` |
| 导航器的 `PathFinder` / `NodeEvaluator` 不是原版 `PathFinder` / `WalkNodeEvaluator` / `FlyNodeEvaluator` 精确类型（模组自定义寻路器） | `nonVanilla` |
| 生物 Brain 有行为表或传感器（`BrainMixin` 实现 `BrainDuck` 判断），且不是已适配异步的 `MoveToTargetSink` 请求（`brainMoveTo=false` 时包括它） | `brainMob` |
| 水平搜索半径 `(int)(followRange + reachRange)` 超过 `asyncPathfinding.maxRadius` 或目标数 > 64 | `radius` / `other` |
| 距世界边界小于 `搜索半径 + 8` 格 | `border` |
| 需要复制的非空区块段数超过 `maxSnapshotSections` | `sections` |
| 排队任务数超过 `maxPendingTasks` 或线程池拒绝 | `queue` |
| 快照/参数捕获期间出现异常（会记录一次日志并回退） | `other` |

---

## 二、算法优化

### 2.1 零分配 A* 评估器（异步寻路的计算内核）

- **消除 EnumSet 分配**：原版 `WalkNodeEvaluator#getBlockPathType` 每评估一个方块就 `EnumSet.noneOf(BlockPathTypes.class)` 并迭代。`SnapshotWalkEvaluator` 用可复用的 `boolean[] seen` + 升序枚举扫描，选择规则（先 FENCE / UNPASSABLE_RAIL，再按 malus 负值/最大、`OPEN && malus == 0 && entityWidth <= 1`）与原版逐条一致；`SnapshotFlyEvaluator` 按 Fly 规则实现（26 邻域、WALKABLE +1、Fly 3 参方块路径类型、聚合时不查 UNPASSABLE_RAIL 特例、OPEN 判定不要求 entityWidth<=1），并支持 Forge 扩展的 `BlockPathTypes`。
- **手动缓存查询**：节点表、方块类型缓存、碰撞缓存改为 `get` + 手动 `put`，去掉 `computeIfAbsent` 的 lambda 调用；`getBlockPathTypeStatic` 直接复用原版静态实现（传入快照 reader）。
- **碰撞语义对齐**：`PathSnapshot.noCollision` 复刻 `BlockCollisions` 的 Cursor3D 扩展扫描流程，但使用主线程捕获的 `SnapshotCollisionContext`（脚底 Y、`isDescending`、主手物品、水/岩浆 `canStandOnFluid`），而不是 `CollisionContext.empty()`，从而让脚手架、细雪、液体等对方块形状敏感的方块与原版结果一致。
- **O(n) 路径重建**：原版 `reconstructPath` 反复 `list.add(0, node)`（O(n²)）；`FastPathFinder` 改为尾插后 `Collections.reverse`。
- **搜索规则 1:1 对齐**：多目标、1.5 倍启发式膨胀、曼哈顿到达判定、访问上限、目标 `HashMap` 构造与并列取舍顺序均与原版 `PathFinder` 保持一致（`/fasterai pathbench` 用真实快照逐节点比对）。

### 2.2 GoalSelector 调度优化

- 目标列表 `availableGoals` 仍是原来的 `LinkedHashSet`（兼容 `getAvailableGoals()`），但 `tick()` / `tickRunningGoals()` 遍历按需重建的 `WrappedGoal[]` 缓存数组，去掉每 tick 的 `LinkedHashSet` 迭代器与清理阶段的 `EnumMap.entrySet().iterator()`。
- 用 4 格数组保存 `MOVE/LOOK/JUMP/TARGET` 锁（`Goal.Flag` 只有这 4 个），空槽对应原版 `NO_GOAL` 的语义（`priority < Integer.MAX_VALUE` 才可替换）。
- 标志冲突用缓存的 4 位掩码检查：`GoalMixin` 在 Goal 首次查询时由 `getFlags()` 计算掩码并缓存，`setFlags` 时标脏；`GoalSelectorMixin` 不再每 tick 对每个 Goal 调用 `WrappedGoal.getFlags()` 再做 4 次 `EnumSet.contains`，不分配迭代器。仅当 Goal 真正启动时才遍历 `goal.getFlags()` 写入 4 格锁数组。
- 保留原版 profiler 节点名（`goalCleanup` / `goalUpdate` / `goalTick`）与判断顺序；`addGoal/removeGoal/removeAllGoals` 的 TAIL 注入只负责标脏缓存。

### 2.3 Brain 行为、记忆与传感器优化

- **行为表扁平缓存 + 运行中行为位图**：`BrainMixin` 把 `availableBehaviorsByPriority` 按原遍历顺序拍平成 `Activity[] + BehaviorControl[][] + BehaviorControl[]` 缓存（`addActivity*` / `removeAllBehaviors` / Forge `copyFromBuilder` 时标脏重建），并按活动额外建立「分组下标」索引（分组下标升序 = 原版遍历顺序）；`startEachNonRunningBehavior` 每 tick 只取当前激活活动对应的分组，多个活动时按分组下标升序归并，严格保持原版顺序；`tryStart` 成功后置位 `long[]` 运行中行为位图（下标即 `allBehaviors` 下标），`tickEachRunningBehavior` 只按位图升序调用 `tickOrStop`（顺序与原版 `getRunningBehaviors()` 完全一致），`stopAll`/缓存重建/状态变化时同步清理；去掉每 tick `getRunningBehaviors()` 新建 `ObjectArrayList` 以及全表扫描。诊断属性 `-Dfasterai.brainVerify=true` 每 tick 对比位图与全表扫描结果（压测 60 万+ Brain tick 0 不一致）。
- **行为记忆条件缓存**（`BehaviorMixin`）：`Behavior#hasRequiredMemories` 每次 `tryStart` 都会遍历 `entryCondition` 并调用 `Brain#checkMemory`；`BrainMixin` 维护一个记忆版本号（`setMemoryInternal` / `clearMemories` / 过期擦除时递增），`BehaviorMixin` 按「实体身份 + Brain 记忆版本」缓存上次布尔结果，版本不变时直接返回，版本变化才重新检查。诊断属性 `-Dfasterai.behaviorVerify=true` 每次缓存命中都重新计算并比对（压测 200 万+ 次命中 0 不一致）。
- **IdentityHashMap 记忆表 + 过期记忆追踪**（参考 26.3 `MemorySlot` 思路，不改原版 `memories` 结构）：`Brain` 构造完成时把 `memories` 从 `HashMap` 替换为按对象身份查找的 `IdentityHashMap`（`MemoryModuleType` 是单例键，语义不变，`get/put/checkMemory` 更省）；`BrainMixin` 用 `IdentityHashMap` 只跟踪 `canExpire()` 的记忆；`forgetOutdatedMemories` 只遍历这些项，永久记忆完全跳过；`setMemoryInternal` 的 TAIL 同步追踪表并校验当前值仍是同一 `ExpirableValue` 实例，避免外部直接改写 `memories` 导致误擦除；`clearMemories` 清空追踪表。
- **最近活体传感器排序**：`NearestLivingEntitySensorMixin` 对 `NearestLivingEntitySensor#doTick` 改为先一次性计算 n 个 `distanceToSqr` 并转成非负 double 原始位模式（long），再用 `EntityDistanceSorter` 做稳定排序：n > 64 使用稳定 LSD 基数排序（8 位一趟，仅对有差异的字节执行，跳过全同字节；临时数组按线程复用），n ≤ 64 使用插入排序，n ≤ 16 仍走原版 `list.sort`；排序结果与原版 TimSort 完全一致（含等距顺序），避免 `n·log n` 次 `distanceToSqr` 虚调用与比较开销。微基准 n=1000：基数排序约 12.7 µs/次，原归并排序约 112.7 µs/次。
- **视线缓存初始容量上限**：`NearestVisibleLivingEntitiesMixin` 把视线判定缓存的初始容量从「整个邻居列表大小」限制为最多 `min(expectedSize, 16)`，避免 1000 只村民同屏时每个传感器都预分配约 1000 容量的大哈希表。
- **POI 查询区块段掩码缓存**：原版 `PoiManager#getInChunk` 每次查询对每个区块遍历全部 24 个 y 分段，逐个 `getOrLoad` + 装箱 + `Optional` + 嵌套 `Stream`。`PoiManagerMixin` 为每个区块缓存「哪些 y 分段存在 `PoiSection`」的位掩码：无 POI 的区块只需一次哈希查找返回空流；有 POI 的区块只访问非空分段并继续调用原版 `PoiSection#getRecords`（过滤/顺序/惰性一致）。POI 增删/票变更会走 `PoiManager#setDirty(sectionKey)`，此时清除对应区块缓存以重建；高度超过 64 个分段的维度自动回退原版。
- **空次要职业点短路**（`SecondaryPoiSensorMixin`）：村民 `SecondaryPoiSensor#doTick` 原版每 40 tick 对 9×5×9 = 405 个方块逐个 `level.getBlockState`，再检查方块是否在当前职业的 `secondaryPoi()` 集合中；对无职业村民（集合为空）这 405 次查询必然无结果。快速路径在 `secondaryPoi().isEmpty()` 时直接执行原版 `brain.eraseMemory(SECONDARY_JOB_SITE)` 并返回，语义完全一致，1000 村民场景中该传感器从 profile 中消失。
- **Brain 生物异步寻路（`MoveToTargetSink`）**：见 1.1 / 1.2。`MoveToTargetSink` 是村民 / 猪灵等执行 `WALK_TARGET` 的通用行为，`tryComputePath` 对 `createPath` 返回 `null` 会按不可达处理并擦除 `WALK_TARGET`。`MoveToTargetSinkMixin` 在 `asyncPathfinding.brainMoveTo=true` 时为其 `createPath` 带上「允许 Brain 异步」标记：
  - 请求在途时 `checkExtraStartConditions` 返回 `false` 但保留 `WALK_TARGET`，不启动行为、不写 `CANT_REACH_WALK_TARGET_SINCE`、不进入随机兜底；后续 tick 再次检查时 `createPath` 取走已完成结果；
  - 成功则完全按原版 `start()` 流程启动行为；失败（包括超时/无路径）则完全按原版失败与随机位置兜底逻辑处理；
  - `AsyncPathManager` 对这类请求要求目标坐标完全一致（目标或形状变化立即替换请求），不把旧目标的路径用到新目标上；
  - 其它直接调用 `createPath` / `moveTo` 的 Brain 行为仍回退原版同步寻路。

### 2.4 实体查询、碰撞与实体同步优化

- **`EntitySection` 原始列表直读**（`EntitySectionMixin` + `ClassInstanceMultiMapAccessor`，`ai.fastEntityLookup`）：原版 `EntitySection#getEntities`（AABB 重载与 `EntityTypeTest` 重载）通过 `ClassInstanceMultiMap.iterator()` 的 Guava `Iterators.unmodifiableIterator` 包装或 `Collections.unmodifiableCollection` 包装遍历。spark 在 1000 村民 / 1000 村民+50 僵尸场景中显示这些包装迭代器的 `hasNext/next` 占服务器线程自耗时约 8%~11%。现在直接按相同顺序遍历内部 `allInstances` / `byClass` 原始列表，判定条件（AABB 相交、`EntityTypeTest.tryCast`、`consumer.accept().shouldAbort()`）与原版完全一致。对于 `EntityTypeTest.forClass(...)` 返回的匿名测试，`tryCast` 只做 `baseClass.isInstance`，而按类缓存的列表已保证全部是 `baseClass` 实例，因此直接跳过逐实体 `tryCast`（自定义 `EntityTypeTest` 如 `EntityType` 仍逐个转换）。
- **区块段内 2 格宽相索引**（`EntitySectionMixin` + `EntityMixin` + `ai.EntityBroadphase*`，`ai.fastEntityBroadphase`，toggle `broadphase`）：
  - 每个 16³ 区块段内部划分为 8×8×8 个 2 格见方的子格，四周各加 1 格 padding 以覆盖普通实体碰撞箱跨出属主区块段边界的情况，共 10×10×10 = 1000 个桶（6×4 bit 打包局部子格范围）；桶数组只在区块段实体数首次超过 8（索引真正启用）时才分配，稀疏区块段不额外占内存，仅非空子格创建小 `ArrayList`；
  - 实体加入/移出区块段时挂在 `EntitySection.add/remove`，同段移动/尺寸变化通过 `Entity.setBoundingBox` 的 TAIL 通知更新（打包的局部子格范围不变时直接返回，零桶操作）；碰撞箱超出 padding 的超大实体（如末影龙）进入独立的 `oversized` 列表每次查询按顺序检查；
  - 区块段缓存 3 个 padding 基准坐标与按 2 格对齐的局部 cell 索引；桶 / oversized 列表直接存 `EntityBroadphaseState`（带 `entity` 反向引用与当前 `box` 引用），查询时不再对每个候选做接口转换、取状态与 null 检查，候选 AABB 过滤直接读 `state.box`；
  - 小范围查询（实体碰撞/挤压/小范围 AABB，覆盖子格数 ≤32）只扫描相关子格：用状态上的查询时间戳去重（跨多子格实体只收集一次），按 `order` 用混合排序（n ≤ 17 插入排序，更大用三数取中快排）还原 `allInstances` / `byClass` 的原始顺序，再按原顺序调用 consumer（提前 `shouldAbort` 语义不变）；暂存 `BroadphaseScratch` 按区块段复用，省去每查询 ThreadLocal 查找；第 13 轮把查询 AABB 的 6 个边界提升为局部变量并内联严格 `<` / `>` 相交判定（每个候选少读 6 次 `box` 字段），早退条件用维护的 `foreignAccessCount` 替代每查询 `storage.size()` 虚调用，`oversized` 列表内实体唯一且不与桶重叠，不再写/查去重时间戳；
  - 大范围查询（如 32×32 的 `NearestLivingEntitySensor`）或空段/实体很少的段（先判 `indexedCount <= 8`，避免读 volatile 开关与 `storage.size()`）直接回退原始列表顺序遍历，避免去重与排序开销；
  - 每个区块段维护 `indexedCount`，与 `storage.size()` 不一致时（例如存在非 `Entity` 的 `EntityAccess` 或直接构造的 `EntitySection`）自动回退原始列表遍历，保证不会漏查；诊断属性 `-Dfasterai.bpVerify=true` 会在每次宽相查询时与原始列表结果逐一比对并记录不一致次数（第 10 轮 1000 僵尸压测 180 万+ 次查询 0 不一致；第 8 轮 160 万+ 次、历史 280 万次均 0 不一致）。
- **`EntitySectionStorage` 直接坐标查表 + 大范围查询优化**（`EntitySectionStorageMixin` + `EntitySectionStorageAccessor`，`ai.fastEntityLookup`）：原版 `forEachAccessibleNonEmptySection` 对 AABB 覆盖的每个 x 列构造 `LongAVLTreeSet.subSet(...).iterator()` 并扫描该列所有区块段再做 y/z 过滤；实体碰撞/挤压每 tick 调用上千次。小范围查询直接按坐标多层循环查 `sections` 哈希表，只访问 AABB 范围内的区块段；只覆盖单个区块段的 AABB 直接一次 `sections.get(SectionPos.asLong(x,y,z))`，`sections` 为空时直接返回。遍历顺序与原版完全一致（x 有符号升序；同一 x 内按 sectionKey 升序，即 z、y 位模式升序）。大范围查询（例如模组用整个维度 ±3e7 的包围盒扫描实体）改为遍历已加载区块段并按 sectionKey 排序后访问，复杂度与已加载段数相关（避免坐标立方循环卡死与原版逐列 `subSet` 的百毫秒级尖峰；见 5.14 节）。
- **`SynchedEntityData` 无锁读取**（`SynchedEntityDataMixin`，`ai.fastEntityDataAccess`）：原版 `get(accessor)` → `getItem(accessor)` 每次都会 `ReentrantReadWriteLock.readLock().lock()/unlock()`，实际只是对 `itemsById`（`Int2ObjectOpenHashMap`）做一次 int 索引查找。spark 在旧 Brain 场景里显示 lock/unlock 合计占服务器线程约 11%。服务端实体数据只在主线程读写，这里与 Lithium 的 `data_tracker.no_locks` 思路一致跳过热路径读锁，其它 `packDirty/assignValues` 等仍保持原锁；关闭后原版加锁路径照常执行。
- **`BlockCollisions` 快速遍历**（`BlockCollisionsMixin` + `Cursor3DAccessor`，`ai.fastBlockCollisions`）：实体移动碰撞每 tick 对每只生物遍历移动 AABB 外扩 1 格的三维区域。快速路径在保持原版遍历顺序（x 最快、y 次之、z 最慢，与 `Cursor3D` 的 index 公式一致）与判定优先级的前提下：
  - 用显式增量坐标循环替代 `Cursor3D.advance()` 的取模/除法运算，类型判定（inside/face/edge/corner）直接比较坐标是否在边界上；区域耗尽时用 `Cursor3DAccessor` 把原版游标 index 置为 end，再交给原版 `computeNext` 返回 `endOfData()`；
  - 空气/空区块段整段跳过：chunk getter 为 null，或当前 16³ 区块段为 null / `hasOnlyAir` 时，同一 chunk 内当前 y/z 下剩余 x 全部是空气，直接跳到该 chunk 末尾（`curX = min(chunkEndX, maxX)`）；非空 section 内的空气方块仍逐格 `state.isAir()` 跳过；
  - 缓存最近区块及其 `LevelChunkSection[]`（非调试世界），按 y 缓存当前 section，直接 `section.getBlockState(x&15,y&15,z&15)`，省去逐格 `LevelChunk.getBlockState` 与段索引查找；
  - **edge 型格子（type==2）跳过**（第 12 轮）：原版 type==2 只接受 `MOVING_PISTON`，而 `LevelChunkSectionMixin` 在区块段调色板上缓存 `fasterai$hasMovingPiston()`（`maybeHas(state -> state.is(Blocks.MOVING_PISTON))`，`setBlockState` / 网络 `read` 时失效）；当前 section 调色板不含 MOVING_PISTON 时，type==2 格子直接跳过，不再读取方块状态（1000 僵尸围场统计中非空气 type2 拒绝约 740 万次 / 3500 万格）；
  - **推迟 `pos.set`**：类型/形状快速拒绝在 `pos.set` 之前完成，只为真正调用 `getCollisionShape` / `isSuffocating` / 结果提供器的方块更新 `MutableBlockPos`；
  - **实心整方块位移形状缓存**（`FullBlockShapeCache`）：`shape == Shapes.block()` 时不再每次 `shape.move(x,y,z)` 新建 `ArrayVoxelShape` + 3 个 `OffsetDoubleList`，改为按坐标在线程本地 64 槽直接映射缓存中复用不可变的世界坐标整方块形状（统计中每 15 s 约 155 万次命中该分支）；
  - 非满方块在 `move()` 前先检查 `isEmpty()`，空形状不再构造位移形状。
  由运行期开关 `ai.fastBlockCollisions`（toggle `collision`）控制；关闭时原版 `computeNext` 照常执行。
- **无流体区域跳过流体扫描**（`EntityMixin` + `LevelChunkSectionMixin`，`ai.fastFluidCheck`，toggle `fluid`）：Forge 的 `Entity.updateFluidHeightAndDoFluidPushing(Predicate)` 每 tick 对每个实体 AABB 内所有方块调用 `level.getFluidState`。`LevelChunkSectionMixin` 在 16³ 区块段上缓存「调色板是否可能含非空流体方块」（`maybeHas(state -> !state.getFluidState().isEmpty())`，仅遍历调色板条目；`setBlockState` 与网络 `read` 时失效）。`EntityMixin` 在该方法 HEAD 检查实体 AABB 覆盖的所有区块段：若全部无流体（且所涉 chunk 都是已加载 `LevelChunk`），原版循环不会产生任何 `interimCalcs` 更新、也不会改变任何状态，直接返回；遇到未加载/非 `LevelChunk` getter 或任一 section 含流体时保守回退原版完整扫描。第 15 轮优化：不再 `deflate(0.001)` 分配新 AABB，直接由碰撞箱边界计算等价方块范围；检查粒度从逐方块（约 36 次 section 检查/实体 tick）改为去重后的 chunk×section 范围（通常 1~2 个 section），每 tick 自耗时从 145 ms 降到 115 ms。
- **无追踪玩家时跳过 `ServerEntity.sendChanges`**（`ServerEntityMixin`，`ai.fastUnobservedTracking`）：原版 `ChunkMap.tick` 对所有处于 entity ticking 范围的实体调用 `sendChanges()`，即使 `TrackedEntity.seenBy` 为空也会构造位置/朝向/速度/实体数据包并广播到空集合。spark 在无玩家在线压测中显示 `sendChanges/sendDirtyEntityData` 合计占服务器线程约 7%~11%。`ServerEntityMixin` 通过 `addPairing/removePairing` 维护追踪观察者计数：计数为 0 且实体不是 `ServerPlayer` 时直接跳过 `sendChanges()`；首个观察者加入前刷新 `trackedDataValues`，随后 `sendChanges` 会按原版补发位置/朝向/脏数据。关闭开关后原版逻辑照常执行。
- **ChunkMap 实体追踪 tick 无分配化**（`ChunkMapMixin` + `ChunkMapAccessor` + `TrackedEntityMixin`，同属 `ai.fastUnobservedTracking`）：原版 `ChunkMap.tick` 对每个被追踪实体每 tick 都 `SectionPos.of(entity)` 新建 `SectionPos`、`sectionPos.chunk().toLong()` 新建 `ChunkPos` 并调用 `SectionPos.equals` 与 `DistanceManager.inEntityTickingRange`。重写后的循环直接用 `entity.blockPosition()` 计算 section 坐标与 `lastSectionPos` 的 x/y/z 比较（只有真的跨段才分配新 `SectionPos` 并 `updatePlayers`），用 `ChunkPos.asLong(sx,sz)` 得到 chunk key，并在同一 tick 内用 16 槽直接映射缓存 `inEntityTickingRange` 结果；在调用 `sendChanges()` 前还通过 `ServerEntityDuck#fasterai$shouldSync()` 判断是否需要同步（与 `ServerEntityMixin` 同一判定：有观察者或是 `ServerPlayer`），无观察者时连方法调用都省去；逻辑与顺序与原版一致。
- **`Level` / `ServerChunkCache` 主线程 FULL 区块同 tick 缓存**（`LevelMixin` + `ServerChunkCacheMixin`，`ai.fastChunkLookup`，toggle `chunk`）：原版只有 4 槽 `lastChunk` 缓冲，而高速 AI/寻路/碰撞每 tick 会在同一批区块上反复查询（`Level.getBlockState`/`getChunkForCollisions`、`PathNavigationRegion` 构造对每只生物遍历约 64 个区块等），4 槽缓冲几乎每轮未命中并反复进入 `getChunkFutureMainThread` 与 map 查找。第 11 轮统计显示 1000 僵尸围场每 tick 约 5~8 万次 FULL 查询、命中率 99.97%，但每 tick 活跃区块仅 8~21 个。现在：
  - `LevelMixin` 在 `Level.getChunk(int,int,ChunkStatus,boolean)` 前加一层 **128 槽直接映射缓存**（槽位 `(x*31+z*17)&127`，槽内保存 key、tick、`ChunkAccess`）：仅服务端主线程、仅 `ChunkStatus.FULL`、仅非 null 结果；命中直接返回，跳过 `getChunkSource().getChunk(...)` 与哈希查找；tick 不同自动失效，无需清表；未命中走后续逻辑并在 RETURN 写入槽位。
  - `ServerChunkCacheMixin` 保留「当前 gameTime 内已加载 FULL 区块」的 `Long2ObjectOpenHashMap<ChunkAccess>` 作为未命中兜底（覆盖直接调用 `chunkSource.getChunk` 的路径）；HEAD 命中直接返回，未命中走原版并在 RETURN 缓存，gameTime 变化整表清空（每 tick 自动失效，不返回跨 tick 卸载/重建的旧区块；区块对象本身不变，tick 内方块更新实时可见）。
- **实体同 tick 方块状态查询缓存**（`EntityMixin`，`ai.fastEntityBlockCache`，toggle `blockcache`）：`getOnPos(float)` / `getBlockStateOnLegacy()` / `getBlockStateOn()` 按 `tickCount + BlockPos` 缓存 `level.getBlockState` 结果，避免 `Entity.move`/`getOnPosLegacy`/`getBlockStateOnLegacy` 在同一 tick 内对同一支撑方块重复查区块；tick 变化自动失效。
- **`LivingEntity.onClimbable()` 同 tick 结果缓存**（`LivingEntityMixin`，`ai.fastLadderCheck`，toggle `ladder`）：Forge 默认 `fullBoundingBoxLadders=true`，每次 `onClimbable()` 都遍历碰撞箱覆盖的所有方块、逐个 `level.getBlockState` 并做 `CLIMBABLE` 标签查询（`Holder.Reference → SetN.contains`）；而 `onClimbable()` 会被 `isPushable()`（密集挤压时每对相邻实体都会调用）与 `aiStep` 每 tick 多次触发。这里按 `tickCount + blockPosition 引用 + AABB 引用` 缓存同 tick 结果（`AABB` 字段均为 final 且 `setBoundingBox` 总替换引用，`BlockPos` 不可变、`blockPosition()` 只在跨方块时换新对象，因此两次引用比较即可代表当前碰撞箱/方块位置，命中时无需再做 6 次 `floor/ceil` 与 9 个整数字段比较），命中时直接返回并在存在梯子时恢复 `lastClimbablePos`；未命中时才调用原版 `ForgeHooks.isLivingOnLadder`；旁观者走原版。spark 中 `SetN.probe` 从 815 ms 降到 325 ms（−60%），`onClimbable` inclusive 从 970 ms 降到 315 ms（−67%）；第 9 轮进一步改为引用比较后，1000 僵尸围场 20 s profile 中 `LivingEntity.onClimbable` 自耗时从 295 ms 降到 225 ms（−24%）。

### 2.5 可选：视线缓存跨 tick 复用

- 原版 `Sensing#tick` 每 tick 清空 seen/unseen，导致同一对生物每 tick 重复射线检测。
- 配置 `ai.lineOfSightCacheTicks=N`（2..20）时每 N tick 才清空一次，最多复用 `(N-1)` 个额外 tick 的结果；**默认 1（完全原版行为）**。
- 实测（见下）在 396 僵尸场景下 2 与 1 的 MSPT 差异在噪声内，且会带来最多 1 tick 的视野延迟，所以默认关闭，仅在 spark 显示 `hasLineOfSight` 为热点时建议尝试。

---

## 三、配置

`config/fasterai-common.toml`（COMMON 配置，支持运行期重载并即时同步到 `FeatureFlags` / 线程池）：

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `general.logStartupStatus` | `true` | 配置加载/重载时输出一次生效状态 |
| `ai.goalSelectorOptimization` | `true` | GoalSelector 调度优化 |
| `ai.brainOptimization` | `true` | Brain 行为扁平缓存/过期记忆追踪/最近活体传感器排序/视线缓存容量上限/POI 区块段掩码缓存 |
| `ai.fastEntityDataAccess` | `true` | `SynchedEntityData.getItem` 跳过读写锁直接读取 |
| `ai.fastEntityLookup` | `true` | `EntitySection` 原始列表直读 + `EntitySectionStorage` 直接坐标查表 + `forClass` 测试跳过重复 `tryCast` |
| `ai.fastEntityBroadphase` | `true` | 区块段内 2 格宽相网格索引（小范围 AABB 查询走子格桶；大范围/不一致时回退原始列表） |
| `ai.fastChunkLookup` | `true` | `Level.getChunk` 128 槽直映缓存 + `ServerChunkCache.getChunk` 同 tick map 兜底（按 gameTime 失效） |
| `ai.fastEntityBlockCache` | `true` | 实体 `getOnPos` / `getBlockStateOnLegacy` / `getBlockStateOn` 的同 tick 方块状态缓存 |
| `ai.fastBlockCollisions` | `true` | `BlockCollisions` 显式坐标遍历 + 空区块段跳段 + `LevelChunkSection` 直读 |
| `ai.fastFluidCheck` | `true` | 实体流体扫描快速跳过（区块段缓存是否含流体；AABB 全无流体时直接返回） |
| `ai.fastLadderCheck` | `true` | `LivingEntity.onClimbable()` 同 tick 结果缓存（`tickCount + blockPosition 引用 + AABB 引用` 命中直接返回） |
| `ai.fastUnobservedTracking` | `true` | 实体追踪/同步优化：`ChunkMap.tick` 无分配 section 比较 + ticking 范围缓存；无追踪玩家时跳过 `ServerEntity.sendChanges` 包构造（玩家自身除外） |
| `ai.lineOfSightCacheTicks` | `1` | 1 = 原版；2..20 = 视线缓存复用 N tick（轻微行为变化） |
| `asyncPathfinding.enabled` | `true` | 异步寻路总开关 |
| `asyncPathfinding.brainMoveTo` | `true` | 允许 Brain 生物的 `MoveToTargetSink` 等待异步寻路结果（其它 Brain 行为仍同步回退） |
| `asyncPathfinding.threads` | `0` | 0 = 自动 `clamp(核心数/2, 1, 4)`；1..32 可手动指定 |
| `asyncPathfinding.maxRadius` | `64` | 允许异步的水平搜索半径上限（方块），超过回退同步（僵尸实体目标 35+16=51；村民 `MoveToTargetSink` 48+8=56） |
| `asyncPathfinding.maxStaleTicks` | `40` | 已完成结果最多保留多少 tick 仍可交给后续同形状请求；0 = 只接受完全相同的目标集合 |
| `asyncPathfinding.maxPendingTasks` | `512` | 排队任务上限，超过即背压回退同步 |
| `asyncPathfinding.maxSnapshotSections` | `256` | 单次请求最多复制多少个非空 16³ 区块段，超过回退同步 |
| `asyncPathfinding.verify` | `false` | 校验模式：每次提交时在主线程同步算一遍原版路径，完成后逐节点比对（诊断用，增加主线程开销） |

---

## 四、命令（权限等级 2 / OP）

| 命令 | 说明 |
| --- | --- |
| `/fasterai status` | 当前开关、线程池、请求/回退/耗时/校验统计 |
| `/fasterai stats` / `stats reset` | 查看 / 清零统计 |
| `/fasterai verify <count>` | 临时校验接下来 N 次异步寻路（0 关闭）；完成后看 `checked / mismatches` |
| `/fasterai pathbench [iterations]` | 寻找 64 格内一只可用的寻路生物（地面或飞行），在同一份真实世界快照上对比原版 `PathFinder+WalkNodeEvaluator/FlyNodeEvaluator` 与 `FastPathFinder+Snapshot` 的耗时和逐节点一致性（主线程会短暂卡顿） |
| `/fasterai perf` | 最近 100 tick 的 avg / p50 / p95 / max 与估算 TPS |
| `/fasterai toggle async\|brainMoveTo\|goal\|brain\|data\|lookup\|broadphase\|chunk\|blockcache\|collision\|fluid\|ladder\|tracking <true\|false>`、`toggle los <1..20>` | 运行期开关单项做 A/B；`resetflags` 恢复配置文件值 |

---

## 五、正确性验证与实测

测试环境：Windows 11 · Intel Core Ultra 9 275HX · JDK 17 · Forge 47.3.0 专用服务器（`runServer`，开发环境） · 超平坦预设（基岩 + 2 层泥土 + 草方块，地表 y=-61） · 无玩家在线，`forceload` 保持实体 ticking · 工作线程 4（自动）。

### 5.1 路径结果逐节点比对

`/fasterai verify` 在每次提交异步任务时，**同时在主线程用原版 `PathFinder` 算一遍同一目标**，工作线程完成后比对：`canReach`、`target`、节点数、每个节点的 `(x,y,z)`；不一致会输出 WARN 并计数。

- 压力测试存档中累计校验 **1269 次**（四段：61 + 34 + 382 + 792），**mismatches = 0**。其中 382 次来自 24 只僵尸 / 8 只再生 V 村民的追逐场景；792 次来自 396 只僵尸 + 24 只再生 V 村民压力场景。
- 默认配置（`lineOfSightCacheTicks=1`）下全新启动后再跑 `/fasterai verify 500`：496 次完成比对、4 次在完成前被新请求取代（`superseded=4`），**mismatches = 0**，`workerErrors = 0`。
- 合计 **1765 次**异步寻路校验，**0 次不一致**；`null = 0`（平坦世界内所有目标均可达）。
- `pathbench` 两轮 A/B（冷启动 40 次 + 热身后 60 次）共 100/100 次输出路径逐节点一致。

> 局限：上述早期校验在超平坦世界完成，未覆盖水生生物与模组自定义寻路器；飞行生物已支持（`FlyNodeEvaluator`，见 5.15 节，含 39 条指令复杂障碍场 pathbench 与实战 verify 0 不一致）。其它场景可用 `/fasterai verify` 在你自己的世界中继续采样。

### 5.2 同快照 A/B 基准（`/fasterai pathbench`，平坦地形，10 个目标，路径均为 9 节点）

| 场景 | 原版 `PathFinder + WalkNodeEvaluator` | FasterAI `FastPathFinder + Snapshot` | 纯计算加速比 | 主线程快照捕获 | 输出一致性 |
| --- | --- | --- | --- | --- | --- |
| 冷 JIT（首次基准，40 次，生物：牛） | 249.27 µs/次 | 149.66 µs/次 | **1.67×** | 15.6 µs（9 个区块段） | 40/40 一致 |
| 热 JIT（压力运行后，60 次，生物：僵尸） | 47.12 µs/次 | 40.34 µs/次 | **1.17×** | 7.6 µs（9 个区块段） | 60/60 一致 |

- 短路径 + 平坦地形下纯计算加速约 **1.17–1.67×**（JIT 状态与地形复杂度影响明显；复杂地形每次 `getBlockPathType` 都会触发原版 EnumSet 分配，预期收益更大）。
- 在 396 僵尸压力场景的稳定运行统计中（关闭校验，`/fasterai status` / A/B 脚本）：
  - `avgSnapshot = 20–27 µs`（A/B 脚本预热后），短时统计中可见 56 µs；`avgCompute = 125–183 µs`；`avgSections = 40–41`；`maxCompute` 偶发 1–3.6 ms（JIT/大搜索尾延迟）。
  - 异步路径的核心收益不只是计算加速，而是把每次约 40–250 µs 的寻路计算从主线程挪到 4 个工作线程，主线程只保留约 8–56 µs 的快照复制与结果应用。
- 典型请求 `autoApplied` 占绝大多数；`consumedExact/consumedStale` 说明探测请求的取回机制在工作；`superseded` 很少。

### 5.3 端到端 MSPT（396 僵尸追逐 24 只再生 V 村民；每阶段前 `spreadplayers` 重置僵尸位置）

> 说明：本节早期测试脚本用 `ActiveEffects Id:10b` 给村民加的是 **再生 V（Regeneration V）**（1.20.1 中抗性提升的数值 Id 是 11）。新版的 48×48 压力测试（5.4 节）已修正为真正的 **抗性提升 V（Resistance V，Id 11，Amplifier 4）**。

交替 A/B（每阶段重置僵尸分布、清统计、预热 5 s、采样 3 次 `/fasterai perf`）：

| 阶段 | 平均 tick | p95 tick | 阶段内异步请求 |
| --- | --- | --- | --- |
| 异步寻路 ON #1 | 4.99 ms | 6.80 ms | 807 |
| 异步寻路 OFF #1 | 5.55 ms | 7.43 ms | 0（全走原版同步） |
| 异步寻路 ON #2 | 5.32 ms | 6.94 ms | 434 |
| 异步寻路 OFF #2 | 5.73 ms | 7.32 ms | 0 |
| 异步寻路 ON #3 | 4.92 ms | 6.93 ms | 491 |
| 异步寻路 OFF #3 | 5.70 ms | 7.39 ms | 0 |

- 异步 ON 平均 **5.08 ms/tick**，OFF 平均 **5.66 ms/tick**：本场景约 **−0.58 ms/tick（约 −10%）**，p95 从约 7.38 ms 降到 6.89 ms。
- 其余单项结果（同脚本，两对交替）：
  - **GoalSelector 优化**：ON 5.35 / 4.97 ms（平均 5.16），OFF 5.45 / 5.39 ms（平均 5.42）；方向为正向但差异接近运行间噪声（约 5%），主要因为该场景耗时由寻路主导。
  - **视线缓存 2 vs 1**：ON 5.29 / 5.04 ms vs OFF 5.03 / 5.31 ms，**无显著差异**，因此默认改为 1（关闭）。
  - **Brain 优化**：24 只村民的 Brain 遍历占比太小，未在 MSPT 上单独分辨；该优化是确定性的「去掉每 tick 每只 Brain 生物一个 ArrayList 分配」，建议在大量村民/猪灵场景用 spark 验证。
- 说明：以上为单机超平坦合成场景、无玩家在线、开发环境 JVM；真实服务器受地形、模组、玩家数量、JIT 状态影响，绝对值会不同。`/fasterai toggle` 可在你的实际场景中快速做 A/B。

### 5.4 48×48 高密度围场压力测试（1000 僵尸 + 50 抗性 V 村民，16 线程；v1.0.0 数据）

完整场地、方法、逐轮数据、ASCII 地图与原始日志见 [`_test/stress_48x48_result.md`](_test/stress_48x48_result.md)；复现脚本为 `_test/arena_layout.py` + `_test/stress_48x48.py`。

- **场地**：超平坦仅一层基岩（`y=-64`），禁用结构生成、关闭自然刷怪（`doMobSpawning=false`、`spawn-monsters/animals=false`、`spawn-npcs=true`）；内侧 48×48（x,z=0..47），四周 10 格高石砖围墙；基础地面草方块（`y=-63`），4 组 1–3 格高的平原式台地/山丘，1 条 2×15 格深沟（露出基岩）、5×5 浅水池、5 段橡木栅栏、4 段 2 格高圆石墙、4 根 2×2×3 石砖柱；共 2182 个可生成格。
- **生物**：1000 只僵尸 + 50 只带**抗性提升 V**（`Id:11b, Amplifier:4b`，已用 `data get` 确认 `minecraft:resistance`）的村民，按确定性种子分散在 2182 个空格上（50 只村民最小两两间距 6 格；377 只僵尸与 12 只村民位于台地上）；`maxEntityCramming=0` 防止高密度踩踏减员。
- **配置**：`asyncPathfinding.threads = 16`；ON = 全部优化开启 + 16 线程；OFF = `async=false, goal=false, brain=false, los=1`（全部原生逻辑）。每轮重建全部生物、按 tick 预热 160 tick、6 次采样（每 2.5 s 一次，100 tick 滚动窗口），三组交替测量（另有 1 轮 OFF 预热不计入）。

| 轮次 | 配置 | avg MSPT | p50 | p95 | 最大单 tick | 实际 TPS |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | **ON 16 线程** | **16.88 ms** | 16.39 ms | 19.04 ms | 21.93 ms | 20.00 |
| 1 | OFF | 25.37 ms | 24.69 ms | 33.34 ms | 38.17 ms | 20.00 |
| 2 | **ON 16 线程** | **16.47 ms** | 16.21 ms | 19.20 ms | 24.16 ms | 20.05 |
| 2 | OFF | 23.09 ms | 22.25 ms | 28.41 ms | 37.78 ms | 19.97 |
| 3 | **ON 16 线程** | **15.90 ms** | 15.66 ms | 18.19 ms | 19.88 ms | 19.98 |
| 3 | OFF | 23.18 ms | 23.30 ms | 29.75 ms | 39.54 ms | 19.97 |
| 均值 | **ON 16 线程** | **16.42 ms** | 16.09 ms | **18.81 ms** | 21.99 ms | 20.01 |
| 均值 | **OFF** | **23.88 ms** | 23.41 ms | **30.50 ms** | 38.50 ms | 19.98 |

- **差距**：平均 tick 降低 **7.46 ms（−31.2%）**，p95 降低 **11.69 ms（−38.3%）**，OFF/ON 平均 tick 加速比 **1.45×**；单 tick 最差峰值从 39.54 ms 降到 24.16 ms。两组都维持 20 TPS，ON 距 50 ms 预算的余量从约 26.1 ms 提高到 33.6 ms。
- **稳定性**：所有轮次（含预热）开始/结束均为 1000 僵尸 / 50 村民；ON 三轮 `workerErrors=0`、`null=0`；`poolThreads=16` 确认 16 个工作线程参与；约 **750 次异步请求/秒**（三轮提交 17,994 / 17,597 / 18,581 次，每轮约 23.5–24 s）；50 只 Brain 村民按设计计入 `brainMob` 同步回退（463–504 次/轮），其它回退原因全部为 0。
- **异步耗时**：ON 三轮 `avgSnapshot = 12.8–13.4 µs`、`avgCompute = 81.0–93.7 µs`、`avgSections = 40.3–40.8`；`maxCompute` 偶发 4.1–8.6 ms（首次计算/GC 尾延迟）。

### 5.5 与 Radium、Where's My Brain 的同场对比（48×48 围场，独立生产服；v1.0.0 数据）

完整数据、版本/哈希、场景说明与机制分析见 [`_test/prod_matrix_result.md`](_test/prod_matrix_result.md)。本轮使用**独立 Forge 1.20.1-47.3.0 生产服务器**（`fasterai-1.0.0.jar` 生产包 + CurseForge/Modrinth 生产 jar），同时验证了生产 jar 的 Mixin 与命令正常。参测：Radium Reforged `0.12.3+git.e2cf570`、Where's My Brain `1.2-SNAPSHOT` + Architectury `9.2.14+forge`；另做「无 Mixin 观察者 jar」纯模组对照。

**同 JVM 配对 A/B（预热 260 tick，5 次采样）**：

| 会话 | 配置 | 平均 MSPT | p95 | 结论 |
| --- | --- | ---: | ---: | --- |
| 仅 FasterAI | OFF（原版） | 29.22 ms | 36.53 ms | — |
| 仅 FasterAI | **ON（16 线程）** | **18.28 ms** | **20.85 ms** | **−10.94 ms（−37.4%），1.60×**；约 20,000 次异步请求/轮，`workerErrors=0` |
| FasterAI + Radium | Radium only（FA OFF） | 13.13 ms | 15.72 ms | Radium 单独在该会话很快，但跨启动方差很大（其它轮次 22.97–33.37 ms） |
| FasterAI + Radium | **Radium + FasterAI** | **12.76 ms** | **15.04 ms** | 仅再降 0.37 ms（−2.8%）；兼容无报错 |

**预热 260–300 tick 后的交叉矩阵（代表值）**：

| 组合 | 平均 MSPT | p95 | 说明 |
| --- | ---: | ---: | --- |
| 原版（FA OFF） | 24.5–25.7 ms | 32.5–32.8 | 多轮 23.6–29.5；run2 的 36.9 ms 为宿主争用异常未计入 |
| FasterAI 16T | 17.9–20.0 ms | 20.8–38.3 | 配对 18.0–18.5 ms；开发服 16.4–16.9 ms |
| Radium 0.12.3 | 12.8–33.4 ms | 14.7–70.1 | 跨启动方差极大；纯 Radium（无 FasterAI Mixin）也有 31.56 ms 轮次，非惰性 Mixin 干扰 |
| WMB 默认 | 28.1–30.0 ms | 62.6–74.1 | 三轮一致；p50 仅 20–24 ms，但每 8 tick 同步爆发拉高均值/尾延迟 |
| WMB fair（关 DAB+regionalTPS） | 25.9–36.3 ms | 36.3–66.5 | 单独无收益 |
| Radium + WMB（默认） | 8.4–9.3 ms* | 14.8–16.3 | *预热充分两轮；早期轮次 18.4–20.5 ms |
| FasterAI + Radium | 11.5–13.0 ms | 12.7–15.4 | 预热后最稳的「保持原版 AI 频率」组合 |
| FasterAI + WMB（默认） | 12.46 ms* | 22.34 | *预热后；WMB 使异步请求 22.8k → 5.3k（约 −77%） |
| FasterAI + WMB fair | 18.0–19.6 ms | 21.6–23.1 | 与单开 FasterAI 持平，兼容无额外收益 |
| **ALL3（FasterAI + Radium + WMB 默认）** | **7.8–8.0 ms*** | **14.3–14.5** | *预热 260/300 两轮 7.99 / 7.76；run1（160 tick）12.19；全场最低 |

**机制与结论**：
- **WMB 默认走「少干活」路线**：本场景无玩家在线，DAB 把所有 1000 僵尸判为 `distant`（倍率 8），且它们在同一 tick 生成、相位对齐 → 每 8 tick 一次 1000 只僵尸同时跑 AI 的爆发尖峰。因此 WMB 单开中位数低但均值和 p95 反而比原版差（纯 WMB 对照同样复现）。真实服务器中玩家 32 格内的生物是 `near`（倍率 1）且自然错峰生成，结论不能直接外推。
- **ALL3 的 7.8–8.0 ms 是「WMB 降频 + Radium 优化 + FasterAI 16 线程卸载」叠加的结果**；FasterAI+Radium 则在不改变 AI 执行频率的前提下达到 11.5–13.0 ms，约比原版快 2 倍、比单开 FasterAI 再快约 35%。
- 所有组合生物数量始终 1000/50，FasterAI 开启的变体 `workerErrors=0`、`null=0`、TPS≈20；所有变体均可正常启动并完成采样。GC 暂停很小（约 0.3–0.4 s/40 s，单次最大 15–55 ms），不是 60–120 ms 抖动的来源。
- 这些数字来自单机、人工围场、无玩家在线；不同 1.20.1 Forge 移植分支（Radium 0.12.4 / Re-Reforged、WMB 其它版本）与真实整合包请用 `/fasterai toggle` + `/fasterai perf` 复测。

### 5.6 Brain 优化与 spark 测试（仅 FasterAI + spark，独立生产服）

完整记录、profile 对照表、逐项开关 A/B 与验证细节见 [`_test/spark_brain_result.md`](_test/spark_brain_result.md)，代表性 `.sparkprofile` 位于 `_test/spark_profiles/`。

- **环境**：独立 Forge 1.20.1-47.3.0 生产服务器，`mods/` 仅 `fasterai-1.1.0.jar` + `spark-1.10.53-forge.jar`；spark 内置 Java 引擎 `--interval 5 --thread *` 采集约 36 s（Windows 不支持 async-profiler）；场景为 `stress` datapack 的 1000 村民（calm）、1000 村民 + 50 僵尸（hostile）与 1000 僵尸 + 50 村民（48×48 原始场景），`threads=16`。
- **关键热点变化（hostile 场景服务器线程占比，spark）**：
  - 旧 build（仅旧 BrainMixin）：`SynchedEntityData` 读锁 lock+unlock **10.94%**、Guava `Iterators$1.hasNext` **7.16%**、`PoiManager.lambda$getInChunk$5` self **6.78%**（`AcquirePoi` incl 13.24%）、`WalkNodeEvaluator` incl 24.22%（`MoveToTargetSink` incl 53.17%）；
  - Brain 算法/实体查询优化后：读写锁与 Guava 包装迭代器热点消失，`PoiManager` incl 降到 **0.28%**，`AcquirePoi` 降到 **0.85%**；剩余主热点变成 `MoveToTargetSink` 的同步寻路（`WalkNodeEvaluator` 30.45%、`PathNavigation` 32.50%）；
  - 再加入 Brain `MoveToTargetSink` 异步寻路与 `maxRadius=64` 后：`WalkNodeEvaluator` 降到 **0.78%**，`PathNavigation` 3.89%，`MoveToTargetSink` 7.25%（主要是 `AsyncPathManager` 3.86% + `PathSnapshot.capture` 2.15%）；当前最大活跃热点变为 `EntitySection.getEntitiesFast` 11.79%（去掉包装后实体碰撞/挤压宽相 AABB 扫描的真实成本）。
- **同实例开关 A/B（最终 build，hostile 场景，2 轮 × 9 s，`/fasterai perf` 滚动平均）**：

| 模式 | 平均 MSPT（两轮） | 相对全开 | 说明 |
| --- | ---: | ---: | --- |
| 全开（ON） | **35.98 ms**（36.11 / 35.85） | — | TPS≈20，`submitted≈5700/9s`，`workerErrors=0` |
| `brainMoveTo=false` | 50.92 ms（49.08 / 52.77） | **+41.5%** | 村民 MTT 回到同步寻路（`brainMob≈5400`） |
| `brain=false` | 47.41 ms（49.07 / 45.76） | **+31.8%** | 关闭扁平缓存/记忆追踪/传感器排序/POI 掩码缓存 |
| `lookup=false` | 38.00 ms（37.19 / 38.81） | +5.6% | 关闭 EntitySection 快速遍历 |
| `data=false` | 37.44 ms（35.38 / 39.49） | +4.1% | 关闭 SynchedEntityData 无锁读取 |

- **calm 场景（1000 村民）**：最终 spark profile 中已无 `PoiManager`/读写锁/Guava 迭代器热点，活跃热点为 `EntitySection.getEntitiesFast` 12.38%、Brain `startEach` handler 5.99%、`BlockCollisions` 5.51%、`EntityDistanceSorter.mergeSort` 5.06%、`getEntitiesTypedFast` 4.14%、`tickEach` 3.26%；`PoiManager` incl 仅 0.51%。同实例 A/B：`brain=false` +15.0%、`lookup=false` +7.6%；`brainMoveTo=false` 在该场景噪声内持平（村民寻路调用少）。采集期间 avg≈30.9 ms、p50≈29.8 ms、TPS=20.0。
- **原始 48×48（1000 僵尸 + 50 村民）**：最终 build 同会话 A/B `async=true` 约 27.5–31.3 ms vs `async=false` 40.71 ms（约 −28%），TPS≈20；Spark 中服务器线程约 64% 为空闲等待，活跃热点为 `EntitySection.getEntitiesFast` 6.17%、`BlockCollisions` 3.47%、`Level.getChunk` 2.97%、`PathSnapshot.capture` 1.38%。
- **正确性与稳定性**：hostile 最终 build `/fasterai verify 300` → `checked=288, mismatches=0`（覆盖村民 `MoveToTargetSink` 异步路径）；POI 功能测试中放置堆肥桶前 5 只测试村民无职业点记忆，放置后全部获得 `potential_job_site [24,-62,24]`（验证掩码缓存失效与发现）；所有压测轮次实体数量稳定、`workerErrors=0`、`null=0`、无 Mixin/运行时异常。
- **说明**：spark 内置 Java 引擎采样本身与宿主机负载会带来明显抖动（跨时段同场景可漂移 20%+），上表单开关对照均为同一运行实例内交替测量；`Unsafe.park` 为服务器跑满 20 TPS 的空闲等待时间，不计入开销。`EntityDistanceSorter`、`BlockCollisions` 与实体碰撞宽相（`EntitySection` 扫描）是当前剩余的主要热点。

### 5.7 第二轮优化与复测（包名 `com.lisheng.fasterentity`）

在 5.6 基础上继续优化，并按要求把 Java 包名/group 改为 `com.lisheng.fasterentity`（`src/main/java/com/lisheng/fasterentity`、mixin `package` 同步更新；modId/命令 `/fasterai` 保持不变）。本轮新增/强化：

- `BrainMixin`：按活动建立分组下标索引（`startEachNonRunningBehavior` 只访问激活活动对应的分组，多活动按原版分组下标升序归并）。
- `EntityDistanceSorter`：改为小段插入排序 + 自底向上迭代归并、双数组乒乓交替。
- `EntitySectionMixin`：`EntityTypeTest.forClass(...)` 测试省去冗余 `tryCast`（列表本身已按 baseClass 过滤）。
- `BlockCollisionsMixin`（`ai.fastBlockCollisions`，toggle `collision`）：空气/空形状提前跳过；`LevelChunk` 走缓存 `LevelChunkSection[]` 直接读方块状态，避免逐格 `LevelChunk.getBlockState`。
- `ServerEntityMixin`（`ai.fastUnobservedTracking`，toggle `tracking`）：没有追踪玩家时跳过 `sendChanges` 包构造（`ServerPlayer` 自身除外，首个观察者加入前刷新 `trackedDataValues`）。

**spark 热点对比（hostile 1000 村民 + 50 僵尸，服务器线程 self/incl）**：

| 热点 | 5.6 最终 profile（`03_final_hostile`） | 本轮 profile（`07_round2_hostile`） |
| --- | ---: | ---: |
| `ServerEntity.sendDirtyEntityData` + `sendChanges` | 4.11% + 1.81%（约 2385 ms） | **0%（未进前列）** |
| `EntityDistanceSorter` 排序（self） | `mergeSort` 3.74%（1505 ms） | `sortByDistanceSquared` 2.39% + `insertionSort` 0.84%（1310 ms）；calm 场景 5.06% → 1.99% |
| `LevelChunk.getBlockState`（BlockCollisions 调用） | 合计在 `BlockCollisions` 自耗时中 | 直接 `LevelChunkSection` 读取后不再出现（calm/hostile 均未进前列） |
| `EntitySection` 查询 | AABB 11.79% + typed 3.58%（self） | AABB `getEntitiesFast` 6.64% + 内联 lambda 2.07% + typed 4.45%（总计约 13%，AABB 路径下降约 25%~30%） |
| `Brain.startEachNonRunningBehavior` handler | 5.42%（2180 ms） | 6.13%（2485 ms，主要剩激活分组内逐个 `getStatus/tryStart`；跨 profile 受宿主波动影响） |
| `BlockCollisions` handler | 4.24%（1705 ms） | 6.75%（2740 ms；宿主/内联归属变化大，见下方同实例 A/B） |

**同实例开关 A/B（宿主噪声较大，均为同一运行实例交替测量）**：

- hostile（1000 村民 + 50 僵尸，9 s/轮 × 2 轮）：`tracking=true` **38.78 ms** vs `tracking=false` **46.33 ms**（约 −16%）；`collision=true` 38.83 ms vs `collision=false` 39.75 ms（约 −2.3%）；`brain=false` 约 59.1 ms（Brain 优化关闭明显变慢）。
- calm（1000 村民，9 s/轮 × 2 轮）：全开 43.99 ms；`lookup=false` 47.13 ms（+7.1%）；`collision=false` 46.35 ms（+5.4%）；`brain=false` 69.30 ms（+57.5%）；`tracking=false` 42.13 ms（该场景 ServerEntity 占比小，噪声内）。
- 原始 48×48（1000 僵尸 + 50 村民）：全开约 28–31 ms（TPS 20.0，`workerErrors=0`）；`tracking` 开关在噪声内。

**正确性/稳定性**：

- hostile 最终 build `/fasterai verify 300` → `checked=298, mismatches=0`，`workerErrors=0`、`null=0`、`brainMob=0`、`radius=0`，实体数量 1000 村民 + 50 僵尸稳定。
- POI 功能测试（全开与 `brain=false` 对照）：在 (24,-62,36) 放置堆肥桶后，5 只测试村民中 1 只成功认领职业点（出现 `potential_job_site` 或 `job_site`，随后变为 Farmer）；堆肥桶 POI 票数有限，其余村民保持重试，与原版行为一致（早先 5.6 里“5 只全部获得”的表述有误，实际是 `limit=1` 多次查询同一只村民）。
- 日志无 Mixin 注入失败/运行时异常；spark 仍由 `--interval 5 --thread *` 采集约 36 s。`Unsafe.park` 是 20 TPS 空闲等待。

### 5.8 实体宽相索引验证与实测

实现见 2.4；新增 `ai.fastEntityBroadphase`（运行期 toggle `broadphase`），并用诊断属性 `-Dfasterai.bpVerify=true` 做了逐查询对照。

**正确性校验（`-Dfasterai.bpVerify=true`）**：在 hostile（1000 村民 + 50 僵尸）、calm（1000 村民）、原始 48×48（1000 僵尸 + 50 村民）三个场景连续运行约 50 s，每次宽相查询都与原始 `allInstances` 顺序遍历结果逐一比对（实体集合、数量、顺序）；日志统计 **checks 超过 2,800,000、mismatches = 0**（无任何“宽相索引校验不一致”日志）。

**同实例开关 A/B（9 s/轮 × 2，交替测量；宿主噪声较大）**：

| 场景 | `broadphase=true` | `broadphase=false` | 变化 |
| --- | ---: | ---: | ---: |
| hostile 1000 村民 + 50 僵尸 | **39.86 ms**（41.35 / 38.37） | 42.53 ms（43.15 / 41.92） | **−6.3%** |
| calm 1000 村民 | **41.57 ms**（42.89 / 40.25） | 46.66 ms（53.21 / 40.11） | **−10.9%** |
| 原始 48×48 1000 僵尸 + 50 村民 | **29.86 ms**（33.18 / 26.53） | 33.30 ms（33.11 / 33.49） | **−10.3%** |

所有轮次 `workerErrors=0`、实体数量稳定。

**Spark 热点对比（hostile，服务器线程）**：profile `10_broadphase_hostile.sparkprofile`（13:22:22，开启宽相）对比 `07_round2_hostile.sparkprofile`（未开启宽相）：

- `EntitySection` AABB 查询（碰撞/挤压小范围查询）：`getEntitiesFast` 6.64%（2695 ms）+ 内联 lambda 2.07%（840 ms）≈ 3535 ms → 宽相后 **1995 ms**（`tryQueryIndexed` incl 1365 ms，其中 self 890 ms；handler `getEntitiesFast` 635 ms），约 **−44%**；
- `EntitySection` 总 incl 从约 13.2% 降到 **10.17%**（4095 ms）；大范围传感器查询仍走原始列表（typed 路径约 4.64%，用于维持顺序与低开销）；
- `Level.getEntities` 的匹配实体消费 lambda 4.28%（1725 ms，真正相交的邻居调用 predicate/加入列表，宽相无法消除）与 `BlockCollisions` 5.97%、`LevelReader.getChunk` 4.91%、Brain `startEach` 5.39% 成为当前主要剩余热点；
- 宽相维护开销（`setBoundingBox` TAIL → `indexUpdate`）未进入自耗时前列；`EntityBroadphase.scratch()` ThreadLocal 取用约 0.45%（180 ms）。

### 5.9 第三轮优化（BlockCollisions 重写、流体扫描跳过、距离基数排序）

本轮优化（实现见 2.3 / 2.4）：

- `EntityDistanceSorter`：稳定 LSD 基数排序（8 位一趟，跳过全同字节；n≤64 插入排序，n≤16 原版排序）；微基准 n=1000 随机距离：基数排序 12.7 µs/次 vs 原归并排序 112.7 µs/次（约 8.9×）。
- `BlockCollisionsMixin`：显式 x/y/z 增量坐标循环替代 `Cursor3D` 取模除法；空 section/缺失 chunk 整 chunk 跳段；按 y 缓存 `LevelChunkSection` 直读；区域耗尽用 `Cursor3DAccessor` 让原版游标同步耗尽后返回 `endOfData()`。
- `EntityMixin` + `LevelChunkSectionMixin`（`ai.fastFluidCheck`，toggle `fluid`）：`LevelChunkSection` 缓存调色板是否含流体方块（`setBlockState`/网络 read 失效）；实体 AABB 覆盖的所有 section 均无流体时跳过 `updateFluidHeightAndDoFluidPushing(Predicate)` 完整扫描。

**正确性验证**：

- 方块碰撞功能测试：在 flat / hill / trench / pond 四个位置上方召唤盔甲架使其下落 5 s，`collision=true` 与 `collision=false` 最终坐标完全一致：flat `[24.5,-62.0,36.5]`、hill `[9.5,-59.0,9.5]`、trench `[19.5,-63.0,20.5]`、pond `[23.5,-63.0,22.5]`。
- 流体快速路径：池水所在区块段 `maybeHas(流体)` 为 true 时回退原版；压测中无实体穿过水面/卡入方块等异常。
- 最终 build hostile 场景 `/fasterai verify 200` → `checked=200, mismatches=0`，`workerErrors=0`、`null=0`、`brainMob=0`，实体数量稳定 1000 村民 + 50 僵尸；日志无 Mixin/运行时异常。

**Spark 热点对比（按 profile 时长归一化为 ms/s，hostile 场景）**：

| 热点 | 上一轮 `07_round2_hostile`（约 40.6 s） | 本轮 `11_round4_hostile`（约 34.3 s） | 归一化变化 |
| --- | ---: | ---: | ---: |
| `updateFluidHeightAndDoFluidPushing` incl | 1560 ms / 40.6 s = 38.4 ms/s | 880 ms / 34.3 s = 25.6 ms/s | **−33%** |
| `EntityDistanceSorter` incl | 1345 ms / 40.6 s = 33.1 ms/s | 835 ms / 34.3 s = 24.3 ms/s | **−27%**（微基准单次排序 8.9×） |
| `BlockCollisions` incl | 3385 ms / 40.6 s = 83.4 ms/s | 2555 ms / 34.3 s = 74.4 ms/s | **−11%** |
| `EntitySection` incl（含宽相） | 5340 ms / 40.6 s = 131.5 ms/s | 3595 ms / 34.3 s = 104.7 ms/s | **−20%**（宽相 + 本轮） |

- 本轮 hostile profile 当前主要活跃热点：Brain `startEach` handler 6.50%（2230 ms）、`BlockCollisions` handler 5.20%（1785 ms）、`Level.lambda$getEntities$2` 4.49%（1540 ms，类型化查询中真正匹配实体的 predicate/入列）、`EntitySection.fasterai$tryQueryIndexed` 4.21%（1445 ms）、`LevelReader.getChunk` 3.98%（1365 ms，`Entity.move` 的 `getOnPos` 等方块查询）、`ChunkMap.processUnloads` 3.66%、`ChunkMap.tick` 3.00%、`PureMemory.tryTrigger` 2.83%、`tickEachRunningBehavior` 2.80%、`EntityDistanceSorter.radixSort` 1.81%。
- 同实例 toggle A/B 受宿主波动影响较大（9 s/轮 × 2）：hostile 全开 35.19 ms vs `collision=false` 39.54 ms vs `fluid=false` 45.95 ms；calm 全开 39.67 ms vs `collision=false` 38.02 ms vs `fluid=false` 32.95 ms（后两项次序/噪声方向与 profile 归一化结果不一致，故以 profile 逐秒耗时与微基准为准）。`workerErrors=0`、实体数量始终稳定。
- 代表 profile：`11_round4_hostile.sparkprofile`（13:51:10）、`12_round4_calm.sparkprofile`（13:47:51）；原始/映射文本 `raw_round4_hostile.txt` / `mapped_round4_hostile.txt`。

### 5.10 第四轮优化（Brain 运行位图 / 记忆表 / 次要职业点传感器 / ChunkMap 追踪 / 爬梯检查缓存）

本轮实现：

- `BrainMixin`：运行中行为位图（`long[]` 按下标升序 tick；`tryStart` 成功置位、`tickOrStop` 后清理、`stopAll` 清空、重建时按当前状态重建）；`Brain` 构造后用 `IdentityHashMap` 替换 `memories`（单例键，语义一致）。
- `SecondaryPoiSensorMixin`：`secondaryPoi()` 为空（无职业村民）时直接 `eraseMemory(SECONDARY_JOB_SITE)`，跳过 405 格 `getBlockState` 扫描。
- `ChunkMapMixin` + `ChunkMapAccessor` + `TrackedEntityMixin`：重写 `ChunkMap.tick` 实体追踪循环——按坐标比较 section（仅跨段才分配 `SectionPos`/`updatePlayers`）、`ChunkPos.asLong` 不分配 `ChunkPos`、8 槽 tick 内 `inEntityTickingRange` 缓存。
- `LivingEntityMixin`（`ai.fastLadderCheck`，toggle `ladder`）：`onClimbable()` 同 tick 结果缓存（第 9 轮起 key = tickCount + blockPosition 引用 + AABB 引用），命中时恢复 `lastClimbablePos` 副作用与原版一致，旁观者走原版。

**正确性验证**：

- `-Dfasterai.brainVerify=true`（每 tick 对比运行位图与全表扫描）：hostile + calm + 原始 48×48 场景连续运行约 40 s，日志累计 **checks > 600,000、mismatches = 0**（`grep 'Brain 运行位图校验不一致'` 0 行）。
- 最终 build hostile `/fasterai verify 100` → `checked=100, mismatches=0`，`workerErrors=0`、`null=0`、`brainMob=0`，实体稳定 1000 村民 + 50 僵尸。
- 各轮压测实体数量稳定、无 Mixin/运行时异常。

**Spark 对比（hostile，`11_round4_hostile` → `13_round5_hostile`，按 profile 时长归一化为 ms/s）**：

| 热点 | 上一轮 `11_round4_hostile`（约 34.3 s） | 本轮 `13_round5_hostile`（约 34.3 s） | 变化 |
| --- | ---: | ---: | ---: |
| `SecondaryPoiSensor`（incl） | 415 ms（1.21%） | **0（未进 profile）** | 405 格/村民/40tick 扫描消除 |
| `SetN.probe`（CLIMBABLE 标签查询） | 815 ms | **325 ms** | **−60%** |
| `LivingEntity.onClimbable`（incl） | 970 ms | **315 ms** | **−67%** |
| `DistanceManager.inEntityTickingRange` | 940 ms（r5 中间 profile）/ 885 ms | **未进前 24 项** | 8 槽 tick 内缓存 + 无分配循环 |
| `LevelReader.getChunk` self | 1270 ms | **155 ms** | 传感器/爬梯/追踪查询减少 |
| `EntityDistanceSorter` incl | 830 ms | 800 ms | 基本持平（基数排序已生效） |
| `BlockCollisions` incl | 2790 ms | 2810 ms | 持平 |

- 本轮 profile 当前主要活跃热点：Brain `startEach` handler 6.33%（2170 ms）、`BlockCollisions` handler 6.21%（2130 ms）、`EntitySection` typed 4.54%（1555 ms）、`PureMemory.tryTrigger` 3.30%（1130 ms）、`Level.getBlockState` 3.02%（1035 ms）、`ChunkMap.tick` 2.95%（1010 ms）、`ServerChunkCache.tickChunks` 2.14%、`EntityDistanceSorter.radixSort` 1.71%。
- 同实例 A/B（`ladder` 开关，9 s/轮 × 2）受宿主噪声影响较大：ON 37.97/38.08 ms vs OFF 35.00/37.21 ms（方向与 profile 中 onClimbable/SetN 下降不一致，以 profile 为准）。
- 代表 profile：`13_round5_hostile.sparkprofile`（14:09:56）；原始/映射文本 `raw_round5_hostile.txt` / `mapped_round5_hostile.txt`。

### 5.11 第五轮优化（行为记忆条件版本缓存、追踪同步调用跳过）

本轮实现：

- `BehaviorMixin` + `BrainMixin` 记忆版本：`Brain` 维护 `fasterai$memoryVersion`（`setMemoryInternal` TAIL、`clearMemories` TAIL、`forgetOutdatedMemories` 过期擦除时递增，通过 `BrainDuck#fasterai$getMemoryVersion()` 暴露）；`Behavior#hasRequiredMemories` HEAD 命中「同一实体 + 同一记忆版本」缓存就直接返回上次布尔结果，未命中/版本变化走原版并在 RETURN 记录结果。缓存只依赖 `entryCondition`（构造后不可变）与 `checkMemory`（只看 present/absent/registered），版本号只增不减即可保证失效正确。
- `ChunkMapMixin` + `TrackedEntityMixin` + `ServerEntityMixin`：在 `ChunkMap.tick` 追踪循环调用 `sendChanges()` 前先调用 `TrackedEntityDuck#fasterai$shouldSendChanges()`（委托 `ServerEntityDuck#fasterai$shouldSync()`：观察者计数 >0 或实体是 `ServerPlayer`），无观察者时直接跳过方法调用；`inEntityTickingRange` 缓存从 8 槽扩到 16 槽减少冲突。

**正确性验证**：

- `-Dfasterai.behaviorVerify=true`（每次条件缓存命中都重新计算并比对）：hostile + calm + 原始 48×48 场景连续运行约 40 s，日志累计 **checks > 2,000,000、mismatches = 0**（`grep '行为记忆条件缓存校验不一致'` 0 行）。
- 最终 build hostile `/fasterai verify 100` → `checked=99, mismatches=0`（1 次被新请求取代），`workerErrors=0`、`null=0`、`brainMob=0`，实体稳定 1000 村民 + 50 僵尸；无 Mixin/运行时异常。

**Spark 对比（hostile，`13_round5_hostile` → `14_round6_hostile`，均约 34.3 s）**：

| 热点 | 上一轮 `13_round5_hostile` | 本轮 `14_round6_hostile` | 变化 |
| --- | ---: | ---: | ---: |
| `Behavior.hasRequiredMemories` self | 320 ms（0.93%） | **未进前 24 项（无采样）** | 条件缓存生效 |
| `ChunkMap$TrackedEntity.fasterai$sendChanges` self | 380 ms（1.11%） | **未进前 24 项（无采样）** | 无观察者跳过调用 |
| Brain `startEach` handler self | 2170 ms | **1990 ms** | **−8.3%** |
| `PureMemory.tryTrigger` self | 1130 ms | 1110 ms | 基本持平（核心触发器逻辑） |
| `ChunkMap.tick` self | 1010 ms | 1100 ms | 噪声内（仍遍历全部 tracked entity） |

- 本轮 profile 当前主要活跃热点：`BlockCollisions` handler 6.06%（2080 ms）、Brain `startEach` handler 5.80%（1990 ms）、`EntitySection` typed 4.97%（1705 ms）、`EntitySection.fasterai$tryQueryIndexed` 4.11%（1410 ms）、`LevelReader.getChunk` 3.78%（1295 ms）、`PureMemory.tryTrigger` 3.24%（1110 ms）、`ChunkMap.tick` 3.21%（1100 ms）、`ServerChunkCache.tickChunks` 1.72%、`AsyncPathManager.tryCreatePath` 1.66%、`PathNavigationRegion.<init>` 1.36%、`Level.getChunkForCollisions` 1.30%、`EntityDistanceSorter.radixSort` 1.27%。
- 代表 profile：`_test/spark_profiles/14_round6_hostile.sparkprofile`（14:18:40）；原始/映射文本 `raw_round6_hostile.txt` / `mapped_round6_hostile.txt`。

### 5.12 第六轮优化（FULL 区块同 tick 缓存、实体方块状态同 tick 缓存）

本轮实现：

- `ServerChunkCacheMixin`（`ai.fastChunkLookup`，toggle `chunk`）：在 `ServerChunkCache.getChunk(int,int,ChunkStatus,boolean)` 上维护当前 gameTime 的 `Long2ObjectOpenHashMap<ChunkAccess>` 缓存（仅主线程、仅 `ChunkStatus.FULL`、仅非 null 结果；gameTime 改变整表清空）。
- `EntityMixin`（`ai.fastEntityBlockCache`，toggle `blockcache`）：`getOnPos(float)` / `getBlockStateOnLegacy` / `getBlockStateOn` 的同 tick `BlockPos -> BlockState` 单条缓存，tickCount 变化自动失效。
- `ChunkMapMixin`：16 槽 ticking 范围缓存的槽位哈希改为 `(sx * 5 + sz) & 15`，避免小坐标区块 `x ^ z` 集中在少数槽位造成冲突。

**验证与结果**：

- 最终 build hostile `/fasterai verify 100` → `checked=100, mismatches=0`，`workerErrors=0`、`null=0`、`brainMob=0`，实体稳定 1000 村民 + 50 僵尸；无 Mixin/运行时异常。
- Spark 对比（hostile，`14_round6_hostile` → `15_round7_hostile`，均约 34.2 s）：
  - `ServerChunkCache.getChunkFutureMainThread`：380 ms（1.11%）→ **未进前 24 项（无采样）**；
  - `Level.getChunkForCollisions`：445 ms（1.30%）→ **未进前 24 项（无采样）**；
  - `PathNavigationRegion.<init>`：465 ms → **330 ms（−29%）**；
  - `LevelReader.getChunk` self：1295 ms → **1180 ms（−8.9%）**；
  - `Level.getBlockState` self：约 825 ms（2.41%）；`Long2ObjectOpenHashMap.get` 355 → 300 ms。
- 本轮 profile 当前主要活跃热点：`EntitySection` typed 5.75%（1965 ms）、Brain `startEach` 5.64%（1930 ms）、`BlockCollisions` handler 5.62%（1920 ms）、`Level.getChunk` 4.72%（1615 ms，包含同 tick 缓存命中路径）、`ChunkMap.tick` 3.63%（1240 ms）、`PureMemory.tryTrigger` 3.61%（1235 ms）、`EntitySection.fasterai$tryQueryIndexed` 3.38%（1155 ms）、`ServerChunkCache.tickChunks` 2.14%、`EntityDistanceSorter.radixSort` 1.40%、`LivingEntity.onClimbable` 1.13%。
- 同实例 `chunk` 开关 A/B（9 s×2）受宿主噪声影响：ON 35.17/39.14 ms vs OFF 33.53/38.18 ms（顺序波动大，以 profile 中 chunk 查询相关热点下降为准）。
- 代表 profile：`_test/spark_profiles/15_round7_hostile.sparkprofile`（14:37:17）；原始/映射文本 `raw_round7_hostile.txt` / `mapped_round7_hostile.txt`。

### 5.13 v1.1.0 完整 OFF/ON 配对补测（端到端）

此前 5.5 节的完整 OFF/ON 同 JVM 配对是 v1.0.0 数据；这里用最终 `fasterai-1.1.0.jar` 在独立 Forge 生产服补测（`mods/` 仅 fasterai，无 spark）。`OFF` 同时关闭全部 13 个优化开关（`async/brainMoveTo/goal/brain/data/lookup/broadphase/chunk/blockcache/collision/fluid/ladder/tracking`，`los=1`），`ON` = `resetflags`（配置全开 + `threads=16`、`maxRadius=64`）。每场景先做 OFF/ON 预热（260 tick，丢弃），再按 ABBA 顺序 `OFF_1, ON_1, ON_2, OFF_2, OFF_3, ON_3` 做 3 对配对；每轮 260 tick 预热后每 2.5 s 采样 5 次（100 tick 滚动窗口）。两场景均无玩家在线，每轮开始/结束 1050 只生物全部存活、`workerErrors=0`、`null=0`、`brainMob=0`，13 个开关状态逐轮校验一致。

| 场景 | ON 三轮（ms） | OFF 三轮（ms） | 平均 OFF→ON | 降低 | 加速比 | p95 OFF→ON |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| ALL：1000 僵尸 + 50 抗性 V 村民（`stress:spawn_all`，同 5.4/5.5） | 11.19 / 11.78 / 10.94（均 11.30） | 31.55 / 24.88 / 22.78（均 26.40） | 26.40 → **11.30 ms** | **−15.10 ms（−57.2%）** | **2.34×** | 37.76 → **12.89 ms（−65.9%）** |
| BRAIN：1000 抗性 V 村民 + 50 僵尸（`stress:spawn_brain`） | 18.42 / 21.59 / 44.01（均 28.01） | 52.58 / 66.95 / 82.25（均 67.26） | 67.26 → **28.01 ms** | **−39.25 ms（−58.4%）** | **2.40×** | 101.29 → **47.85 ms（−52.8%）** |

- 逐对配对差值：ALL −64.5% / −52.7% / −52.0%（配对均值 −56.4%）；BRAIN −65.0% / −67.8% / −46.5%（配对均值 −59.7%）；6 对全部大幅下降。
- BRAIN 场景实际 TPS：OFF 三轮 19.22 / 15.14 / 11.40，ON 三轮 20.00 / 19.97 / 19.91（第 3 对虽受宿主争用影响，ON 仍维持约 20 TPS）。ALL 场景两组均约 20 TPS，ON 把平均 tick 压到约 11 ms（距 50 ms 预算余量约 39 ms）。
- 异步统计：ALL ON 约 20.7k 次请求/轮（`avgSnapshot=12.9 µs`、`avgCompute=87–97 µs`、`avgSections≈41`）；BRAIN ON 约 15.3–15.8k 次/轮（`avgSnapshot=22–44 µs`、`avgCompute=430–974 µs`、`avgSections≈62.5`）。
- 对比 5.5 v1.0.0 配对（OFF 29.22 → ON 18.28 ms，−37.4%，1.60×）：v1.1.0 在原始场景 ON 平均 11.30 ms（比 v1.0.0 的 18.28 ms 低约 38%；跨会话宿主不同，仅作参考），OFF→ON 降幅扩大到 −57.2%（2.34×）。
- 噪声与口径：宿主机噪声明显（首轮无预热 2 对配对波动大，已归档于 `_test/paired_v110_run1_*`；正式结果中 `ALL_OFF_1` 偏高、BRAIN 第 3 对受争用最重）。OFF 关闭了全部功能开关，但区块段宽相索引的维护（`add/remove/setBoundingBox` 的索引增删改）仍会执行、所有查询快速路径均已关闭，因此理论上有偏向 ON 的极小偏差。
- 记录：`_test/paired_v110_result.txt`、`_test/paired_v110_results.jsonl`、`_test/paired_v110_console.log`；脚本 `_test/setup_prod_v110.py`（重建生产服与数据包）、`_test/paired_v110.py`。

### 5.14 模组包实战测试：圣地宗门大战秽灾（含大 AABB 兼容修复）

> 注：本轮记录的是「异步飞行寻路支持前」的结果（`submitted=0`）；5.15 节加入 `FlyNodeEvaluator` 异步支持后已复测，ON 4.30 ms vs OFF 11.75 ms。

在 `The Immortal Path Of Yvanchu 1.20.1-1.0pre` 同版本模组包（Forge 1.20.1-47.4.23 独立服务端，保留 89 个服务端模组 + ExFakePlayer）的一层基岩超平坦世界中搭建场景：`/zongmen spawn wild shengdi zhengdao Taixu` 建立圣地级宗门（2 名修士：宗主 41 / 执事长老 39，护山 60000），拆除外围 99×99 围墙，把卡在 3 层台基内的 NPC 抬到台基表面；`/huizai level set minecraft:overworld 7`；在宗门南侧召唤 256 只 `yvanchuhuizai:xiesui`、64 只 `yvanchuhuizai:huiwang` 与 2 只 `yvanchuhuizai:huizai_node`（NBT `NodeLevel:7`，否则 `/summon` 默认 3 级），修士会飞出宗门与邪祟交战，TPS 约 20。

- **关键修复：大 AABB 查询导致模组包服务端周期性卡死**。`yvanchuxiuzhen` 的 `LingliOrbManager.scanAndClean` 每 200 tick（10 s）用整个维度包围盒 `±3e7` 调 `level.getEntitiesOfClass(LingliOrbEntity.class, ...)`；原实现的坐标立方循环会卡死主线程 2.5~3 分钟（JFR 冻结期间 93 样本/秒全落在 `EntitySectionStorageMixin.forEachAccessibleFast`），空载服务器启动约 10 s 即复现。修复后大范围查询改为遍历已加载区块段、筛选后按 sectionKey 排序访问：空载 RCON ping 稳定，4 轮完整战斗试验无卡死；ON 的 spark profile 中 `LongAVLTreeSet.subSet`/`Subset.iterator`（修复前 3.10%+2.98%）彻底消失（OFF 走原版仍有 `subSet` 3.52% 与 150~250 ms 周期尖峰）。修复后的 jar（151909 字节，sha256 `fbe93f15...c9bf655`）已同步到整合包 `mods/`。
- **性能**：此场景活体约 170（融合后 xiesui 110~125、huiwang 50~56、2 节点、2 修士），`submitted=0`——7 级邪祟/秽王与修士使用 `FlyNodeEvaluator`，不在当前仅接管 `WalkNodeEvaluator` 的异步范围内。同场交替开关（含创意观察者让 `yvanchupatch` 按距离 AI 降频以玩家在场方式生效）：ON 三阶段均值 **8.20 ms**（p95 18.05）vs OFF **8.01 ms**（p95 14.97），**+2.3%（噪声内持平）**，两模式 TPS≈20；战斗随时间减员是主要变化。每轮恢复 base 的独立配对因宿主噪声与战斗随机性波动极大（ON 5.84/23.30、OFF 25.00/22.12，仅作原始记录）。
- **热点**：最终 ON spark profile 活跃热点为 `LevelChunk.getFluidState` 9.65%（`PathNavigationRegion.getFluidState`）、`PathNavigationRegion.getFluidState` 3.41%、`FluidState.is` 2.47%、`FlyNodeEvaluator`/`WalkNodeEvaluator.checkNeighbourBlocks` 等；后续若要让 FasterAI 加速此类战斗，需要让异步寻路支持 `FlyNodeEvaluator`。
- 详细步骤、验证数据、profile 与脚本见 [`_test/huizai_sect_result.md`](_test/huizai_sect_result.md)；profile 在 `_test/hy_profiles/`，解析文本 `mapped_hy_ON.txt` / `mapped_hy_ON_beforeFly.txt` / `mapped_hy_OFF_vanilla.txt`。

### 5.15 飞行寻路异步支持（FlyNodeEvaluator）

- **实现**：
  - 新增 `SnapshotPathEvaluator`，`SnapshotWalkEvaluator` 与新 `SnapshotFlyEvaluator` 共用 `FastPathFinder`；`MobPathProfile.flying` 标记评估器类型，`FastPathFinder` 按它选择 Walk/Fly 快照评估器。
  - `SnapshotFlyEvaluator` 1:1 移植 1.20.1 `FlyNodeEvaluator`：26 邻域顺序与 `isOpen/hasMalus` 条件、`findAcceptedNode`（WALKABLE 额外 +1 代价）、Fly 专用方块路径类型（下方 LAVA/DAMAGE_FIRE→DAMAGE_FIRE、DAMAGE_OTHER/COCOA/FENCE 特判、WALKABLE/OPEN 都 `checkNeighbourBlocks`）及按实体占位聚合（不查 UNPASSABLE_RAIL 特例、OPEN 判定不要求 entityWidth<=1）。
  - `AsyncPathManager` 放行原版 `FlyNodeEvaluator` + `PathFinder`；`PathNavigationMixin` 在 `isDone()` 清理 `autoApplyNext/brainAsyncNext` 适配 `FlyingPathNavigation` 不调用 `super.tick()` 的重写（自动应用通过 `isDone()` HEAD 钩子生效）；`AiBench` 支持飞行生物 `pathbench`。
- **正确性**：
  - Parrot 开放地形 `pathbench 40`：**40/40 逐节点一致**，纯计算 413.19 → 326.65 µs（1.26×）。
  - Parrot 复杂障碍场（水域/岩浆/火/灵魂火/栅栏/墙/木门开关/铁门/铁轨/活板门/仙人掌/甜浆果/细雪/滴水石/凋灵玫瑰/蜂蜜/树叶/栅栏门/台阶/楼梯/睡莲等）：`pathbench 60`：**60/60 逐节点一致**，纯计算 607.84 → 438.45 µs（1.39×），快照 518.6 µs（9 段）。
  - 实战「圣地 vs 秽灾」`verify 500`：约 36 s 内 `submitted=2078`、`path=2077`、`null=0`、`workerErrors=0`、`nonVanilla=0`，**`checked=467, mismatches=0`**（其余 33 条被更新目标替换未结算）；另一轮 20 s `submitted=1162` 全部成功、`verify 200` checked=196 mismatches=0。
- **实战性能（同场交替 ON/OFF，创意观察者，完整一轮）**：ON **4.71 / 4.41 / 3.77 ms**（均 **4.30 ms**，p95 7.34）vs OFF **14.85 / 9.26 / 11.15 ms**（均 **11.75 ms**，p95 20.83）：**−7.46 ms（−63.4%，2.74×），p95 −64.8%**，TPS≈20；ON 各阶段提交 507/1098/626 条飞行异步请求（16 线程，`workerErrors=0`）。首轮归档 ON 5.53/4.44/5.08（5.02）vs OFF 6.25/22.78/5.94（11.66）：−57.0%，2.32×。对比 5.14（支持前 ON 8.20 vs OFF 8.01，`submitted=0`）提升明显。
- **Spark（ON，25 s，提交 1901 条）**：`LevelChunk.getFluidState` 9.65% → **0.36%**；`PathNavigationRegion.getFluidState` 3.41%、`FluidState.is` 2.47%、`FlyNodeEvaluator/WalkNodeEvaluator.checkNeighbourBlocks` 退出主线程前列；空闲 `Unsafe.park` 68.08%；当前活跃自热点 `ServerChunkCache.tickChunks` 2.66%、`Level.getChunk` 0.94%、`LivingEntity.isAlive` 0.92%、`BlockCollisions` 0.64%、`PathSnapshot.capture` 0.50%。
- **产物**：最终 jar 158299 字节（sha256 `6ec158be...22660`）已同步到整合包 `mods/`；profile `_test/hy_profiles/{hy_ON,hy_ON_beforeFly,hy_OFF_vanilla}.sparkprofile`；记录见 `_test/huizai_sect_result.md` 第 7 节。

### 5.16 第 8 轮小优化：Goal 标志位缓存与宽相查询/排序

- **变更**：
  - `GoalMixin` + `GoalFlagsDuck`：在 Goal 上缓存由 `getFlags()` 计算的 4 位标志掩码，`setFlags` 时标脏；`GoalSelectorMixin` 的 cleanup/update 不再调用 `WrappedGoal.getFlags()` + 4 次 `EnumSet.contains`。hy 场景 profile 中该项自耗时 105 ms（0.42% wall）。
  - 宽相索引：桶/oversized 直接存带 `entity` 反向引用的 `EntityBroadphaseState`；`order` 还原由插入排序改为混合排序（n ≤ 17 插入，更大三数取中快排）；`tryQueryIndexed` 先判 `indexedCount <= 8`；`forEachAccessibleFast` 增加空表返回与单 section AABB 直接查表。
  - 曾尝试 `AttributeMap.getInstance` 快路径，因同场 toggle A/B 无法证明收益且增加 Mixin 回调开销，已回退。
- **正确性**：`prod-test` 生产服（1000 僵尸 + 50 抗性 V 村民，48×48 围场）加 `-Dfasterai.bpVerify=true` 运行 30 s：宽相逐查询对比原版列表结果，日志累计 **1,600,000+ checks, mismatches=0**；异步寻路 `submitted=23660, path=23206, workerErrors=0`，存活数量稳定。脚本 `_test/round8_verify.py`。
- **Spark（20 s，1000 僵尸 + 50 村民，16 线程全开，`submitted=15864, path=15627, workerErrors=0`）**：`WrappedGoal.getFlags` 退出热点榜；GoalSelector tick 5.94% wall / 9.4% active，耗时全部落在 Goal 本体 `canContinueToUse` / `canUse` / `tick` / `requiresUpdateEveryTick`；服务器线程空闲 36.77%（活跃约 12.6 s），活跃自热点为 `Level.getChunk` 5.39%、`ChunkMap.tick` 4.96%、`BlockCollisions.computeNext` 4.68%、`EntitySection.fasterai$tryQueryIndexed` 3.98%。
- **噪声说明**：本轮 1000 僵尸服务器实测 MSPT 受宿主争用影响在 11~25 ms 间波动，未能给出可靠的端到端配对差值；以 `bpVerify`、异步统计、实体存活与 spark 热点变化作为验证依据。模组包圣地场景最终实测仍以 5.15 节为准（ON 4.30 ms vs OFF 11.75 ms）。
- **产物**：`_test/round8_result.md`、`_test/round8_arena_ON.sparkprofile`、`_test/round8_arena_ON_analysis.txt`、`_test/round8_spark.py`、`_test/round8_verify.py`；最终 jar 160711 字节（sha256 `a5901293...fe16d`）已同步到整合包 `mods/`。

### 5.17 第 9 轮：onClimbable 缓存命中路径优化

- **变更**（`LivingEntityMixin`）：缓存 key 由 `tickCount + blockPosition 坐标 + 碰撞箱 6 个 floor/ceil 边界` 改为 `tickCount + blockPosition 引用 + AABB 引用`。`AABB` 六个坐标字段均为 `final`，`Entity.setBoundingBox` 总是替换引用；`BlockPos` 不可变，`Entity.blockPosition()` 返回缓存字段、仅在跨方块时创建新对象。因此命中路径只需两次引用比较，省去 6 次 `Mth.floor/ceil` 与 9 个整数字段比较；同时命中恢复 `lastClimbablePos` 时改用缓存的布尔结果判断，不再调用 `Optional.isPresent()`。语义（旁观者返回 false、未命中调用 `ForgeHooks.isLivingOnLadder`、命中恢复副作用）保持不变。
- **实测**（1000 僵尸 + 50 抗性 V 村民，16 线程全开，20 s spark profile）：
  - 优化前（`round8_arena_ON.sparkprofile`）：`LivingEntity.onClimbable` 自耗时 **295 ms**（1.48% wall / 2.34% active）。
  - 优化后（`round9_arena_ON.sparkprofile`）：`LivingEntity.onClimbable` 自耗时 **225 ms**（1.13% wall / 1.84% active），**−70 ms（−24% wall，active 占比 −0.50 pp）**；`submitted=16000, path=15736, workerErrors=0`，1000 僵尸 + 50 村民存活稳定。
- **产物**：`_test/round9_result.md`、`_test/round9_arena_ON.sparkprofile`、`_test/round9_arena_ON_analysis.txt`；脚本 `_test/round8_spark.py`（支持传入输出路径）。最终 jar 160219 字节（sha256 `1e1828a7...93f2`）已同步到整合包 `mods/`。

### 5.18 第 10 轮：tryQueryIndexed 宽相细化（2 格网格 + 延迟分桶 + 查询微优化）

- **统计定位**（`-Dfasterai.bpStats=true`，1000 僵尸 + 50 村民围场）：4 格网格（216 桶）下每次带索引查询平均扫描 **1.76 格 / 18.11 个候选 / 1.36 个命中**（约 92% 候选被 AABB 拒绝），35% 查询需要排序（平均结果数 2.84）。瓶颈是网格过粗导致候选过多。
- **变更**：
  - 网格由 4 格一格（6×6×6=216 桶）细化为 2 格一格（10×10×10=1000 桶），局部子格范围改为 6×4 bit 打包；实体/查询局部 cell 索引缓存到 `EntitySection` 字段（`fasterai$baseX/Y/Z`），不再每次查询重算。
  - **延迟分桶**：实体数 ≤8 的稀疏区块段不分配 1000 桶数组也不维护桶，首次超过 8 个实体时才一次性构建；已构建的桶在实体减少后保留，避免阈值抖动反复重建。
  - `EntityBroadphaseState` 增加当前 `box` 引用（随 `setBoundingBox` TAIL 同步），碰撞箱过滤直接 `state.box.intersects(box)`，只对命中候选读取 `entity`。
  - `BroadphaseScratch` 改为按区块段复用（替代每查询 ThreadLocal 查找）；未命中/复用保持原 `inUse` 重入保护。
- **统计对比（2 格网格）**：索引查询 157 万+ 次，平均 **2.62 格 / 10.89 个候选（−40%） / 1.48 个命中**，排序调用占比约 35%（平均 2.95）。候选与命中比从 13.3 降到 7.4。
- **正确性**：`prod-test` 1000 僵尸 + 50 抗性 V 村民 + `-Dfasterai.bpVerify=true` 30 s：**1,800,000+ checks, mismatches=0**；`submitted=23701, path=23365, workerErrors=0`，存活数量稳定。脚本 `_test/round8_verify.py`。
- **剖析**（20 s spark，1000 僵尸 + 50 村民，16 线程全开；宿主负载在轮次间有波动，绝对值仅作参考）：
  - 第 9 轮基线（4 格）：`EntitySection.fasterai$tryQueryIndexed` 自耗时 **715 ms**（3.58% wall / 5.86% active）。
  - 第 10 轮：两次独立 profile 分别为 **410 ms**（2.05% wall）与 **470 ms**（2.35% wall），相对基线约 **−34%~−43%**；本轮最终 profile 服务器线程空闲 64.14%（活跃 7.16 s，性能口径 13~18 ms/tick），其余热点 `Level.getChunk` 720 ms（3.61% wall）、`BlockCollisions.computeNext` 705 ms（3.53%）、`PathSnapshot.capture` 275 ms（1.38%）、`ChunkMap.tick` 250 ms（1.25%）。
  - 两次最终 profile 的 `submitted` 为 16058 / 15818，`workerErrors=0`，1000 僵尸 + 50 村民存活稳定。
- **产物**：`_test/round10_result.md`、`_test/round10_arena_ON.sparkprofile`、`_test/round10_arena_ON_analysis.txt`；脚本 `_test/round8_spark.py`、`_test/round8_verify.py`。最终 jar 160366 字节（sha256 `b4fdc40f...e4caa`）已同步到整合包 `mods/`。

### 5.19 第 11 轮：Level.getChunk 直映快速路径

- **统计定位**（临时统计 `-Dfasterai.chunkStats=true`，1000 僵尸 + 50 村民围场）：十几秒内累计约 **2100 万次** `Level/ServerChunkCache.getChunk` FULL 查询，既有同 tick map 缓存命中率 **99.97%**（`hits=21,093,140 / calls=21,100,000`），每 tick 涉及区块仅 **8~21 个**（`cacheSize=8..21`），每 tick 约 5~8 万次调用；主要成本是高频调用下的 `Level.getChunk` 方法链 + `ServerChunkCache` 回调 + `Long2ObjectOpenHashMap.get`。
- **变更**（`LevelMixin` + `ai.fastChunkLookup`）：
  - 在 `Level.getChunk(int,int,ChunkStatus,boolean)` HEAD 加 128 槽直接映射缓存：槽位 `(chunkX*31 + chunkZ*17) & 127`，槽内保存 key、tick 与 `ChunkAccess` 引用；仅服务端主线程（`ServerLevel.getServer().isSameThread()`）、仅 `ChunkStatus.FULL`、仅非 null 结果。
  - 命中直接返回，跳过 `getChunkSource().getChunk(...)` 虚拟调用、`ServerChunkCacheMixin` 回调与 map 查找；tick 不同自动失效（比较槽内 tick），无需清表。
  - 未命中继续走原版后续（`ServerChunkCacheMixin` 的 map 缓存兜底），RETURN 时写入槽位；`ServerChunkCacheMixin` 保留不变，覆盖直接调用 `chunkSource.getChunk` 的路径。
- **实测**（20 s spark，1000 僵尸 + 50 村民，16 线程全开；两次独立 profile）：
  - 优化前（第 10 轮 `round10_arena_ON.sparkprofile`）：`Level.getChunk` 自耗时 **720 ms**（3.61% wall / 10.06% active），服务器线程空闲 64.14%（活跃 7.16 s）。
  - 优化后（`round11_arena_ON.sparkprofile`）：`Level.getChunk` 退出热点榜（采样命中仅 ~10 ms 级）；服务器线程空闲 **71.26%**（活跃 5.74 s），perf 12~13 ms/tick；`submitted=16094, path=15878, workerErrors=0`，1000 僵尸 + 50 村民存活稳定。
  - 复测 profile：`Level.getChunk` 同样未进入热点榜；`submitted=15170, path=15014, workerErrors=0`；活跃 5.89 s。
  - 优化后当前主要自热点：`BlockCollisions.computeNext` 665~740 ms（3.3%~3.7% wall）、`EntitySection.fasterai$tryQueryIndexed` 430~435 ms（2.15%~2.18% wall）、`BlockGetter.lambda$clip$2` 210~250 ms（1.05%~1.25%）、`Entity.skipFluidScanWhenDry` 185 ms（0.93%）、`LivingEntity.onClimbable` 160 ms（0.80%）。
- **产物**：`_test/round11_result.md`、`_test/round11_arena_ON.sparkprofile`、`_test/round11_arena_ON_analysis.txt`；脚本 `_test/round8_spark.py`。最终 jar 162221 字节（sha256 `f06464fc...bfa58`）已同步到整合包 `mods/`。

### 5.20 第 12 轮：BlockCollisions.computeNext 分支裁剪与整方块形状缓存

- **统计定位**（临时统计 `-Dfasterai.bcStats=true`，1000 僵尸 + 50 村民围场，15 s 约 3500 万非角格子 / 225 万次 computeNext 调用）：
  - 各分支：air 1947 万（55.6%）、非空气 1551 万（44.3%）；非空气中 type1 拒绝 619 万、type2 拒绝 740 万，只有 192 万（12.4%）真正进入 `getCollisionShape`；非空形状中整方块 174 万（90.9%）、非满 16 万；返回碰撞形状 156 万次。
  - 结论：约 87.6% 的非空气格子被类型/形状条件直接拒绝；type2（edge 型，两个轴都在扫描边界上）原版只接受 `MOVING_PISTON`，却仍逐格读取方块状态；整方块返回路径每 15 s 调用 `shape.move` 约 155 万次。
- **变更**：
  - `LevelChunkSectionMixin` 新增 `fasterai$hasMovingPiston()` 调色板缓存（`maybeHas(state -> state.is(Blocks.MOVING_PISTON))`，`setBlockState` / `read` 失效）；`BlockCollisionsMixin` 在当前 section 不含 `MOVING_PISTON` 时直接跳过 type==2 格子，不再做 `getBlockState` / 空气检查（generic 非 `LevelChunk` getter 回退原逻辑）。
  - `BlockCollisionsMixin` 把 `pos.set(x,y,z)` 推迟到类型/形状快速拒绝之后，只为需要 `isSuffocating` / `getCollisionShape` / `resultProvider` 的方块更新位置。
  - 新增 `FullBlockShapeCache`：整方块（`shape == Shapes.block()`）命中时按坐标复用线程本地 64 槽缓存的世界坐标移动后形状（`VoxelShape` 不可变），避免每次 `shape.move` 新建 `ArrayVoxelShape` + 3 个 `OffsetDoubleList`。
  - `LevelChunkSectionFluidDuck` 增加 `fasterai$hasMovingPiston()` 接口方法（仍由 `LevelChunkSectionMixin` 实现）。
- **实测**（20 s spark，1000 僵尸 + 50 村民，16 线程全开）：
  - 优化前（第 11 轮 `round11_arena_ON.sparkprofile`）：`BlockCollisions.handler$...computeNext` 自耗时 **665 ms**（3.33% wall / 11.59% active；复测 740 ms / 3.70% wall），perf 12~13 ms/tick。
  - 优化后（`round12_arena_ON.sparkprofile`，新世界/同负载）：**530 ms**（2.65% wall / 8.73% active），**−135 ms（−20% wall，active 占比 −2.86 pp）**；`submitted=16066, path=15800, workerErrors=0`，1000 僵尸 + 50 村民存活稳定。
  - 另一次独立复测在宿主较慢时（perf ~22 ms/tick）测得 600 ms，绝对值受宿主影响，仅作参考。
  - 优化后当前主要自热点：`EntitySection.fasterai$tryQueryIndexed` 390 ms（1.95% wall）、`PalettedContainer.copy` 245 ms（1.23%，PathSnapshot）、`BlockStateBase.getCollisionShape` 210 ms（1.05%，主要来自 ClipContext，约 21% 来自 computeNext）、`Unsafe.allocateInstance` 160 ms（0.80%）、`VoxelShape.get` 155 ms（0.78%）。
- **产物**：`_test/round12_result.md`、`_test/round12_arena_ON.sparkprofile`、`_test/round12_arena_ON_analysis.txt`；脚本 `_test/round8_spark.py`。最终 jar 164526 字节（sha256 `11c7c8e5...af3044`）已同步到整合包 `mods/`。

### 5.21 第 13 轮：tryQueryIndexed 相交判定与早退路径优化

- **变更**：
  - 查询 AABB 的 6 个 `double` 边界在进入扫描循环前提升到局部变量（`qMinX/qMinY/qMinZ/qMaxX/qMaxY/qMaxZ`），同时复用于 `Mth.floor` 子格范围计算与每个候选的相交判定；候选循环内直接比较 `state.box` 的 6 个字段（与 `AABB.intersects` 完全相同的严格 `<` / `>` 语义），避免每个候选重复从 `box` 读取 6 个边界。
  - 早退条件中的 `indexedCount != storage.size()` 改为维护 `fasterai$foreignAccessCount`（`add/remove` TAIL 中对非 `Entity` 的 `EntityAccess` 计数），每个带索引查询少一次 `storage.size()` 虚调用；`foreignAccessCount != 0` 时保持原列表遍历回退。
  - `oversized` 列表内每个实体只出现一次且不与普通桶重叠，扫描时不再写/查去重时间戳。
  - 试探过「桶按 order 有序插入 + 单格子查询跳过排序」方案，但该场景单格子查询占比很低且增加更新成本，实测无收益，已回退（保留按需混合排序）。
- **正确性**：`prod-test` 1000 僵尸 + 50 抗性 V 村民 + `-Dfasterai.bpVerify=true` 30 s：**1,800,000+ checks, mismatches=0**；`submitted=24136, path=23646, workerErrors=0`，存活稳定。脚本 `_test/round8_verify.py`。
- **实测**（20 s spark，1000 僵尸 + 50 村民，16 线程全开，新世界；宿主负载与第 12 轮接近，perf 12~13 ms/tick）：
  - 优化前（第 12 轮 `round12_arena_ON.sparkprofile`）：`EntitySection.fasterai$tryQueryIndexed` 自耗时 **390 ms**（1.95% wall / 6.43% active），服务器线程空闲 69.60%（活跃 6.07 s）。
  - 优化后（`round13_arena_ON.sparkprofile`）：**265 ms**（1.33% wall / 5.02% active），**−125 ms（−32% wall，active 占比 −1.41 pp）**；服务器线程空闲 73.59%（活跃 5.28 s）；`submitted=16181, path=15986, workerErrors=0`，1000 僵尸 + 50 村民存活稳定。
  - 优化后主要自热点：`BlockCollisions.computeNext` 425 ms（2.13% wall）、`tryQueryIndexed` 265 ms（1.33%）、`AsyncPathManager.onNavigationTickOrQuery` 195 ms（0.98%）、`BlockGetter.lambda$clip$2` 190 ms（0.95%）。
- **产物**：`_test/round13_result.md`、`_test/round13_arena_ON.sparkprofile`、`_test/round13_arena_ON_analysis.txt`；脚本 `_test/round8_spark.py`、`_test/round8_verify.py`。最终 jar 164788 字节（sha256 `38e6f233...4ffdc3`）已同步到整合包 `mods/`。

### 5.22 第 14 轮：PathNavigation isDone/tick 的异步挂起快速判空

- **统计定位**（第 13 轮 profile）：`AsyncPathManager.onNavigationTickOrQuery` 自耗时 195 ms（0.98% wall），97.4% 来自 `PathNavigationMixin.beforeIsDone`（`isDone()` 被 AI/目标逻辑高频调用），2.6% 来自 `beforeTick`；绝大多数调用时该导航器没有挂起异步请求，却每次都要经过 Mixin 回调、`onNavigationTickOrQuery` 方法调用、`PathNavigationDuck` 接口转换与 `getPending()` 虚调用。
- **变更**（`PathNavigationMixin`）：
  - 把 `autoApplyNext` / `brainAsyncNext` 两个 boolean 合并为单字段 `fasterai$navFlags`（bit0 / bit1）；`isDone()` / `tick()` 的 HEAD 注入直接 `navFlags = 0`，并在 `fasterai$pending == null` 时直接返回，不再进入 `AsyncPathManager.onNavigationTickOrQuery`；`getPath()` / `stop()` / `moveTo(Path,double)` 同样先 `pending != null` 快速判空；`createPath` 入口一次读取并清零 `navFlags`。
  - 语义保持不变：挂起请求存在时仍走原 `AsyncPathManager` 逻辑（取消、完成自动应用、探测请求保留等）；`moveTo`/`recomputePath` 标记、`MoveToTargetSink` 的 brainAsync 标记、`stop` 清理都按位操作。
- **实测**（20 s spark，1000 僵尸 + 50 村民，16 线程全开；本轮宿主负载偏高，perf 17~26 ms/tick）：
  - 优化前（`round13_arena_ON.sparkprofile`）：`onNavigationTickOrQuery` 自耗时 **195 ms**（0.98% wall）。
  - 优化后（`round14_arena_ON.sparkprofile`）：`onNavigationTickOrQuery` 采样仅 **~15 ms**（0.08% wall，约 **−92%**），退出热点榜；`submitted=16893, path=16551, workerErrors=0`。
  - 自动应用回归检查（1000 僵尸 + 50 村民 12 s）：`submitted=10810, path=10502, autoApplied=8218, consumedExact=444, consumedStale=1376, superseded=476, cancelled=44, workerErrors=0`，存活 1000/50 稳定。
  - 说明：第一次构建尝试省略 Mixin 回调参数被运行时拒绝（Mixin 0.8.5 要求保留 `CallbackInfo/CallbackInfoReturnable`），已恢复签名；最终实现仍保留回调对象，但绝大多数调用不再进入 `AsyncPathManager` 与接口调用。
- **产物**：`_test/round14_result.md`、`_test/round14_arena_ON.sparkprofile`、`_test/round14_arena_ON_analysis.txt`；脚本 `_test/round8_spark.py`。最终 jar 164901 字节（sha256 `aae77564...a772db`）已同步到整合包 `mods/`。

### 5.23 第 15 轮：流体扫描快速判空按区块段去重

- **问题**：第 13 轮 profile 中 `Entity.handler$...skipFluidScanWhenDry` 自耗时 145 ms（0.73% wall），`hasNoFluidInAABB` 每次调用都会 `getBoundingBox().deflate(0.001D)` 分配新 `AABB`，并按方块坐标（约 3×4×3 = 36 次）对同一 section 重复调用 `fasterai$hasFluid()` 与 `getSectionIndex(y)`。
- **变更**（`EntityMixin.fasterai$hasNoFluidInAABB`）：
  - 不再分配 deflate 后的 `AABB`，直接以 `min + 0.001` / `max - 0.001` 的等价边界计算 `Mth.floor/Mth.ceil` 方块范围；
  - 把方块范围换算为去重后的 chunk 范围（`x>>4` / `(z>>4)`）与 section 索引范围（`(y>>4) - level.getMinSection()`），每个 chunk 只 `getChunkForCollisions` 一次、每个 section 只检查一次 `hasOnlyAir` / `fasterai$hasFluid()`；出界 section 按原逻辑跳过；y 范围为空时仍按原逻辑检查所涉 chunk 是否为已加载 `LevelChunk`。
  - 语义与原逐方块检查完全等价（同一组 section 的并集），全无流体时仍跳过原版流体扫描，含流体或非 `LevelChunk` getter 时保守回退原版。
- **实测**（20 s spark，1000 僵尸 + 50 村民，16 线程全开，新世界，perf 12~13 ms/tick）：
  - 优化前（`round13_arena_ON.sparkprofile`）：`Entity.handler$...skipFluidScanWhenDry` 自耗时 **145 ms**（0.73% wall）。
  - 优化后（`round15_arena_ON.sparkprofile`）：**115 ms**（0.58% wall，active 占比约 2.1%），**约 −21% wall / −24% active**；`submitted=16844, path=16597, workerErrors=0`，1000 僵尸 + 50 村民存活稳定。
  - 优化后主要热点：`BlockCollisions.computeNext` 490 ms（2.45% wall）、`EntitySection.fasterai$tryQueryIndexed` 350 ms（1.75%）、`BlockGetter.lambda$clip$2` 165 ms（0.83%）、`WrappedGoal.canContinueToUse` 145 ms（0.73%）、`VoxelShape.get` 130 ms（0.65%）、`PathNavigation.tick` 120 ms（0.60%）。
- **产物**：`_test/round15_result.md`、`_test/round15_arena_ON.sparkprofile`、`_test/round15_arena_ON_analysis.txt`；脚本 `_test/round8_spark.py`。最终 jar 164962 字节（sha256 `e599c41d...6bb745`）已同步到整合包 `mods/`。

---

## 六、兼容性与限制

- **不需要客户端安装**：模组只改服务端逻辑；单机（集成服务器）与专用服务器都生效，客户端装上也不会产生副作用（客户端侧异步入口直接返回、不接管）。
- **Brain 生物寻路**：`MoveToTargetSink`（村民、猪灵等执行 `WALK_TARGET` 的通用行为）在 `asyncPathfinding.brainMoveTo=true` 时走异步寻路，通过等待机制避免误清 `WALK_TARGET`，且异步结果与原版逐节点一致（`/fasterai verify` 可复核）；其它直接调用 `createPath/moveTo` 的 Brain 行为仍回退原版同步寻路。关闭 `brainMoveTo` 后 Brain 生物全部同步。
- **模组自定义寻路器**：`PathFinder` 或 `NodeEvaluator` 不是原版精确类型时全部走同步寻路，不尝试猜测其语义。
- **首次调用延迟**：异步寻路对调用方表现为「首次 `createPath` 返回 `null`，结果在后续 tick 到达」。`moveTo`/`recomputePath` 的结果会自动应用到导航；直接 `createPath` 的目标选择器通常重试，`maxStaleTicks` 机制避免目标移动导致重试饥饿。极少数只调用一次 `createPath` 且把 `null` 视为永久失败的模组 Goal 可能表现变慢/不启动——遇到时可将 `asyncPathfinding.enabled=false` 或使用同步回退白名单场景。
- **快照一致性**：寻路使用提交瞬间的区块快照（与原版在那一刻计算等价）；快照生成到结果应用之间的方块变化不会被该次寻路看到，下一次寻路会看到。
- **碰撞语义**：快照使用捕获的实体上下文（脚底 Y、下降状态、主手物品、水/岩浆站立能力）；世界边界附近回退同步。依赖其它实体碰撞或非水/岩浆自定义流体行走能力的模组生物可能回退/不适用异步，校验模式可发现差异。
- **性能上限**：快照复制在主线程进行；搜索半径大（`maxRadius`）或区域非空区块段多（`maxSnapshotSections`）时会回退同步，避免快照开销反超。高度自定义的区块/方块 `getBlockPathType` 钩子在工作线程上运行，必须保持线程安全（原版/Forge 默认实现满足）。
- **线程安全声明**：工作线程只读 `PathSnapshot`（深拷贝的 `PalettedContainer`）、`MobPathProfile` 与 `SnapshotCollisionContext`；不访问 `Level`、`ChunkAccess`、`Entity`、`BlockEntity`。

---

## 七、构建

需要 JDK 17（ForgeGradle 6 在 1.20.1 线要求）。`gradle.properties` 中的 `org.gradle.java.home` 默认指向本机 JDK 17，可按环境修改或删除并设置 `JAVA_HOME`。

```bash
./gradlew build            # 产物 build/libs/fasterai-1.1.0.jar（已 reobf）
./gradlew runServer        # 开发服务器（首次需 run/eula.txt 写入 eula=true）
./gradlew runClient        # 开发客户端
```

- 开发运行与生产 jar 两条 Mixin 加载路径都已配置：`mixin { config "fasterai.mixins.json" }` + jar MANIFEST `MixinConfigs: fasterai.mixins.json`；refmap 由 `org.spongepowered:mixin:0.8.5:processor` 生成。
- 测试脚本：`_test/rcon.py`（Python RCON 批量客户端）、`_test/ab_perf.py` / `_test/ab_pairs.py`（早期 A/B 压测）、`_test/arena_layout.py` + `_test/stress_48x48.py`（48×48 围场 1000 僵尸 + 50 抗性 V 村民、16 线程压测，见 5.4 节）、`_test/toggles_ab.py`（单项开关 A/B）、`_test/map_spark.py`（spark SRG→Mojmap 映射，见 5.6 节与 `_test/spark_brain_result.md`）、`_test/setup_prod_v110.py` + `_test/paired_v110.py`（重建独立生产服并运行 v1.1.0 完整 OFF/ON 配对，见 5.13 节）、`_test/setup_hy_server.py` + `_test/hy_build_base.py` + `_test/hy_paired_trials.py` + `_test/hy_live_toggle.py` + `_test/hy_spark_profile.py`（模组包圣地宗门实战场景，见 5.14 节与 `_test/huizai_sect_result.md`）、`_test/round8_verify.py` + `_test/round8_spark.py`（第 8 轮宽相校验与 1000 僵尸围场 spark，见 5.16 节）、`_test/rcon.cjs`（Node RCON 客户端）。测试服务器配置位于 `run/server.properties`（RCON 端口 25576、密码 `fasterai`、仅一层基岩超平坦、禁用结构）。

---

## 八、目录结构

```
src/main/java/com/lisheng/fasterentity/
├── FasterAi.java                 模组入口（注册配置、日志状态）
├── config/
│   ├── FasterAiConfig.java       ForgeConfigSpec 定义
│   └── FeatureFlags.java         volatile 运行期开关 + 线程数解析
├── async/
│   ├── PathSnapshot.java         只读区块段快照 + 碰撞扫描
│   ├── SnapshotCollisionContext.java  主线程捕获的最小碰撞上下文
│   ├── MobPathProfile.java       生物寻路参数/代价表快照
│   ├── SnapshotWalkEvaluator.java  无 Mob 依赖的 WalkNodeEvaluator 移植（零 EnumSet 分配）
│   ├── SnapshotFlyEvaluator.java / SnapshotPathEvaluator.java  无 Mob 依赖的 FlyNodeEvaluator 移植（26 邻域/飞行方块类型）
│   ├── FastPathFinder.java       对齐原版规则的快速 A*
│   ├── AsyncPathRequest.java     请求状态（工作线程只写 result/done）
│   ├── AsyncPathExecutor.java    有界线程池 + 背压
│   └── AsyncPathManager.java     主线程调度：镜像/挂起/快照/提交/自动应用/校验
├── bridge/
│   ├── PathNavigationDuck.java   导航器状态访问接口（由 Mixin 实现）
│   ├── GoalFlagsDuck.java        Goal 标志位掩码缓存接口（GoalMixin 实现）
│   └── BrainDuck.java            Brain 是否有行为表
├── mixin/
│   ├── PathNavigationMixin.java  异步寻路接入点
│   ├── GoalMixin.java            Goal 标志位掩码缓存（setFlags 标脏）
│   ├── GoalSelectorMixin.java    GoalSelector 调度优化
│   ├── BrainMixin.java           Brain 行为表扁平缓存 + 过期记忆追踪
│   ├── NearestLivingEntitySensorMixin.java / NearestVisibleLivingEntitiesMixin.java
│   ├── PoiManagerMixin.java      POI 查询区块段掩码缓存
│   ├── EntityMixin.java          实体碰撞箱变化通知宽相索引
│   ├── EntitySectionMixin.java   EntitySection 快速遍历 + 2 格宽相网格索引
│   ├── EntitySectionStorageMixin.java  区块段直接坐标查表 + sectionKey 注入
│   ├── ai/EntityBroadphase*.java 宽相常量/状态/查询暂存
│   ├── SynchedEntityDataMixin.java  实体数据无锁读取
│   ├── BlockCollisionsMixin.java  方块碰撞显式坐标遍历 / 空区块段跳段 / LevelChunkSection 直读
│   ├── LevelChunkSectionMixin.java 区块段流体存在性缓存（供流体扫描快速跳过）
│   ├── BehaviorMixin.java        Behavior.hasRequiredMemories 记忆条件版本缓存
│   ├── SecondaryPoiSensorMixin.java 无职业村民空次要职业点短路
│   ├── LivingEntityMixin.java     onClimbable 同 tick 结果缓存
│   ├── LevelMixin.java           Level.getChunk 128 槽直映缓存（快速路径）
│   ├── ServerChunkCacheMixin.java FULL 区块同 tick 缓存
│   ├── ChunkMapMixin.java / ChunkMapAccessor.java / TrackedEntityMixin.java  ChunkMap 实体追踪循环优化
│   ├── Cursor3DAccessor.java     耗尽游标状态，供 BlockCollisions 返回 endOfData
│   ├── ServerEntityMixin.java     无追踪玩家时跳过 sendChanges
│   ├── MoveToTargetSinkMixin.java   Brain MoveToTargetSink 异步寻路等待机制
│   ├── SensingMixin.java         可选视线缓存
│   ├── ClassInstanceMultiMapAccessor.java / EntitySectionStorageAccessor.java / SectionStorageAccessor.java
│   ├── NearestLivingEntitySensorMixin / PathNavigationRegionAccessor.java / PathFinderAccessor.java
├── ai/EntityDistanceSorter.java  最近实体距离稳定归并排序
├── diag/PathStats.java           原子计数器与摘要
├── bench/AiBench.java            游戏内真实快照 A/B 基准
├── command/FasterAiCommand.java  /fasterai 命令
└── event/                        mod/forge 总线事件（配置同步、停服关池）
```

---

## 许可

Copyright (C) 2026 lisheng233, deepseek。

本项目以 **GNU General Public License v3.0 or later** 发布，完整条款见 [LICENSE](LICENSE)。你可以再分发和/或修改它，但须遵循 GPLv3 的相同方式共享要求。
