# 第 14 轮优化：PathNavigation isDone/tick 的异步挂起快速判空（2026-12-19）

## 统计定位

第 13 轮 profile（1000 僵尸 + 50 村民围场，20 s spark）：

- `AsyncPathManager.onNavigationTickOrQuery` 自耗时 **195 ms**（0.98% wall），其中 **97.4%** 来自 `PathNavigationMixin.beforeIsDone`（`isDone()` 被 AI/目标逻辑高频调用），2.6% 来自 `beforeTick`。
- 绝大多数调用时导航器没有挂起异步请求，但每次都要经过 Mixin 回调 → `onNavigationTickOrQuery` 调用 → `PathNavigationDuck` 接口转换 → `getPending()` 虚调用后才返回。

## 变更（`PathNavigationMixin`）

- 将 `autoApplyNext` / `brainAsyncNext` 两个 boolean 合并为单字段 `fasterentity$navFlags`（bit0 = autoApplyNext，bit1 = brainAsyncNext）：
  - `fasterentity$isAutoApplyNext()` / `setAutoApplyNext()` / `setBrainAsyncNext()` 按位读写；
  - `createPath` 入口一次读取并清零 `navFlags`，拆分 `autoApply` / `brainAsync`；
  - `tick()` / `isDone()` HEAD 直接 `navFlags = 0`，并在 `fasterentity$pending == null` 时立即返回，不再调用 `AsyncPathManager.onNavigationTickOrQuery`；
  - `getPath()` / `stop()` / `moveTo(Path,double)` 同样先判 `pending != null` 再进入管理器。
- 语义不变：存在挂起请求时仍走原 `AsyncPathManager` 逻辑（取消、完成自动应用、探测请求结果保留、brainAsync 等待等）；`moveTo` / `recomputePath` 标记、`MoveToTargetSink` 的 `setBrainAsyncNext(true)` 与 `stop` 清理都保持原行为。
- 兼容性备注：Mixin 0.8.5 要求 `@Inject` 处理器保留 `CallbackInfo/CallbackInfoReturnable` 参数；首次尝试省略参数在服务器启动时被 Mixin 拒绝，已恢复签名并完成验证。

## 实测

环境：`prod-test` 独立 Forge 1.20.1-47.3.0 服务器，`stress:spawn_all`（1000 僵尸 + 50 抗性 V 村民，48×48 围场），16 线程全开，20 s spark profile；本轮宿主负载偏高（perf 17~26 ms/tick）。

| 指标 | 第 13 轮基线 | 第 14 轮 |
| --- | ---: | ---: |
| `AsyncPathManager.onNavigationTickOrQuery` 自耗时 | **195 ms**（0.98% wall） | **~15 ms**（0.08% wall） |
| 变化 | — | **约 −92%**，退出热点榜 |
| 异步统计（profile） | `submitted=16181, path=15986` | `submitted=16893, path=16551` |
| workerErrors | 0 | 0 |

自动应用回归检查（1000 僵尸 + 50 村民，12 s）：

- `submitted=10810, path=10502, null=0, autoApplied=8218, consumedExact=444, consumedStale=1376, superseded=476, cancelled=44, workerErrors=0`
- 存活数量稳定：`zombies=1000, villagers=50`。

## 产物

- Profile：`_test/round14_arena_ON.sparkprofile`；映射分析：`_test/round14_arena_ON_analysis.txt`。
- 脚本：`_test/round8_spark.py`。
- 记录：`README_zh.md` / `README.md` 5.22 节、本文件。
- 最终 jar：164901 字节，sha256 `aae7756404b4e12d02ba5cd2244b519554e7f97cbc9e7d82735c452488a772db`（已同步到模组包 `mods/`）。
