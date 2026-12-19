# 第 12 轮优化：BlockCollisions.computeNext 分支裁剪与整方块形状缓存（2026-12-19）

## 统计定位

临时统计（`-Dfasterentity.bcStats=true`，1000 僵尸 + 50 抗性 V 村民，48×48 围场，15 s 约 3500 万非角格子 / 225 万次 `computeNext` 调用；统计代码测完后已移除）：

| 分支 | 次数 | 占非角格子 |
| --- | ---: | ---: |
| 空气（`state.isAir()`） | 19.47M | 55.6% |
| 非空气 | 15.51M | 44.3% |
| — type1 拒绝（`!hasLargeCollisionShape`） | 6.19M | 17.7% |
| — type2 拒绝（非 `MOVING_PISTON`） | 7.40M | 21.1% |
| — 进入 `getCollisionShape` | 1.92M | 5.5% |
| — — 整方块（`Shapes.block()`） | 1.74M | — |
| — — 非满形状 | 0.16M | — |
| 返回碰撞形状（`returns`） | 1.56M | — |

- 约 87.6% 的非空气格子被类型/形状条件直接拒绝；type2（edge 型，两个轴都在扫描边界上）原版只接受 `MOVING_PISTON`，却仍逐格读取方块状态并做空气检查。
- 实心整方块返回路径每 15 s 调用 `shape.move(x,y,z)` 约 155 万次（每次新建 `ArrayVoxelShape` + 3 个 `OffsetDoubleList`）。

## 变更

- `LevelChunkSectionMixin`：新增 `fasterentity$hasMovingPiston()` 调色板缓存（`maybeHas(state -> state.is(Blocks.MOVING_PISTON))`，`setBlockState` / 网络 `read` 时失效），并通过 `LevelChunkSectionFluidDuck` 暴露。
- `BlockCollisionsMixin`：
  - 当前 `LevelChunkSection` 不含 `MOVING_PISTON` 时，type2 格子直接跳过，不再调用 `getBlockState` / 空气检查（generic 非 `LevelChunk` getter 走原逻辑）。
  - `pos.set(x,y,z)` 推迟到 type1/type2/`onlySuffocatingBlocks` 快速拒绝之后，只为真正调用 `isSuffocating` / `getCollisionShape` / `resultProvider` 的方块更新位置。
  - 整方块结果改用 `FullBlockShapeCache.get(x,y,z)`。
- 新增 `FullBlockShapeCache`：64 槽线程本地直接映射缓存（key 为 `BlockPos.asLong`，槽位 `(x*31+y*17+z*43)&63`），缓存不可变的 `Shapes.block().move(x,y,z)` 世界坐标形状。
- 更新 `mods.toml` 描述、中英文 README（2.4 节、5.20 节）。

## 实测

环境：`prod-test` 独立 Forge 1.20.1-47.3.0 服务器，`stress:spawn_all`（1000 僵尸 + 50 抗性 V 村民，48×48 围场），16 线程全开，20 s spark profile。

| 指标 | 第 11 轮基线 run1 | 第 11 轮基线 run2 | 第 12 轮（新世界） |
| --- | ---: | ---: | ---: |
| `BlockCollisions.handler$...computeNext` 自耗时 | 665 ms | 740 ms | **530 ms** |
| 占 wall | 3.33% | 3.70% | **2.65%** |
| 占 active | 11.59% | — | **8.73%** |
| 服务器线程空闲 | 71.26% | 70.54% | 69.60% |
| perf 平均 | 12~13 ms/tick | 12~13 ms/tick | 12~13 ms/tick |
| 异步统计 | `submitted=16094, path=15878` | `submitted=15170, path=15014` | `submitted=16066, path=15800` |
| 错误/存活 | `workerErrors=0` | `workerErrors=0` | `workerErrors=0`，1000/50 稳定 |

- 相对第 11 轮 run1：**−135 ms（−20% wall，active 占比 −2.86 pp）**；相对 run2 740 ms 为 −28%。
- 另一次独立复测在宿主较慢时（perf ~22 ms/tick）测得 600 ms，宿主负载影响绝对值，仅作参考。
- 优化后当前主要自热点（第 12 轮 profile）：`EntitySection.fasterentity$tryQueryIndexed` 390 ms（1.95% wall）、`PalettedContainer.copy` 245 ms（1.23%，PathSnapshot）、`BlockStateBase.getCollisionShape` 210 ms（1.05%，主要来自 ClipContext，约 21% 来自 computeNext）、`Unsafe.allocateInstance` 160 ms（0.80%）、`VoxelShape.get` 155 ms（0.78%）。

## 产物

- Profile：`_test/round12_arena_ON.sparkprofile`；映射分析：`_test/round12_arena_ON_analysis.txt`。
- 脚本：`_test/round8_spark.py`。
- 记录：`README_zh.md` / `README.md` 5.20 节、本文件。
- 最终 jar：164526 字节，sha256 `11c7c8e5b6a98731fe0ce3f7828b4a0de0f35ff3ea81c63e0d872effc0af3044`（已同步到模组包 `mods/`；代码与验证/剖析所用构建相同，仅更新 `mods.toml` 描述）。
