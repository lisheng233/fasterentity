# FasterEntity 1.21.1 第 20 轮优化（2026-12-21）

## 背景

1.21.1 清洁 Brain profile（1000 抗性 V 村民 + 50 僵尸，ON，auto 12 线程）显示：
- `Brain.startEachNonRunningBehavior` 1055 ms self / 2410 ms incl
- `BlockCollisions.computeNext` 635 ms
- `PureMemory$1.tryTrigger` 410 ms、`EntitySection.tryQueryIndexed` 390 ms
- `NearestItemSensor` 在存在 323 个掉落物时 `doTick` 750 ms（其中 TimSort 比较器 580 ms、`wantsToPickUp` 160 ms）
- `ImmutableCollections$SetN.probe` 205 ms（约一半来自 `IBlockExtension.isLadder` 标签查询）
- `ArrayList.grow` 320 ms incl（最近实体传感器结果列表扩容）

## 变更

- **`NearestItemSensorMixin`**（`ai.brainOptimization` 控制）
  - 新增 `EntitySectionIndexDuck.fasterentity$collectClassInBox(Class, AABB, List)`：按区块段 `byClass` 列表直接按原顺序收集 AABB 内实体；`NearestItemSensor` 通过 `LevelEntityGetterAdapterAccessor` 调用 `forEachAccessibleNonEmptySection` + 该方法收集 `ItemEntity`。
  - `EntityDistanceSorter.sortByDistanceSquared` 泛化为 `<T extends Entity>`，物品排序复用距离平方位模式稳定基数/插入排序（只算一次距离）。
  - 过滤保持原版「按排序后的距离升序、遇到第一个满足 `wantsToPickUp && closerThan(32) && hasLineOfSight` 即停」的惰性顺序（早期试过先过滤再排序，因对所有物品提前调用 `wantsToPickUp` 反而变慢，已替换）。
  - 新增 `-Dfasterentity.itemSensorVerify=true` 校验（`BrainOptDiag.recordItemSensor`），同时计算原版查询/排序/过滤结果并比对物品身份。
- **`LadderStateCache` + `LivingEntityMixin`**（`ai.fastLadderCheck` 控制）
  - 与 NeoForge 1.21.1 `CommonHooks.isLivingOnLadder` 等价实现：保留 `NeoForgeConfig.SERVER.fullBoundingBoxLadders` 分支；对采用默认 `IBlockExtension.isLadder`（`state.is(BlockTags.CLIMBABLE)`，通过 `ClassValue` 检查方法声明类）的方块按 BlockState 身份缓存结果，覆写该方法的模组方块走原方法；循环复用 `MutableBlockPos`。
- **自适应列表容量**：`NearestLivingEntitySensorMixin` / `NearestItemSensorMixin` 结果列表按上一次结果大小 + 余量初始化（clamp 32..1024 / 16..512），避免密集场景 `ArrayList.grow`。

## 验证

- `./gradlew test`：28 项单元测试全部通过。
- 物品传感器校验（`FE_VERIFY_PROPS=fasterentity.itemSensorVerify`，1000 村民 + 50 僵尸 + 不断 TPS 的物品场景）：
  - 初版预过滤实现累计 60,000+ 次 checks、mismatches=0；
  - 最终「排序后惰性过滤」实现累计 20,000+ 次 checks、mismatches=0；无异常日志。
- profile 对比（同一 1000 村民 + 50 僵尸 + 掉落物场景，25 s spark）：
  - 旧版（`neoforge_brain_ON.sparkprofile`，323 个物品）：`NearestItemSensor.doTick` 750 ms（Comparator 580 ms、wantsToPickUp 160 ms）。
  - 新版（`neoforge_items_r20_final.sparkprofile`，356 个物品）：`NearestItemSensor` 降至 400 ms（incl，其中 `collectItemsFast` 100 ms）；`SetN.probe` 205 → 105 ms；`ArrayList.grow` 退出热点；开发服 perf 约 18–19 ms/tick（物品场景）。
- 最终 jar：`build/libs/fasterentity-1.21.1-1.2.0.jar`（重新构建通过，含 mixin 列表与任务改动）。

## 产物

- `src/main/java/com/lisheng/fasterentity/ai/{LadderStateCache,EntityDistanceSorter,BrainOptDiag}.java`
- `src/main/java/com/lisheng/fasterentity/bridge/EntitySectionIndexDuck.java`
- `src/main/java/com/lisheng/fasterentity/mixin/{NearestItemSensorMixin,NearestLivingEntitySensorMixin,LivingEntityMixin,EntitySectionMixin}.java`
- `src/main/resources/fasterentity.mixins.json`
- `_test/neoforge_brain_clean.sparkprofile`、`_test/neoforge_items_r20_final.sparkprofile`
