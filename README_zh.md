[English](README.md) | **简体中文**

# FasterEntity（Minecraft 1.12.2 / Forge）

Minecraft **1.12.2 / Forge 14.23.5.2860+** 生物 AI 与世界查询优化模组：AI 任务调度、实体查询宽相索引、碰撞/方块状态快速路径、同步数据快速读写与寻路评估器优化。

- **Mod ID**：`fasterentity`
- **包名**：`com.lisheng.fasterentity`
- **版本**：1.12.2-1.0.0
- **作者**：lisheng233, deepseek
- **许可证**：[GPL-3.0-or-later](LICENSE)
- **环境**：Minecraft 1.12.2 · Forge 14.23.5.2860+ · Java 8
- **前置**：需要安装 [MixinBooter](https://github.com/CleanroomMC/MixinBooter)（已测试 11.18 与 12.8）

> 1.12.2 原版没有 1.13+ 的 Brain / 数据驱动传感器与 `PathNavigation` 异步体系；本版本针对 1.12.2 的
> `EntityAITasks`、`ChunkCache` / `WalkNodeProcessor`、`World` 查询与碰撞等实际热点做算法与零分配优化，
> 所有优化项可单独开关，关闭后回退原版实现。

---

## 功能总览

| 模块 | 做法 | 开关 |
| --- | --- | --- |
| **AI 任务调度**（`EntityAITasksMixin`） | `taskEntries` 数组缓存（`addTask/removeTask` 标脏，数量变化自动重建）；`executingTaskEntries` 的有序数组镜像替代每 tick 的 `LinkedHashSet` 迭代器；`canUse` 直接遍历镜像数组，避免嵌套集合迭代 | `aiTasks` |
| **最近目标选择**（3 个 AI Mixin） | `EntityAINearestAttackableTarget` / `EntityAIFindEntityNearest` / `EntityAIFindEntityNearestPlayer` 的 `shouldExecute` 原本对整个候选列表 `Collections.sort` 后只取 `get(0)`；改为 O(n) 稳定最小值选择（等距保留原顺序） | `aiTasks` |
| **实体查询**（`ChunkMixin` + `ClassInheritanceMultiMapMixin` + `WorldMixin`） | 绕过 `ClassInheritanceMultiMap` 的 Guava 迭代器/filter 包装，直接读内部列表；保留原版区块段/插入顺序与多部件实体逻辑；`World.getEntitiesInAABBexcluding` 用带加载区块缓存的单次查询替代 `isChunkLoaded + getChunk` 双重查找 | `entityQuery` |
| **区块段实体宽相**（`ChunkMixin` + `EntityMixin` + `ChunkSectionIndex`） | 每个 16³ 区块段维护 8×8×8 个 2 格子格（四周 1 格 padding，10×10×10 桶）；实体数 > 8 才分配桶并在 `addEntity` / `removeEntityAtIndex` / `setEntityBoundingBox` 时增量维护；小范围 AABB 查询只扫相邻子格并按插入顺序还原结果，大范围查询与大实体自动回退原始列表；宽相结果已做 AABB 过滤，后续不再重复检测 | `broadphase` |
| **碰撞盒快速路径**（`WorldMixin` + `BlockMixin`） | `World.getCollisionBoxes` 直接读 `LevelChunk` / `ExtendedBlockStorage`，对未覆写任何碰撞方法的普通整方块（`PlainBlockCache`，按 Block 实例缓存标志）直接判定整方块盒；其它方块仍走 `IBlockState.addCollisionBoxToList`。`collidesWithAnyBlock` 的遍历（寻路热路径）同样快路径并在命中时提前返回；当有模组监听 `GetCollisionBoxesEvent` 时该路径回退原版以保证逐方块事件语义；世界边界附近 / 调试世界回退原版；调试属性读取改为静态常量，不再每次碰撞查询分配 `PropertyPermission` | `collision` |
| **方块状态读取**（`WorldMixin` + `ChunkMixin` + `ChunkLookupCache`） | `World.getBlockState(BlockPos)` 使用每线程最近加载区块缓存（校验 `isLoaded` 与坐标，并保持 `unloadQueued` 复位副作用），随后走 `Chunk.getBlockState` 快路径；`Chunk.getBlockState(int,int,int)` 缓存 debug-world 标记并直接读 `ExtendedBlockStorage`，省去每格 `getWorldType()` 与 try/catch | `chunkLookup` |
| **村庄门扫描**（`VillageCollectionMixin` + `ChunkMixin`） | `VillageCollection.addDoorsAround` 原本对 32×8×32 区域调用 8192 次 `World.getBlockState`；快路径保持原迭代顺序（x 外层、y 中层、z 内层）与门处理逻辑，每个 x 仅取 2–3 个区块列并直接读 `ExtendedBlockStorage`；未加载区块/调试世界回退原版逻辑 | `villageScan` |
| **同步实体数据**（`EntityDataManagerMixin`） | 参考 Lithium `entity.data_tracker.no_locks`：跳过服务端主线程 `getEntry` 热路径上的 `ReentrantReadWriteLock.readLock()`，用 id 索引数组（0..254）替代 `HashMap<Integer, DataEntry>`，并把数组快速路径内联进 `get`/`set`/`getEntry`，热读写不再经过额外虚调用 | `entityData` |
| **寻路评估器**（`WalkNodeProcessorMixin` + `PathNavigateGroundMixin` + `PathBlockCache`） | `WalkNodeProcessor.init/postProcess` 与 `PathNavigateGround.isDirectPathBetweenPoints` 开启/关闭每次寻路作用域的每线程缓存：4096 槽直接映射表分别缓存方块状态与 `getPathNodeType(access,x,y,z)` 结果（O(1) generation 清空），大幅减少邻格扫描与 3×2×3 节点评估中的重复读取；`getPathNodeTypeRaw`/`checkNeighborBlocks` 使用缓存状态、AIR 提前返回、`BlockMixin` 按方块实例缓存危险/普通整方块/`isPassable` 覆写标志；`isPositionClear` 用嵌套循环替代 `BlockPos.getAllInBox` 的迭代器与逐格 `BlockPos` 分配 | `pathOpt` |
| **世界/Forge tick 快速路径**（`WorldMixin` + `DimensionManagerMixin` + `ForgeChunkManagerMixin`） | 空实体/方块实体移除表时跳过 `ArrayList.removeAll` 的全表扫描；缓存 `DimensionManager.getIDs()` 返回数组并在 `setWorld` 时失效；世界无强制加载区块时 `ForgeChunkManager.getPersistentChunksIterableFor` 直接返回原迭代器，避免每 tick 重建 `ImmutableSet` 并对所有已加载区块计算哈希 | `tickOpt` |

---

## 命令与配置

配置文件：`config/fasterentity.cfg`（分类 `ai` / `world` / `entity` / `debug` / `general`）。

| 命令 | 说明 |
| --- | --- |
| `/fasterentity status` | 查看版本、配置路径与当前运行期开关 |
| `/fasterentity perf` | 最近 100 tick 的 avg / p50 / p95 / max（直接读取 `MinecraftServer.tickTimeArray`） |
| `/fasterentity toggle <aiTasks\|entityQuery\|broadphase\|collision\|chunkLookup\|villageScan\|entityData\|pathOpt\|tickOpt\|verify> <true\|false>` | 运行期单项开关做 A/B |
| `/fasterentity resetflags` | 恢复配置文件中的值 |
| `/fasterentity sample [seconds]` | 诊断：后台线程对服务器线程采样并输出最热栈顶方法到日志 |
| `/fasterentity devspawn <villagers> <zombies>` | 仅 `-Dfasterentity.devtest=true` 时启用：在服务器线程清理实体、强制出生点周围区块（ForgeChunkManager ticket）并生成压力测试生物 |

`verify` 开启时：`EntityAITasks` 每 tick 校验有序镜像与原版集合一致；`Chunk` 每次实体查询都与原版 `ClassInheritanceMultiMap` 原始遍历结果逐元素比对；`World` 每次碰撞查询都与原版方块状态循环逐盒比对；`EntityDataManager` 将数组结果与原 `HashMap` 结果比对；`PathBlockCache` 每次方块状态命中都与一次新的 `getBlockState` 结果比对。不一致会以 ERROR 级别写入日志。

---

## 正确性验证与实测

### 单元/运行验证

- 无独立 JUnit 测试集（1.12.2 ForgeGradle 3 / Gradle 4.9 无内建测试环境配置）；采用运行期 `verify` 逐项对照原版实现。
- 开发服（ForgeGradle `runServer`，Forge 14.23.5.2860，Java 8，MixinBooter 12.8）与生产服（Forge 14.23.5.2860 独立服务器 + MixinBooter 11.18）均验证全部 16 个 Mixin 成功注入且无注入/异常日志：
  - 每轮优化后在 `verify=true` 下运行压力场景，无 `broadphase verify mismatch` / `collision verify mismatch` / `EntityAITasks mirror` / `EntityDataManager cache mismatch` / `path block cache mismatch` 不一致日志；
  - 1000 村民 + 50 僵尸加载稳定运行，实体保持在地面并持续移动/寻路，无崩溃或异常日志；开发服与生产服采样确认 `World.getBlockStateFast`、`Chunk` 实体查询、`VillageCollectionMixin`、`WalkNodeProcessorMixin`、`DimensionManagerMixin` 等优化路径实际生效。

### 性能（生产服，1000 村民 + 50 僵尸，同进程交替 OFF/ON 各 4 块，每块 80 tick 稳定 + 6×1 s 采样）

最终一轮（2026-12-21，包含寻路缓存、村庄门直读扫描、区块加载缓存与 Forge tick 快速路径）：

| 模式 | 平均 MSPT | p50 MSPT | p95 MSPT |
| --- | ---: | ---: | ---: |
| 全部关闭（OFF） | 21.84 ms | 16.92 ms | 49.68 ms |
| 全部开启（ON） | **11.22 ms** | **8.62 ms** | **25.15 ms** |
| 变化 | **−48.6%（1.95×）** | **−49.0%** | **−49.4%** |

- 测试期间宿主机同时运行其他 Minecraft 服务/编译任务，墙钟波动较大（OFF 单块均值 13.15–37.22 ms，ON 单块均值 7.73–16.38 ms）；同一 JVM 内交替分块时 ON 各块始终低于 OFF（如 OFF_1 37.22 ms vs ON_1 16.38 ms，OFF_3 17.33 ms vs ON_3 7.73 ms）。
- 首轮（基础 7 项优化）同场基准为 OFF 13.52 ms / ON 9.34 ms（−30.9%，1.45×）；本轮进一步新增寻路作用域缓存、村庄门直读扫描、区块加载缓存、同步数据快速路径与 Forge tick 快速路径后，ON 的 p50 明显继续下降（受宿主机负载影响绝对值仅供参考，详见 `_test/bench112_results*.jsonl`）。

### 优化前热点（1.12.2 开发服 1000 村民 + 50 僵尸采样）

优化前主要耗时为：`World.getCollisionBoxes` 内嵌 `World.getBlockState`（`World.isOutsideBuildHeight` + `World.getChunkFromBlockCoords` + `Chunk.getBlockState`）以及 `WalkNodeProcessor.checkNeighborBlocks` 经 `collidesWithAnyBlock` 触发的整表方块扫描；`EntityDataManager.get` 的读写锁、`ClassInheritanceMultiMap` 的 Guava 迭代器、`VillageCollection.addDoorsAround` 的 8192 次 `getBlockState`、`ForgeChunkManager` 的持久区块迭代器构建也是固定开销。对应优化落地后，采样热点已分散到 `World.getBlockStateFast` 的路径缓存未命中、实体碰撞/查询与 `EntityDataManager` 读取。

---

## 兼容性与限制

- **仅服务端逻辑**：专用服务器与单人集成服务器生效；客户端碰撞/状态路径保持原版（`World.getBlockState` 快速路径在 `isRemote` 时回退）。
- **MixinBooter**：1.12.2 需要 MixinBooter 提供 Mixin 0.8.x 运行时；本模组通过 `SortingIndex` 在 MixinBooter 初始化后注册配置，不依赖 mods 目录中 jar 的字母顺序。
- **模组方块**：`PlainBlockCache` / `HazardBlockCache` / `PassableBlockCache` 会在方块实例上缓存“是否覆写相关方法”的标志（`BlockMixin`）；自定义形状/危险路径类型/自定义 `isPassable` 方块自动走原版虚调用。
- **`GetCollisionBoxesEvent`**：若检测到任何模组监听该事件，`collidesWithAnyBlock` 的 gather 路径会回退原版逐方块事件触发；普通碰撞盒列表查询仍走快速路径。
- **`EntityDataManager` 锁**：假设实体同步数据只在服务端主线程读写（与 Lithium 相同）；如有模组跨线程读写实体数据，可关闭 `fastEntityData`。
- **寻路缓存**：`PathBlockCache` 只在一次同步寻路搜索/直接路径检测作用域内缓存方块状态与节点类型，作用域结束后失效；若其他模组在寻路中途直接改写方块状态且不经过 `World.setBlockState` 等常规路径，可关闭 `pathOpt`。
- **村庄门扫描 / tick 快速路径**：`VillageCollection.addDoorsAround` 快路径在未加载区块或调试世界回退原版；`DimensionManager.getIDs` 缓存会在 `setWorld` 时失效；`ForgeChunkManager` 快路径仅在无强制加载区块时生效，有强制区块时仍走原版逻辑。可通过 `villageScan` / `tickOpt` 单独关闭。
- **异步寻路**：1.12.2 没有 1.13+ 的 `PathNavigation` 异步体系；本版本未包含多线程寻路，后续可针对 1.12.2 `PathNavigate` 单独实现快照 + 异步 A*。
- **世界边界 / 调试世界**：碰撞快速路径在实体靠近或处于世界边界、调试世界、客户端世界时自动回退原版。

---

## 构建

需要 JDK 8（Gradle 4.9 / ForgeGradle 3.0.197，本机为 `D:/jdk8`）。

```bash
JAVA_HOME=D:/jdk8 ./gradlew build --offline -Dnet.minecraftforge.gradle.test_certs=false
# 产物：build/libs/fasterentity-1.12.2-1.0.0.jar（已 reobf，含 Mixin refmap 与 shadow 字段 SRG 重映射）
```

- 开发服运行还需在 `libs/mixinbooter-12.8.jar` 放入 MixinBooter（`libs/` 已忽略，不随仓库分发），并执行 `./gradlew runServer`；构建脚本只把 `fasterentity-*.jar` 打包，不内嵌 MixinBooter 或 Mixin。
- 生产安装：把 `fasterentity-1.12.2-1.0.0.jar` 与 MixinBooter 一起放入 `mods/`（MixinBooter 会初始化 Mixin；本模组无需 MixinBooter 的源接口，jar 扫描顺序无关）。
- 测试脚本：`_test/stress112.py`（RCON 与压力场初始化的辅助工具）、`_test/bench112.py`（同进程 OFF/ON 交替基准）。
