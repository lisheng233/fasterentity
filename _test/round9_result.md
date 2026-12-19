# 第 9 轮优化：onClimbable 缓存命中路径（2026-12-19）

## 变更

- **`LivingEntityMixin`**：`onClimbable()` 同 tick 缓存的 key 由
  `tickCount + blockPosition 坐标 + 碰撞箱 6 个 floor/ceil 边界`
  改为
  `tickCount + blockPosition 引用 + AABB 引用`。
- 依据：
  - `AABB` 的 `minX/minY/minZ/maxX/maxY/maxZ` 均为 `final`，`Entity.setBoundingBox` 总是替换 `Entity.bb` 引用；同一 `AABB` 引用的方块范围必然不变。
  - `BlockPos` 不可变；`Entity.blockPosition()` 直接返回缓存字段，`setPosRaw` 只在跨方块时才替换为新 `BlockPos`。
  - 因此在同一 tick 内，`bp == cachedBp && bb == cachedBb` 等价于原先的坐标 + 边界范围比较，但命中路径从 6 次 `Mth.floor/ceil` + 9 个整数字段比较降为 2 次引用比较。
- 命中恢复 `lastClimbablePos` 时改用缓存的布尔结果判断，不再调用 `Optional.isPresent()`。
- 语义保持不变：旁观者直接走原版（返回 false）；未命中调用 `ForgeHooks.isLivingOnLadder` 并在有梯子时更新 `lastClimbablePos`；命中返回缓存布尔并在有梯子时恢复 `lastClimbablePos`；仍由 `ai.fastLadderCheck`（toggle `ladder`）控制。

## 实测

环境：`prod-test` 独立 Forge 1.20.1-47.3.0 服务器，`stress:spawn_all`（1000 僵尸 + 50 抗性 V 村民，48×48 围场），16 线程全开，spark 20 s profile。

| Profile | `LivingEntity.onClimbable` 自耗时 | 占 wall | 占 active | 异步统计 |
| --- | ---: | ---: | ---: | --- |
| 优化前（`round8_arena_ON.sparkprofile`） | **295 ms** | 1.48% | 2.34% | `submitted=15864, path=15627, workerErrors=0` |
| 优化后（`round9_arena_ON.sparkprofile`） | **225 ms** | 1.13% | 1.84% | `submitted=16000, path=15736, workerErrors=0` |

- 变化：**−70 ms（−24% wall，active 占比 −0.50 pp）**；1000 僵尸 + 50 村民存活稳定。
- 本轮只改了缓存命中路径的内部实现，未改缓存语义与开关；未做 ladder 实景单独 A/B（围场内无梯子，命中的均为 false；命中/未命中路径与原版集合一致）。

## 产物

- Profile：`_test/round9_arena_ON.sparkprofile`；映射分析：`_test/round9_arena_ON_analysis.txt`。
- 脚本：`_test/round8_spark.py`（第 2 个参数可指定输出 profile 路径）。
- 记录：`README_zh.md` / `README.md` 5.17 节、本文件。
- 最终 jar：160219 字节，sha256 `1e1828a7d9e623d7f8e5f34142c4b5b25918dc9bfba0f2a97c1a60b2f36493f2`。
