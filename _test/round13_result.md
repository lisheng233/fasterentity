# 第 13 轮优化：tryQueryIndexed 相交判定与早退路径（2026-12-19）

## 变更

- **查询边界提升 + 内联相交判定**：`tryQueryIndexed` 进入扫描循环前把 `box` 的 6 个边界读入局部变量（`qMinX/qMinY/qMinZ/qMaxX/qMaxY/qMaxZ`），同时复用于 `Mth.floor` 子格范围计算与每个候选的相交判定；候选循环内直接比较 `state.box` 的 6 个字段，条件与 `AABB.intersects` 的严格 `<` / `>` 语义完全一致，避免每个候选重复从 `box` 读取 6 个边界。
- **`foreignAccessCount` 替代 `storage.size()`**：在 `EntitySection.add/remove` 的 TAIL 注入中维护非 `Entity` 的 `EntityAccess` 计数（`fasterentity$foreignAccessCount`）；带索引查询早退条件由 `indexedCount != storage.size()` 改为 `foreignAccessCount != 0`，每查询省去一次 `ClassInstanceMultiMap.size()` 虚调用；存在非 Entity 元素时仍回退原始列表遍历。
- **oversized 列表免时间戳**：oversized 列表内每个实体只出现一次且不与普通桶重叠，扫描时不再写/查 `state.stamp`。
- **试探后回退**：尝试过「桶按 order 有序插入 + 单格子查询跳过排序」，但单格子查询占比低、且每次桶插入/移动增加有序维护成本，实测无收益，已回退；保留按需混合排序（n ≤ 17 插入，更大三数取中快排）。

## 正确性验证

`prod-test` 独立 Forge 1.20.1-47.3.0 服务器，1000 僵尸 + 50 抗性 V 村民，`-Dfasterentity.bpVerify=true` 30 s：

- 宽相逐查询对比原版列表结果：**1,800,000+ checks, mismatches=0**；
- 异步寻路：`submitted=24136, path=23646, workerErrors=0`；
- 存活数量稳定：`zombies=1000, villagers=50`。
- 脚本：`_test/round8_verify.py`。

## 实测（20 s spark，1000 僵尸 + 50 村民，16 线程全开，新世界）

| 指标 | 第 12 轮基线 | 第 13 轮 |
| --- | ---: | ---: |
| `EntitySection.fasterentity$tryQueryIndexed` 自耗时 | **390 ms** | **265 ms** |
| 占 wall | 1.95% | **1.33%** |
| 占 active | 6.43% | **5.02%** |
| 服务器线程空闲 | 69.60% | 73.59% |
| 服务器线程活跃 | 6.07 s | 5.28 s |
| perf 平均 | 12~13 ms/tick | 12~13 ms/tick |
| 异步统计 | `submitted=16066, path=15800` | `submitted=16181, path=15986` |
| 错误/存活 | `workerErrors=0` | `workerErrors=0`，1000/50 稳定 |

- 相对第 12 轮：**−125 ms（−32% wall，active 占比 −1.41 pp）**。
- 优化后主要自热点：`BlockCollisions.computeNext` 425 ms（2.13% wall）、`tryQueryIndexed` 265 ms（1.33%）、`AsyncPathManager.onNavigationTickOrQuery` 195 ms（0.98%）、`BlockGetter.lambda$clip$2` 190 ms（0.95%）。

## 产物

- Profile：`_test/round13_arena_ON.sparkprofile`；映射分析：`_test/round13_arena_ON_analysis.txt`。
- 脚本：`_test/round8_verify.py`、`_test/round8_spark.py`。
- 记录：`README_zh.md` / `README.md` 5.21 节、本文件。
- 最终 jar：164788 字节，sha256 `38e6f2330b94b7c0f57386751678197a5105c67c265f1c39756c7b9e5c4ffdc3`（已同步到模组包 `mods/`）。
