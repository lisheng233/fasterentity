# FasterEntity 1.21.1 / NeoForge 移植记录（2026-12-21）

## 环境与版本

- Minecraft 1.21.1 · NeoForge 21.1.249 · ModDevGradle 2.0.144 · Gradle Wrapper 9.2.1 · Java 21
- 版本号：`1.21.1-1.2.0`（分支 `1.21.1`）
- 构建产物：`build/libs/fasterentity-1.21.1-1.2.0.jar`（202233 字节，sha256 `71698b4502145d4b064e00578b8872b01b70315a725f9f52c6f1fc5f53b3fe36`）
- 单元测试：`./gradlew test`（NeoForge ModDevGradle `unitTest` 环境）28 项全部通过。

## 1. 1.21.1 API 适配

- **构建**：FG6 + MixinGradle 替换为 ModDevGradle 2.0.144；`META-INF/mods.toml` → `META-INF/neoforge.mods.toml`（`[[mixins]] config` 加载混入，运行期 official/Mojmap 名称，无需 refmap）；配置注册改为 `ModContainer.registerConfig(COMMON, ModConfigSpec)`；事件订阅迁移到 `net.neoforged.bus.api.SubscribeEvent` / `@EventBusSubscriber`（去掉 1.21.1 已弃用的 `bus` 参数）；`ForgeHooks.isLivingOnLadder` → `CommonHooks.isLivingOnLadder`；`ForgeEvents` 重命名为 `NeoForgeEvents`。
- **寻路（重写 Snapshot evaluators）**：
  - `BlockPathTypes` → `PathType`；新增 `SnapshotPathTypeSupport`，按 1.21.1 `WalkNodeEvaluator.getPathTypeFromState / getPathTypeStatic / checkNeighbourBlocks` 与 `FlyNodeEvaluator.getPathType` 逐条复刻（含 LEAVES、DANGER_TRAPDOOR、DAMAGE_CAUTIOUS、单参 `isPathfindable(PathComputationType)`、NeoForge `getBlockPathType / getAdjacentBlockPathType` 扩展点），不依赖服务器 `PathTypeCache`。
  - `SnapshotWalkEvaluator`：按 1.21.1 的 Direction.Plane.HORIZONTAL 顺序（N/E/S/W + 顺时针对角）、`isDiagonalValid`、`tryJumpOn` / `tryFindFirstNonWaterBelow` / `tryFindFirstGroundNodeBelow`、`maxUpStep()`（替代 `getStepHeight()`）与新的 OPEN 还原规则重写。
  - `SnapshotFlyEvaluator` 改为继承 `SnapshotWalkEvaluator`（1.21.1 Fly 继承 Walk，聚合含 UNPASSABLE_RAIL 与 OPEN 还原规则），单格类型走 `flyStatic`，26 邻域与 WALKABLE +1 保持一致。
  - `SnapshotSwimEvaluator` / `SnapshotAmphibiousEvaluator` 适配 1.21.1 签名（单参 `isPathfindable(WATER)`、`PathType` 枚举、`AmphibiousNodeEvaluator.getPathType` 的 `WATER_BORDER` 规则）。
  - `MobPathProfile`：`PathType` / `mob.maxUpStep()`；`AsyncPathManager`：`getStart` 小区域起点、`PathNavigationRegion` 与 `PathSnapshot` 适配 1.21.1。
- **Mixin 目标修复**：
  - `EntityMixin`：`updateFluidHeightAndDoFluidPushing` 目标改为 1.21.1 无参 `updateFluidHeightAndDoFluidPushing()V`。
  - `LevelMixin` / `ServerChunkCacheMixin`：`ChunkStatus` 移至 `net.minecraft.world.level.chunk.status`。
  - `BrainMixin`：移除已不存在的 NeoForge `BrainBuilder.copyFromBuilder` 注入。
  - `LivingEntityMixin`：`getFeetBlockState()` → `getInBlockState()`。
  - `ChunkMapMixin`：1.21.1 `ChunkMap.tick()` 新增在线玩家 `updateChunkTracking` 循环，快速路径通过 `ChunkMapAccessor @Invoker` 保留该循环后再执行实体追踪循环。
  - `PathNavigationMixin`：补充 1.21.1 新增重载 `moveTo(DDDID)Z` 的自动应用标记。
  - `SynchedEntityDataMixin` 与 `fastEntityDataAccess` 配置项已移除：1.21.1 原版 `SynchedEntityData.getItem` 已改为无锁数组直接读取，无需优化。
  - `GoalSelector` 缓存兼容 1.21.1 `ObjectLinkedOpenHashSet`；`FasterEntityCommand` 的 `perf` 改用 `getTickTimesNanos()` / `getAverageTickTimeNanos()`。
- **单测**：`FastBlockClipTest` 适配 1.21.1 `ClipContext(…, CollisionContext)` 重载；`build.gradle` 启用 ModDevGradle `unitTest` 以在 NeoForge 引导环境中运行测试。

## 2. 运行验证（NeoForge 开发服 `runServer`）

- **Brain 场景**（1000 抗性 V 村民 + 50 僵尸，`_test/neoforge_stress` datapack，`/fasterentity verify 30000`，并通过 `FE_VERIFY_PROPS=fasterentity.raycastVerify,fasterentity.startVerify,fasterentity.sensorVerify` 打开三个校验）：
  - 路径逐节点校验：`checked=24542, mismatches=0`
  - 射线检测校验：`checked=118533, mismatches=0`
  - 传感器查询校验：`checks=30000+ , mismatches=0`（日志 checks=1/10000/20000/30000...）
  - 起点小区域 vs 完整区域：无不一致日志
  - `submitted=24748 path=24701 null=0 workerErrors=0`；无 `Exception` / `ERROR` / 混入错误日志。
- **水池 + 村庄场景**（鱼 / 海豚 / 守卫者 / 美西螈 / 海龟 + 无业与 2 级农民村民 + 30 个堆肥桶）：
  - `checked=1529, mismatches=0, workerErrors=0`
  - 异步提交：`walk=262 / swim=1498 / amphibious=407`，`AcquirePoi=28`
  - 无异常日志。

## 3. 性能（开发服，auto 12 线程，同场同批实体 OFF/ON 交替各 3 块）

测试脚本 `_test/neoforge_brain_ab.py`，原始数据 `_test/neoforge_brain_ab.jsonl`。OFF 关闭全部 14 个运行期开关并设 `los=1`；ON = `resetflags`（`threads=0` 自动 12 线程）。每块 110 tick 稳定 + 4×1.5 s 采样。

| 场景 | OFF avg / p50 | ON avg / p50 | 变化 | 加速比 |
| --- | ---: | ---: | ---: | ---: |
| 1000 僵尸 + 50 抗性 V 村民 | 23.92 / 23.46 ms | **10.88 / 10.33 ms** | **−54.5%** | **2.20×** |
| 1000 抗性 V 村民 Brain（50 僵尸） | 55.59 / 54.99 ms | **16.13 / 15.85 ms** | **−71.0%** | **3.45×** |

- 两场景测试前后实体数量保持 1000/50，`workerErrors=0`。
- datapack 适配 1.21.1：`pack_format=48`、`data/stress/function/`（单数目录）、抗性 V 使用 1.21.1 `active_effects:[{id:"minecraft:resistance",amplifier:4b,duration:200000,show_particles:0b}]` NBT 格式（位于 `_test/neoforge_stress`）。

## 4. 产物

- 分支 `1.21.1`：`build.gradle` / `settings.gradle` / `gradle.properties` / Gradle 9.2.1 wrapper
- `src/main/resources/META-INF/neoforge.mods.toml`、`pack.mcmeta`（pack_format 34）
- `src/main/java/com/lisheng/fasterentity/async/{SnapshotPathTypeSupport,SnapshotWalkEvaluator,SnapshotFlyEvaluator,SnapshotSwimEvaluator,SnapshotAmphibiousEvaluator,MobPathProfile,AsyncPathManager,PathSnapshot}.java`
- 其余 mixin 的 1.21.1 适配（见第 1 节）
- `_test/neoforge_brain_ab.py` / `_test/neoforge_brain_ab.jsonl` / `_test/neoforge_stress/`
- 构建：`build/libs/fasterentity-1.21.1-1.2.0.jar`
