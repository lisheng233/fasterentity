# 第 16 轮优化：BlockGetter.clip 射线空气短路 + 服务端 Level 区块段直读（2026-12-20）

## 问题

第 15 轮 profile 中射线检测相关自耗时：

- `BlockGetter.lambda$clip$2` 165 ms（0.83% wall）
- `VoxelShape.get` 130 ms（0.65% wall，主要来自 `findIndex` / `collideX`）

`BlockGetter.clip(ClipContext)` 是 1.20.1 的接口默认方法，视线检测（`LivingEntity.hasLineOfSight`、
`NearestVisibleLivingEntities` 等）每 tick 大量调用；原版对射线穿过的每一格（绝大多数是空气）都执行
`getBlockState + getFluidState → getBlockShape → clipWithInteractionOverride → getFluidShape → clip`。

## 变更

- **`BlockGetterMixin`（`@Mixin(value = BlockGetter.class, priority = 1100)`）**
  - Mixin 0.8.5 的 `MixinApplicatorInterface` 禁止在接口 Mixin 中做 `@Inject`（会抛 `InvalidInterfaceMixinException`），
    因此对默认方法 `clip(ClipContext)` 使用 `@Overwrite`，委托给 `FastBlockClip.clip`。
  - 生产环境经 reobf 后方法名重映射为 `m_45547_`（refmap 未单列该 overwrite 条目，已由实机启动验证）。
- **`FastBlockClip`**
  - 1:1 复刻原版 `BlockGetter.traverseBlocks` 的 DDA 步进、`Mth.lerp(-1e-7)` 边界、方向与 tie-break、miss 结果；
    把 `ctx.getFrom()/getTo()` 提升到循环外，去掉 `BiFunction` lambda 调用。
  - 空气格短路：`state.isAir() && fluid.isEmpty()` 直接返回 null（原版此时两种形状均空，后续裁剪必为 null）。
  - 空形状短路：`blockShape.isEmpty()` 不再调 `clipWithInteractionOverride`；`fluidShape.isEmpty()` 不再调 `VoxelShape.clip`。
  - 服务端 `Level`（非调试世界）直读 `LevelChunkSection`：单次射线内缓存当前 chunk 与 `getSections()`，
    `hasOnlyAir()` 段整段跳过；非空段直接读 `section.getBlockState(x&15,y&15,z&15)`，
    流体状态取同一条目的 `BlockState.getFluidState()`（与 `LevelChunk.getFluidState` 读取同一调色板条目等价），
    省去每格两次 `Level.getBlockState/getFluidState` 的区块查找与重复调色板读取。
  - 其它 `BlockGetter` 实现或调试世界走通用路径（`getBlockState + getFluidState` + 空气/空形状短路）；
    关闭开关时走不做空气跳过的等价原版逻辑。
  - 校验模式 `-Dfasterentity.raycastVerify=true`：每次调用同时计算快速路径与不做空气跳过的原版等价路径，
    逐字段比对 `type / blockPos / direction / location / inside`，日志输出不一致样本；
    `/fasterentity status` 输出 `射线检测校验: checked=... mismatches=...`。
- **配置 / 命令 / 状态**
  - 新增 `ai.fastBlockRaycast`（默认 `true`）、`FeatureFlags.fastBlockRaycast`。
  - `/fasterentity toggle raycast <true|false>` 运行期 A/B；`status` / 启动日志输出该开关。
- **纯逻辑单元测试（JUnit 5，`src/test/java`）**
  - `FastBlockClipTest`：内存假 `BlockGetter` + 原版方块状态（`@BeforeAll` 先 `Bootstrap.bootStrap()`），
    覆盖空气射线 miss、空气后命中石头、火把空碰撞形状（COLLIDER miss / OUTLINE hit）、下射顶面、起点在方块内 inside 命中、
    零长度射线、对角线 DDA、反向最近方块、开关关闭回退一致性。
  - `EntityDistanceSorterTest`：插入排序 / 基数排序内核与稳定 `Comparator` 参考实现逐元素一致（n=0..2049、重复键稳定性、
    全等键早退、多字节差异、trailing 容量不被修改）。
  - `EntityBroadphaseTest`：网格常量一致性、`baseCoord`、`computeCells` 多子格打包、padding 边界、超大实体 -1、负区块段坐标。
  - `BroadphaseScratchTest`：几何扩容、数据保留、不缩容、边界容量。
  - 为可测性把 `EntityDistanceSorter.insertionSort/radixSort` 改为包内可见；把宽相 `baseCoord/computeCells` 纯逻辑抽到
    `EntityBroadphase` 供 `EntitySectionMixin` 调用。
- **CI**：`.github/workflows/build.yml`（ubuntu-latest + JDK 17 + setup-gradle），执行
  `./gradlew build --no-daemon -Dorg.gradle.java.home="$JAVA_HOME"`（含测试与 reobf）并上传 jar；
  `-D` 用于覆盖 `gradle.properties` 中的本机 Windows JDK 路径。

## 实测与验证

环境：prod-test 独立 Forge 1.20.1-47.3.0 服务器，`stress:spawn_all`（1000 僵尸 + 50 抗性 V 村民，48×48 围场），16 线程。

- **单元测试**：`./gradlew test --offline` — **26 tests, 0 failed**。
- **生产服启动与校验**（`_test/round16_verify.py`，`-Dfasterentity.raycastVerify=true`）：
  - 服务器正常启动，无 Mixin / Overwrite 错误；`fasterentity status` 显示 `fastBlockRaycast=true`。
  - 20 s 内 `射线检测校验: checked=401398 mismatches=0`（覆盖服务端 `Level` 直读路径 vs 不做空气跳过的原版等价路径）。
  - 异步寻路 `submitted=17296 path=16876 null=0 workerErrors=0`，`brainMob=21`（仅非 MoveToTargetSink 的 Brain 行为回退）。
  - `toggle raycast false/true` 运行期切换正常，`resetflags` 恢复配置值。
- **Profile 说明**：第 16 轮两次 spark profile 采样时宿主机负载明显偏高（Server thread `Unsafe.park` 占比由第 15 轮的
  72.6% 降到 41%~28%，`/fasterentity perf` 绝对值漂移到 18~50 ms/tick，且含新世界区块生成/保存噪声），因此本轮
  **不引用绝对 MSPT 对比**，正确性以逐字段校验与单元测试为准；产物 `_test/round16_arena_ON.sparkprofile` 与
  `_test/round16_arena_ON_analysis.txt` 留存备查。
- **最终产物**：`build/libs/fasterentity-1.1.0.jar`（`./gradlew build` 通过）。

## 产物

- `_test/round16_verify.py`：生产服开关 + 射线校验脚本。
- `_test/round16_arena_ON.sparkprofile` / `_test/round16_arena_ON_analysis.txt`：噪声环境下的参考 profile。
- `src/test/java/com/lisheng/fasterentity/ai/*Test.java`：4 个测试类共 26 项测试。
- `.github/workflows/build.yml`：GitHub Actions 构建与测试。
