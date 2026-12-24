package org.yanbwe.raritycore.event;

import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.AddReloadListenerEvent;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.yanbwe.raritycore.cache.DualCacheManager;
import org.yanbwe.raritycore.nbtmatching.SimpleNbtCache;
import org.yanbwe.raritycore.edit.EditModeManager;
import org.yanbwe.raritycore.nbtmatching.NbtRarityMatcher;
import org.yanbwe.raritycore.network.SyncManager;
import org.yanbwe.raritycore.registry.RarityRegistry;
import org.yanbwe.raritycore.service.ServiceFactory;

/**
 * RarityCore 事件处理器
 * 负责处理所有事件监听
 */
public class RarityCoreEventHandler {

    @SubscribeEvent
    public void addReloadListeners(AddReloadListenerEvent event) {
        ServiceFactory factory = ServiceFactory.getInstance();
        event.addListener(factory.getRarityDataLoader());
        event.addListener(factory.createNbtConfigLoader());
    }

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        // Begin the authoritative sync session before any reload/scheduled work can enqueue.
        SyncManager.beginServerSession(event.getServer());
        ServiceFactory factory = ServiceFactory.getInstance();
        factory.getSchedulerService().startScheduledTasks();
        org.yanbwe.raritycore.service.ConfigReloadService.reloadOnStartup();
    }

    @SubscribeEvent
    public void onServerStopped(ServerStoppedEvent event) {
        try {
            ServiceFactory factory = ServiceFactory.getInstance();
            factory.getSchedulerService().stopScheduledTasks();
            org.yanbwe.raritycore.calc.AutoRarityCalculator.resetForServerStop();
            // Clears batch, timers, per-player baselines, epoch/revision and any client override.
            SyncManager.endServerSession();
            // The common static client state must not keep server-synced rules or UI state alive.
            NbtRarityMatcher.clearAllRules();
            SimpleNbtCache.reinitializeCache();
            DualCacheManager.handleConfigReload();
            EditModeManager.reset();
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
            // A reconnect is a new connection generation: discard old baselines/retries first.
            SyncManager.onPlayerLogin(serverPlayer);
            SyncManager.syncRarityToPlayer(serverPlayer,
                    RarityRegistry.getItemRarityMap(),
                    RarityRegistry.getAutoRarityMap(),
                    org.yanbwe.raritycore.config.TagRarityConfigManager.getSyncedRules());
            org.yanbwe.raritycore.network.NbtSyncManager.syncNbtRulesToPlayer(serverPlayer);
        }
    }

    @SubscribeEvent
    public void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer serverPlayer) {
            SyncManager.onPlayerLogout(serverPlayer);
            EditModeManager.reset();
        }
    }
}
