# 第 10 轮优化：tryQueryIndexed 宽相细化（2 格网格 + 延迟分桶 + 查询微优化）（2026-12-19）

## 统计定位（4 格网格基线）

使用临时统计（`-Dfasterentity.bpStats=true`，1000 僵尸 + 50 抗性 V 村民，48×48 围场；临时统计代码测完后已移除）：

- 4 格网格（6×6×6 = 216 桶）：约 105 万次带索引查询，`avgCells=1.76`、`avgCand=18.11`、`avgHits=1.36`、`avgRes=1.36`，`sortCalls` 占 35%，`avgSortN=2.84`。
- 约 92% 的候选被 AABB 拒绝 —— 4 格一格过粗，每次查询扫描的候选实体过多。

## 变更

- **网格细化**：`EntityBroadphase.CELL_SHIFT` 2 → 1（2 格一格），每 16³ 区块段 8×8×8 子格 + 四周 1 格 padding = 10×10×10 = 1000 桶；局部子格范围打包由 6×3 bit 改为 6×4 bit（`CELL_BITS=4, CELL_MASK=15`）。
- **延迟分桶**：实体数 ≤8 的稀疏区块段不分配 `Object[1000]`，也不维护桶；首次超过 8 个实体时 `fasterentity$buildBuckets()` 一次性从 `storage.allInstances()` 构建；桶一旦构建就保留，避免阈值抖动重建。
- **区块段缓存基准坐标**：`fasterentity$setSectionKey` 时计算 `fasterentity$baseX/Y/Z`，`computeCells` 与查询不再每次重算 `SectionPos.x/y/z << shift - PAD`。
- **状态缓存当前碰撞箱**：`EntityBroadphaseState.box` 随 `indexAdd` / `indexUpdate`（`setBoundingBox` TAIL）更新；查询用 `state.box.intersects(box)` 过滤候选，只在命中时读取 `state.entity`。
- **暂存复用**：`BroadphaseScratch` 改为区块段字段 `fasterentity$scratch` 复用，去掉每查询 ThreadLocal 查找（保留 `inUse` 重入时新建）。

## 统计对比（2 格网格）

- `avgCells=2.62`（+49%）
- `avgCand=10.89`（**−40%**，来自 18.11）
- `avgHits=1.48`、`avgRes=1.48`
- `sortCalls` 约 35%，`avgSortN=2.95`
- 候选/命中比从 13.3 降到 7.4

## 正确性验证

`prod-test` 独立 Forge 1.20.1-47.3.0 服务器，1000 僵尸 + 50 抗性 V 村民，`-Dfasterentity.bpVerify=true` 30 s：

- 宽相逐查询对比原版列表结果：**1,800,000+ checks, mismatches=0**（无任何不一致日志）；
- 异步寻路：`submitted=23701, path=23365, workerErrors=0`；
- 存活数量稳定：`zombies=1000, villagers=50`。
- 脚本：`_test/round8_verify.py`。

## 剖析对比（20 s spark，1000 僵尸 + 50 村民，16 线程全开）

宿主负载在不同轮次间波动明显（perf 均值 13~23 ms/tick），绝对值仅作参考：

| 轮次 | `tryQueryIndexed` 自耗时 | 占 wall | 占 active | 备注 |
| --- | ---: | ---: | ---: | --- |
| 第 9 轮（4 格网格） | **715 ms** | 3.58% | 5.86% | `round9_arena_ON.sparkprofile`，active 12.21 s |
| 第 10 轮 run1（最终 jar） | **410 ms** | 2.05% | 5.73% | `round10_arena_ON.sparkprofile`，active 7.16 s，idle 64.14% |
| 第 10 轮 run2（最终 jar） | **470 ms** | 2.35% | 7.94% | 独立复测，active 5.92 s，idle 70.36% |

- 相对第 9 轮基线：`tryQueryIndexed` 自耗时约 **−34%~−43%**；两次 run 的 `submitted` 为 16058 / 15818，`workerErrors=0`，实体存活稳定。
- 本轮最终 profile（run1）其余活跃自热点：`Level.getChunk` 720 ms（3.61% wall）、`BlockCollisions.computeNext` 705 ms（3.53%）、`PathSnapshot.capture` 275 ms（1.38%）、`ChunkMap.tick` 250 ms（1.25%）。

## 产物

- Profile：`_test/round10_arena_ON.sparkprofile`；映射分析：`_test/round10_arena_ON_analysis.txt`。
- 脚本：`_test/round8_verify.py`、`_test/round8_spark.py`。
- 记录：`README_zh.md` / `README.md` 5.18 节、本文件。
- 最终 jar：160366 字节，sha256 `b4fdc40f7d3585a22f5e343b0cffe219cd16b9e322d3c9b90b69f443690e4caa`（已同步到模组包 `mods/`；代码与验证/剖析所用构建相同，仅更新 `mods.toml` 描述）。
