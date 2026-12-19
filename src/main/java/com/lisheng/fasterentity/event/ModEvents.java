package com.lisheng.fasterentity.event;

import com.lisheng.fasterentity.FasterEntity;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;

/**
 * mod 总线：配置加载/重载时把配置同步到运行期开关（FeatureFlags / 线程池）。
 */
@Mod.EventBusSubscriber(modid = FasterEntity.MODID, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class ModEvents {

    private ModEvents() {
    }

    @SubscribeEvent
    public static void onConfigLoading(ModConfigEvent.Loading event) {
        if (event.getConfig().getType() == ModConfig.Type.COMMON) {
            FasterEntity.onConfigChanged("config-loading");
        }
    }

    @SubscribeEvent
    public static void onConfigReloading(ModConfigEvent.Reloading event) {
        if (event.getConfig().getType() == ModConfig.Type.COMMON) {
            FasterEntity.onConfigChanged("config-reloading");
        }
    }
}
