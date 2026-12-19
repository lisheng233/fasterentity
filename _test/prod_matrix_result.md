# Radium / WMB 同场对比结果（48×48 围场，1000 僵尸 + 50 抗性 V 村民，16 线程）

测试时间：2026-12-18
环境：Windows 11 · Intel Core Ultra 9 275HX（24 逻辑核）· JDK 17 · **独立生产版 Forge 1.20.1-47.3.0 服务器**（`java @user_jvm_args.txt @libraries/.../win_args.txt nogui`，`-Xmx4G -XX:+UseG1GC`）· 无玩家在线。

## 1. 参测模组（全部为生产 jar，放在 `mods/` 实测）

| 模组 | 版本 / 文件 | SHA-256 | 来源 |
| --- | --- | --- | --- |
| FasterEntity（本模组） | 1.0.0 · `fasterentity-1.0.0.jar`（reobf 生产包） | `d57ebf8af8c6639f40cd25f52e1a52a09b0f17f291396ead4c502ff3b0d4fa4d` | 本仓库构建产物 |
| Radium Reforged | 0.12.3+git.e2cf570 · `radium-mc1.20.1-0.12.3+git.e2cf570.jar`（modId `radium`，最新 1.20.1 官方版为 0.12.4，未测） | `aba5d0c4e2f94d3b0b4a793658442028cdf2a6a635fecaaec5ecb56db13431e2` | CurseForge 570017 / file 5224365（`edge.forgecdn.net`） |
| Where's My Brain (WMB) | 1.2-SNAPSHOT · `wmb-forge-1.2-SNAPSHOT.jar`（modId `wmb`） | `09d6a741ab5b3f9ed87b2e802b59a3071a8736d354c2a79a71c330d7720f25ae` | Modrinth 项目 `1nxidmR9` 的唯一 Forge 版本（version id `8RmW9Q9a`） |
| Architectury API（WMB 前置） | 9.2.14+forge · `architectury-9.2.14-forge.jar` | `218b471d0b8a1f6cda14cfc1beb9eeb0df54304500acc6c5613d9b88ec65d9af` | Modrinth 项目 `lhGA9TYQ`（version id `1MKTLiiG`） |

- **纯模组对照（PURE_*）**：把 FasterEntity 生产 jar 去掉 `MixinConfigs`/`fasterentity.mixins.json` 做成 `fasterentity-observer-nomixin.jar`，仅保留 `/fasterentity perf/status/stats` 命令作为计时探针，不含任何 Mixin；用于排除「FasterEntity 关闭时残留 Mixin 影响 Radium/WMB」的可能。
- 生产服启动日志确认 WMB `WMB initialized`、Radium 配置加载、FasterEntity `threads=16`；全部 15 种组合/子场景均正常启动并完成采样，无崩溃。

## 2. 场景与测试方法

- 与上次 48×48 压力测试完全相同：仅一层基岩超平坦、禁用结构、关闭自然刷怪；48×48 石砖围墙内 4 组 1–3 格台地、2×15 沟槽、5×5 水池、5 段橡木栅栏、4 段圆石墙、4 根石砖柱；**1000 只僵尸 + 50 只抗性提升 V 村民**（`Id:11b, Amplifier:4b`），确定性种子铺满 2182 个空格；`maxEntityCramming=0`；固定夜晚。
- 每次试验：`kill @e[type=!player]` 清场 → `stress:spawn_all` 在 1 tick 内重新生成 1050 只生物 → 预热（160/260/300 tick；主表使用 260/300 tick）→ 每 2.5 s 采一次 `/fasterentity perf`（100 tick 滚动窗口），每组 5–6 次 → 记录 `/fasterentity status`、存活数量与实际 TPS。
- FasterEntity 状态：ON = `threads=16`、async + GoalSelector + Brain 开启、`los=1`；OFF = `async=false, goal=false, brain=false, los=1`（全原样逻辑，仍加载着 4 个惰性 Mixin）。
- WMB 两种配置：
  - **WMB default**：内置默认 `wmb.toml`（`dab.enabled=true`、`regionalTPS.enabled=true`、pathfinding throttle/cache 开启）。
  - **WMB fair**：`dab.enabled=false`、`regionalTPS.enabled=false`，仅保留 pathfinding throttle/cache 及其他服务，不降低 AI tick 频率。
- 脚本：`_test/prod_matrix.py`（单变体矩阵 + 纯模组对照）、`_test/paired_runs.py`（同 JVM 内 OFF/ON 配对）、`_test/wmb_fair.toml`；原始数据 `_test/prod_matrix_*_results.jsonl`、`_test/paired_runs_results.jsonl` 与对应 `*_result.txt`。

## 3. 结果 A：同 JVM 配对 A/B（最可信的对照）

为排除跨 JVM/启动时间漂移，每个会话用同一个服务器进程、同一套模组，交替执行 OFF / ON，预热 260 tick，5 次采样。

### A1. 仅 FasterEntity（mods = fasterentity）

| 轮次 | 配置 | 平均 MSPT | p50 | p95 | 最大 tick | 实际 TPS |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | FasterEntity OFF（原版） | 29.53 ms | 28.21 | 37.05 | 46.31 | 19.94 |
| 1 | **FasterEntity 16T ON** | **18.02 ms** | 17.27 | 20.68 | 25.72 | 19.97 |
| 2 | FasterEntity OFF（原版） | 28.91 ms | 28.21 | 36.00 | 38.42 | 19.97 |
| 2 | **FasterEntity 16T ON** | **18.53 ms** | 17.91 | 21.01 | 23.86 | 20.00 |
| **均值** | **OFF** | **29.22 ms** | 28.21 | **36.53** | 42.4 | 19.96 |
| **均值** | **ON** | **18.28 ms** | 17.59 | **20.85** | 24.8 | 19.99 |

- **FasterEntity 净效果：−10.94 ms/tick（−37.4%）**，平均 tick 加速比 **1.60×**；p95 **−15.7 ms（−42.9%）**。
- ON 两轮分别提交 20,083 / 19,973 次异步请求，`workerErrors=0`、`null=0`，Brain 村民回退 `brainMob=523/532`，其余回退原因 0；每次约 20,000 次请求（约 830 次/秒），`avgSnapshot=14.3–15.4 µs`、`avgCompute=82.9–85.8 µs`。
- 两轮 ON 采样曲线平稳（avg 17.1–19.6 ms），OFF 稳定在 24.5–33.9 ms。

### A2. Radium + FasterEntity（mods = fasterentity + radium）

| 轮次 | 配置 | 平均 MSPT | p50 | p95 | 最大 tick | 实际 TPS |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | Radium only（FasterEntity OFF） | 13.49 ms | 13.08 | 16.70 | 21.75 | 19.97 |
| 1 | **Radium + FasterEntity 16T** | **12.53 ms** | 12.19 | 14.70 | 18.88 | 19.97 |
| 2 | Radium only（FasterEntity OFF） | 12.77 ms | 12.47 | 14.74 | 21.98 | 20.00 |
| 2 | **Radium + FasterEntity 16T** | **12.98 ms** | 12.72 | 15.37 | 20.88 | 20.00 |
| **均值** | **Radium only** | **13.13 ms** | 12.78 | **15.72** | 21.9 | 19.99 |
| **均值** | **Radium + FasterEntity** | **12.76 ms** | 12.46 | **15.04** | 19.9 | 19.99 |

- 在 Radium 已经开启的情况下，再开 FasterEntity 只再降低 **0.37 ms/tick（−2.8%）**、p95 −0.68 ms；两者兼容，无报错，1000/50 稳定。
- Radium+FasterEntity 两轮各提交约 20,000 次异步请求（20,631 / 19,949），`workerErrors=0`、`null=0`；`avgCompute=38.2/47.8 µs`，比纯 FasterEntity 的 83–86 µs 更短，说明 Radium 在场时僵尸的寻路目标/路径更短或更局部（行为层有差异）。
- **重要观察**：Radium only 在这个会话里达到 12.8–13.5 ms，但之前多轮 RADIUM 单测得到 22.97–33.37 ms（p95 44.7–70.1 ms），纯 Radium（无 FasterEntity Mixin）也有 31.56 ms。说明 Radium 在该极端场景下的**跨启动方差很大**（同一 JVM 内配对时很稳，与场景动态/宿主负载有关）；不能把早期的 30 ms 解释为 FasterEntity 惰性 Mixin 的干扰。

## 4. 结果 B：预热后的交叉矩阵（260–300 tick 预热）

第一轮（160 tick 预热）中 WMB/部分组合明显处于 JIT 爬坡（样本从 36 ms 递减到 12 ms），因此以下主表优先采用 260/300 tick 预热的数据，并保留 160 tick 轮次作对照。

| 变体（模组） | 代表平均 MSPT | 代表 p95 | 典型实际 TPS | 备注 / 多轮范围 |
| --- | ---: | ---: | ---: | --- |
| **原版（FasterEntity OFF）** | **24.5–25.7 ms** | 32.5–32.8 ms | 20.0 | 23.6–29.5 ms 多轮（run2 的 36.9 ms 为宿主争用异常）；纯观察者无 Mixin 24.49 ms |
| **FasterEntity 16T** | **17.9–20.0 ms** | 20.8–38.3 ms | 20.0 | 配对 18.0–18.5 ms；开发服 16.4–16.9 ms |
| **Radium 0.12.3** | **12.8–33.4 ms** | 14.7–70.1 ms | 20.0 | 配对会话 12.8–13.5 ms；早期矩阵 22.97–33.37 ms；纯 Radium 31.56 ms → 跨启动方差极大 |
| **WMB 默认** | **28.1–30.0 ms** | 62.6–74.1 ms | 19.9–20.0 | 三轮高度一致（28.14 / 28.87 / 纯 29.96）；p50 20–24 ms 更低，但 8 tick 同步爆发拉高均值与 p95 |
| **WMB fair** | **25.9–36.3 ms** | 36.3–66.5 ms | 20.0 | 无 DAB/区域降频，单独使用无收益且不稳定 |
| **Radium + WMB** | **8.4–9.3 ms**（预热后两轮） | 14.8–16.3 ms | 20.0 | run1 18.39、纯 20.45；预热充分时非常快且平稳 |
| **FasterEntity + Radium** | **11.5–13.0 ms** | 12.7–15.4 ms | 20.0 | 两轮独立矩阵 11.46/11.71 + 配对会话 12.53/12.98，最稳的「保持原版 AI 频率」组合 |
| **FasterEntity + WMB 默认** | **12.46 ms**（预热后） | 22.34 ms | 20.0 | run1 未充分预热 23.93；提交请求仅 5,324（WMB DAB 生效） |
| **FasterEntity + WMB fair** | **18.0–19.6 ms** | 21.6–23.1 ms | 20.0 | 与纯 FasterEntity 基本持平（18.03 / 19.59），兼容、无额外收益 |
| **ALL3（FasterEntity + Radium + WMB 默认）** | **7.76–7.99 ms** | 14.3–14.5 ms | 20.0 | run1 12.19（预热 160）；预热 260/300 两轮 7.99 / 7.76，稳定最低 |
| 纯原版观察者（无 Mixin） | 24.49 ms | 32.78 ms | 20.0 | 与带惰性 Mixin 的原版一致 |
| 纯 WMB 默认（无 Mixin） | 29.96 ms | 74.07 ms | 19.9 | 证实 DAB 同步爆发不是 FasterEntity 造成的 |
| 纯 WMB fair（无 Mixin） | 36.25 ms | 66.51 ms | 20.0 | 证实 WMB 仅 pathfinding throttle 时在本场景无收益 |
| 纯 Radium + WMB（无 Mixin） | 20.45 ms | 48.89 ms | 20.0 | 同样受跨启动方差影响 |

- 所有变体每次试验结束均为 **1000 僵尸 / 50 村民**，无减员。
- FasterEntity 开启的变体 `workerErrors=0`、`null=0`；ALL3 预热后 `submitted≈5,400–5,600`、`avgSnapshot≈19–20 µs`、`avgCompute≈29–34 µs`、`poolThreads=16`；FasterEntity+Radium 为 `submitted≈23,400`、`avgCompute≈43 µs`；FasterEntity 单开为 `submitted≈20,000–22,800`、`avgCompute≈83–101 µs`。
- 实际 TPS 在所有预热后试验均保持 19.97–20.05（平均 MSPT 均 < 50 ms）。

## 5. 机制解释与注意事项

1. **WMB 默认配置在本次场景是「少干活」路线**：无玩家在线时 `ProximityService.nearestPlayerDistSqr` 返回 `+∞`，所有僵尸/村民落入 `distant` 桶 → `dab.multipliers.distant=8`，AI 每 8 tick 才执行一次（`MobMixin.serverAiStep` 取消其余 7 tick）。`spawn_all` 在同一个 tick 生成全部 1000 只僵尸，它们的 `wmb$counter` 相位完全对齐 → **每 8 tick 出现一次 1000 只僵尸同时跑 AI 的爆发尖峰**（样本中 p50 低至 20–24 ms，但 p95 63–74 ms、最大 118–176 ms；纯 WMB 同样复现）。这是 WMB 默认在本人工场景平均 MSPT 反而不如原版的原因，并不代表它在「玩家周围 32 格内（near 倍率 1）+ 自然错峰生成」的真实服务器中同样差。
2. **WMB 确实在工作**：FasterEntity+WMB 默认时异步寻路请求从 ~22,800 降到 ~5,300（约 −77%），与 AI tick 频率降为 1/8 一致。
3. **WMB fair（关闭 DAB 与 regionalTPS）**：单独无收益、且在本场景有明显波动；与 FasterEntity 组合时与纯 FasterEntity 基本一致（18.0–19.6 ms），兼容无冲突。
4. **Radium 0.12.3 的行为**：在预热充分、宿主安静的配对会话里非常强（单独 12.8–13.5 ms；叠加 FasterEntity 11.5–13.0 ms）；但跨启动曾出现 23–33 ms 与 p95 45–70 ms 的慢轮次（纯 Radium 无 FasterEntity Mixin 也有 31.56 ms，因此不是惰性 Mixin 干扰）。可能与场景动态（僵尸/村民随机行为、集群演化）或宿主负载有关；未测试 Radium 0.12.4 / Radium Re-Reforged / Harium 等其它 1.20.1 分支。
5. **ALL3（FasterEntity + Radium + WMB 默认）**：预热 260/300 tick 后两轮稳定在 7.76–7.99 ms、p95 14.3–14.5 ms，是本次全场最低；它同时叠加了 WMB 的 8× AI 降频、Radium 的实体/逻辑优化与 FasterEntity 的 16 线程异步寻路。其中 WMB 的降频改变了 AI 节奏（无玩家时全部为 distant 桶），因此「ALL3 比 FasterEntity 单开快 2.3×」不能全部归功于计算加速。
6. **宿主噪声与异常轮次**：run2 开头出现 VANILLA 36.89 ms / FAST16 33.67 ms 的整体抬升（同期观测到 `pwsh`、`svchost`、Qoder 等进程争用 CPU），随后同轮后半段组合恢复 8–12 ms；该两值不计入主结论。GC 日志显示各变体 full-run 的 STW 暂停累计约 0.31–0.42 s / 约 40 s，单次最大 15–55 ms，不是 WMB/Radium 60–120 ms 尖峰的主因。
7. **公平性总结**：
   - 想保持原版 AI 节奏（不降频、不剔除）并只看计算加速：**FasterEntity 16T + Radium**（预热后 11.5–13.0 ms，相对原版 24.5–29.2 ms 约 2× 以上）是最佳组合；只装 FasterEntity 也有稳定 −37%（同 JVM 配对）到 −22–31%（多轮）的收益。
   - 想要本围场里的最低 MSPT 且接受 WMB 的距离降频语义：**FasterEntity + Radium + WMB 默认**（7.8–8.0 ms，p95 14.5 ms）。
   - 只加 WMB 默认或 WMB fair 在这个「无玩家 + 同 tick 生成 1000 只」的人工场景里不划算；Radium 单开则方差过大，建议与 FasterEntity 联用并在目标整合包实测。
