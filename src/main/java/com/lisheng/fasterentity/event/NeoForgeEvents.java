package com.lisheng.fasterentity.event;

import com.lisheng.fasterentity.FasterEntity;
import com.lisheng.fasterentity.async.AsyncPathExecutor;
import com.lisheng.fasterentity.diag.PathStats;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;

/**
 * NeoForge 游戏总线：服务器停止时关闭寻路工作线程池（下次提交会自动重建，单机重开存档不会残留旧线程）。
 */
@EventBusSubscriber(modid = FasterEntity.MODID)
public final class NeoForgeEvents {

    private NeoForgeEvents() {
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        AsyncPathExecutor.shutdown();
        FasterEntity.LOGGER.info("[fasterentity] 服务器停止，寻路工作线程池已关闭。累计统计：{}", PathStats.summaryLine());
    }
}
