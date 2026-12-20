package com.lisheng.fasterentity.config;

import net.minecraftforge.common.ForgeConfigSpec;

/**
 * FasterEntity 配置（config/fasterentity-common.toml）。
 *
 * <p>所有 getter 在配置尚未加载时返回默认值，保证模组构造期/数据生成阶段行为确定。
 * 运行期可热重载（{@link com.lisheng.fasterentity.event.ModEvents} 会同步到 {@link FeatureFlags}）。
 */
public final class FasterEntityConfig {

    public static final ForgeConfigSpec SPEC;

    private static final ForgeConfigSpec.BooleanValue LOG_STARTUP_STATUS;

    private static final ForgeConfigSpec.BooleanValue GOAL_SELECTOR_OPTIMIZATION;
    private static final ForgeConfigSpec.BooleanValue BRAIN_OPTIMIZATION;
    private static final ForgeConfigSpec.BooleanValue FAST_ENTITY_DATA_ACCESS;
    private static final ForgeConfigSpec.BooleanValue FAST_ENTITY_LOOKUP;
    private static final ForgeConfigSpec.BooleanValue FAST_ENTITY_BROADPHASE;
    private static final ForgeConfigSpec.BooleanValue FAST_CHUNK_LOOKUP;
    private static final ForgeConfigSpec.BooleanValue FAST_ENTITY_BLOCK_CACHE;
    private static final ForgeConfigSpec.BooleanValue FAST_BLOCK_COLLISIONS;
    private static final ForgeConfigSpec.BooleanValue FAST_BLOCK_RAYCAST;
    private static final ForgeConfigSpec.BooleanValue FAST_FLUID_CHECK;
    private static final ForgeConfigSpec.BooleanValue FAST_LADDER_CHECK;
    private static final ForgeConfigSpec.BooleanValue FAST_UNOBSERVED_TRACKING;
    private static final ForgeConfigSpec.IntValue LINE_OF_SIGHT_CACHE_TICKS;

    private static final ForgeConfigSpec.BooleanValue ASYNC_PATHFINDING;
    private static final ForgeConfigSpec.BooleanValue ASYNC_BRAIN_MOVE_TO;
    private static final ForgeConfigSpec.BooleanValue ASYNC_BRAIN_BEHAVIORS;
    private static final ForgeConfigSpec.IntValue ASYNC_THREADS;
    private static final ForgeConfigSpec.IntValue ASYNC_MAX_RADIUS;
    private static final ForgeConfigSpec.IntValue ASYNC_MAX_STALE_TICKS;
    private static final ForgeConfigSpec.IntValue ASYNC_MAX_PENDING_TASKS;
    private static final ForgeConfigSpec.IntValue ASYNC_MAX_SNAPSHOT_SECTIONS;
    private static final ForgeConfigSpec.BooleanValue ASYNC_VERIFY;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();

        b.comment(
            "FasterEntity —— 生物 AI 加速（多线程异步寻路 + 算法优化）。",
            "所有开关都可以单独关闭；关闭后对应路径完全走原版逻辑。"
        );

        LOG_STARTUP_STATUS = b
            .comment("配置加载/重载时在日志输出一次生效状态。")
            .define("general.logStartupStatus", true);

        b.push("ai");
        GOAL_SELECTOR_OPTIMIZATION = b
            .comment(
                "GoalSelector 算法优化：用缓存数组替代 LinkedHashSet 迭代器，",
                "用 4 格锁数组 + 位掩码替代 EnumMap/EnumSet 查找，Goal 标志位用 4 位掩码缓存（setFlags 标脏），语义与原版一致。"
            )
            .define("goalSelectorOptimization", true);
        BRAIN_OPTIMIZATION = b
            .comment(
                "Brain 算法优化（村民 / 猪灵 / 监守者等大脑生物）：",
                "1) 行为表按活动扁平化缓存 + 运行行为 long[] 位图，只遍历当前激活活动分组并只 tick RUNNING 行为，",
                "   去掉每 tick 的嵌套迭代器与 ArrayList 分配；",
                "2) 记忆表替换为 IdentityHashMap，过期记忆只追踪带 TTL 的条目，永久记忆直接跳过；",
                "3) Behavior.hasRequiredMemories 按「实体身份 + 记忆版本」缓存，避免同一 tick 重复检查记忆条件；",
                "4) NearestLivingEntitySensor 先算一次距离再稳定基数排序/插入排序，避免 n·log n 次 distanceToSqr 虚调用；",
                "5) NearestVisibleLivingEntities 的视线缓存初始容量限制为最多 16，避免按整个实体列表预分配大哈希表；",
                "6) PoiManager.getInChunk 按区块缓存非空 POI 区块段位掩码，跳过空 y 段；SecondaryPoiSensor 空列表短路。"
            )
            .define("brainOptimization", true);
        FAST_ENTITY_DATA_ACCESS = b
            .comment(
                "SynchedEntityData 快速读取：跳过 getItem() 的 ReentrantReadWriteLock 读锁直接读 itemsById。",
                "spark 在 1000 村民场景里实体数据读取的 lock/unlock 占服务器线程约 11%（Brain 每 tick 大量读写 entityData）；",
                "服务端实体数据只在主线程读写，与 Lithium 的 data_tracker.no_locks 思路一致，语义不变。"
            )
            .define("fastEntityDataAccess", true);
        FAST_ENTITY_LOOKUP = b
            .comment(
                "实体区块段查询快速路径：EntitySection.getEntities 直接遍历 ClassInstanceMultiMap 原始列表，",
                "绕过 Guava 不可变迭代器 / unmodifiableCollection 包装（顺序与判定条件与原版一致）。",
                "spark 中实体挤压 pushEntities 与邻近实体传感器的包装迭代器曾占服务器线程约 8%~11%。"
            )
            .define("fastEntityLookup", true);
        FAST_ENTITY_BROADPHASE = b
            .comment(
                "实体区块段内宽相索引：把 16³ 区块段划分为 8×8×8 个 2 格子格 + 四周各 1 个子格 padding（10×10×10 = 1000 桶），",
                "实体按碰撞箱加入覆盖的子格；桶数组只在区块段实体数超过 8 时延迟分配，稀疏段零额外内存；",
                "小范围查询（AABB 覆盖 ≤32 个子格）只扫描相关子格并内联相交判定，按插入顺序还原结果；",
                "超大实体单独列表，大范围查询或存在非 Entity 外部存入时回退原始列表。"
            )
            .define("fastEntityBroadphase", true);
        FAST_CHUNK_LOOKUP = b
            .comment(
                "Level.getChunk(int,int,ChunkStatus,boolean) 主线程 FULL 区块直映缓存：原版仅 4 槽 lastChunk 缓冲，",
                "高速 AI/寻路/碰撞每 tick 反复查询同一批区块；这里用 128 槽直接映射缓存（槽位 (x*31+z*17)&127，",
                "按 gameTime 失效），命中跳过 getChunkSource 调用与哈希查找；ServerChunkCache 另保留同 tick map 缓存作为兜底。",
                "仅缓存主线程非 null FULL 区块，tick 内方块更新仍实时可见；关闭后完全走原版。"
            )
            .define("fastChunkLookup", true);
        FAST_ENTITY_BLOCK_CACHE = b
            .comment(
                "实体同 tick 方块状态查询缓存：getOnPos(float) / getBlockStateOnLegacy / getBlockStateOn",
                "按 tickCount + BlockPos 缓存 level.getBlockState 结果，避免 Entity.move/getOnPosLegacy/getBlockStateOnLegacy",
                "在同一 tick 内对同一支撑方块重复查区块；tick 变化自动失效。"
            )
            .define("fastEntityBlockCache", true);
        FAST_BLOCK_COLLISIONS = b
            .comment(
                "BlockCollisions 快速遍历：显式 x→y→z 坐标循环替代 Cursor3D 运算，空区块/空区块段整段跳过，直读 LevelChunkSection；",
                "type2 格在区块段调色板不含 MOVING_PISTON 时直接跳过，pos.set 延迟到快速拒绝之后，整方块碰撞形状走线程本地缓存。",
                "保持 Cursor3D 顺序与全部判定条件与原版一致；spark 中 computeNext 曾占服务器线程约 5%~6%。"
            )
            .define("fastBlockCollisions", true);
        FAST_BLOCK_RAYCAST = b
            .comment(
                "方块射线检测快速路径（BlockGetter.clip）：原版对射线穿过的每个方块（包括空气）都计算方块形状与流体形状并做裁剪，",
                "而视线检测（LivingEntity.hasLineOfSight）等每 tick 大量调用的射线绝大部分是空气格；",
                "这里保持相同的 DDA 步进、命中优先级与 miss 结果：空气格（isAir 且流体为空）直接跳过，空形状不再调用 clip；",
                "服务端 Level 还直读 LevelChunkSection（hasOnlyAir 段整段跳过），省去每格两次区块/调色板查找。关闭后走原版等价逻辑。"
            )
            .define("fastBlockRaycast", true);
        FAST_FLUID_CHECK = b
            .comment(
                "实体流体扫描快速路径：updateFluidHeightAndDoFluidPushing 每 tick 对 AABB 逐格取 FluidState；",
                "在区块段上缓存「调色板是否含流体方块」，AABB 覆盖的所有 section 均无流体时直接跳过扫描",
                "（结果等价于空循环；方块变更/网络 read 时缓存失效，未加载或非 LevelChunk getter 保守回退原版）。"
            )
            .define("fastFluidCheck", true);
        FAST_LADDER_CHECK = b
            .comment(
                "LivingEntity.onClimbable() 同 tick 结果缓存：Forge 默认 fullBoundingBoxLadders 每次调用都遍历碰撞箱内方块",
                "并做 CLIMBABLE 标签查询，而 onClimbable 会被 isPushable/aiStep 每 tick 多次触发；",
                "按 tickCount + blockPosition 引用 + AABB 引用缓存结果，命中时与未命中副作用一致，旁观者走原版。"
            )
            .define("fastLadderCheck", true);
        FAST_UNOBSERVED_TRACKING = b
            .comment(
                "无追踪玩家时跳过 ServerEntity.sendChanges 的包构造（实体不在任何玩家追踪范围内时没有接收者；",
                "玩家实体自身不跳过）。首个观察者加入前刷新实体数据快照，下一次 sendChanges 正常补发状态。",
                "spark 在无玩家压测场景中显示 sendChanges/sendDirtyEntityData 合计占服务器线程约 7%~11%。"
            )
            .define("fastUnobservedTracking", true);
        LINE_OF_SIGHT_CACHE_TICKS = b
            .comment(
                "Sensing 视线（hasLineOfSight）结果跨 tick 复用次数。",
                "1 = 原版行为（每 tick 清空缓存，默认）。",
                "2..20 = 每 N tick 才清空一次，最多复用 (N-1) 个额外 tick，减少重复射线检测；",
                "同时视野判定最多延迟 (N-1) tick，属于轻微行为变化。",
                "本机 400 僵尸压力场景下 2 与 1 的 MSPT 差异在噪声内，默认保守设为 1；",
                "仅建议在 spark 显示 hasLineOfSight 为热点时再尝试调大。"
            )
            .defineInRange("lineOfSightCacheTicks", 1, 1, 20);
        b.pop();

        b.push("asyncPathfinding");
        ASYNC_PATHFINDING = b
            .comment(
                "异步寻路总开关。仅接管：主线程、服务端、原版 WalkNodeEvaluator / FlyNodeEvaluator / SwimNodeEvaluator /",
                "AmphibiousNodeEvaluator + PathFinder、已适配的 Brain 行为（MoveToTargetSink、AcquirePoi、YieldJobSite），",
                "世界边界安全距离内、搜索半径不超过 maxRadius、快照区块段数不超过 maxSnapshotSections 的请求。",
                "其它 Brain 行为（VillagerMakeLove / PrepareRamNearestTarget / LongJumpToRandomPos 等需要同步结果的）与",
                "模组自定义寻路器一律回退原版同步寻路；单次请求失败（无路可走）返回 null，与原版一致。",
                "注意：调用方第一次调用 createPath 会得到 null，结果在后续 tick 到达；",
                "moveTo/recomputePath 发起的请求完成后会自动应用到导航，直接 createPath 的调用方需重试（原版目标选择器通常会重试）。"
            )
            .define("enabled", true);
        ASYNC_BRAIN_MOVE_TO = b
            .comment(
                "是否允许 Brain 生物（村民 / 猪灵等）的 MoveToTargetSink 行为走异步寻路。",
                "MoveToTargetSink 对 createPath 返回 null 会擦除 WALK_TARGET；这里改为等待异步结果（保留 WALK_TARGET，",
                "完成后再按原版启动行为）。关闭后仅 MoveToTargetSink 回到原版同步实现（其它已适配行为由 brainBehaviors 控制）。"
            )
            .define("brainMoveTo", true);
        ASYNC_BRAIN_BEHAVIORS = b
            .comment(
                "是否允许其它已适配的 Brain 行为走异步寻路（目前：AcquirePoi 认领 POI、YieldJobSite 让出职业点）。",
                "这些行为用自定义等待协议在后续 tick 取回结果，不改变原版触发条件与记忆操作；",
                "其它直接调用 createPath 且需要同步结果的 Brain 行为（VillagerMakeLove / PrepareRamNearestTarget /",
                "LongJumpToRandomPos）以及未适配的模组行为仍回退原版同步寻路。关闭后这些行为回到原版同步实现。"
            )
            .define("brainBehaviors", true);
        ASYNC_THREADS = b
            .comment(
                "寻路工作线程数。0 = 自动：clamp(可用核心数 / 2, 1, 16)。范围 0..32。",
                "修改后需重启或触发配置重载才会重建线程池；游戏内 /fasterentity toggle 仅临时切换运行期开关，不写回配置文件。"
            )
            .defineInRange("threads", 0, 0, 32);
        ASYNC_MAX_RADIUS = b
            .comment(
                "允许异步的水平搜索半径上限（方块）。请求的 (followRange + reachRange) 超过它则回退同步。",
                "原版僵尸 followRange=35（实体目标请求 35+16=51）、村民 followRange=48（MoveToTargetSink 请求 48+8=56）；",
                "默认 64 覆盖绝大多数陆地/Brain 生物。"
            )
            .defineInRange("maxRadius", 64, 8, 96);
        ASYNC_MAX_STALE_TICKS = b
            .comment(
                "已完成但未被取走的异步结果最多保留多少 tick 仍可交给后续同形状请求。",
                "用于容忍目标位置变化（例如追击的生物每 tick 移动一格），避免调用方反复重试却永远拿不到结果。",
                "0 = 只接受完全相同的坐标集合。"
            )
            .defineInRange("maxStaleTicks", 40, 0, 200);
        ASYNC_MAX_PENDING_TASKS = b
            .comment("工作队列中最多同时排队的寻路任务数；超过后背压回退主线程同步计算。")
            .defineInRange("maxPendingTasks", 512, 16, 8192);
        ASYNC_MAX_SNAPSHOT_SECTIONS = b
            .comment(
                "单个寻路请求最多复制多少个非空 16³ 区块段作为快照。",
                "复制在主线程进行；超过上限说明搜索区域过于复杂/范围过大，回退同步以免快照开销反超。"
            )
            .defineInRange("maxSnapshotSections", 256, 8, 2048);
        ASYNC_VERIFY = b
            .comment(
                "校验模式：每次提交异步寻路时同时在主线程跑一遍原版 PathFinder，",
                "工作线程完成后逐节点比对两条路径并统计不一致数（/fasterentity status 查看）。",
                "校验模式会明显增加主线程开销，只用于验证正确性；也可用 /fasterentity verify <次数> 临时开启。"
            )
            .define("verify", false);
        b.pop();

        SPEC = b.build();
    }

    private FasterEntityConfig() {
    }

    public static boolean logStartupStatus() {
        return !SPEC.isLoaded() || LOG_STARTUP_STATUS.get();
    }

    public static boolean goalSelectorOptimization() {
        return !SPEC.isLoaded() || GOAL_SELECTOR_OPTIMIZATION.get();
    }

    public static boolean brainOptimization() {
        return !SPEC.isLoaded() || BRAIN_OPTIMIZATION.get();
    }

    public static boolean fastEntityDataAccess() {
        return !SPEC.isLoaded() || FAST_ENTITY_DATA_ACCESS.get();
    }

    public static boolean fastEntityLookup() {
        return !SPEC.isLoaded() || FAST_ENTITY_LOOKUP.get();
    }

    public static boolean fastEntityBroadphase() {
        return !SPEC.isLoaded() || FAST_ENTITY_BROADPHASE.get();
    }

    public static boolean fastChunkLookup() {
        return !SPEC.isLoaded() || FAST_CHUNK_LOOKUP.get();
    }

    public static boolean fastEntityBlockCache() {
        return !SPEC.isLoaded() || FAST_ENTITY_BLOCK_CACHE.get();
    }

    public static boolean fastBlockCollisions() {
        return !SPEC.isLoaded() || FAST_BLOCK_COLLISIONS.get();
    }

    public static boolean fastBlockRaycast() {
        return !SPEC.isLoaded() || FAST_BLOCK_RAYCAST.get();
    }

    public static boolean fastFluidCheck() {
        return !SPEC.isLoaded() || FAST_FLUID_CHECK.get();
    }

    public static boolean fastLadderCheck() {
        return !SPEC.isLoaded() || FAST_LADDER_CHECK.get();
    }

    public static boolean fastUnobservedTracking() {
        return !SPEC.isLoaded() || FAST_UNOBSERVED_TRACKING.get();
    }

    public static int lineOfSightCacheTicks() {
        return SPEC.isLoaded() ? LINE_OF_SIGHT_CACHE_TICKS.get() : 1;
    }

    public static boolean asyncPathfinding() {
        return !SPEC.isLoaded() || ASYNC_PATHFINDING.get();
    }

    public static boolean asyncBrainMoveTo() {
        return !SPEC.isLoaded() || ASYNC_BRAIN_MOVE_TO.get();
    }

    public static boolean asyncBrainBehaviors() {
        return !SPEC.isLoaded() || ASYNC_BRAIN_BEHAVIORS.get();
    }

    public static int asyncThreads() {
        return SPEC.isLoaded() ? ASYNC_THREADS.get() : 0;
    }

    public static int asyncMaxRadius() {
        return SPEC.isLoaded() ? ASYNC_MAX_RADIUS.get() : 64;
    }

    public static int asyncMaxStaleTicks() {
        return SPEC.isLoaded() ? ASYNC_MAX_STALE_TICKS.get() : 40;
    }

    public static int asyncMaxPendingTasks() {
        return SPEC.isLoaded() ? ASYNC_MAX_PENDING_TASKS.get() : 512;
    }

    public static int asyncMaxSnapshotSections() {
        return SPEC.isLoaded() ? ASYNC_MAX_SNAPSHOT_SECTIONS.get() : 256;
    }

    public static boolean asyncVerify() {
        return SPEC.isLoaded() && ASYNC_VERIFY.get();
    }
}
