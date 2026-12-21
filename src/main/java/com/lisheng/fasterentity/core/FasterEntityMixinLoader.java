package com.lisheng.fasterentity.core;

import net.minecraftforge.fml.common.FMLLog;
import net.minecraftforge.fml.relauncher.IFMLLoadingPlugin;

import javax.annotation.Nullable;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * FML core plugin for Minecraft 1.12.2.
 *
 * <p>MixinBooter (SortingIndex = Integer.MIN_VALUE) initializes Mixin 0.8.5 before this plugin runs.
 * This class intentionally does NOT reference any MixinBooter interface at class-load time so that jar scan
 * order in the mods folder never matters (a coremod implementing IEarlyMixinLoader would fail to load if its
 * jar is scanned before MixinBooter). Instead, {@code injectData} registers our mixin configuration through
 * Mixin's {@code Mixins.addConfiguration} after MixinBooter has bootstrapped the Mixin subsystem.
 */
@IFMLLoadingPlugin.MCVersion("1.12.2")
@IFMLLoadingPlugin.Name("FasterEntityMixinLoader")
@IFMLLoadingPlugin.SortingIndex(1000)
public final class FasterEntityMixinLoader implements IFMLLoadingPlugin {

    @Override
    public String[] getASMTransformerClass() {
        return new String[0];
    }

    @Nullable
    @Override
    public String getModContainerClass() {
        return null;
    }

    @Nullable
    @Override
    public String getSetupClass() {
        return null;
    }

    @Override
    public void injectData(Map<String, Object> data) {
        try {
            Class<?> mixins = Class.forName("org.spongepowered.asm.mixin.Mixins");
            Method addConfiguration = mixins.getMethod("addConfiguration", String.class);
            addConfiguration.invoke(null, "mixins.fasterentity.json");
            FMLLog.log.info("[fasterentity] Mixin config registered: mixins.fasterentity.json");
        } catch (Throwable t) {
            FMLLog.log.error("[fasterentity] Unable to register mixin config (MixinBooter / Mixin not initialized?)", t);
        }
    }

    @Nullable
    @Override
    public String getAccessTransformerClass() {
        return null;
    }
}
