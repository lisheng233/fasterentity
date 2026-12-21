# FasterEntity 1.12.2 Forge 移植与优化（2026-12-21）

## 环境

- Minecraft 1.12.2 · Forge 14.23.5.2860 · Java 8（`D:/jdk8`）
- 构建：ForgeGradle 3.0.197 + Gradle Wrapper 4.9 + MCP snapshot 20171003-1.12
- Mixin：Mixin 0.8.5 annotation processor 手动生成 refmap（`-AoutRefMapFile/-AreobfTsrgFile/-AmappingTypes=tsrg`）；
  生产运行依赖外置 MixinBooter（测试 11.18 与 12.8）
- Mixin 加载：本模组不再实现 MixinBooter 的 `IEarlyMixinLoader`（避免 mods 目录文件名扫描顺序导致
  `NoClassDefFoundError`），而是 `@IFMLLoadingPlugin.SortingIndex(1000)` 在 MixinBooter 初始化后通过
  `Mixins.addConfiguration("mixins.fasterentity.json")` 注册配置。
- 生产 shadow 字段重映射：Mixin AP 生成的 composite TSRG 经 `generateMixinReobfSrg` 转为合法 TSRG，
  通过 `reobfJar.extraMapping(...)` 交给 SpecialSource，确保 `@Shadow` 字段/方法与目标 SRG 名一致。

## 优化项（均可在 config/fasterentity.cfg 或 `/fasterentity toggle` 单项开关）

1. **`EntityAITasksMixin`**（`aiTasks`）
   - `taskEntries` 数组缓存 + `executingTaskEntries` 有序数组镜像；`canUse` 直接遍历镜像数组。
   - `verify` 模式每 tick 对比镜像与原版 `LinkedHashSet`。
2. **目标选择 O(n)**：`EntityAINearestAttackableTargetMixin` / `EntityAIFindEntityNearestMixin` /
   `EntityAIFindEntityNearestPlayerMixin` 将 `shouldExecute` 中的 `Collections.sort(list, sorter).get(0)`
   替换为稳定最小值选择（`TargetSortHelper.selectFirst`）。
3. **`ChunkMixin` + `ClassInheritanceMultiMapMixin` + 宽相**（`entityQuery` / `broadphase`）
   - 直接读取 `ClassInheritanceMultiMap` 内部列表，跳过 Guava iterator/filter 包装；保持原版区块段顺序、
     类型过滤与多部件实体（`getParts()`）逻辑。
   - 每 16³ 区块段 2 格宽相网格（10×10×10 桶，实体 >8 才分配）；`Chunk.addEntity` /
     `removeEntityAtIndex` / `Entity.setEntityBoundingBox` 增量维护；查询按插入顺序还原结果；
     大查询/超大实体回退原表。`verify` 模式逐元素比对原版遍历结果。
4. **`WorldMixin` 碰撞快速路径**（`collision`）
   - `World.getCollisionBoxes(Entity, AABB, boolean, List)`：直接读取 `Chunk.getBlockStorageArray()` 与
     `ExtendedBlockStorage.get`；`PlainBlockCache` 对未覆写 `addCollisionBoxToList /
     getCollisionBoundingBox / getBoundingBox` 的普通整方块直接判定整方块盒；其它方块仍调用
     `IBlockState.addCollisionBoxToList`。
   - 寻路热路径 `collidesWithAnyBlock`（private 方法 boolean=true）同样走快速路径并命中提前返回；
     通过反射检查 `GetCollisionBoxesEvent` 监听器（`LISTENER_LIST.getListeners(busID)`），有监听器时
     回退原版以保证逐方块事件语义；世界边界/调试世界/客户端回退原版。`verify` 模式逐盒对照原版。
5. **`ChunkMixin` 方块状态快路径 + `WorldMixin.getBlockState(BlockPos)`**（`chunkLookup`）
   - `Chunk.getBlockState(int,int,int)` 缓存 debug-world 标记并直接读 `ExtendedBlockStorage`；
   - `World.getBlockState(BlockPos)` 内联高度检查、直接 `getLoadedChunk`。
6. **`EntityDataManagerMixin`**（`entityData`）
   - `getEntry` 热路径去掉 `ReentrantReadWriteLock.readLock()`（Lithium no_locks 思路），
     并用 id 下标数组（0..254）替代 `HashMap<Integer, DataEntry>`；`verify` 模式与 map 结果比对。
7. **`WalkNodeProcessorMixin` + `HazardBlockCache`**（`pathOpt`）
   - `checkNeighborBlocks` 复用 `MutableBlockPos`；`HazardBlockCache` 用 ClassValue 判断方块类是否覆写
     `isBurning` / `getAiPathNodeType`（3/4 参），无覆写普通方块跳过虚调用；
     `getPathNodeTypeRaw` 的 `getAiPathNodeType` 调用做同样跳过。

## 命令与配置

- 配置：`config/fasterentity.cfg`；命令 `/fasterentity status|perf|toggle|resetflags|sample|devspawn`。
- `perf` 直接读取 `MinecraftServer.tickTimeArray` 统计 avg/p50/p95/max。
- `sample` 为内置诊断采样器（对服务器线程采样并输出最热栈顶方法；开发用，生产默认也可用）。
- `devspawn` 仅在 `-Dfasterentity.devtest=true` 时启用，由服务器线程直接生成压力实体并用
  `ForgeChunkManager` ticket 保持出生点周围 5×5 区块持续 tick。

## 验证

- 开发服（`runServer`，MixinBooter 12.8）与生产服（独立 Forge 14.23.5.2860 + MixinBooter 11.18）：
  `Mixing ... from mixins.fasterentity.json` 10 个 Mixin 全部成功注入；生产服打开
  `-Dmixin.debug=true` 时确认全部目标类混合成功，无注入错误。
- 生产服运行 `verify=true`（10 s）+ 开发服 `verify=true`：无 broadphase / collision / EntityAITasks
  / EntityDataManager mismatch 日志。
- 开发服/生产服 1000 村民 + 50 僵尸运行稳定，实体在地面持续移动寻路，无崩溃或异常日志。
- 注意：开发环境共享 Gradle 缓存中 `mapped_snapshot` Forge jar 的 `Side` 枚举被污染含 `BUKKIT`
  导致 FML `NetworkRegistry.newChannel` NPE；已备份后修复本地缓存中的 `Side.class`（不影响仓库/产物）。
  Forge 2860 独立服务器 jar 本身无此问题。

## 性能（生产服，1000 村民 + 50 僵尸，同进程 OFF/ON 交替 4 块，80 tick 稳定 + 6×1 s 采样）

| 模式 | 平均 MSPT | p50 MSPT | p95 MSPT |
| --- | ---: | ---: | ---: |
| OFF | 13.52 ms | 12.26 ms | 21.67 ms |
| ON | **9.34 ms** | **8.10 ms** | **16.68 ms** |
| 变化 | **−30.9%（1.45×）** | **−33.9%** | **−23.0%** |

- 测试期间宿主机有其它 MC 服务器/编译任务，墙钟值漂移明显（OFF 块均值 9.1–21.7 ms，ON 7.6–10.3 ms）；
  同 JVM 同实体交替对比 ON 持续低于 OFF。
- 生产服稳定单次 `/fasterentity perf`：avg 9.72 ms / p50 7.91 ms / p95 16.78 ms。

## 产物

- `D:\programs\coding\yvanchu\1.12.2fasterentity`
- `build/libs/fasterentity-1.12.2-1.0.0.jar`（reobf，内含 refmap 与 shadow 字段 SRG 重映射）
- README_zh.md / README.md
- `_test/stress112.py` / `_test/bench112.py` / `_test/bench112_results.jsonl` / `_test/round1_1122_result.md`
