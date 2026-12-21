# FasterEntity 1.12.2 第二轮优化（2026-12-21）

第 1 轮基础 7 项优化（见 `round1_1122_result.md`）完成后，继续用内置采样器定位热点并加入以下优化。
Mixin 配置共 16 个：`BlockMixin`、`ChunkMixin`、`ClassInheritanceMultiMapMixin`、`DimensionManagerMixin`、
`EntityAIFindEntityNearestMixin`、`EntityAIFindEntityNearestPlayerMixin`、`EntityAINearestAttackableTargetMixin`、
`EntityAITasksMixin`、`EntityDataManagerMixin`、`EntityMixin`、`ForgeChunkManagerMixin`、
`PathNavigateGroundMixin`、`PathNavigateMixin`、`VillageCollectionMixin`、`WalkNodeProcessorMixin`、`WorldMixin`。

## 新增 / 增强优化

1. **寻路作用域缓存**（`PathBlockCache` + `WalkNodeProcessorMixin` + `PathNavigateGroundMixin`，`pathOpt`）
   - `WalkNodeProcessor.init/postProcess`（A* 搜索）与 `PathNavigateGround.isDirectPathBetweenPoints`（直接路径检测）开启/关闭每线程缓存作用域。
   - 两张 4096 槽直接映射表（方块状态、`getPathNodeType(IBlockAccess,int,int,int)` 结果）共用 generation 计数 O(1) 清空；节点类型表独立，不会被状态查找挤出。
   - 未命中时复用 `MutableBlockPos` 避免临时分配；`verifyMode` 下每次状态命中重新读取并比对。
   - `getPathNodeTypeRaw`/`checkNeighborBlocks` 使用缓存状态、`Blocks.AIR` 提前返回（跳过危险方法判定）、`BlockMixin` 按 Block 实例缓存危险/普通整方块/`isPassable` 标志；`isPassable` 对未覆写方块缓存常量结果，不再逐格分配 `BlockPos`。
   - redirect `findPathOptions` / `getSafePoint` / `getPathNodeType` 重载中的 `getBlockState` 调用走缓存。
2. **无分配直接路径检查**（`PathNavigateGroundMixin`，`pathOpt`）
   - `isPositionClear` 用嵌套循环（保持 x 最内层、z 最外层的原顺序）替代 `BlockPos.getAllInBox` 的迭代器与逐格 `BlockPos` 分配，并使用缓存状态与缓存的 passable 结果。
3. **村庄门直读扫描**（`VillageCollectionMixin` + `ChunkBlockAccessDuck`，`villageScan`）
   - `VillageCollection.addDoorsAround` 保持原迭代顺序与门处理（`checkDoorExistence`/`addToNewDoorsList`/`setLastActivityTimestamp`），每个 x 仅查询 2–3 个区块列并直接读 `ExtendedBlockStorage`；未加载区块回退 `world.getBlockState` 并回填缓存，调试世界回退原版。
4. **区块加载缓存 + 实体查询**（`ChunkLookupCache`、`ChunkMixin`、`WorldMixin`，`chunkLookup`/`entityQuery`）
   - `World.getBlockState` 使用每线程最近加载区块缓存（校验 `isLoaded`、坐标，并复位 `unloadQueued` 保持与 `getLoadedChunk` 相同副作用）。
   - `World.getEntitiesInAABBexcluding` 快路径用一次缓存加载区块查询替代 `isChunkLoaded + getChunk` 双重查找（客户端 World 回退原版）。
   - 宽相结果已做 AABB 过滤，`ChunkMixin` 宽相分支不再重复 `intersects`；宽相查询 stamp 改为 `long` 原子自增。
5. **同步实体数据快速路径内联**（`EntityDataManagerMixin`，`entityData`）
   - `get`/`set`/`getEntry` 全部直接走 id 数组快路径（仅数组为空或条目缺失时走慢路径），`set` 同时内联 `notifyDataManagerChange`/dirty 逻辑。
6. **世界 / Forge tick 快速路径**（`WorldMixin`、`DimensionManagerMixin`、`ForgeChunkManagerMixin`，`tickOpt`）
   - `World.updateEntities` 中 `List.removeAll` 在移除集合为空时直接跳过（原版会全表扫描实体/方块实体列表）。
   - `DimensionManager.getIDs()` 返回数组缓存并在 `setWorld` 时失效，消除每 tick 装箱/复制与 `PropertyPermission`/数组反射开销。
   - `ForgeChunkManager.getPersistentChunksIterableFor` 在世界无强制加载区块时直接返回原迭代器，避免每 tick 重建 `ImmutableSet` 并对每个已加载区块计算哈希。
7. **碰撞验证属性读取修正**（`WorldMixin`）
   - `Boolean.getBoolean("fasterentity.collisionVerify")` 由每次碰撞查询读取改为静态常量，消除每查询分配 `PropertyPermission` 的热点（采样中曾占 3.2%）。
8. **生产环境混淆安全的方法覆写判定**（`MethodOverrides` + `PlainBlockCache` / `PassableBlockCache` / `HazardBlockCache`）
   - 原先用 `getDeclaredMethod("isPassable"/...)` 按 MCP 名查找，在生产服（运行时方法名为 SRG）会漏判 `isPassable` 覆写并导致 `BlockDoor` 在 `PassableBlockCache` 中以 `null` world 调用 `isPassable` 崩溃，同时会把非整方块误判为 plain。现同时匹配 MCP 名与 SRG 名并校验参数类型，开发/生产行为一致。
9. **诊断增强**（`SamplingProfiler`）
   - `/fasterentity sample` 除自耗时外额外输出最热 7 层调用栈（`TRACE`），用于定位热点调用链。

## 配置 / 命令变更

- 新增开关：`villageScan`（`world:B:villageScanOptimization`）、`tickOpt`（`world:B:tickOptimization`）。
- `chunkLookupOptimization` / `pathOptimization` 配置注释更新为实际行为。
- 运行时开关总数：`aiTasks, entityQuery, broadphase, collision, chunkLookup, villageScan, entityData, pathOpt, tickOpt, verify`。
- `_test/stress112.py` 的 `ALL_FLAGS` 同步新增 `villageScan`、`tickOpt`。

## 验证

- 开发服（MixinBooter 12.8）与生产服（Forge 14.23.5.2860 + MixinBooter 11.18）启动无 Mixin 注入错误或异常日志。
- 开发服与生产服 `verify=true` 压力场景（1000 村民 + 50 僵尸）运行后无 `broadphase / collision / EntityAITasks / EntityDataManager / path block cache` 不一致日志。
- 生产服额外验证：在压力场景中放置木板门、石台阶、橡木楼梯并开启 `verify=true` 运行 120 tick，无崩溃、无碰撞快速路径 mismatch；放置带单侧屋顶的橡木门后，`VillageCollectionMixin` 快速扫描成功识别门并生成 `villages.dat`（含 Village 与 Doors 坐标 460,-610），确认生产服混淆环境下 `PlainBlockCache`/`PassableBlockCache` 与 `VillageCollectionMixin` 的 `@Shadow` 门处理均正常。
- 生产服采样确认新优化路径实际生效：`World.getBlockStateFast`、`Chunk.getEntitiesWithinAABBForEntity` handler、`World.getEntitiesInAABBexcluding` fast handler、`VillageCollection.addDoorsAroundFast`、`WalkNodeProcessor` fast handler、`DimensionManager.getIDsFast`。
- 1000 村民 + 50 僵尸持续稳定运行，无崩溃或异常。

## 性能（生产服，1000 村民 + 50 僵尸，同进程 OFF/ON 交替 ×4 块，80 tick 稳定 + 6×1 s 采样）

最终一轮（`bench112_results.jsonl`）：

| 模式 | 平均 MSPT | p50 MSPT | p95 MSPT |
| --- | ---: | ---: | ---: |
| OFF | 21.84 ms | 16.92 ms | 49.68 ms |
| ON | **11.22 ms** | **8.62 ms** | **25.15 ms** |
| 变化 | **−48.6%（1.95×）** | **−49.0%** | **−49.4%** |

- 宿主机同时运行其他 Minecraft 服务/编译任务，墙钟漂移较大（OFF 单块均值 13.15–37.22 ms，ON 7.73–16.38 ms）；同 JVM 交替分块中 ON 每块都低于 OFF（OFF_1 37.22 vs ON_1 16.38；OFF_3 17.33 vs ON_3 7.73）。
- 紧接的上一轮最终基准（`bench112_results_final_run1.jsonl`）为 OFF 27.49 / ON 12.70（−53.8%，2.16×），p50 −47.4%，p95 −60.1%；两轮差异主要来自宿主机负载波动。
- 相比第 1 轮（OFF 13.52 / ON 9.34，−30.9%），开启优化后的 p50 继续下降（绝对值受宿主机负载影响）。
- 说明：上述基准使用同一批优化代码；之后仅补了 `mcmod.info` 与生产环境混淆安全的 `MethodOverrides` 判定修正，平面草方块压力场无台阶/门，性能数据不受影响。

## 产物

- `D:\programs\coding\yvanchu\1.12.2fasterentity`
- `build/libs/fasterentity-1.12.2-1.0.0.jar`（86465 字节，sha256 `4f91dcf92dfc54eca8b0ee42ff0d516e68354640e829096c3b3f37b93be01384`，reobf，含 refmap 与全部 shadow 字段 SRG 重映射；16 个 Mixin）
- 基准数据：`_test/bench112_results.jsonl`、`_test/bench112_results_final_run1.jsonl`、`_test/bench112_results_round1.jsonl`、`_test/bench112_results_round2_tl.jsonl`
- 采样日志：`_test/round2_dev.log`、`_test/round2b_dev.log`、`_test/round2c_dev.log`、`_test/round3_dev.log`、`_test/round4_dev.log`、`_test/round2_prod_final.log`
