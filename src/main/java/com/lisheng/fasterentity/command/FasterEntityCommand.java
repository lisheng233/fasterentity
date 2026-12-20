package com.lisheng.fasterentity.command;

import com.lisheng.fasterentity.FasterEntity;
import com.lisheng.fasterentity.ai.FastBlockClip;
import com.lisheng.fasterentity.async.AsyncPathExecutor;
import com.lisheng.fasterentity.bench.AiBench;
import com.lisheng.fasterentity.config.FeatureFlags;
import com.lisheng.fasterentity.diag.PathStats;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * {@code /fasterentity <status|stats|verify|pathbench|perf|toggle|resetflags>}，需要权限等级 2。
 */
@Mod.EventBusSubscriber(modid = FasterEntity.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class FasterEntityCommand {

    private FasterEntityCommand() {
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("fasterentity")
            .requires(source -> source.hasPermission(2))
            .executes(ctx -> status(ctx.getSource()))
            .then(Commands.literal("status").executes(ctx -> status(ctx.getSource())))
            .then(Commands.literal("stats")
                .executes(ctx -> stats(ctx.getSource()))
                .then(Commands.literal("reset").executes(ctx -> resetStats(ctx.getSource()))))
            .then(Commands.literal("verify")
                .then(Commands.argument("count", IntegerArgumentType.integer(0, 1_000_000))
                    .executes(ctx -> verify(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "count")))))
            .then(Commands.literal("pathbench")
                .executes(ctx -> pathBench(ctx.getSource(), 40))
                .then(Commands.argument("iterations", IntegerArgumentType.integer(5, 500))
                    .executes(ctx -> pathBench(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "iterations")))))
            .then(Commands.literal("perf").executes(ctx -> perf(ctx.getSource())))
            .then(Commands.literal("toggle")
                .then(Commands.literal("async")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleAsync(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("brainMoveTo")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleBrainMoveTo(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("brainBehaviors")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleBrainBehaviors(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("goal")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleGoal(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("brain")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleBrain(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("data")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleData(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("lookup")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleLookup(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("broadphase")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleBroadphase(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("chunk")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleChunk(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("blockcache")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleBlockCache(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("collision")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleCollision(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("raycast")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleRaycast(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("fluid")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleFluid(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("ladder")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleLadder(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("tracking")
                    .then(Commands.argument("enabled", BoolArgumentType.bool())
                        .executes(ctx -> toggleTracking(ctx.getSource(), BoolArgumentType.getBool(ctx, "enabled")))))
                .then(Commands.literal("los")
                    .then(Commands.argument("ticks", IntegerArgumentType.integer(1, 20))
                        .executes(ctx -> toggleLos(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "ticks"))))))
            .then(Commands.literal("resetflags").executes(ctx -> resetFlags(ctx.getSource()))));
    }

    private static int status(CommandSourceStack source) {
        send(source, "=== FasterEntity 状态 ===");
        send(source, String.format(Locale.ROOT,
            "开关: asyncPath=%s goalSelector=%s brain=%s brainMoveTo=%s brainBehaviors=%s fastEntityData=%s fastEntityLookup=%s fastEntityBroadphase=%s fastChunkLookup=%s fastEntityBlockCache=%s fastBlockCollisions=%s fastBlockRaycast=%s fastFluidCheck=%s fastLadderCheck=%s fastUnobservedTracking=%s losCacheTicks=%d",
            FeatureFlags.asyncPathfinding, FeatureFlags.goalSelectorOptimization,
            FeatureFlags.brainOptimization, FeatureFlags.asyncBrainMoveTo, FeatureFlags.asyncBrainBehaviors, FeatureFlags.fastEntityDataAccess,
            FeatureFlags.fastEntityLookup, FeatureFlags.fastEntityBroadphase, FeatureFlags.fastChunkLookup,
            FeatureFlags.fastEntityBlockCache, FeatureFlags.fastBlockCollisions, FeatureFlags.fastBlockRaycast,
            FeatureFlags.fastFluidCheck,
            FeatureFlags.fastLadderCheck, FeatureFlags.fastUnobservedTracking,
            FeatureFlags.effectiveLosCacheTicks()));
        send(source, String.format(Locale.ROOT,
            "工作线程池: configured=%d auto=%d | poolThreads=%d active=%d queue=%d inFlight=%d | 上限: maxRadius=%d maxStaleTicks=%d maxSnapshotSections=%d maxPending=%d",
            FeatureFlags.asyncThreadsConfigured, FeatureFlags.resolveWorkerThreads(),
            AsyncPathExecutor.workerThreads(), AsyncPathExecutor.activeWorkers(),
            AsyncPathExecutor.queueSize(), AsyncPathExecutor.inFlightTasks(),
            FeatureFlags.asyncMaxRadius, FeatureFlags.asyncMaxStaleTicks,
            FeatureFlags.asyncMaxSnapshotSections, FeatureFlags.asyncMaxPendingTasks));
        sendStats(source);
        send(source, "校验模式: verifyAlways=" + FeatureFlags.asyncVerifyAlways
            + " 临时剩余=" + PathStats.verifyRemaining.get()
            + "（/fasterentity verify <次数> 可临时开启逐节点对比）");
        send(source, "射线检测校验: checked=" + FastBlockClip.verifyChecks()
            + " mismatches=" + FastBlockClip.verifyMismatches()
            + "（-Dfasterentity.raycastVerify=true 时逐次对照原版等价实现）");
        return 1;
    }

    private static int stats(CommandSourceStack source) {
        sendStats(source);
        return 1;
    }

    private static void sendStats(CommandSourceStack source) {
        send(source, "请求: submitted=" + PathStats.submitted.get()
            + " path=" + PathStats.completedPath.get()
            + " null=" + PathStats.completedNull.get()
            + " autoApplied=" + PathStats.autoApplied.get()
            + " consumedExact=" + PathStats.consumedExact.get()
            + " consumedStale=" + PathStats.consumedStale.get()
            + " superseded=" + PathStats.superseded.get()
            + " cancelledByStop=" + PathStats.cancelledByStop.get()
            + " workerErrors=" + PathStats.workerExceptions.get());
        send(source, "回退同步: nonVanilla=" + PathStats.fallbackNonVanilla.get()
            + " brainMob=" + PathStats.fallbackBrainMob.get()
            + " brainBusy=" + PathStats.fallbackBrainBusy.get()
            + " offThread=" + PathStats.fallbackNotServerThread.get()
            + " radius=" + PathStats.fallbackRadius.get()
            + " border=" + PathStats.fallbackBorder.get()
            + " sections=" + PathStats.fallbackSections.get()
            + " queue=" + PathStats.fallbackQueue.get()
            + " other=" + PathStats.fallbackOther.get());
        send(source, String.format(Locale.ROOT,
            "耗时: avgSnapshot=%.1f us avgCompute=%.1f us maxCompute=%.1f us avgSections=%.1f",
            PathStats.avgSnapshotMicros(), PathStats.avgComputeMicros(),
            PathStats.maxComputeMicros(),
            PathStats.snapshotRequests.get() == 0 ? 0.0D
                : (double) PathStats.snapshotSections.get() / (double) PathStats.snapshotRequests.get()));
        send(source, "校验: checked=" + PathStats.verifyChecked.get()
            + " mismatches=" + PathStats.verifyMismatches.get());
        send(source, "Brain 行为异步请求: acquirePoi=" + PathStats.brainAcquirePoiAsync.get()
            + " yieldJobSite=" + PathStats.brainYieldJobSiteAsync.get());
        send(source, "寻路器异步提交: walk=" + PathStats.asyncWalk.get()
            + " fly=" + PathStats.asyncFly.get()
            + " swim=" + PathStats.asyncSwim.get()
            + " amphibious=" + PathStats.asyncAmphibious.get());
    }

    private static int resetStats(CommandSourceStack source) {
        PathStats.reset();
        send(source, "FasterEntity 统计与校验日志配额已清零。");
        return 1;
    }

    private static int verify(CommandSourceStack source, int count) {
        PathStats.verifyRemaining.set(count);
        PathStats.verifyLogBudget.set(6);
        if (count == 0) {
            send(source, "已关闭临时校验；下一次异步寻路不再同步对比原版。");
        } else {
            send(source, "接下来 " + count + " 次异步寻路将在主线程额外计算原版路径并逐节点比对；"
                + "完成后用 /fasterentity status 查看 checked / mismatches。校验期间主线程开销会增大。");
        }
        return 1;
    }

    private static int pathBench(CommandSourceStack source, int iterations) {
        int iters = Math.max(5, Math.min(iterations, 500));
        send(source, "开始寻路基准（迭代 " + iters + " 次，含预热共约 " + (iters + 8)
            + " 轮原版+快速计算，主线程会卡顿约 0.2~2 秒）...");
        List<String> lines = AiBench.pathBench(source.getLevel(), source.getPosition(), iters);
        for (String line : lines) {
            send(source, line);
        }
        return 1;
    }

    private static int perf(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        long[] times = server.tickTimes;
        long[] copy = Arrays.copyOf(times, times.length);
        Arrays.sort(copy);
        double avgMs = server.getAverageTickTime();
        double p50Ms = copy[copy.length / 2] / 1_000_000.0D;
        double p95Ms = copy[(int) Math.min(copy.length - 1, Math.floor(copy.length * 0.95D))] / 1_000_000.0D;
        double maxMs = copy[copy.length - 1] / 1_000_000.0D;
        double tps = avgMs <= 0.0D ? 20.0D : Math.min(20.0D, 1000.0D / Math.max(avgMs, 50.0D));
        send(source, String.format(Locale.ROOT,
            "== 服务器 tick 性能（最近 100 tick）== tickCount=%d avg=%.2f ms p50=%.2f ms p95=%.2f ms max=%.2f ms ~TPS=%.2f",
            server.getTickCount(), avgMs, p50Ms, p95Ms, maxMs, tps));
        send(source, "提示：/fasterentity toggle <async|brainMoveTo|brainBehaviors|goal|brain|data|lookup|broadphase|chunk|blockcache|collision|raycast|fluid|ladder|tracking|los> ... 可在运行期开关单项做 A/B；resetflags 恢复配置文件值。");
        return 1;
    }

    private static int toggleAsync(CommandSourceStack source, boolean enabled) {
        FeatureFlags.asyncPathfinding = enabled;
        send(source, "asyncPathfinding = " + enabled + "（运行期生效，重启或 /fasterentity resetflags 后恢复配置值）");
        return 1;
    }

    private static int toggleBrainMoveTo(CommandSourceStack source, boolean enabled) {
        FeatureFlags.asyncBrainMoveTo = enabled;
        send(source, "asyncBrainMoveTo = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleBrainBehaviors(CommandSourceStack source, boolean enabled) {
        FeatureFlags.asyncBrainBehaviors = enabled;
        send(source, "asyncBrainBehaviors = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleGoal(CommandSourceStack source, boolean enabled) {
        FeatureFlags.goalSelectorOptimization = enabled;
        send(source, "goalSelectorOptimization = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleBrain(CommandSourceStack source, boolean enabled) {
        FeatureFlags.brainOptimization = enabled;
        send(source, "brainOptimization = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleData(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastEntityDataAccess = enabled;
        send(source, "fastEntityDataAccess = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleLookup(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastEntityLookup = enabled;
        send(source, "fastEntityLookup = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleBroadphase(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastEntityBroadphase = enabled;
        send(source, "fastEntityBroadphase = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleChunk(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastChunkLookup = enabled;
        send(source, "fastChunkLookup = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleBlockCache(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastEntityBlockCache = enabled;
        send(source, "fastEntityBlockCache = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleCollision(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastBlockCollisions = enabled;
        send(source, "fastBlockCollisions = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleRaycast(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastBlockRaycast = enabled;
        send(source, "fastBlockRaycast = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleFluid(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastFluidCheck = enabled;
        send(source, "fastFluidCheck = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleLadder(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastLadderCheck = enabled;
        send(source, "fastLadderCheck = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleTracking(CommandSourceStack source, boolean enabled) {
        FeatureFlags.fastUnobservedTracking = enabled;
        send(source, "fastUnobservedTracking = " + enabled + "（运行期生效）");
        return 1;
    }

    private static int toggleLos(CommandSourceStack source, int ticks) {
        FeatureFlags.lineOfSightCacheTicks = ticks;
        send(source, "lineOfSightCacheTicks = " + FeatureFlags.effectiveLosCacheTicks() + "（运行期生效）");
        return 1;
    }

    private static int resetFlags(CommandSourceStack source) {
        FasterEntity.onConfigChanged("command-resetflags");
        send(source, "运行期开关已恢复为当前配置文件的值。");
        return 1;
    }

    private static void send(CommandSourceStack source, String message) {
        source.sendSuccess(() -> Component.literal(message), false);
    }
}
