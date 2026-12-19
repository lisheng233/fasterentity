# 第 11 轮优化：Level.getChunk 直映快速路径（2026-12-19）

## 统计定位

临时统计（`-Dfasterentity.chunkStats=true`，1000 僵尸 + 50 抗性 V 村民，48×48 围场；统计代码测完后已移除）：

- 十几秒内累计约 **2100 万次** `Level/ServerChunkCache.getChunk` FULL 查询（约每 tick 5~8 万次）。
- 既有 ServerChunkCache 同 tick map 缓存命中率 **99.97%**（`hits=21,093,140 / calls=21,100,000`）。
- 每 tick 实际涉及的区块只有 **8~21 个**（`cacheSize=8..21`），`tickChanges` 与 tick 同步。
- 高频调用下剩余成本集中在 `Level.getChunk` 方法链、`ServerChunkCache` 回调与 `Long2ObjectOpenHashMap.get`。

## 变更

- 新增 **`LevelMixin`**（`ai.fastChunkLookup`，toggle `chunk`）：
  - 在 `Level.getChunk(int,int,ChunkStatus,boolean)` HEAD 增加 128 槽直接映射缓存：
    - 槽位 `(chunkX * 31 + chunkZ * 17) & 127`；
    - 槽内保存 `ChunkPos.asLong` key、tick 与 `ChunkAccess` 引用；
    - 仅服务端主线程（`ServerLevel.getServer().isSameThread()`）、仅 `ChunkStatus.FULL`、仅非 null 结果。
  - 命中直接返回，跳过 `getChunkSource().getChunk(...)` 虚拟调用、`ServerChunkCacheMixin` 回调与哈希表查找；tick 不同自动失效（无需清表）。
  - 未命中继续走原版后续逻辑（`ServerChunkCacheMixin` 的 map 缓存兜底），在 RETURN 时写入槽位；客户端/非主线程/非 FULL 直接放行。
- `ServerChunkCacheMixin` 保持不变，覆盖直接调用 `chunkSource.getChunk` 的路径。
- 更新 `fasterentity.mixins.json`、`mods.toml` 描述、中英文 README（2.4 节、配置表、5.19 节、目录结构）。

## 实测

环境：`prod-test` 独立 Forge 1.20.1-47.3.0 服务器，`stress:spawn_all`（1000 僵尸 + 50 抗性 V 村民，48×48 围场），16 线程全开，20 s spark profile，两次独立运行。

| 指标 | 第 10 轮基线 | 第 11 轮 run1 | 第 11 轮 run2 |
| --- | ---: | ---: | ---: |
| `Level.getChunk` 自耗时 | **720 ms**（3.61% wall / 10.06% active） | 退出热点榜（采样 ~10 ms 级） | 退出热点榜 |
| 服务器线程空闲 | 64.14% | **71.26%** | 70.54% |
| 服务器线程活跃 | 7.16 s | **5.74 s** | 5.89 s |
| perf 平均 | 13~18 ms/tick | 12~13 ms/tick | 12~13 ms/tick |
| 异步提交 | 16058 / 15818 | `submitted=16094, path=15878` | `submitted=15170, path=15014` |
| 异步错误 | `workerErrors=0` | `workerErrors=0` | `workerErrors=0` |
| 实体存活 | 1000 / 50 | 1000 / 50 | 1000 / 50 |

- 优化后当前主要自热点（run1）：`BlockCollisions.computeNext` 665 ms（3.33% wall）、`EntitySection.fasterentity$tryQueryIndexed` 435 ms（2.18% wall）、`BlockGetter.lambda$clip$2` 210 ms（1.05%）、`Entity.skipFluidScanWhenDry` 185 ms（0.93%）、`LivingEntity.onClimbable` 160 ms（0.80%）。
- 第二次 profile：`BlockCollisions.computeNext` 740 ms（3.70% wall）、`EntitySection.fasterentity$tryQueryIndexed` 430 ms（2.15% wall）、`Level.getChunk` 未进入热点榜。

## 产物

- Profile：`_test/round11_arena_ON.sparkprofile`；映射分析：`_test/round11_arena_ON_analysis.txt`。
- 脚本：`_test/round8_spark.py`。
- 记录：`README_zh.md` / `README.md` 5.19 节、本文件。
- 最终 jar：162221 字节，sha256 `f06464fca1576db000094e9a406329a5501a877bc04756be225aa30197ebfa58`（已同步到模组包 `mods/`；代码与验证/剖析所用构建相同，仅更新 `mods.toml` 描述）。
