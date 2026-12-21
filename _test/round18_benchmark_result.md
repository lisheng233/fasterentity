# Round 18 基准复核（2026-12-21）

## 环境说明

- 当前机为笔记本，插电但电池处于充电/供电受限状态：`% Processor Performance` 约 90–130%（此前满速时可到 170–192%），`Processor Frequency` 计数器约 2300 MHz；期间另一会话的 `_work/review/run-trade-test` 还运行过 Minecraft 交易测试客户端。
- 因此**绝对 MSPT 比 12-19 的满速基线偏高约 1.5×**，不直接与旧值 26.40 → 11.30 ms/tick 对比；以下均为**同场配对/交替 OFF-ON**，比例有效。
- 代码：`4d6b510`（round17 水生/两栖 + AcquirePoi/YieldJobSite 异步 + `brainBehaviors` + 默认线程 clamp 1..16），jar 为 `build/libs/fasterentity-1.1.0.jar`（199046 字节）。

## 1) 1000 僵尸 + 50 抗性 V 村民（48×48 围场，16 线程）

方式：全新 prod-test 世界，`stress:spawn_all` 一次生成后**同一批实体**交替切换 OFF/ON（OFF = 全部 15 个开关 false + los=1；ON = resetflags；含新增 `raycast`、`brainBehaviors`），
4 个循环 × 2 模式 × 4 个 1.5 s 采样；按每 100 tick 的 p50/avg 取中位数（抑制本机频率波动与偶发尖峰）。

| 指标（中位数） | OFF | ON | 变化 |
| --- | ---: | ---: | ---: |
| p50 MSPT | 36.82 ms | **18.45 ms** | **−49.9%**（约 **2.00×**） |
| avg MSPT | 39.76 ms | **20.70 ms** | **−47.9%**（约 **1.92×**） |
| 16 个 p50 样本区间 | 32.5–39.3 ms | 15.0–29.5 ms | — |

- 期间 flags 校验通过，`workerErrors=0`、`submitted/path` 正常增长；ON 下 p50 最低 15.0 ms（接近本机降频态极限）。
- 原始输出：`c0..c3` 交替块采样（见本节记录）；脚本 `_test/paired_round18.py`（完整 ABBA 版本，供满速环境复跑）。

## 2) 1000 抗性 V 村民 + 50 僵尸（Brain 场景，48×48 围场，16 线程）

方式：全新 prod-test 世界，`stress:spawn_brain`；OFF_PRE/ON_PRE 预热后 3 对 ABBA 配对（`OFF_1,ON_1,ON_2,OFF_2,OFF_3,ON_3`），每 trial 260 tick 预热 + 5×(2.5 s) 采样；
OFF 关闭全部 15 个开关（含 `raycast`、`brainBehaviors`），ON = resetflags（threads=16，全部开启）。

| 指标 | OFF | ON | 变化 |
| --- | ---: | ---: | ---: |
| avg MSPT（3 次均值） | 58.87 ms | **20.06 ms** | **−65.9%**（**2.93×**） |
| p95 MSPT（3 次均值） | 80.39 ms | **26.99 ms** | **−66.4%** |
| 各次 avg（ms） | 54.09 / 53.42 / 69.10 | 21.01 / 17.82 / 21.36 | 每对 −61.2% / −66.6% / −69.1% |
| 异步统计 | submitted=0 | submitted≈15.3–15.7k，workerErrors=0 | — |

- 相比 12-19 基线（OFF 67.26 → ON 28.01，2.40×），Brain 场景相对提升扩大到 **2.93×**（round16 `BlockGetter.clip` 空气短路与 round17 Brain 行为异步化均作用于该场景）。
- 平均每对配对降幅 −65.6%；ON 的 p50 约 17.8–19.1 ms，OFF 的 p50 约 54.6–66.6 ms。

## 结论

- 当前代码在 1000 僵尸场景确认约 **1.9–2.0×** 的实测提速（p50 中位 36.82 → 18.45 ms，−49.9%），在 1000 村民 Brain 场景确认 **2.93×**（58.87 → 20.06 ms，−65.9%）。
- 绝对数值受本机当前供电/降频与偶发后台任务影响，不宜与 12-19 满速基线直接比较；在同场配对下比例稳定（Brain 三对配对 −61.2% ~ −69.1%，无 workerErrors、无校验不一致）。
