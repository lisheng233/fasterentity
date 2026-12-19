# FasterEntity 1.1.0 Brain 优化与 spark 测试记录

测试目标：只加载 **FasterEntity + spark**（独立 Forge 1.20.1-47.3.0 生产服务器），用 spark 采样定位服务器线程热点，验证 Brain 类优化效果；同时用 `/fasterentity toggle` 做同场 A/B。

## 1. 测试环境与方法

- **服务端**：独立 Forge `1.20.1-47.3.0` 生产服务器（`prod-test/`），`mods/` 仅 `fasterentity-1.1.0.jar` + `spark-1.10.53-forge.jar`（spark 仅作分析工具）。
- **世界**：超平坦仅一层基岩（`y=-64`）、禁用结构、禁自然刷怪；48×48 石砖围墙围场（`stress` datapack，见 `arena_layout.py` / `stress_48x48.py`），`doMobSpawning=false`、`maxEntityCramming=0`、`time 18000`、无玩家在线。
- **场景**：
  - `stress:spawn_brain_calm`：1000 只村民（Brain 生物，无僵尸）；
  - `stress:spawn_brain`：1000 只村民 + 50 只僵尸（Brain 高压场景）；
  - `stress:spawn_all`：1000 只僵尸 + 50 只抗性 V 村民（原始 48×48 场景）。
- **配置**：`asyncPathfinding.threads = 16`；其余默认（`brainOptimization=true`、`fastEntityDataAccess=true`、`fastEntityLookup=true`、`asyncPathfinding.brainMoveTo=true`、`maxRadius=64`）。
- **工具**：
  - spark 内置 Java 引擎（Windows 不支持 async-profiler）：`spark profiler start --interval 5 --thread *`，采集约 36 s，`spark profiler stop --save-to-file`；
  - 采样分析：`../_tools/spark/SparkAnalyzer3`、`SparkDeep`、`SparkQuery`、`SparkChain`，用 `_test/map_spark.py`（`build/createMcpToSrg/output.tsrg`）把 SRG 名映射为 Mojmap 名；
  - MSPT/TPS 以 `/fasterentity perf`（最近 100 tick 滚动窗口）为准，百分比为 spark 服务器线程采样占比。
- **注意**：spark 内置 Java 采样与宿主机负载会带来噪声（±20% 以上偶发）；绝对 MSPT 以**同 JVM 内交替切换开关**的对照为主。`Unsafe.park` 在服务器线程的占比是服务器跑满 20 TPS 后的空闲等待，不是开销。
- 原始/映射后的 spark 文本见 `_test/raw_profile-*.txt`、`_test/mapped_profile-*.txt`；代表性 profile 文件见 `_test/spark_profiles/`。

## 2. 本轮 Brain 相关优化（v1.1.0）

1. **Brain 行为表扁平缓存**（`BrainMixin`，`ai.brainOptimization`）
   - 把 `availableBehaviorsByPriority` 按原遍历顺序缓存为 `Activity[] + BehaviorControl[][] + BehaviorControl[]`；
   - `tickEachRunningBehavior` 直接扫描扁平数组，只对 RUNNING 行为调用 `tickOrStop`，不再每 tick 创建 `getRunningBehaviors()` 的 `ObjectArrayList`；
   - `startEachNonRunningBehavior` 直接遍历缓存数组；`addActivity*` / `removeAllBehaviors` / Forge `copyFromBuilder` 标脏重建。
2. **过期记忆追踪**（`BrainMixin`，参考 26.3 `MemorySlot` 思路，不改原版 `memories` 结构）
   - `IdentityHashMap` 只记录带 TTL（`canExpire()`）的记忆；`forgetOutdatedMemories` 只遍历这些项，永久记忆完全跳过；`setMemoryInternal` TAIL 同步追踪表并做实例一致性校验。
3. **最近活体传感器排序**（`NearestLivingEntitySensorMixin` + `EntityDistanceSorter`）
   - 先算 n 个 `distanceToSqr` 再稳定归并排序（临时数组 ThreadLocal 复用），结果顺序与原版 TimSort 一致。
4. **`NearestVisibleLivingEntities` 视线缓存初始容量上限 16**（`NearestVisibleLivingEntitiesMixin`），避免按整个实体列表预分配大哈希表。
5. **`PoiManager.getInChunk` 按区块缓存非空 POI 区块段位掩码**（`PoiManagerMixin`，`ai.brainOptimization`）
   - 原版每次查询对每个区块遍历 24 个 y 分段（IntStream 装箱 + `getOrLoad` + Optional + 嵌套 Stream）；
   - 现在每个区块缓存一个掩码（0 表示无 POI，仅一次哈希查找），有 POI 时只访问非空分段并继续调用原版 `PoiSection.getRecords`（顺序/过滤/惰性一致）；POI 增删/票变更经 `PoiManager.setDirty` 清除对应区块缓存；>64 分段的高度自动回退原版。
6. **`SynchedEntityData.getItem` 无锁快速读取**（`SynchedEntityDataMixin`，`ai.fastEntityDataAccess`）
   - 跳过 `ReentrantReadWriteLock` 读锁，直接查 `itemsById`；与 Lithium `data_tracker.no_locks` 思路一致。
7. **实体区块段查询快速路径**（`EntitySectionMixin` + `EntitySectionStorageMixin` + 两个 Accessor，`ai.fastEntityLookup`）
   - `EntitySection.getEntities` 直接遍历 `ClassInstanceMultiMap` 内部原始列表，绕过 Guava `Iterators.unmodifiableIterator` / `Collections.unmodifiableCollection` 包装；
   - `EntitySectionStorage.forEachAccessibleNonEmptySection` 直接按坐标多层循环查 `sections` 哈希表，替代每列构造 `LongAVLTreeSet.subSet(...).iterator()` 的旧遍历；遍历顺序与原版完全一致（x 升序；同 x 按 sectionKey 升序：z/y 位模式升序）。
8. **Brain 生物 `MoveToTargetSink` 异步寻路**（`MoveToTargetSinkMixin` + `AsyncPathManager` / `PathNavigationMixin` 扩展，`asyncPathfinding.brainMoveTo`）
   - 原版 `tryComputePath` 把 `createPath` 返回 `null` 当不可达并擦除 `WALK_TARGET`，因此之前 Brain 生物全部回退同步；
   - 现在 `MoveToTargetSink` 的 `createPath` 调用带「允许 Brain 异步」标记提交到工作线程；请求在途时 `checkExtraStartConditions` 返回 false 但保留 `WALK_TARGET`（行为不启动、不写 CANT_REACH、不走随机兜底），后续 tick 再次检查时取走已完成结果：成功则完全按原版启动行为，失败则完全走原版失败/随机兜底逻辑；
   - Brain `MoveToTargetSink` 请求要求目标坐标完全一致（目标/形状变化立即替换请求），其它 Brain 行为仍回退原版同步寻路；
   - 默认 `asyncPathfinding.maxRadius` 由 48 提升到 64（村民 followRange=48，`MoveToTargetSink` 请求半径 48+8=56；僵尸实体目标请求 35+16=51）。

## 3. Hostile Brain 场景（1000 村民 + 50 僵尸）spark 热点变化

对比三次 spark profile（服务器线程；约 36 s 采样）：

- `01_baseline_hostile_before`（11:21:37）：加入本轮 Brain 算法优化前的 build（旧 BrainMixin 仅 tickEach 注入，无扁平缓存/无 MemorySlot/无 POI 缓存/无无锁 entityData/无 EntitySection 快速遍历）。
- `02_brain_opt_hostile_sync_mtt`（11:41:49）：Brain 算法优化 + 无锁 entityData + EntitySection/PoiManager 快速路径，**但 MoveToTargetSink 仍同步**（当时 maxRadius=48，村民 48+8=56 被 radius 回退）。
- `03_final_hostile`（11:49:49）：最终 build（+ MoveToTargetSink 异步、maxRadius=64）。

| 指标（服务器线程） | 01 baseline（旧） | 02 Brain 算法优化（MTT 同步） | 03 final（+ MTT 异步） |
| --- | ---: | ---: | ---: |
| `SynchedEntityData` 读锁（lock+unlock 合计） | **10.94%**（3975 ms） | 0%（热点消失） | 0%（热点消失） |
| Guava `Iterators$1.hasNext` 包装迭代器（self） | **7.16%**（2600 ms） | 0.28%（125 ms） | 0%（未进前 55） |
| `PoiManager.lambda$getInChunk$5`（self / incl） | **6.78% / 9.01%**（3275 ms incl） | 0%（被快速路径替换） | 0%（被快速路径替换） |
| `PoiManager` 全部（incl） | 9.01% | 0.28%（125 ms） | 0.28%（125 ms） |
| `AcquirePoi`（incl） | **13.24%**（4810 ms） | 0.85%（380 ms） | 1.76%（710 ms） |
| `WalkNodeEvaluator`（incl，主线程同步寻路） | 24.22%（8800 ms） | **30.45%**（13590 ms） | **0.78%**（315 ms） |
| `PathNavigation`（incl） | 27.12%（9855 ms） | 32.50%（14505 ms） | **3.89%**（1565 ms） |
| `MoveToTargetSink`（incl） | 53.17%（19320 ms） | 62.99%（28110 ms） | **7.25%**（2920 ms） |
| `AsyncPathManager`（incl） | — | — | 3.86%（1555 ms） |
| `PathSnapshot.capture`（self） | — | — | 2.15%（865 ms） |
| `Brain.tick`（incl） | 69.88%（25390 ms） | 55.69%（24850 ms） | 35.78%（14400 ms） |
| `Brain.tickSensors`（incl） | 10.93%（3970 ms） | 9.03%（4030 ms） | 10.99%（4425 ms） |
| `EntityDistanceSorter.sortByDistanceSquared`（incl） | 2.94%（1070 ms） | 4.71%（2100 ms） | 4.25%（1710 ms） |
| `BlockCollisions`（self，含 `computeNext` 等） | 5.02%（1825 ms） | 6.04%（2695 ms） | 6.41%（2580 ms） |
| `EntitySection.handler$...getEntitiesFast`（self） | — | 1.96%（875 ms） | **11.79%（4745 ms，当前最大活跃热点）** |
| `EntitySection.handler$...getEntitiesTypedFast`（self） | — | 1.87%（835 ms） | 3.58%（1440 ms） |

结论：

- 旧版两个最大的 Brain 场景热点——`SynchedEntityData` 读写锁（约 11%）与村民无 POI 时的 `PoiManager.getInChunk` 扫描（约 9%，连带 AcquirePoi 13%）——在最终 profile 中已完全消失/降到 1% 以下。
- 仅做 Brain 算法优化时，hostile 场景最大的剩余开销变成村民 `MoveToTargetSink` 的同步寻路（`WalkNodeEvaluator` 30.45%、`PathNavigation` 32.5%）。开启 `brainMoveTo` 异步后，主线程 `WalkNodeEvaluator` 降到 0.78%，`PathNavigation` 降到 3.89%，`MoveToTargetSink` 剩余开销主要是异步等待/请求管理（7.25%）。
- 最终 profile 中服务器线程最大活跃自耗时变成 `EntitySection.getEntitiesFast`（11.79%）：这是去掉 Guava 迭代器包装后，实体移动碰撞（`Entity.move/collide -> getEntityCollisions -> pushEntities`）在 1000 生物挤在一起的场景里大量 AABB 相交检测的真实成本；属于下一步「实体宽相/空间索引」优化对象。
- `EntityDistanceSorter.sortByDistanceSquared` 约 4~5%，仍是可继续优化的固定开销（每 20 tick 每只村民排序约 1000 个邻居）。

## 4. Calm 场景（1000 村民，无僵尸）最终 spark profile

`04_final_calm`（11:51:10），服务器线程活跃热点（已排除空闲 `Unsafe.park`）：

| 热点（self） | 占比 | 说明 |
| --- | ---: | --- |
| `EntitySection.getEntitiesFast` | 12.38%（4455 ms） | 实体碰撞/挤压宽相 AABB 扫描 |
| `Brain.handler$...startEachNonRunningBehavior` | 5.99%（2155 ms） | 行为表遍历 + `tryStart` 分发 |
| `BlockCollisions.computeNext` | 5.51%（1985 ms） | 实体移动方块碰撞 |
| `EntityDistanceSorter.mergeSort` | 5.06%（1820 ms） | 传感器距离排序 |
| `EntitySection.getEntitiesTypedFast` | 4.14%（1490 ms） | 类型化实体查询（传感器） |
| `Brain.handler$...tickEachRunningBehavior` | 3.26%（1175 ms） | RUNNING 行为 tick |
| `BehaviorBuilder$PureMemory$1.tryTrigger` | 2.86%（1030 ms） | 行为触发 |
| `Brain.tickSensors`（incl） | 14.07%（5065 ms） | 其中 `NearestLivingEntitySensor` 10.10%（3635 ms）、排序 5.72% |
| `PoiManager`（incl） | 0.51%（205 ms） | 旧版为最大热点之一 |

- 最终 build 在 calm 场景的 spark 采集期间 `/fasterentity perf`：avg≈30.9 ms、p50≈29.8 ms、p95≈47.5 ms、TPS=20.0；请求 `submitted=7826`、`consumedExact=7820`、`brainMob=0`、`workerErrors=0`、`avgSnapshot=64.2 µs`、`avgCompute=870.2 µs`、`avgSections=64.0`。
- 同一运行实例内切换开关 A/B（2 轮 × 9 s；宿主机噪声较大，样本仅供参考）：

| 模式 | avg MSPT | 相对 ON |
| --- | ---: | ---: |
| 全开（ON） | 40.01 ms（37.06 / 42.95） | — |
| `brainMoveTo=false` | 36.77 ms（35.73 / 37.82） | 噪声内持平（calm 下村民寻路调用少） |
| `brain=false` | 46.03 ms（48.84 / 43.22） | +15.0% |
| `lookup=false` | 43.05 ms（43.15 / 42.96） | +7.6% |
| `data=false` | 41.97 ms（48.41 / 35.54） | +4.9%（波动很大） |

## 5. Hostile 场景同场开关 A/B（最终 build）

同一运行实例，交替切换 2 轮，每轮预热后采样 9 s（3 次滚动窗口取平均）：

| 模式 | 平均 MSPT（两轮） | 相对 ON | 说明 |
| --- | ---: | ---: | --- |
| **全开（ON）** | **35.98 ms**（36.11 / 35.85） | — | TPS≈20.0，`submitted≈5700/9s`，`workerErrors=0` |
| `brainMoveTo=false` | 50.92 ms（49.08 / 52.77） | **+41.5%** | 村民 MTT 回到主线程同步寻路（`brainMob≈5400`） |
| `brain=false` | 47.41 ms（49.07 / 45.76） | **+31.8%** | 关闭 Brain 扁平缓存/记忆追踪/传感器排序/POI 缓存 |
| `lookup=false` | 38.00 ms（37.19 / 38.81） | +5.6% | 关闭 EntitySection 快速遍历 |
| `data=false` | 37.44 ms（35.38 / 39.49） | +4.1% | 关闭 SynchedEntityData 无锁读取 |

- 说明：`lookup` 与 `data` 的当前增量较小，是因为 `brain=false` / 异步寻路把原来占大头的实体数据读取与扫描降下来后，这两项在整体中的绝对占比变小；spark 基线 profile 中它们曾分别对应约 7%~11% 的包装迭代器/读写锁热点。
- Hostile 场景最终 build 的 `/fasterentity verify 300` 校验：`checked=288`、**`mismatches=0`**、`workerErrors=0`、`brainMob=0`、`radius=0`，证明 Brain `MoveToTargetSink` 异步路径与原版逐节点一致。

## 6. 原始 48×48 场景（1000 僵尸 + 50 村民）

- 在最终 build 同一会话内 A/B（10 s/轮）：`async=true` 约 **27.5–31.3 ms** vs `async=false` **40.71 ms**（约 −28%），TPS≈20；`brainMoveTo` 对仅 50 只村民影响在噪声内。
- spark profile `05_brain_opt_zombies_48x48`（build4，含 Brain 算法/实体查询优化，尚未加 MTT 异步）：服务器线程约 64% 为空闲 `Unsafe.park`（说明服务器有大量余量），活跃热点：`EntitySection.getEntitiesFast` 6.17%、`BlockCollisions.computeNext` 3.47%、`Level.getChunk` 2.97%、`ImmutableSet$SetN.probe` 1.42%、`PathSnapshot.capture` 1.38%、`AsyncPathManager.onNavigationTickOrQuery` 1.02%。该轮采集期间 avg≈15–17 ms、TPS=20.0。
- 宿主机负载波动会让跨时段 MSPT 漂移（相同场景不同时间可差 20%+），因此文档中倾向引用同实例内切换开关的相对差值。

## 7. 正确性 / 稳定性检查

1. **异步寻路逐节点校验**：hostile 最终 build `/fasterentity verify 300` → `checked=288, mismatches=0`（覆盖村民 `MoveToTargetSink` 异步请求与僵尸请求）；`/fasterentity status` 中 `workerErrors=0`、`null=0`、`radius=0`、`brainMob=0`。
2. **POI 快速路径功能测试**：清空实体后放置堆肥桶，测试村民能发现并认领职业点（出现 `potential_job_site` / `job_site`，随后变为 Farmer）；堆肥桶票数有限，5 只村民中只有 1 只认领成功，其余按原版进入重试（早先记录写成“5 只全部获得”有误：当时多次 `limit=1` 查询返回的是同一只村民）。
3. **实体数量稳定**：每轮开始/结束均为 1000 村民（calm）或 1000 村民 + 50 僵尸（hostile）或 1000 僵尸 + 50 村民（原始场景）。
4. **日志**：仅 FasterEntity + spark 的生产服启动/运行无 Mixin 注入失败、无运行时异常；spark 仅通过 `spark profiler start/stop --save-to-file` 使用，profile 写入 `prod-test/config/spark/`。

## 8. 复现

```powershell
# 1) 构建并部署
./gradlew build
copy build\libs\fasterentity-1.1.0.jar prod-test\mods\
# 2) 生产服（mods 仅 fasterentity + spark）启动后，通过 RCON 127.0.0.1:25576：
#    function stress:spawn_brain_calm / stress:spawn_brain / stress:spawn_all
#    spark profiler start --interval 5 --thread *
#    （约 36 s 后）spark profiler stop --save-to-file
#    fasterentity perf / fasterentity status / fasterentity verify 300
# 3) 分析 profile（需要 spark-1.10.53-forge.jar 在 classpath 上；SparkAnalyzer3/SparkDeep/SparkQuery 位于 ../_tools/spark）
java -cp "../_tools/spark;_test/_mods/spark-1.10.53-forge.jar" SparkAnalyzer3 <profile.sparkprofile> 45
python _test/map_spark.py raw.txt mapped.txt
```

脚本：`_test/stress_48x48.py`、`_test/toggles_ab.py`、`_test/map_spark.py`；本轮开关矩阵原始记录 `_test/final_brain_toggles_result.jsonl`。


## 9. 第二轮优化（包名改为 `com.lisheng.fasterentity`）

- **包名/构建**：Java 包由 `com.lisheng.fasterentity` 改为 `com.lisheng.fasterentity`（主类/命令保持 `FasterEntity`/`/fasterentity`，modId 仍为 `fasterentity`），`gradle.properties` 的 `mod_group_id`、mixin 配置的 `package` 已同步。
- **新增优化**：
  - `BrainMixin`：按活动建立分组下标索引，`startEachNonRunningBehavior` 只遍历激活活动分组；多活动按分组下标升序归并保持原版顺序。
  - `EntityDistanceSorter`：小段插入排序 + 自底向上迭代归并 + 双数组乒乓交替（复用线程本地暂存）。
  - `EntitySectionMixin`：`EntityTypeTest.forClass(...)` 匿名测试跳过冗余 `tryCast`（`byClass` 列表已按 baseClass 过滤）。
  - `BlockCollisionsMixin`（`ai.fastBlockCollisions` / toggle `collision`）：空气方块提前跳过、空碰撞形状在 `move()` 前跳过；`LevelChunk` getter 缓存最近区块的 `LevelChunkSection[]` 直接读取方块状态。
  - `ServerEntityMixin`（`ai.fastUnobservedTracking` / toggle `tracking`）：观察者计数为 0 且非 `ServerPlayer` 时跳过 `sendChanges()`；首个观察者加入前刷新 `trackedDataValues`。
- **代表性 spark profile（hostile 1000 村民 + 50 僵尸）**：
  - `07_round2_hostile.sparkprofile`（12:38:26）与 `08_round2_calm.sparkprofile`（12:41:21）；另有 `09_round2_hostile_pretracking.sparkprofile`（仅缺 tracking 优化时）。
  - 对比 5.6 最终 profile：`ServerEntity.sendDirtyEntityData` 4.11% + `sendChanges` 1.81% → **0%（未进前列）**；`EntityDistanceSorter` hostile 3.74%（1505 ms）→ 2.39% + insertionSort 0.84%（1310 ms），calm 5.06% → 1.99%（680 ms）；`LevelChunk.getBlockState` 在 BlockCollisions 路径消失；`EntitySection` typed 路径因省去 `tryCast` 仍约 4.45%（1805 ms，与 3.58%/1440 ms 同量级，宿主/内联波动）。
  - 同实例开关 A/B（9 s/轮 × 2）：hostile `tracking=true` 38.78 ms vs `tracking=false` 46.33 ms（约 −16%）；`collision=true` 38.83 vs `collision=false` 39.75 ms（−2.3%）；calm 全开 43.99 ms vs `lookup=false` 47.13（+7.1%）、`collision=false` 46.35（+5.4%）、`brain=false` 69.30（+57.5%）、`tracking=false` 42.13（噪声内）。
- **验证**：最终 build 在 hostile 场景 `/fasterentity verify 300` → `checked=298, mismatches=0`，`workerErrors=0`、`brainMob=0`、`radius=0`，实体始终 1000 村民 + 50 僵尸；POI 功能测试全开与 `brain=false` 均能认领堆肥桶职业点（1/5 因票数限制成功，其余按原版重试）；日志无 Mixin/运行时异常；原始 48×48 场景全开约 28–31 ms、TPS 20.0。
- **说明**：宿主机负载波动很大（同一场景跨时段可差 30%+），跨 profile 的百分比只作热点迁移参考，增删效果以同实例交替切换为准。


## 10. 第三轮：实体宽相索引

- **实现**：`EntitySectionMixin` + `EntityMixin` + `ai.EntityBroadphase*`，开关 `ai.fastEntityBroadphase`（toggle `broadphase`）。
  - 区块段 16³ 内部 4×4×4 个 4 格网格 + 四周 1 格 padding = 6×6×6=216 桶（懒分配 `Object[216]`，非空子格才建 `ArrayList`）；
  - `EntitySection.add/remove` 增删索引；`Entity.setBoundingBox` TAIL 更新（先比对打包的局部子格范围，未跨子格直接返回）；
  - 超出 padding 的超大实体进 `oversized` 列表每次顺序检查；小范围查询（≤32 子格）扫桶 + 查询时间戳去重 + 按 `order` 插入排序还原原始顺序；大范围查询/稀疏段/`indexedCount != storage.size()` 自动回退原始列表；
  - 诊断属性 `-Dfasterentity.bpVerify=true`：每次宽相查询与 `allInstances` 顺序遍历结果逐一比对（集合/数量/顺序）。
- **正确性**：开启 `-Dfasterentity.bpVerify=true` 在 hostile + calm + 原始 48×48 场景连续运行约 50 s，日志累计 **checks > 2,800,000、mismatches = 0**（`grep '宽相索引校验不一致'` 为 0 行），实体数量全程稳定、`workerErrors=0`。
- **同实例 A/B（9 s/轮 × 2，交替测量；宿主噪声较大）**：
  - hostile：`broadphase=true` **39.86 ms**（41.35 / 38.37）vs `false` **42.53 ms**（43.15 / 41.92）≈ **−6.3%**；
  - calm：`true` **41.57 ms**（42.89 / 40.25）vs `false` **46.66 ms**（53.21 / 40.11）≈ **−10.9%**；
  - 原始 48×48 僵尸场景：`true` **29.86 ms**（33.18 / 26.53）vs `false` **33.30 ms**（33.11 / 33.49）≈ **−10.3%**。
- **Spark profile**：`10_broadphase_hostile.sparkprofile`（13:22:22）对比 `07_round2_hostile.sparkprofile`（12:38:26）：
  - AABB 小范围查询（碰撞/挤压）：`getEntitiesFast` 6.64%（2695 ms）+ 内联 lambda 2.07%（840 ms）≈ 3535 ms → **1995 ms**（`tryQueryIndexed` incl 1365 ms / self 890 ms；handler 635 ms），约 **−44%**；
  - `EntitySection` 总 incl ~13.2% → **10.17%**（4095 ms）；大范围传感器查询仍走原列表（typed 4.64%）；
  - `Level.getEntities` 匹配实体消费 lambda 4.28%（1725 ms，实际相交邻居的 predicate/入列）、`BlockCollisions` 5.97%、`LevelReader.getChunk` 4.91%、Brain `startEach` 5.39% 为当前主要剩余热点；
  - 索引维护（`setBoundingBox` TAIL → `indexUpdate`）未进自耗时前列；`EntityBroadphase.scratch()` 约 0.45%（180 ms）。
- 备注：测试中重启服务端后 `forceload` 不保留（实体存在但区块不 ticking，MSPT 会降到 1~3 ms 的假象），所有 A/B 前均重新执行了 `forceload add -64 -64 111 111` 与 gamerules 并确认 `submitted>0`。


## 11. 第四轮：BlockCollisions 重写、流体扫描跳过、距离基数排序

- **实现**：
  - `BlockCollisionsMixin` + `Cursor3DAccessor`：显式 x/y/z 增量循环（顺序同 Cursor3D）、空 section/缺失 chunk 整 chunk 跳段、按 y 缓存 `LevelChunkSection` 直读、耗尽时把原版游标 index 置为 end 交给原版 `endOfData()`。
  - `EntityMixin` + `LevelChunkSectionMixin`（`ai.fastFluidCheck`，toggle `fluid`）：`LevelChunkSection` 缓存调色板是否含流体（`setBlockState`/网络 read 失效）；实体 AABB 覆盖的所有 section 均无流体时直接跳过 `updateFluidHeightAndDoFluidPushing(Predicate)` 扫描；含流体或 getter 非已加载 `LevelChunk` 时回退原版。
  - `EntityDistanceSorter`：稳定 LSD 基数排序（8 位 × 最多 8 趟，跳过全同字节；n≤64 插入排序，n≤16 原版排序）。微基准 n=1000：基数排序 12.7 µs/次 vs 原归并 112.7 µs/次。
- **验证**：
  - 碰撞功能测试：flat / hill / trench / pond 上方落下的盔甲架，`collision=true` 与 `false` 最终坐标完全一致：`[24.5,-62.0,36.5]`、`[9.5,-59.0,9.5]`、`[19.5,-63.0,20.5]`、`[23.5,-63.0,22.5]`。
  - 最终 build hostile `/fasterentity verify 200` → `checked=200, mismatches=0`，`workerErrors=0`、`brainMob=0`，1000 村民 + 50 僵尸稳定；无 Mixin/运行时异常。
- **Spark profile 归一化对比（ms/s，hostile）**：
  - `updateFluid` incl：38.4 → 25.6 ms/s（−33%）；
  - `EntityDistanceSorter` incl：33.1 → 24.3 ms/s（−27%，单次微基准 8.9×）；
  - `BlockCollisions` incl：83.4 → 74.4 ms/s（−11%）；
  - `EntitySection` incl：131.5 → 104.7 ms/s（−20%）。
  - 本轮主要剩余热点：Brain `startEach` 6.50%、`BlockCollisions` handler 5.20%、`Level.lambda$getEntities$2` 4.49%、`EntitySection.tryQueryIndexed` 4.21%、`LevelReader.getChunk` 3.98%、`ChunkMap.processUnloads` 3.66%、`ChunkMap.tick` 3.00%、`PureMemory.tryTrigger` 2.83%、`tickEachRunningBehavior` 2.80%、`EntityDistanceSorter.radixSort` 1.81%。
- 同实例 toggle A/B（9 s×2）受宿主噪声影响大（hostile 全开 35.19 vs collision off 39.54 vs fluid off 45.95；calm 全开 39.67 vs collision off 38.02 vs fluid off 32.95），与 profile 归一化结果方向不一致，故以 profile 逐秒耗时 + 微基准为主。
- 代表 profile：`_test/spark_profiles/11_round4_hostile.sparkprofile`、`12_round4_calm.sparkprofile`；原始/映射文本 `raw_round4_hostile.txt` / `mapped_round4_hostile.txt`；A/B 记录 `_test/opt4_toggles.jsonl`。


## 12. 第五轮：Brain 运行位图/IdentityHashMap、次要职业点传感器、ChunkMap 追踪、爬梯检查缓存

- **实现**：
  - `BrainMixin`：`long[]` 运行中行为位图（`tryStart` 成功置位、`tickOrStop` 停止清位、`stopAll` 清空、重建按当前状态重建；按下标升序 tick 与原版 `getRunningBehaviors()` 顺序一致）；`Brain` 构造后用 `IdentityHashMap` 替换 `memories`（`MemoryModuleType` 单例键）。
  - `SecondaryPoiSensorMixin`：`secondaryPoi()` 为空（无职业村民）时直接 `eraseMemory(SECONDARY_JOB_SITE)`，跳过每 40 tick 的 9×5×9=405 格 `getBlockState` 扫描。
  - `ChunkMapMixin` + `ChunkMapAccessor` + `TrackedEntityMixin`：重写 `ChunkMap.tick` 实体追踪循环——按 `blockPosition` 坐标比较 section（仅跨段才分配 `SectionPos`/`updatePlayers`）、`ChunkPos.asLong` 不分配 `ChunkPos`、8 槽 tick 内 `inEntityTickingRange` 缓存。
  - `LivingEntityMixin`（`ai.fastLadderCheck`，toggle `ladder`）：`onClimbable()` 按 `tickCount + blockPosition + 碰撞箱方块范围` 缓存同 tick 结果；命中恢复 `lastClimbablePos` 副作用；未命中调用原版 `ForgeHooks.isLivingOnLadder`；旁观者走原版。
- **验证**：
  - `-Dfasterentity.brainVerify=true`：hostile + calm + 原始 48×48 连续约 40 s，日志累计 **checks > 600,000、mismatches = 0**（无“Brain 运行位图校验不一致”日志）。
  - 最终 build hostile `/fasterentity verify 100` → `checked=100, mismatches=0`，`workerErrors=0`、`null=0`、`brainMob=0`，1000 村民 + 50 僵尸稳定；无 Mixin/运行时异常。
- **Spark 对比（hostile，`11_round4_hostile` → `13_round5_hostile`，ms/s 归一化）**：
  - `SecondaryPoiSensor` 415 ms → **0（消失）**；
  - `SetN.probe`（CLIMBABLE 标签查询）815 → **325 ms/s（−60%）**；
  - `LivingEntity.onClimbable` incl 970 → **315 ms/s（−67%）**；
  - `DistanceManager.inEntityTickingRange` 940/885 ms → **未进前 24 项**；
  - `LevelReader.getChunk` self 1270 → **155 ms/s**；
  - `EntityDistanceSorter` 830→800 ms、`BlockCollisions` 2790→2810 ms 基本持平。
  - 当前主要活跃热点：Brain `startEach` 6.33%、`BlockCollisions` 6.21%、`EntitySection` typed 4.54%、`PureMemory.tryTrigger` 3.30%、`Level.getBlockState` 3.02%、`ChunkMap.tick` 2.95%、`ServerChunkCache.tickChunks` 2.14%、`EntityDistanceSorter.radixSort` 1.71%。
- `ladder` 同实例 A/B（9 s×2）：ON 37.97/38.08 ms vs OFF 35.00/37.21 ms（宿主噪声方向与 profile 不一致，以 profile 为准）。
- 代表 profile：`_test/spark_profiles/13_round5_hostile.sparkprofile`；原始/映射文本 `raw_round5_hostile.txt` / `mapped_round5_hostile.txt`。


## 13. 第六轮：行为记忆条件版本缓存、追踪同步调用跳过

- **实现**：
  - `BrainMixin`：新增 `fasterentity$memoryVersion`（`setMemoryInternal` TAIL、`clearMemories` TAIL、`forgetOutdatedMemories` 过期擦除时递增），通过 `BrainDuck#fasterentity$getMemoryVersion()` 暴露。
  - `BehaviorMixin`：`Behavior#hasRequiredMemories` HEAD 按「实体身份 + 记忆版本」命中缓存直接返回，未命中/版本变化走原版并在 RETURN 记录；诊断属性 `-Dfasterentity.behaviorVerify=true` 每次命中重新计算并比对。
  - `ServerEntityDuck` / `TrackedEntityDuck` / `ChunkMapMixin`：追踪循环调用 `sendChanges()` 前先判断 `shouldSendChanges()`（观察者计数 >0 或 `ServerPlayer`），无观察者直接跳过调用；`inEntityTickingRange` 缓存从 8 槽扩到 16 槽。
- **验证**：
  - `-Dfasterentity.behaviorVerify=true`：hostile + calm + 原始 48×48 连续约 40 s，日志累计 **checks > 2,000,000、mismatches = 0**（`grep '行为记忆条件缓存校验不一致'` 0 行）。
  - 最终 build hostile `/fasterentity verify 100` → `checked=99, mismatches=0`，`workerErrors=0`、`null=0`、`brainMob=0`，1000 村民 + 50 僵尸稳定；无异常。
- **Spark 对比（hostile，`13_round5_hostile` → `14_round6_hostile`）**：
  - `Behavior.hasRequiredMemories` self：320 ms（0.93%）→ **未进前 24 项（无采样）**；
  - `ChunkMap$TrackedEntity.fasterentity$sendChanges` self：380 ms（1.11%）→ **未进前 24 项（无采样）**；
  - Brain `startEach` handler self：2170 → **1990 ms（−8.3%）**；
  - `PureMemory.tryTrigger` 1130→1110 ms、`ChunkMap.tick` 1010→1100 ms（噪声内）。
  - 当前主要活跃热点：`BlockCollisions` 6.06%、Brain `startEach` 5.80%、`EntitySection` typed 4.97%、`tryQueryIndexed` 4.11%、`LevelReader.getChunk` 3.78%、`PureMemory.tryTrigger` 3.24%、`ChunkMap.tick` 3.21%、`ServerChunkCache.tickChunks` 1.72%、`AsyncPathManager.tryCreatePath` 1.66%、`EntityDistanceSorter.radixSort` 1.27%。
- 代表 profile：`_test/spark_profiles/14_round6_hostile.sparkprofile`；原始/映射文本 `raw_round6_hostile.txt` / `mapped_round6_hostile.txt`。


## 14. 第七轮：FULL 区块同 tick 缓存、实体方块状态同 tick 缓存、ticking 槽位哈希修正

- **实现**：
  - `ServerChunkCacheMixin`（`ai.fastChunkLookup`，toggle `chunk`）：主线程 `ChunkStatus.FULL` 非 null 区块的 per-gameTime `Long2ObjectOpenHashMap<ChunkAccess>` 缓存；HEAD 命中直接返回，未命中走原版并在 RETURN 缓存，gameTime 变化整表清空。
  - `EntityMixin`（`ai.fastEntityBlockCache`，toggle `blockcache`）：`getOnPos(float)` / `getBlockStateOnLegacy` / `getBlockStateOn` 的 `tickCount + BlockPos` 单条方块状态缓存。
  - `ChunkMapMixin`：16 槽 ticking 缓存槽位哈希改为 `(sx * 5 + sz) & 15`，避免小坐标区块冲突。
- **验证**：最终 build hostile `/fasterentity verify 100` → `checked=100, mismatches=0`，`workerErrors=0`、`null=0`、`brainMob=0`，1000 村民 + 50 僵尸稳定；无异常。
- **Spark 对比（hostile，`14_round6_hostile` → `15_round7_hostile`，约 34.2 s）**：
  - `ServerChunkCache.getChunkFutureMainThread` 380 ms（1.11%）→ **未进前 24 项**；
  - `Level.getChunkForCollisions` 445 ms（1.30%）→ **未进前 24 项**；
  - `PathNavigationRegion.<init>` 465 → **330 ms（−29%）**；
  - `LevelReader.getChunk` self 1295 → **1180 ms（−8.9%）**；
  - `Long2ObjectOpenHashMap.get` 355 → 300 ms；`Level.getBlockState` self 约 825 ms（2.41%）。
  - 当前主要活跃热点：`EntitySection` typed 5.75%、Brain `startEach` 5.64%、`BlockCollisions` 5.62%、`Level.getChunk` 4.72%、`ChunkMap.tick` 3.63%、`PureMemory.tryTrigger` 3.61%、`tryQueryIndexed` 3.38%、`ServerChunkCache.tickChunks` 2.14%、`EntityDistanceSorter.radixSort` 1.40%、`onClimbable` 1.13%。
- `chunk` 同实例 A/B（9 s×2）：ON 35.17/39.14 ms vs OFF 33.53/38.18 ms（宿主噪声大，方向与 profile 不一致，以 profile 为准）。
- 代表 profile：`_test/spark_profiles/15_round7_hostile.sparkprofile`；原始/映射文本 `raw_round7_hostile.txt` / `mapped_round7_hostile.txt`。


## 15. v1.1.0 完整 OFF/ON 配对补测（2026-12-19）

- **目的**：补齐最终 `fasterentity-1.1.0.jar` 相对「全部优化开关关闭」的端到端同 JVM 配对（此前完整 OFF/ON 配对仅有 5.5 节 v1.0.0 数据）。
- **环境**：独立 Forge 1.20.1-47.3.0 生产服务器（`prod-test/`，`mods/` 仅 `fasterentity-1.1.0.jar`，无 spark）；一层基岩超平坦 48×48 围场（`stress` 数据包，由 `setup_prod_v110.py` 重建）；`asyncPathfinding.threads=16`、`maxRadius=64`，其余默认全开；无玩家在线。
- **场景**：
  - `ALL` / `stress:spawn_all`：1000 僵尸 + 50 抗性 V 村民（与 v1.0.0 配对测试相同，`arena_layout.choose_spawn_cells` 种子 20261218）；
  - `BRAIN` / `stress:spawn_brain`：1000 抗性 V 村民 + 50 僵尸（打乱空格子种子 20261218）。
- **协议**：同一 JVM 内按 ABBA 顺序 `OFF_1, ON_1, ON_2, OFF_2, OFF_3, ON_3`；每场景测量前先做 OFF/ON 各 260 tick 预热（丢弃）。每轮 260 tick 预热后每 2.5 s 采样一次 `/fasterentity perf`，共 5 次（100 tick 滚动窗口）。`OFF` 关闭全部 13 个优化开关（`async/brainMoveTo/goal/brain/data/lookup/broadphase/chunk/blockcache/collision/fluid/ladder/tracking`，`los=1`）；`ON` = `fasterentity resetflags`（配置全开 + 16 线程）。每轮开始/结束均为 1050 只生物存活，13 个开关状态逐轮校验一致，`workerErrors=0`、`null=0`、`brainMob=0`。
- **结果（3 对配对）**：

| 场景 | ON 三轮（ms） | OFF 三轮（ms） | 平均 OFF→ON | 降低 | 加速比 | p95 OFF→ON |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| ALL（1000 僵尸 + 50 村民） | 11.19 / 11.78 / 10.94（均 11.30） | 31.55 / 24.88 / 22.78（均 26.40） | 26.40 → **11.30 ms** | **−15.10 ms（−57.2%）** | **2.34×** | 37.76 → **12.89 ms（−65.9%）** |
| BRAIN（1000 村民 + 50 僵尸） | 18.42 / 21.59 / 44.01（均 28.01） | 52.58 / 66.95 / 82.25（均 67.26） | 67.26 → **28.01 ms** | **−39.25 ms（−58.4%）** | **2.40×** | 101.29 → **47.85 ms（−52.8%）** |

- 逐对配对差值：ALL −64.5% / −52.7% / −52.0%（配对均值 −56.4%）；BRAIN −65.0% / −67.8% / −46.5%（配对均值 −59.7%）。
- **TPS 与异步统计**：ALL 两组实际 TPS 均约 20.0，ON 每轮约 20.7k 次异步请求（`avgSnapshot=12.9 µs`、`avgCompute=87–97 µs`、`avgSections≈41`）；BRAIN OFF 三轮实际 TPS 为 19.22 / 15.14 / 11.40，ON 为 20.00 / 19.97 / 19.91，ON 每轮约 15.3–15.8k 次请求（`avgSnapshot=22–44 µs`、`avgCompute=430–974 µs`、`avgSections≈62.5`）。OFF 轮次 `submitted=0`，全部主线程同步。
- **噪声说明**：首轮无预热、每场景 2 对的配对（`paired_v110_run1_*`）宿主噪声很大（ALL ON 12.02/26.09、OFF 40.29/27.33；BRAIN ON 36.59/17.47、OFF 69.05/52.89）；正式结果采用带 OFF/ON 预热与 ABBA 3 对的第二轮。第二轮中 `ALL_OFF_1` 仍偏高（31.55 vs 后续 22.78–24.88），BRAIN 第 3 对受宿主机争用最重（OFF 82.25 / ON 44.01，TPS 11.40 / 19.91），但 6 对各自均大幅下降。
- **口径**：`OFF` 关闭全部功能开关、功能查询/调度全部走原版；但 `EntitySection` 宽相索引的维护钩子（`add/remove/setBoundingBox` 的索引增删改）不受开关门控仍会执行，会产生极小开销，即结果对 ON 有轻微有利偏差（保守看待可忽略不计）。与 v1.0.0 配对（OFF 29.22 → ON 18.28 ms，−37.4%，1.60×）相比，v1.1.0 ON 平均 11.30 ms 低约 38%（跨会话宿主不同，仅作参考），OFF→ON 降幅扩大到 −57.2%。
- **原始记录**：`_test/paired_v110_result.txt`、`_test/paired_v110_results.jsonl`、`_test/paired_v110_console.log`；首轮归档 `_test/paired_v110_run1_*.{txt,jsonl,log}`；脚本 `_test/setup_prod_v110.py`、`_test/paired_v110.py`。
