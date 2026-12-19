# 模组包实战测试：圣地宗门大战秽灾（2026-12-19）

测试目标：在 `The Immortal Path Of Yvanchu 1.20.1-1.0pre` 同版本模组包中搭建「圣地级宗门 vs 秽灾 7 级」场景，验证 FasterEntity 在真实整合包里的兼容性并测量服务端 tick 性能；同时排查测试中暴露的问题。

## 1. 测试环境

- **服务端**：独立 Forge 1.20.1-**47.4.23** 服务器（`java @user_jvm_args.txt @libraries/net/minecraftforge/forge/1.20.1-47.4.23/win_args.txt nogui`，`-Xms4G -Xmx6G -XX:+UseG1GC`），不渲染客户端。
- **模组**：从 `D:\programs\mc\.minecraft\versions\The Immortal Path Of Yvanchu 1.20.1-1.0pre\mods` 复制全部 118 个 jar，剔除 29 个客户端专用模组（Oculus/Embeddium/ImmediatelyFast/entityculling/dynamic-fps/xaero/JEI 等），保留 89 个模组 + `exfakeplayer-0.2.0.jar`（用于生成真实 `ServerPlayer` 执行需要玩家上下文的命令）+ 修复后的 `fasterentity-1.1.0.jar`；`config/`、`defaultconfigs/`、`kubejs/` 从该实例复制（`ftbbackups2` 自动备份与 spark 后台采样在测试服务器中关闭）。
- **FasterEntity 配置**：`asyncPathfinding.threads=16`、`maxRadius=64`，其余默认全开。
- **世界**：新生成的一层基岩超平坦（`level-type=minecraft:flat`，`layers=[bedrock×1]`，种子 12345），`doMobSpawning=false`、`doDaylightCycle=false`、`doWeatherCycle=false`、`randomTickSpeed=0`、`maxEntityCramming=0`、`doFireTick=false`、`mobGriefing=false`，`difficulty=normal`，时间固定 18000；`forceload add -80 -80 95 159`（chunk `[-5,-5]..[5,9]`，165 块）。

## 2. 场景搭建（可复现步骤）

1. `forceload add -80 -80 95 159` + 上述 gamerules。
2. `efp spawn builder 0 -63 0`（假人站在基岩上，`blockPos=(0,-63,0)`）。
3. `execute as builder at @s run zongmen spawn wild shengdi zhengdao Taixu`：
   - 生成宗门 `Taixu`（id `wild_9gk9p`，等级 `圣地`，成员 2，护山 60000），完整放置 97×97 圣地建筑群（台基 101×103、主殿/四塔/藏经阁/炼丹炼器室/斋堂/牌坊/灵田）并生成 2 名修士：宗主（境界 41）与执事长老（境界 39）；护山大阵方块 `yvanchuzongmen:hushan_array` 位于 `(0,-60,0)` 并绑定 `sectId`。
   - `efp remove builder`。
4. **拆墙**：`function hy:clear_walls`（4 条 `fill`，清掉 `y=-60..-55`、外围 `x/z=-49..-48` 与 `48..49` 的 99×99 围墙，保留 `y=-63..-61` 台基与院内建筑；校验 `(-48,-58,0)` 从 `white_concrete` 变为 `air`）。
5. **校正 NPC 位置**：`spawnWildSect` 把 NPC 刷在 `player.position()`（山门 y=-63），而 `zm_frame_lv5` 台基占据 y=-63..-61（3 层），NPC 会卡在台基内部；执行 `execute as @e[type=diguoshidai:zhengdao_xiushi] at @s run tp @s ~ ~3 ~` 把宗主/长老抬到台基表面（脚 y=-60）。抬出后修士会主动飞向宗门南侧与邪祟交战。
6. **秽灾等级**：`huizai level set minecraft:overworld 7` → `[秽灾] minecraft:overworld 等级变为 7（点数=3780000）`。
7. **召唤邪祟**：`function hy:summon_horde`（322 条 `summon`）在宗门**南侧** `z=62..119, x=-30..30` 网格（16×20 格、间距 4×3）召唤 **256 只 `yvanchuhuizai:xiesui` + 64 只 `yvanchuhuizai:huiwang`**，并在后方 `(-38.5,-63,128.5)` 与 `(38.5,-63,128.5)` 召唤 **2 只 `yvanchuhuizai:huizai_node`**（NBT：`PersistenceRequired:1b,NodeLevel:7`，因为 `/summon` 默认节点等级为 3；世界等级 7 下设定的节点等级为 7）。全部 `PersistenceRequired:1b`。
   - 召唤后 0.8 s 计数：xiesui 251、huiwang 61、node 2、修士 2（其余已开始融合/互噬；`xiesui.json` 的 fusion/devour 配置生效）。
   - 之后双方交战：修士飞出宗门（观测位置从 `(2.5,-58,0.5)` 移至 `z=69~85`），大阵脉冲/秽王远程/锥形攻击/邪祟群聚与融合同时运行；各轮结束修士均存活（有一轮长时间战斗后阵亡 1 名）。

## 3. 关键发现：模组包 10 秒周期性卡死与修复

**现象**：加载该模组包后，**即使无玩家、无秽灾、无宗门**，服务器启动约 10 秒后主线程 100% CPU 卡死，RCON 无响应；约 2.5~3 分钟后才恢复，随后再次卡死（每次卡顿约 150~180 秒）。

**定位**：为卡死进程录制 JFR（`-XX:StartFlightRecording`），冻结期间 Server thread 每秒约 93 个执行样本全部落在：

```
EntitySectionStorage.handler$...fasterentity$forEachAccessibleFast  (EntitySectionStorageMixin)
  ← EntitySectionStorage.forEachAccessibleNonEmptySection
  ← Level.getEntitiesOfClass
  ← LingliOrbManager.scanAndClean            (yvanchuxiuzhen)
  ← LingliOrbManager.onServerTick            (每 200 tick = 10 秒)
```

`yvanchuxiuzhen` 的 `LingliOrbManager.scanAndClean` 每 200 tick 用整个维度包围盒 `AABB(-3e7, minY, -3e7, 3e7, maxY, 3e7)` 调用 `level.getEntitiesOfClass(LingliOrbEntity.class, whole, ...)` 扫描灵力球。FasterEntity v1.1.0 原先的 `EntitySectionStorageMixin.forEachAccessibleFast` 对 AABB 做 `x/z/y` 坐标立方循环（`O(nx*ny*nz)`），对整维度箱是 375 万 × 375 万 × 高度段，直接卡死；原版用 `LongAVLTreeSet.subSet` 按非空段遍历，不会卡死但也会因逐列 `subSet` 产生约 100–200 ms 的周期性尖峰。

**修复（`EntitySectionStorageMixin.java`）**：
- 保留小范围查询的坐标立方循环（`nx<=32 && ny<=16 && nz<=32 && nx*ny*nz<=4096`）。
- 大范围查询改为直接遍历 `sections` 中已加载的区块段，筛选落在范围内的段，按 sectionKey 升序排序后访问（与原有遍历顺序等价：x 有符号升序；同一 x 内 z/y 位模式升序）。复杂度 `O(已加载段数 log 已加载段数)`，不再碰坐标立方或原版逐列 `subSet`。
- 修复后验证：空载服务器 RCON 每 tick 连续 ping 14 s 全部正常；随后 4 轮完整战斗试验（每轮约 50 s）与多次 spark/观察者试验均无卡死；spark 对比中 ON 的 `LongAVLTreeSet.subSet`/`Subset.iterator` 热点（修复前 3.10%+2.98%）彻底消失，而 OFF（走原版）仍有 `LongAVLTreeSet.subSet` 3.52% 及周期性 150~250 ms 尖峰。
- 最终 jar 已同步到整合包：`...\mods\fasterentity-1.1.0.jar`（151909 字节，sha256 `fbe93f15...c9bf655`）。

## 4. 性能测试结果

场景活体规模约 170（融合后 xiesui ~110–125 + huiwang ~50–56 + 2 节点 + 2 修士）；`/fasterentity async` 统计 **`submitted=0`**：7 级邪祟/秽王与修士使用 `FlyNodeEvaluator`（飞行寻路），不在 FasterEntity 当前只接管原版 `WalkNodeEvaluator` 的异步范围内，全部同步寻路；FasterEntity 生效的是实体查询/宽相/碰撞/流体/爬梯/区块缓存等。

### 4.1 同场交替开关（推荐口径）

单一进行中的战斗（同一世界/实体），预热 160 tick 后按 `ON_1, OFF_1, OFF_2, ON_2, ON_3, OFF_3` 切换（`apply_mode`: OFF 关闭全部 13 个开关，ON = `resetflags`）；每阶段 1 s 稳定 + 4 次 × 2.5 s 采样。为了模拟玩家在场（否则 `yvanchupatch` 的按距离 AI 降频会把所有生物按最远档 1/5 频率运行），在院内 `(0.5,-60,40.5)` 放置创意模式假人 `observer`（邪祟/大阵均忽略创造玩家）。

| 阶段 | 模式 | avg MSPT | p50 | p95 | max | TPS | 活体（xiesui/huiwang/节点/修士） |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| ON_1 | ON | 14.47 | 17.33 | 36.62 | 85.50 | 19.96 | 111 / 50 / 2 / 2 |
| OFF_1 | OFF | 10.99 | 10.12 | 18.97 | 84.82 | 20.00 | 97 / 44 / 2 / 2 |
| OFF_2 | OFF | 9.49 | 8.89 | 18.99 | 27.16 | 19.96 | 80 / 31 / 2 / 2 |
| ON_2 | ON | 5.89 | 5.60 | 10.46 | 19.37 | 20.00 | 58 / 28 / 2 / 2 |
| ON_3 | ON | 4.23 | 4.22 | 7.06 | 9.82 | 20.00 | 53 / 26 / 2 / 1 |
| OFF_3 | OFF | 3.56 | 4.00 | 6.95 | 45.12 | 20.00 | 46 / 18 / 2 / 1 |

- ON 三阶段均值 **8.20 ms**（p95 18.05），OFF 三阶段均值 **8.01 ms**（p95 14.97）；差 **+0.18 ms（+2.3%）**，方向随阶段波动（修士/邪祟数量与法术随机性导致负载从 ~15 ms 单调衰减到 ~4 ms），属于噪声内持平。
- 结论：该场景整体负载远低于 50 ms 预算（TPS≈20），FasterEntity 主要优化的原版 Walk 寻路/实体数据路径不是这里的瓶颈；瓶颈在 `FlyNodeEvaluator` 飞行寻路（`PathNavigationRegion.getFluidState` 9.65%、`PathNavigationRegion.getFluidState` 自身 3.41%、`FluidState.is` 2.47%、`WalkNodeEvaluator.checkNeighbourBlocks` 等；见 `_test/mapped_hy_ON.txt`）与模组自定义 AI。

### 4.2 每轮恢复 `world_base` 的配对试验（噪声参考）

每轮重新复制 `world_base`、启动新服务端、召唤完整邪祟并预热 160 tick 后采样 5 × 2.5 s（无观察者玩家）。由于每次重启后战斗随机演化与宿主机负载波动（宿主机同时运行 Qoder/msedgewebview2/Omen 等，负载 38%），结果不可作为稳定结论：

| 轮次 | 模式 | avg | p50 | p95 | max | TPS |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| OFF_1 | OFF | 25.00 | 20.80 | 55.27 | 245.97 | 20.01 |
| ON_1 | ON | 5.84 | 3.53 | 13.66 | 24.94 | 20.07 |
| ON_2 | ON | 23.30 | 21.30 | 50.52 | 143.39 | 20.01 |
| OFF_2 | OFF | 22.12 | 5.07 | 26.88 | 246.89 | 19.98 |
| 均值 | ON | 14.57 | — | 32.09 | — | — |
| 均值 | OFF | 23.56 | — | 41.08 | — | — |

均值差 −8.99 ms（−38.2%，1.62×），但同一模式两轮相差 4 倍（ON 5.84 vs 23.30、OFF 25.00 vs 22.12），且与 4.1 的同场交替结果（持平）矛盾；因此仅作为原始记录保留，结论以 4.1 为准。

## 5. Spark 对比（hotspot 迁移）

- `_test/hy_profiles/hy_OFF_vanilla.sparkprofile`（OFF，原版路径）：`EntitySectionStorage.forEachAccessibleNonEmptySection` → `LongAVLTreeSet.subSet` 3.52%、`locateKey` 0.52%；其余 `FlyNodeEvaluator` `WalkNodeEvaluator.checkNeighbourBlocks` 1.60%；空闲 `Unsafe.park` 86.45%。
- `_test/hy_profiles/hy_ON_beforeLargePath.sparkprofile`（ON，回退原版版）：同样存在 `LongAVLTreeSet.subSet` 3.10% + `Subset.iterator` 2.98%；`LevelChunk.getFluidState` 5.27%、`checkNeighbourBlocks` 4.57%；空闲 68.94%。
- `_test/hy_profiles/hy_ON_beforeFly.sparkprofile`（ON，大 AABB 优化后、Fly 支持前）：`LongAVLTreeSet.subSet` 消失；活跃热点变为 `LevelChunk.getFluidState` 9.65%（← `PathNavigationRegion.getFluidState`）、`PathNavigationRegion.getFluidState` 3.41%、`FluidState.is` 2.47%、`WalkNodeEvaluator`/`FlyNodeEvaluator` 若干项、`EntitySection.fasterentity$tryQueryIndexed` 0.60%；空闲 `Unsafe.park` 51.42%。
- `_test/hy_profiles/hy_ON.sparkprofile`（ON，最终含 Fly 异步版，见第 7 节）：`LevelChunk.getFluidState` 9.65% → **0.36%**，`PathNavigationRegion.getFluidState`/`FlyNodeEvaluator`/`checkNeighbourBlocks` 退出主线程前列；空闲 `Unsafe.park` 68.08%；活跃热点变为 `ServerChunkCache.tickChunks` 2.66%、`Level.getChunk` 0.94%、`LivingEntity.isAlive` 0.92%、`BlockCollisions` 0.64%、`PathSnapshot.capture` 0.50% 等。
- 注：spark profile 为 25 s 短采样且宿主噪声大，百分比仅作热点参考；`mapped_hy_ON.txt`、`mapped_hy_ON_beforeLargePath.txt`、`mapped_hy_OFF_vanilla.txt` 为映射后的分析文本。

## 6. 产物与复现脚本

- 场景脚本：`_test/setup_hy_server.py`（复制模组包到测试服、剔除客户端专用 jar、写入配置/端口）、`_test/hy_build_base.py`（构建圣地+拆墙+等级 7 的 `world_base`）、`_test/hy_paired_trials.py`、`_test/hy_live_toggle.py`、`_test/hy_spark_profile.py`；数据包函数在 `_test/hy_datapack/`（`clear_walls`、`summon_horde`）。
- 记录：`_test/hy_paired_result.txt` / `hy_paired_results.jsonl`、`_test/hy_live_toggle_result.txt` / `hy_live_toggle_results.jsonl`、`_test/hy_spark_ON_v2_console.log`、`_test/mapped_hy_*.txt`。
- 结论要点：
  1. 修复了 **大 AABB 导致主线程卡死数分钟** 的严重兼容问题，并把大范围实体查询从 `O(nx*ny*nz)` / 原版逐列 `subSet` 优化为已加载区块段排序遍历；
  2. 「圣地宗门 vs 256 邪祟 + 2 节点 + 64 秽王」场景可稳定运行、双方真实交战（2 名圣地修士足以长期抗衡，约 20–40 s 后开始减员；TPS 保持 20）；
  3. 该场景本身负载较轻（典型 4–15 ms/tick），同场交替 ON/OFF 无显著差异；若要继续提升此类战斗，下一步应让异步寻路支持 `FlyNodeEvaluator`（7–9 级邪祟/修士飞行寻路），当前 `submitted=0` 说明 FasterEntity 尚未介入这部分。


## 7. 飞行寻路异步支持（FlyNodeEvaluator，2026-12-19 后续）

- **实现**：
  - 新增 `SnapshotPathEvaluator` 接口；`SnapshotWalkEvaluator` 与其新实现 `SnapshotFlyEvaluator` 共用 `FastPathFinder`。
  - `SnapshotFlyEvaluator` 1:1 移植 1.20.1 `FlyNodeEvaluator`：26 邻域顺序与 `isOpen/hasMalus` 组合条件；`findAcceptedNode`（WALKABLE 额外 +1 代价）；Fly 专用 3 参方块路径类型（下方 LAVA/DAMAGE_FIRE→DAMAGE_FIRE、DAMAGE_OTHER/COCOA/FENCE 特判、WALKABLE 与 OPEN 都做 `checkNeighbourBlocks`）与按实体占位（entityWidth/Height/Depth）聚合规则（不检查 UNPASSABLE_RAIL 特例、OPEN 判定不要求 entityWidth<=1）。
  - `MobPathProfile.flying`（`evaluator instanceof FlyNodeEvaluator`）；`FastPathFinder` 按它选择 **Walk** 或 **Fly** 快照评估器；`AsyncPathManager` 放行原版 `FlyNodeEvaluator` + `PathFinder`（仍要求精确类；Brain 生物门控不变）。
  - `PathNavigationMixin`：在 `isDone()` 同步清理 `autoApplyNext/brainAsyncNext`（`FlyingPathNavigation.tick()` 重写且不调用 `super.tick()`，自动应用通过其调用的 `isDone()` HEAD 钩子生效）。
  - `AiBench` 支持飞行生物（`/fasterentity pathbench` 可对鹦鹉/蜜蜂等飞行生物做同快照 A/B）。
- **正确性**：
  - 超平坦开放场景 Parrot `/fasterentity pathbench 40`：**40/40 逐节点一致**，纯计算 413.19 → 326.65 µs（1.26×），快照 557.1 µs（9 段）。
  - 复杂障碍场（39 条指令布置：水、岩浆、火、灵魂火、栅栏、圆石墙、木门开关、铁门、铁轨、活板门、仙人掌、甜浆果、细雪、滴水石、凋灵玫瑰、蜂蜜块、树叶、栅栏门、台阶、楼梯、睡莲等）：Parrot `/fasterentity pathbench 60`：**60/60 逐节点一致**，纯计算 607.84 → 438.45 µs（1.39×），快照 518.6 µs（9 段）。
  - 实战场景（圣地 vs 秽灾）`/fasterentity verify 500`：约 36 s 内 `submitted=2078`、`path=2077`、`null=0`、`workerErrors=0`、`nonVanilla=0`；**`checked=467, mismatches=0`**（其余 33 条请求被更新目标替换，未进入最终校验）。另一轮 20 s 实测 `submitted=1162 path=1162 null=0 workerErrors=0`，`/fasterentity verify 200` → `checked=196, mismatches=0`。
- **实战性能（同场交替 ON/OFF，创意观察者，`submitted>0`）**：
  - 第二轮（完整一轮）：ON **4.71 / 4.41 / 3.77 ms**（均 **4.30 ms**，p95 7.34），OFF **14.85 / 9.26 / 11.15 ms**（均 **11.75 ms**，p95 20.83）；差 **−7.46 ms（−63.4%），2.74×**，p95 **−64.8%**，TPS≈20。ON 各阶段提交 507 / 1098 / 626 条飞行异步请求，`pool=16`、`workerErrors=0`。
  - 首轮（归档 `hy_live_toggle_fly_run1_*`）：ON 5.53 / 4.44 / 5.08（均 5.02）vs OFF 6.25 / 22.78 / 5.94（均 11.66），−57.0%，2.32×。
  - 对比第 4.1 节（加入 Fly 支持前，同场景）：ON 8.20 vs OFF 8.01（持平，`submitted=0`）；现在 ON 稳定 ~4.3 ms，OFF ~11.7 ms。
- **Spark（`hy_profiles/hy_ON.sparkprofile`，25 s，提交 1901 条）**：`LevelChunk.getFluidState` 9.65% → **0.36%**，`PathNavigationRegion.getFluidState` 3.41%、`FluidState.is` 2.47%、`FlyNodeEvaluator`/`WalkNodeEvaluator.checkNeighbourBlocks` 全部退出主线程前列；服务器线程 68.08% 为空闲 `Unsafe.park`；当前活跃自热点 `ServerChunkCache.tickChunks` 2.66%、`Level.getChunk` 0.94%、`LivingEntity.isAlive` 0.92%、`BlockCollisions` 0.64%、`PathSnapshot.capture` 0.50%。
- **产物**：最终 jar 158299 字节（sha256 `6ec158be...22660`，已同步到整合包 `mods/`）；profile `_test/hy_profiles/{hy_ON,hy_ON_beforeFly,hy_OFF_vanilla}.sparkprofile`；映射文本 `mapped_hy_ON.txt`/`mapped_hy_ON_beforeFly.txt`/`mapped_hy_OFF_vanilla.txt`；结果 `hy_live_toggle_result.txt`、`hy_live_toggle_fly_run1_result.txt`。
