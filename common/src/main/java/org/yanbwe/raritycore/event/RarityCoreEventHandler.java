package org.yanbwe.raritycore.event;

import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.AddServerReloadListenersEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import org.yanbwe.raritycore.service.ConfigReloadService;
import org.yanbwe.raritycore.service.ServiceFactory;

public class RarityCoreEventHandler {

    private static final Identifier RARITY_DATA_LOADER_KEY = Identifier.fromNamespaceAndPath("raritycore", "rarity");
    private static final Identifier ITEM_DATA_CONFIG_LOADER_KEY = Identifier.fromNamespaceAndPath("raritycore", "item_data_matches");

    private org.yanbwe.raritycore.tick.ServerTickListener serverTickListener;

    @SubscribeEvent
    public void addReloadListeners(AddServerReloadListenersEvent event) {
        ServiceFactory factory = ServiceFactory.getInstance();
        event.addListener(RARITY_DATA_LOADER_KEY, factory.getRarityDataLoader());

        event.addListener(ITEM_DATA_CONFIG_LOADER_KEY, factory.createItemDataConfigLoader());

        // CacheInvalidationListener 已通过 @EventBusSubscriber 注解自动注册
        // 此处不再手动注册，避免重复订阅导致每个事件触发多次
        // ItemDataConfigLoader.loadAllConfigs() 已移至 ConfigReloadService.reloadOnStartup() 统一管理
    }

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        ServiceFactory factory = ServiceFactory.getInstance();
        // 服务器启动时执行完整配置重载（此时所有模组物品已注册，保证模组物品的稀有度配置正确加载）
        ConfigReloadService.reloadOnStartup();
        factory.getSchedulerService().startScheduledTasks();

        serverTickListener = new org.yanbwe.raritycore.tick.ServerTickListener();
        NeoForge.EVENT_BUS.register(serverTickListener);

        // 服务器启动/重载后重置网络调度器状态，避免旧残留
        org.yanbwe.raritycore.network.DelayedSyncManager.reset();
    }

    @SubscribeEvent
    public void onServerStopped(ServerStoppedEvent event) {
        try {
            ServiceFactory factory = ServiceFactory.getInstance();
            factory.getSchedulerService().stopScheduledTasks();

            if (serverTickListener != null) {
                NeoForge.EVENT_BUS.unregister(serverTickListener);
                serverTickListener = null;
            }

            org.yanbwe.raritycore.calc.AutoRarityCalculator.resetForServerStop();
            org.yanbwe.raritycore.network.SyncManager.clearChangeBuffer();
            org.yanbwe.raritycore.network.SyncBatchManager.clearAllOperations();

            org.yanbwe.raritycore.network.DelayedSyncManager.shutdown();
            org.yanbwe.raritycore.network.ItemDataSyncManager.shutdown();
            org.yanbwe.raritycore.network.NetworkRetryManager.shutdown();
        } catch (NoClassDefFoundError | Exception e) {
            org.yanbwe.raritycore.RarityCore.LOGGER.debug("Error during server stop cleanup: {}", e.getMessage());
        }
    }

    @SubscribeEvent
    public void registerCommands(RegisterCommandsEvent event) {
        org.yanbwe.raritycore.command.RarityCoreCommands.register(event.getDispatcher());
    }

    @SubscribeEvent
    public void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer serverPlayer) {
            org.yanbwe.raritycore.network.SyncManager.syncRarityToPlayer(serverPlayer,
                org.yanbwe.raritycore.registry.RarityRegistry.getItemRarityMap(),
                org.yanbwe.raritycore.registry.RarityRegistry.getAutoRarityMap(),
                org.yanbwe.raritycore.config.TagRarityLoader.getSyncedRules());

            org.yanbwe.raritycore.network.ItemDataSyncManager.syncItemDataRulesToPlayer(serverPlayer);
        }
    }
}
