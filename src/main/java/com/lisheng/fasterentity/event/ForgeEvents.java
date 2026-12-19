package com.lisheng.fasterentity.event;

import com.lisheng.fasterentity.FasterEntity;
import com.lisheng.fasterentity.async.AsyncPathExecutor;
import com.lisheng.fasterentity.diag.PathStats;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Forge 总线：服务器停止时关闭寻路工作线程池（下次提交会自动重建，单机重开存档不会残留旧线程）。
 */
@Mod.EventBusSubscriber(modid = FasterEntity.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ForgeEvents {

    private ForgeEvents() {
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        AsyncPathExecutor.shutdown();
        FasterEntity.LOGGER.info("[fasterentity] 服务器停止，寻路工作线程池已关闭。累计统计：{}", PathStats.summaryLine());
    }
}
