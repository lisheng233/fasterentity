package com.lisheng.fasterentity.event;

import com.lisheng.fasterentity.FasterEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;

/**
 * mod 总线：配置加载/重载时把配置同步到运行期开关（FeatureFlags / 线程池）。
 */
@EventBusSubscriber(modid = FasterEntity.MODID)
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
