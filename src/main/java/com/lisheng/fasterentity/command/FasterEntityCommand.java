package com.lisheng.fasterentity.command;

import com.lisheng.fasterentity.config.FasterEntityConfig;
import com.lisheng.fasterentity.config.FeatureFlags;
import com.lisheng.fasterentity.diag.PerfStats;
import com.lisheng.fasterentity.diag.SamplingProfiler;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** /fasterentity <help|status|perf|toggle <flag> <true|false>|resetflags|sample <seconds>> */
public class FasterEntityCommand extends CommandBase {

    private static final List<String> TOGGLE_NAMES = Arrays.asList(
        "aiTasks", "entityQuery", "broadphase", "collision", "chunkLookup", "villageScan", "entityData", "pathOpt", "tickOpt", "verify");

    @Override
    public String getName() {
        return "fasterentity";
    }

    @Override
    public List<String> getAliases() {
        return Collections.singletonList("fe");
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "/fasterentity <help|status|perf|toggle <flag> <true|false>|resetflags|sample <seconds>>";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 2;
    }

    private static void send(ICommandSender sender, String msg) {
        sender.sendMessage(new TextComponentString("[FasterEntity] " + msg));
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        if (args.length == 0 || "help".equalsIgnoreCase(args[0])) {
            send(sender, getUsage(sender));
            return;
        }
        String sub = args[0].toLowerCase();
        if ("status".equalsIgnoreCase(sub)) {
            send(sender, "version=" + com.lisheng.fasterentity.FasterEntity.VERSION
                + " config=" + FasterEntityConfig.configFile().getAbsolutePath());
            send(sender, "flags: " + FeatureFlags.describe());
            return;
        }
        if ("perf".equalsIgnoreCase(sub)) {
            send(sender, PerfStats.summarize(server));
            return;
        }
        if ("resetflags".equalsIgnoreCase(sub)) {
            FeatureFlags.resetToConfig();
            send(sender, "restored config flags: " + FeatureFlags.describe());
            return;
        }
        if ("toggle".equalsIgnoreCase(sub)) {
            if (args.length < 3) {
                send(sender, "usage: /fasterentity toggle <" + String.join("|", TOGGLE_NAMES) + "> <true|false>");
                return;
            }
            boolean value = "true".equalsIgnoreCase(args[2]) || "on".equalsIgnoreCase(args[2]);
            if (applyToggle(args[1], value)) {
                send(sender, args[1] + " = " + value + " (runtime)");
            } else {
                send(sender, "unknown flag: " + args[1]);
            }
            return;
        }
        if ("devspawn".equalsIgnoreCase(sub)) {
            if (!Boolean.getBoolean("fasterentity.devtest")) {
                send(sender, "devtest disabled");
                return;
            }
            int villagers = args.length > 1 ? safeInt(args[1], 1000) : 1000;
            int zombies = args.length > 2 ? safeInt(args[2], 50) : 50;
            scheduleStressSpawn(server, villagers, zombies);
            send(sender, "scheduled stress spawn: villagers=" + villagers + " zombies=" + zombies);
            return;
        }
        if ("sample".equalsIgnoreCase(sub)) {
            int seconds = 15;
            if (args.length >= 2) {
                try {
                    seconds = Integer.parseInt(args[1]);
                } catch (NumberFormatException ignored) {
                }
            }
            if (SamplingProfiler.start(server, seconds)) {
                send(sender, "sampler started for " + seconds + "s (results in latest.log)");
            } else {
                send(sender, "sampler already running");
            }
            return;
        }
        send(sender, "unknown subcommand: " + args[0]);
        send(sender, getUsage(sender));
    }

    private static net.minecraftforge.common.ForgeChunkManager.Ticket devTicket;

    private static void ensureDevTicket(net.minecraft.world.World world) {
        if (devTicket != null) {
            return;
        }
        net.minecraftforge.common.ForgeChunkManager.Ticket ticket =
            net.minecraftforge.common.ForgeChunkManager.requestTicket(
                com.lisheng.fasterentity.FasterEntity.instance, world,
                net.minecraftforge.common.ForgeChunkManager.Type.NORMAL);
        if (ticket == null) {
            com.lisheng.fasterentity.FasterEntity.LOGGER.warn("[fasterentity] dev ticket request returned null");
            return;
        }
        ticket.setChunkListDepth(64);
        net.minecraft.util.math.BlockPos spawn = world.getSpawnPoint();
        int cx = spawn.getX() >> 4;
        int cz = spawn.getZ() >> 4;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                net.minecraftforge.common.ForgeChunkManager.forceChunk(ticket,
                    new net.minecraft.util.math.ChunkPos(cx + dx, cz + dz));
            }
        }
        devTicket = ticket;
        com.lisheng.fasterentity.FasterEntity.LOGGER.info("[fasterentity] dev persistent ticket forced chunks around {},{}", cx, cz);
    }

    private static int safeInt(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void scheduleStressSpawn(final MinecraftServer server, final int villagers, final int zombies) {
        server.addScheduledTask(new Runnable() {
            @Override
            public void run() {
                net.minecraft.world.World world = server.getWorld(0);
                ensureDevTicket(world);
                net.minecraft.util.math.BlockPos spawn = world.getSpawnPoint();
                int baseX = spawn.getX() - 24;
                int baseZ = spawn.getZ() - 24;
                java.util.List<net.minecraft.entity.Entity> existing =
                    new java.util.ArrayList<net.minecraft.entity.Entity>(world.loadedEntityList);
                for (net.minecraft.entity.Entity e : existing) {
                    if (!(e instanceof net.minecraft.entity.player.EntityPlayer)) {
                        world.removeEntityDangerously(e);
                    }
                }
                int spawnedV = 0;
                int grid = (int) Math.ceil(Math.sqrt(villagers));
                double spacing = 46.0D / Math.max(1, grid);
                for (int i = 0; i < villagers; i++) {
                    double x = baseX + 2.0D + (i % grid + 0.5D) * spacing;
                    double z = baseZ + 2.0D + (i / grid + 0.5D) * spacing;
                    double y = world.getHeight((int) Math.floor(x), (int) Math.floor(z));
                    net.minecraft.entity.passive.EntityVillager villager =
                        new net.minecraft.entity.passive.EntityVillager(world);
                    villager.setLocationAndAngles(x, y, z, 0.0F, 0.0F);
                    villager.enablePersistence();
                    net.minecraft.entity.ai.attributes.IAttributeInstance maxHealth =
                        villager.getEntityAttribute(net.minecraft.entity.SharedMonsterAttributes.MAX_HEALTH);
                    if (maxHealth != null) {
                        maxHealth.setBaseValue(100.0D);
                    }
                    villager.setHealth(100.0F);
                    villager.addPotionEffect(new net.minecraft.potion.PotionEffect(
                        net.minecraft.init.MobEffects.RESISTANCE, 1000000, 4, false, false));
                    if (world.spawnEntity(villager)) {
                        spawnedV++;
                    }
                }
                int spawnedZ = 0;
                for (int i = 0; i < zombies; i++) {
                    double x = baseX + 18.0D + (i % 10) * 1.2D;
                    double z = baseZ + 18.0D + (i / 10) * 1.2D;
                    double y = world.getHeight((int) Math.floor(x), (int) Math.floor(z));
                    net.minecraft.entity.monster.EntityZombie zombie = new net.minecraft.entity.monster.EntityZombie(world);
                    zombie.setLocationAndAngles(x, y, z, 0.0F, 0.0F);
                    zombie.enablePersistence();
                    if (world.spawnEntity(zombie)) {
                        spawnedZ++;
                    }
                }
                com.lisheng.fasterentity.FasterEntity.LOGGER.info(
                    "[fasterentity] devspawn done: villagers={} zombies={} spawn={},{},{}",
                    spawnedV, spawnedZ, spawn.getX(), spawn.getY(), spawn.getZ());
            }
        });
    }

    private static boolean applyToggle(String name, boolean value) {
        if ("aiTasks".equalsIgnoreCase(name)) {
            FeatureFlags.aiTaskOptimization = value;
        } else if ("entityQuery".equalsIgnoreCase(name)) {
            FeatureFlags.entityQueryOptimization = value;
        } else if ("broadphase".equalsIgnoreCase(name)) {
            FeatureFlags.entityBroadphase = value;
        } else if ("collision".equalsIgnoreCase(name)) {
            FeatureFlags.collisionOptimization = value;
        } else if ("entityData".equalsIgnoreCase(name)) {
            FeatureFlags.fastEntityData = value;
        } else if ("pathOpt".equalsIgnoreCase(name)) {
            FeatureFlags.pathOptimization = value;
        } else if ("chunkLookup".equalsIgnoreCase(name)) {
            FeatureFlags.chunkLookupOptimization = value;
        } else if ("villageScan".equalsIgnoreCase(name)) {
            FeatureFlags.villageScanOptimization = value;
        } else if ("tickOpt".equalsIgnoreCase(name)) {
            FeatureFlags.tickOptimization = value;
        } else if ("verify".equalsIgnoreCase(name)) {
            FeatureFlags.verifyMode = value;
        } else {
            return false;
        }
        return true;
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args,
                                          @Nullable BlockPos pos) {
        if (args.length == 1) {
            return getListOfStringsMatchingLastWord(args, "help", "status", "perf", "toggle", "resetflags", "sample");
        }
        if (args.length == 2 && "toggle".equalsIgnoreCase(args[0])) {
            return getListOfStringsMatchingLastWord(args, TOGGLE_NAMES);
        }
        if (args.length == 3 && "toggle".equalsIgnoreCase(args[0])) {
            return getListOfStringsMatchingLastWord(args, "true", "false");
        }
        return Collections.emptyList();
    }
}
