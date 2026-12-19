# 第 8 轮优化：Goal 标志位缓存 + 宽相查询/排序（2026-12-19）

## 变更

### 1. Goal 标志位掩码缓存（`GoalMixin` + `GoalFlagsDuck` + `GoalSelectorMixin`）

- 之前 `GoalSelectorMixin` 在 `goalCleanup` / `goalUpdate` 中每个 Goal 每 tick 调用 `WrappedGoal.getFlags()` 并做 4 次 `EnumSet.contains`（hy 场景 spark 中 `WrappedGoal.getFlags` 自耗时 105 ms / 0.42% wall）。
- `GoalMixin` 在 Goal 首次查询时通过 `getFlags()` 计算 4 位掩码并缓存（bit0=MOVE, bit1=LOOK, bit2=JUMP, bit3=TARGET）；`Goal.setFlags` TAIL 注入把缓存标脏。
- `GoalSelectorMixin` 的 cleanup / update 改读缓存的位掩码；仅当 Goal 真正启动时遍历 `goal.getFlags()` 写入 4 格锁数组。
- 仍由 `ai.goalSelectorOptimization`（toggle `goal`）控制。

### 2. 宽相索引（`EntitySectionMixin` + `EntityBroadphaseState` + `EntitySectionStorageMixin`）

- **桶直接存 `EntityBroadphaseState`**：`EntityBroadphaseState` 增加 `entity` 反向引用，桶 / oversized 列表改为存状态对象；查询时不再对每个候选执行 `EntityIndexDuck` 接口转换 + `bpGetState()` + null 检查。
- **混合排序**：用并行数组排序替代插入排序——n ≤ 17 走插入排序，更大的用三数取中快排（避免密集场景下 O(n²) 退化），仍严格按 `order` 升序还原 `allInstances` / `byClass` 顺序。
- **稀疏段快速短路**：`tryQueryIndexed` 先判断 `indexedCount <= 8`（最便宜的字段读取），再读 volatile 开关与 `storage.size()`；实体很少的区块段跳过后续所有开销。
- **单区块段查询快路径**：`forEachAccessibleFast` 对只覆盖一个 section 的小 AABB 直接一次 `sections.get(SectionPos.asLong(x,y,z))`；`sections` 为空时直接返回，不再进入嵌套循环。
- 仍由 `ai.fastEntityLookup` / `ai.fastEntityBroadphase` 控制。

### 3. 尝试后回退

- `AttributeMap.getInstance` 快路径（`@Inject` HEAD + `CallbackInfoReturnable`）在同场 toggle A/B 中因宿主噪声无法证明收益，且每次调用多一层 Mixin 回调与可能的 `CallbackInfoReturnable` 开销，已回退，不作为默认项。

## 正确性验证

- Forge 1.20.1-47.3.0 生产服 `prod-test` + `stress:spawn_all`（1000 僵尸 + 50 抗性 V 村民，48×48 围场），启动参数 `-Dfasterentity.bpVerify=true`：
  - 30 s 压测：宽相索引逐查询对比原版列表结果，日志累计 **1,600,000+ checks, mismatches=0**（无任何不一致日志）；
  - 异步寻路 `submitted=23660, path=23206, workerErrors=0`，存活 `zombies=1000, villagers=50`；
  - 脚本：`_test/round8_verify.py`；日志：`prod-test/logs/matrix_ROUND8_VERIFY.log`。
- 最终版本 spark 复测（`round8_arena_ON.sparkprofile`，20 s，`submitted=15864, path=15627, workerErrors=0`）运行稳定。

## 剖析与性能说明

- 最终 20 s spark（1000 僵尸 + 50 村民围场，16 线程，全开）：
  - Server thread 空闲 `Unsafe.park` 36.77%（活跃约 12.6 s）；`WrappedGoal.getFlags` 已退出热点榜（GoalSelector tick 5.94% wall / 9.4% active，耗时全部落在 Goal 本体 `canContinueToUse` / `canUse` / `tick` / `requiresUpdateEveryTick` 上）。
  - 活跃自热点：`Level.getChunk` 5.39% wall、`ChunkMap.tick` 4.96%、`BlockCollisions.handler$...computeNext` 4.68%、`EntitySection.fasterentity$tryQueryIndexed` 3.98%、`TickingTracker.getLevel` 1.70%。
- 本轮 1000 僵尸服务器实测 MSPT 受宿主争用影响在 11~25 ms 间波动，无法给出可靠的端到端配对差值；因此以 `bpVerify`（160 万次查询 0 不一致）、异步寻路统计与 spark 热点变化作为验证依据。
- 圣地宗门模组包场景的最终实测仍以 5.15 节为准：ON 4.30 ms vs OFF 11.75 ms（−63.4%，2.74×）。

## 产物

- Profile：`_test/round8_arena_ON.sparkprofile`；映射分析：`_test/round8_arena_ON_analysis.txt`。
- 脚本：`_test/round8_spark.py`、`_test/round8_verify.py`。
- 记录：`README_zh.md` / `README.md` 5.16 节、本文件。
- 最终 jar：160711 字节，sha256 `a590129370ecbedb6f13807b3366620f3993a7c130e84703fb8c2288c61fe16d`（已同步到模组包 `mods/`；代码与验证所用 160674 字节构建相同，仅更新 `mods.toml` 描述）。
