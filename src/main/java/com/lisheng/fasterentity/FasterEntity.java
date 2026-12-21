package com.lisheng.fasterentity;

import com.lisheng.fasterentity.command.FasterEntityCommand;
import com.lisheng.fasterentity.config.FasterEntityConfig;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod(
    modid = FasterEntity.MODID,
    name = "FasterEntity",
    version = FasterEntity.VERSION,
    acceptedMinecraftVersions = "[1.12.2]",
    dependencies = "required-after:mixinbooter;required-after:forge@[14.23.5.2860,)"
)
public class FasterEntity {

    public static final String MODID = "fasterentity";
    public static final String VERSION = "1.12.2-1.0.0";
    public static final Logger LOGGER = LogManager.getLogger("fasterentity");
    public static FasterEntity instance;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        instance = this;
        net.minecraftforge.common.ForgeChunkManager.setForcedChunkLoadingCallback(this,
            new net.minecraftforge.common.ForgeChunkManager.LoadingCallback() {
                @Override
                public void ticketsLoaded(java.util.List<net.minecraftforge.common.ForgeChunkManager.Ticket> tickets,
                                          net.minecraft.world.World world) {
                }
            });
        FasterEntityConfig.load(event.getModConfigurationDirectory());
        FeatureFlags.applyConfig();
        if (FeatureFlags.logStartupStatus) {
            LOGGER.info("[fasterentity] {} loaded; flags: {}", VERSION, FeatureFlags.describe());
        }
    }

    @Mod.EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new FasterEntityCommand());
    }
}
