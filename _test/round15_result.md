# 第 15 轮优化：流体扫描快速判空按区块段去重（2026-12-19）

## 问题

第 13 轮 profile 中 `Entity.handler$...skipFluidScanWhenDry` 自耗时 145 ms（0.73% wall）：

- `hasNoFluidInAABB` 每次调用都 `getBoundingBox().deflate(0.001D)` 分配新 `AABB`；
- 按方块坐标（约 3×4×3 = 36 次循环）对同一个 section 重复调用 `chunk.getSectionIndex(y)` / `fasterentity$hasFluid()` / `hasOnlyAir()`。

## 变更（`EntityMixin.fasterentity$hasNoFluidInAABB`）

- 不再分配 deflate 后的 `AABB`：直接以 `min + 0.001` / `max - 0.001` 等价边界做 `Mth.floor/ceil` 得到方块范围。
- 将方块范围换算为去重后的 chunk 范围（`x >> 4`、`z >> 4`）与 section 索引范围（`(y >> 4) - level.getMinSection()`）：
  - 每个 chunk 只调用一次 `level.getChunkForCollisions(cx, cz)` 并校验 `LevelChunk`；
  - 每个 section 只检查一次 `hasOnlyAir()` / `fasterentity$hasFluid()`；
  - 越界 section 按原逻辑跳过；y 范围为空时仍检查所涉 chunk 是否为已加载 `LevelChunk`，与原逐方块逻辑等价。
- 语义保持不变：覆盖的所有 section 全无流体时跳过原版流体扫描；任一 section 含流体或 getter 非 `LevelChunk` 时保守回退原版完整扫描。

## 实测

环境：`prod-test` 独立 Forge 1.20.1-47.3.0 服务器，`stress:spawn_all`（1000 僵尸 + 50 抗性 V 村民，48×48 围场），16 线程全开，20 s spark，新世界，perf 12~13 ms/tick。

| 指标 | 第 13 轮基线 | 第 15 轮 |
| --- | ---: | ---: |
| `Entity.handler$...skipFluidScanWhenDry` 自耗时 | **145 ms** | **115 ms** |
| 占 wall | 0.73% | **0.58%** |
| 异步统计 | `submitted=16181, path=15986` | `submitted=16844, path=16597` |
| workerErrors | 0 | 0 |

- 约 **−21% wall / −24% active**；profile 中 `getFluidState` / `Entity.updateFluidHeightAndDoFluidPushing` 仍不在热点榜，说明无流体区域跳过仍生效。
- 优化后主要自热点：`BlockCollisions.computeNext` 490 ms（2.45% wall）、`EntitySection.fasterentity$tryQueryIndexed` 350 ms（1.75%）、`BlockGetter.lambda$clip$2` 165 ms（0.83%）、`WrappedGoal.canContinueToUse` 145 ms（0.73%）、`VoxelShape.get` 130 ms（0.65%）、`PathNavigation.tick` 120 ms（0.60%）。

## 产物

- Profile：`_test/round15_arena_ON.sparkprofile`；映射分析：`_test/round15_arena_ON_analysis.txt`。
- 脚本：`_test/round8_spark.py`。
- 记录：`README_zh.md` / `README.md` 5.23 节、本文件。
- 最终 jar：164962 字节，sha256 `e599c41d166a923dd442a61603c0f960ed5f3ac46e2fdbad19379616316bb745`（已同步到模组包 `mods/`）。
