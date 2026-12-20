# 第 17 轮扩展：水生 / 两栖异步寻路、更多 Brain 行为与默认线程上限（2026-12-20）

## 变更

### 1. 水生 / 两栖异步寻路

- **`SnapshotSwimEvaluator`**（`SwimNodeEvaluator` 1:1 移植）：
  - 6 方向（`Direction.values()`）+ 4 水平对角（`Direction.Plane.HORIZONTAL` + `getClockWise()`），顺序与原版一致；
  - `findAcceptedNode`：`(allowBreaching && BREACH) || WATER` 且 malus >= 0 时建节点，`costMalus = max(old, malus)`，所在格流体为空时 +8；
  - 方块路径类型按实体占位逐格检查 `fluidState.isEmpty() && state.isPathfindable(level, pos.below(), WATER) && state.isAir()` → `BREACH`、非水流体 → `BLOCKED`；
    循环结束后保持原版 mutable pos 停在最后一格，再判一次 `isPathfindable(WATER)` → `WATER/BLOCKED`。
- **`SnapshotAmphibiousEvaluator`**（`AmphibiousNodeEvaluator` 移植，继承 `SnapshotWalkEvaluator`）：
  - `isAmphibious() = true`：`findAcceptedNode` 对 WATER 不再进入下沉/坠落展开，水格 floor 为 y + 0.5；
  - `cellBlockPathType`：先取 raw，若为 WATER 则检查 6 邻 raw 是否 BLOCKED → `WATER_BORDER`，否则 `WATER`；非 WATER 走 `getBlockPathTypeStatic`；
  - `getNeighbors` 追加 up/down 竖直邻域（仅 WATER 类型有效，向下在 fromType == TRAPDOOR 时跳过），`prefersShallowSwimming` 时对所有 WATER 邻居且 y < seaLevel - 10 的节点 costMalus +1；
  - `WalkNodeEvaluator.getFloorLevel` 规则同步为 `(canFloat || isAmphibious) && 水格 → y + 0.5`。
- **`MobPathProfile`**：改为 `EvaluatorKind { WALK, FLY, SWIM, AMPHIBIOUS }`，捕获 `allowBreaching`（`SwimNodeEvaluatorAccessor`）、
  `prefersShallowSwimming`（`AmphibiousNodeEvaluatorAccessor`）与 `seaLevel`；`capture(Mob, NodeEvaluator)` 接受四种评估器。
- **`AsyncPathManager`**：资格判断接受 `PathFinder` + 四种原版精确评估器类型（`PathFinder` 类精确匹配）；新增按评估器分类的提交计数
  （`walk / fly / swim / amphibious`）；`AiBench` 的 `pathbench` 同步支持四种评估器。
- 青蛙的 `FrogNodeEvaluator`（自定义子类）按精确类型检查回退同步；海龟/美西螈使用 `AmphibiousPathNavigation` 默认评估器，
  鱼/海豚/守卫者/溺尸水生导航使用 `SwimNodeEvaluator`。

### 2. 更多 Brain 行为异步（AcquirePoi / YieldJobSite）

- **请求归属标记**：`PathNavigationDuck.fasterentity$markBrainAsync(Object owner)` + `AsyncPathRequest.requester`。
  同一导航已有其它行为持有的挂起请求时，新请求**不抢占、不取消**，本次回退同步并计入 `brainBusy`；
  同一行为的目标/形状变化才替换自己的请求。避免多个行为共享同一导航时互相覆盖/取消。
- **`AcquirePoi`**（`AcquirePoiMixin` + `AsyncAcquirePoiControl`）：
  - `AcquirePoi.create` 在 `asyncPathfinding.brainBehaviors` 开启时返回自定义 `BehaviorControl<PathfinderMob>`；
  - 完整保留原版：记忆前提（目标/关联记忆均为空）、首次随机延迟 20 tick、尝试间隔 20 + rand(20) tick、
    48 格 POI 扫描（最近 5 个 + `JitteredLinearRetry` 过滤）、按可达性认领 POI（`PoiManager.take`）并写入
    `absentMemory`（村民场景即 `POTENTIAL_JOB_SITE`）、失败时为候选写入相同的线性退避标记（40..400 tick）；
  - 仅 `createPath(set, validRange)` 改为带归属标记的异步请求；在途期间 `tryStart` 返回 false（OneShot 不触发、不改任何记忆），
    后续 tick 用同一候选集合轮询，完成后按原版分支处理；其它行为占用/取消该导航时自动回退同步或重新提交。
- **`YieldJobSite`**（`YieldJobSiteMixin` + `AsyncYieldJobSite extends OneShot<Villager>`）：
  - 原版 `canReachPos` 的 `createPath(pos, validRange)` 改为带归属标记的异步请求（挂在候选村民自己的导航上）；
  - 保留原版记忆前提、婴儿/职业检查、按 `NEAREST_LIVING_ENTITIES` 顺序 `findFirst` 语义（遇到第一个需要路径判断的候选时若在途
    直接返回 false 等待，不跳过它去选后续候选）；完成且 `canReach` 时按原版顺序擦除当前村民的 WALK/LOOK/POTENTIAL 记忆并转交，
    否则继续尝试下一候选；
  - 候选变化/状态失效/关闭开关时取消自己持有的挂起请求，不干扰其它行为。

### 3. 默认线程数与配置

- `FeatureFlags.resolveWorkerThreads()` 自动模式：`clamp(可用核心数 / 2, 1, 16)`（原为 1..4）。
- 新增配置 `asyncPathfinding.brainBehaviors`（默认 `true`）；`/fasterentity toggle brainBehaviors <true|false>`；
  启动日志、`status` 输出新开关、`brainAcquirePoiAsync / brainYieldJobSiteAsync`、`asyncWalk/Fly/Swim/Amphibious` 与 `brainBusy`。
- `AsyncPathManager` 增加 `fallbackBrainBusy` 统计；`PathStats.summaryLine()` 同步包含 `brainBusy` 与行为/评估器计数。
- `FasterEntityConfig` 注释、`BrainMixin` 类注释、两份 README 同步更新。

## 实测与验证

环境：全新 prod-test（Forge 1.20.1-47.3.0，`spawn-animals=true`），`_test/round17_verify.py`：
- 水池（y -62..-52，23×19×11，带石/黏土障碍）：40 条鱼（鳕/鲑/热带鱼/河豚）、6 海豚、4 守卫者、12 美西螈、8 海龟（4 水内 + 4 岸上）；
- 村庄（30 个堆肥桶职业点）：16 无业村民先召唤 2.5 s 让 AcquirePoi 认领，再召唤 12 名 2 级农民村民（无 JOB_SITE，不触发
  `ResetProfession`）作为 YieldJobSite 候选；
- `/fasterentity verify 100000`，运行约 35 s。

结果：

- `submitted=2065 path=1897 null=0 autoApplied=1343 superseded=219 cancelledByStop=18 workerErrors=0`
- `fallback: nonVanilla=0 brainMob=0 brainBusy=7 offThread=0 radius=0 border=0 sections=0 queue=0 other=0`
- `verify: checked=1714 mismatches=0`
- `Brain 行为异步请求: acquirePoi=31 yieldJobSite=1`
- `寻路器异步提交: walk=297 fly=0 swim=1491 amphibious=277`
- 全程 `error-like log lines: 0`，`toggle brainBehaviors / brainMoveTo` 与 `resetflags` 正常；`/fasterentity perf` 该轻载场景 avg 1.7~2.9 ms/tick。
- 单元测试：`./gradlew test --offline` 通过（新增 `ThreadPoolConfigTest` 校验自动线程 clamp 1..16 与手动/上限 32）。

## 产物

- `src/main/java/com/lisheng/fasterentity/async/SnapshotSwimEvaluator.java`
- `src/main/java/com/lisheng/fasterentity/async/SnapshotAmphibiousEvaluator.java`
- `src/main/java/com/lisheng/fasterentity/ai/brain/AsyncAcquirePoiControl.java`
- `src/main/java/com/lisheng/fasterentity/ai/brain/AsyncYieldJobSite.java`
- `src/main/java/com/lisheng/fasterentity/mixin/{AcquirePoiMixin,YieldJobSiteMixin,SwimNodeEvaluatorAccessor,AmphibiousNodeEvaluatorAccessor}.java`
- `_test/round17_verify.py`：生产服水池 + 村庄验证脚本
- `src/test/java/com/lisheng/fasterentity/config/ThreadPoolConfigTest.java`
