# 第 19 轮优化：BRAIN 场景 profile 定位 + 快照/传感器/状态缓存（2026-12-21）

## 1. Profile 定位

代码 `4d6b510` + `round19_brain_spark.py`（独立 prod-test 服务器，`stress:spawn_brain` 1000 村民 + 50 僵尸，16 线程全开，25 s spark，`interval=5 --thread *`）。
Server thread 总 25085 ms，其中 `Unsafe.park` 4010 ms，活跃约 21075 ms（84% wall）。活跃 self 热点（active 占比）：

| 热点 | self ms | active 占比 | 说明 |
| --- | ---: | ---: | --- |
| `Brain.handler$...startEachNonRunningBehavior` | 1630 | 7.73% | 行为表遍历 + tryStart；含 `MoveToTargetSink` 1250、`OneShot` 1395 |
| `BlockCollisions.handler$...computeNext` | 1485 | 7.05% | 实体移动方块碰撞 |
| `EntitySection.getEntitiesTypedFast` | 1140 | 5.41% | `NearestLivingEntitySensor` 的 ±16 查询（doTick incl 1650，排序 450） |
| `BehaviorBuilder$PureMemory$1.tryTrigger` | 920 | 4.37% | 行为记忆条件链 |
| `EntitySection.fasterentity$tryQueryIndexed` | 875 | 4.15% | 实体碰撞/挤压小范围查询 |
| `PalettedContainer.copy` | 505 | 2.40% | `PathSnapshot.capture` 深拷贝 |
| `EntityDistanceSorter.radixSort` | 305 | 1.45% | 传感器距离排序 |
| `PathNavigationRegion.<init>` | 290 | 1.38% | 每次异步提交为起点构造整块区域 |
| `SetN.probe` | 250 | 1.19% | `Holder.Reference.is(TagKey)`，来自 `collisionExtendsVertically`（getOnPos 245 via） |
| `AsyncPathManager.tryCreatePath` incl | 1275 | 6.05% | PathNavigationRegion 290 + PathSnapshot 620 + getStart 120 |

profile：`_test/round19_brain_ON.sparkprofile`，映射分析：`_test/round19_brain_ON_analysis_mapped.txt`。

## 2. 本轮变更

- **寻路快照深拷贝缓存 + 直接区块列读取**（`PathSnapshot`、`LevelChunkSectionMixin`、`LevelChunkSectionFluidDuck`）
  - `PathSnapshot.capture(Level, center, radius, maxSections, ctx)` 直接按 `center ± radius` 计算区块列，不再构造整块 `PathNavigationRegion` 用于快照。
  - 主线程 ThreadLocal 256 槽缓存：同一 `gameTime` 内按 `(LevelChunkSection 身份, contentVersion)` 复用 `getStates().copy()` 只读副本；`LevelChunkSectionMixin` 在 `setBlockState` / `read` 递增 `contentVersion` 使缓存失效。
  - 同 tick 内按 `(chunkPos, gameTime)` 缓存 `ChunkSource.getChunkNow` 结果（只缓存非空；跨 tick 失效），减少每请求 64 次 chunk 查询。
  - `AiBench` 同步改用新签名。
- **起点小区域 + 目标集延迟拷贝**（`AsyncPathManager`）
  - 原版 `NodeEvaluator.getStart()` 只查询生物脚下附近方块：当 `mob.onGround() && !mob.isInWater()`（或 Swim 评估器不查方块）时，用 ±16 的小 `PathNavigationRegion` 调用 `prepare/getStart/capture`；其余情况保持完整搜索区域。
  - `-Dfasterentity.startVerify=true` 时额外用完整区域计算同一 mob 的起点与 `MobPathProfile`，逐字段比对（节点坐标/type/costMalus、kind/全部 malus/标志），不一致计数并打日志。
  - `tryCreatePath` 在挂起等待、回退同步分支不再构造 `LinkedHashSet` 目标副本，只在真正提交时复制 `targetSet`/`targetPositions`。
- **NearestLivingEntitySensor 直接区块段扫描**（`NearestLivingEntitySensorMixin`、`EntitySectionMixin`、`EntitySectionIndexDuck`、新增 `LevelEntityGetterAdapterAccessor`）
  - 通过 `level.getEntities()` 的 `LevelEntityGetterAdapter.sectionStorage` 调用 `forEachAccessibleNonEmptySection`（自身顺序已校验与 vanilla 一致），再对每个 section 的 `byClass(LivingEntity.class)` 列表直接执行 `living != body && living.isAlive() && AABB intersects`，保持原顺序与过滤语义；省去 `getEntitiesOfClass` 的 EntityTypeTest、消费者 lambda 与 `EntityAccess` 接口调用。
  - `-Dfasterentity.sensorVerify=true` 时同时执行原版查询并逐元素比对（含顺序），输出检查计数/不一致计数（`BrainOptDiag.recordSensor`）。
- **`collisionExtendsVertically` 状态缓存**（`CollisionExtendsCache`、`EntityMixin`）
  - Forge 默认实现只依赖 BlockState（FENCES/WALLS 标签或 FenceGateBlock）；用 `ClassValue` 判断方块类是否覆写了该方法，仅对默认实现按实体最后一次 BlockState 身份缓存布尔结果，覆写的模组方块始终走原方法。`Entity.getOnPos` 热路径不再每 tick 做两次不可变集合探测。
- **诊断**：`-Dfasterentity.sensorVerify`、`-Dfasterentity.startVerify`；未新增运行期开关。

## 3. 正确性验证

- 单元测试：`./gradlew build --offline` — 原有 28 项全部通过。
- `round19_verify.py`（prod-test，JVM 加 `-Dfasterentity.startVerify=true -Dfasterentity.sensorVerify=true`）：
  - BRAIN（1000 村民 + 50 僵尸）与 ALL（1000 僵尸 + 50 村民）各 25 s：
    - 路径逐节点校验 **checked=24601 / 25773，mismatches=0**（两轮分别运行），`workerErrors=0`，`flags` 全开。
    - 传感器查询校验 `checks=1, 10000, 20000, 30000+`，**mismatches=0**。
    - 起点小区域 vs 完整区域校验：**无任何不一致日志**（error-like log lines: 0）。
- `round17_verify.py`（水池 70 条水生/两栖 + 村庄 30 职业点）：
  - `submitted=1978 path=1765 null=0 workerErrors=0`；`acquirePoi=28 yieldJobSite=5`；`walk=275 swim=1390 amphibious=313`；
  - 路径校验 `checked=1592 mismatches=0`；error-like log lines: 0。

## 4. 性能实测（BRAIN ON，旧 jar 4d6b510 vs 新 jar，ABBA 2 对，独立服务器）

脚本 `_test/round19_ab_brain.py`，每轮新启动服务器 + `stress:spawn_brain`，260 tick 预热 + 5×2.5 s 采样，全部开关 ON、16 线程。

| 试次 | avg ms | p50 ms | p95 ms | TPS | avgSnapshot |
| --- | ---: | ---: | ---: | ---: | ---: |
| OLD_1 | 31.16 | 26.51 | 77.97 | 19.97 | 56.6 µs |
| NEW_1 | 37.50* | 25.52 | 70.06 | 19.88 | 40.7 µs |
| NEW_2 | 26.65 | 24.08 | 37.36 | 20.07 | 36.6 µs |
| OLD_2 | 32.96 | 28.38 | 75.84 | 20.07 | 52.5 µs |

\* NEW_1 的 avg 含宿主侧尖峰（s2=58.31、s5=46.39；p50 不受影响）。

- p50：OLD 平均 27.45 → NEW 平均 **24.80 ms（−9.7%）**。
- 干净配对（NEW_2 vs OLD_2）：avg **32.96 → 26.65 ms（−19.1%）**，p95 75.84 → 37.36 ms（−50.7%）。
- `avgSnapshot`：52.5–56.6 → **36.6–40.7 µs（约 −29%）**。
- 新 profile `_test/round19_after_brain_ON.sparkprofile`（映射 `_test/round19_after_brain_ON_analysis_mapped.txt`）中：
  - `PalettedContainer.copy`（505 ms）、`PathNavigationRegion.<init>`（290 ms）、`SetN.probe`/`collisionExtendsVertically`（约 390 ms）热点消失；
  - `NearestLivingEntitySensor` 查询由 `getEntitiesTypedFast`（1140 ms）变为 `collectLivingInBox`（1000 ms），连同去掉的消费者/lambda，传感器 doTick 整体略降；
  - `BlockCollisions.computeNext` 1485→1200、`tryQueryIndexed` 875→800、`startEachNonRunningBehavior` 1630→1495（后三项含宿主机波动，趋势一致）。
- 剩余主要热点（下一轮候选）：`startEachNonRunningBehavior` / `OneShot` 触发链（`PureMemory.tryTrigger`）、`BlockCollisions.computeNext`、`EntitySection` 查询与 `collectLivingInBox`、`ChunkMap`/`ServerChunkCache.tickChunks`、`PathSnapshot.capture` 的区块列遍历（590 ms self，已含快照缓存命中）。

## 5. 产物

- `src/main/java/com/lisheng/fasterentity/{ai/CollisionExtendsCache,ai/BrainOptDiag,async/PathSnapshot,async/AsyncPathManager,bench/AiBench}.java`
- `src/main/java/com/lisheng/fasterentity/bridge/{EntitySectionIndexDuck,LevelChunkSectionFluidDuck}.java`
- `src/main/java/com/lisheng/fasterentity/mixin/{EntityMixin,EntitySectionMixin,LevelChunkSectionMixin,NearestLivingEntitySensorMixin,LevelEntityGetterAdapterAccessor}.java`
- `_test/round19_brain_spark.py`、`round19_verify.py`、`round19_ab_brain.py`、`round19_ab_brain_results.jsonl`
- `_test/round19_brain_ON.sparkprofile`（优化前）、`_test/round19_after_brain_ON.sparkprofile`（优化后）及对应 `*_analysis_mapped.txt`
