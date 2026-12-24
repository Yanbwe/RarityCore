package org.yanbwe.raritycore.client;

import net.minecraft.world.item.Item;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.cache.DualCacheManager;
import org.yanbwe.raritycore.nbtmatching.SimpleNbtCache;
import org.yanbwe.raritycore.edit.EditModeManager;
import org.yanbwe.raritycore.edit.EditModeEventHandler;
import org.yanbwe.raritycore.event.RarityChangeEvent;
import org.yanbwe.raritycore.nbtmatching.NbtConfigLoader;
import org.yanbwe.raritycore.nbtmatching.NbtRarityMatcher;
import org.yanbwe.raritycore.network.DelayedSyncManager;
import org.yanbwe.raritycore.network.NetworkRetryManager;
import org.yanbwe.raritycore.network.RaritySyncPacket;
import org.yanbwe.raritycore.network.SyncBatchManager;
import org.yanbwe.raritycore.registry.RarityRegistry;
import org.yanbwe.raritycore.util.CacheRefreshCoordinator;

/**
 * 缓存失效监听器
 * 监听多种事件并及时使缓存失效
 */
@Mod.EventBusSubscriber(modid = RarityCore.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public class CacheInvalidationListener {

    @SubscribeEvent
    public static void onRarityChange(RarityChangeEvent event) {
        try {
            Item item = event.getItem();
            if (item != null) {
                CacheRefreshCoordinator.coordinateRefresh();
            }
        } catch (Exception e) {
            RarityCore.LOGGER.error("Error handling rarity change event", e);
        }
    }

    public static void onClientConfigChange() {
        try {
            CacheRefreshCoordinator.coordinateRefresh();
        } catch (Exception e) {
            RarityCore.LOGGER.error("Error handling client config change", e);
        }
    }

    public static void onNetworkSync() {
        try {
            CacheRefreshCoordinator.coordinateRefresh();
        } catch (Exception e) {
            RarityCore.LOGGER.error("Error handling network sync", e);
        }
    }

    /**
     * Always drops the network baseline so a reconnect must receive a fresh full snapshot.
     * Only a standalone client (no logical server, i.e. a remote-server connection) also clears
     * the client-side registry layers, default override, synced NBT rules, caches, edit state and
     * pending sync work. Integrated-host state belongs to the running server and is cleaned by
     * its ServerStopped lifecycle instead.
     */
    @SubscribeEvent
    public static void onClientDisconnect(ClientPlayerNetworkEvent.LoggingOut event) {
        RaritySyncPacket.resetClientVersion();
        if (ServerLifecycleHooks.getCurrentServer() != null) {
            RarityCore.LOGGER.debug("Client network baseline reset; integrated-host state left intact");
            return;
        }

        RarityCore.LOGGER.debug("Standalone client disconnect: clearing server-synced rarity state");
        try {
            RarityRegistry.clearClientSyncState();
            RarityRegistry.clearSyncedNoRarityDefault();
        } catch (RuntimeException e) {
            RarityCore.LOGGER.error("Failed to clear client rarity registry on disconnect", e);
        }
        try {
            NbtRarityMatcher.clearAllRules();
            NbtConfigLoader.loadAllConfigs();
            SimpleNbtCache.reinitializeCache();
        } catch (RuntimeException e) {
            RarityCore.LOGGER.error("Failed to restore local NBT rules on disconnect", e);
        }
        try {
            DualCacheManager.handleConfigReload();
        } catch (RuntimeException e) {
            RarityCore.LOGGER.error("Failed to rebuild client caches on disconnect", e);
        }
        EditModeManager.reset();
        EditModeEventHandler.resetPanelState();
        SyncBatchManager.clearAllOperations();
        DelayedSyncManager.shutdown();
        NetworkRetryManager.shutdown();
    }
}
