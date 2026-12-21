# FasterEntity 1.21.1 第 22 轮优化（2026-12-21）

## 变更

- **`BrainMixin` 运行位图兼作行为状态镜像**（`ai.brainOptimization` 控制）
  - 原版 `Brain.startEachNonRunningBehavior` 在每个激活活动的分组里对每个行为逐个调用 `getStatus()`（虚调用）
    判断是否 STOPPED；高密度 Brain 场景（1000 村民）每 tick 约 4 万次状态检查。
  - 复用已有的 `runningBits` 位图（按 `allBehaviors` 扁平下标）：`tryStart` 返回 true 时置位，
    `tickEachRunningBehavior` 在 `tickOrStop` 后未保持 RUNNING 时清位，`stopAll` 清零；
    起始循环直接读位图跳过已运行行为，仅对未运行行为调用 `tryStart`（完全保持原版遍历顺序与调用集合）。
  - 关闭 `brain` 开关期间原版会直接改写行为状态：注入点在关闭时丢弃镜像位图，重新开启/行为表重建时
    由 `fasterentity$ensureRunningBits` 按真实 `getStatus()` 重建。
  - 校验属性 `-Dfasterentity.brainVerify=true`：`tickEachRunningBehavior` 原有整表比对保留，
    `startEachNonRunningBehavior` 新增 `fasterentity$verifyStatusBit` 逐位对照真实状态，不一致时记录错误并以真实状态修复。

## 验证

- `./gradlew build --offline`：31 项 JUnit 5 单元测试全部通过。
- 开发服运行校验（`FE_VERIFY_PROPS=fasterentity.brainVerify,fasterentity.behaviorVerify`，
  1000 抗性 V 村民 + 50 僵尸，120+ tick）：
  - Brain 运行位图校验 `checks=200000, mismatches=0`；
  - 行为记忆条件缓存校验 `checks=1000000, mismatches=0`；
  - 起始循环状态镜像不一致日志 0 条；无异常日志。
- spark profile 对比（同一 1000 村民 + 50 僵尸场景、同一 `_test/neoforge_round22_capture.py` 流程，
  基线 `cfdda0b` vs 本轮）：
  - `Brain.handler$...startEachNonRunningBehavior` inclusive：5370 ms → **4370 ms（−18.6%）**；
  - 其中 handler self：1595 ms → **225 ms**；
  - `tickEachRunningBehavior` inclusive：750 ms → 700 ms；
  - 注：测试期间后台 CPU 负载较高，`/fasterentity perf` 的墙钟 tick 样本与部分方法绝对采样波动较大；
    同进程交替 A/B（临时 `statusmirror` 开关，4 组镜像/对照交替）镜像侧均值 avg 30.43 vs 38.48 ms、
    p50 26.23 vs 28.45 ms，仅作方向性参考。

### 未保留的尝试

- **Brain 记忆解包 Optional 缓存**：在 `getMemoryInternal` / `getMemory` HEAD 注入缓存查找以省去
  `optional.map(ExpirableValue::getValue)` 的 Optional 分配。校验 9,000,000+ 次零不一致，但 profile 显示
  `BehaviorBuilder$PureMemory$1.tryTrigger` self 790 ms → 1255 ms：原版读取在记忆为空时直接返回
  `Optional.empty()` 不分配，对高频小方法做 HEAD 注入的调度开销反而净亏，故未保留（实现备份在
  `_test/_tmp/BrainMixin.r22.java` / `BrainOptDiag.r22.java`）。

## 产物

- `src/main/java/com/lisheng/fasterentity/mixin/BrainMixin.java`
- `README.md` / `README_zh.md`
- `_test/neoforge_round22_capture.py`、`_test/neoforge_round22_ab.py`
- `_test/neoforge_brain_base_cfdda0b.sparkprofile` / `.perf.json`
- `_test/neoforge_brain_bitset.sparkprofile` / `.perf.json`
- `_test/neoforge_round22_ab.json`
- `_test/neoforge_round22_result.md`
