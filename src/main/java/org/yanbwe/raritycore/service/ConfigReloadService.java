package org.yanbwe.raritycore.service;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.calc.AutoRarityConfigManager;
import org.yanbwe.raritycore.config.ClientConfigManager;
import org.yanbwe.raritycore.config.FinalRarityConfigFolderLoader;
import org.yanbwe.raritycore.config.RarityConfigLoader;
import org.yanbwe.raritycore.config.RarityStyleConfigManager;
import org.yanbwe.raritycore.config.ServerConfigManager;
import org.yanbwe.raritycore.config.TagRarityConfigManager;
import org.yanbwe.raritycore.nbtmatching.NbtConfigLoader;
import org.yanbwe.raritycore.nbtmatching.SimpleNbtCache;
import org.yanbwe.raritycore.network.NbtSyncManager;
import org.yanbwe.raritycore.network.RaritySyncPacket;
import org.yanbwe.raritycore.network.SyncManager;
import org.yanbwe.raritycore.registry.RarityManualLayer;
import org.yanbwe.raritycore.registry.RarityRegistry;
import org.yanbwe.raritycore.util.CacheRefreshCoordinator;
import org.yanbwe.raritycore.util.ServerThreadExecutor;
import org.yanbwe.raritycore.util.StarDisplayManager;

import java.util.List;
import java.util.Map;

/** Unified, server-thread-only config reload pipeline. */
public class ConfigReloadService {

    public static void reloadAllConfigs(CommandSourceStack source, boolean isStartup) {
        if (!ServerThreadExecutor.isServerThread()) {
            MinecraftServer server = ServerThreadExecutor.currentServer();
            if (server != null) {
                server.execute(() -> reloadAllConfigs(source, isStartup));
                return;
            }
        }
        try {
            RarityCore.LOGGER.info("Starting {} config reload process", isStartup ? "startup" : "manual");
            if (source != null) sendProgressMessage(source, Component.translatable("rarity.core.reload_starting_all"));

            ServerConfigManager.loadServerConfig();
            if (source != null) sendProgressMessage(source, Component.translatable("rarity.core.loading_client_config"));

            int oldDefault = RarityStyleConfigManager.getDefaultsNoRarityDefaultRarity();
            List<RaritySyncPacket.TagRuleEntry> oldTagRules = TagRarityConfigManager.getSyncedRules();
            ClientConfigManager.loadClientConfig();
            RarityStyleConfigManager.loadConfig();
            StarDisplayManager.getInstance().reloadConfiguration();
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.post(
                    new org.yanbwe.raritycore.event.RarityConfigReloadEvent.Client(isStartup, source));
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.post(
                    new org.yanbwe.raritycore.event.RarityStyleReloadEvent(-1, false));

            TagRarityConfigManager.loadConfig();
            List<RaritySyncPacket.TagRuleEntry> newTagRules = TagRarityConfigManager.getSyncedRules();
            boolean tagRulesChanged = !oldTagRules.equals(newTagRules);
            int newDefault = RarityStyleConfigManager.getDefaultsNoRarityDefaultRarity();
            boolean defaultChanged = oldDefault != newDefault;

            if (source != null) sendProgressMessage(source, Component.translatable("rarity.core.loading_nbt_config"));
            NbtConfigLoader.loadAllConfigs();
            SimpleNbtCache.reinitializeCache();
            if (!isStartup) NbtSyncManager.syncNbtRulesToAllPlayers();

            // Build both rarity layers as candidates. Main/folder IO failure discards the whole
            // manual candidate; an auto parse failure keeps only the old auto layer.
            RarityManualLayer.Builder manualCandidateBuilder = RarityManualLayer.builder();
            boolean mainOk = RarityConfigLoader.loadInto(manualCandidateBuilder);
            boolean folderOk = mainOk && FinalRarityConfigFolderLoader.loadInto(manualCandidateBuilder);
            RarityManualLayer manualCandidate = mainOk && folderOk ? manualCandidateBuilder.build() : null;
            if (!mainOk) RarityCore.LOGGER.warn("FinalRarity.json could not be loaded; retaining previous manual layer");
            if (mainOk && !folderOk) RarityCore.LOGGER.warn("FinalRarityConfig folder could not be read; retaining previous manual layer");
            Map<net.minecraft.resources.ResourceLocation, Integer> autoCandidate = AutoRarityConfigManager.parseAutoRarityConfig();
            if (autoCandidate == null) RarityCore.LOGGER.warn("auto_rarity.json could not be parsed; retaining previous auto layer");

            boolean registryChanged = RarityRegistry.applyConfigReload(manualCandidate, autoCandidate);
            // Reload publishes a full snapshot. Drop older queued deltas from commands/edit mode so
            // a late timer cannot overwrite that snapshot on remote clients.
            SyncManager.clearChangeBuffer();
            boolean clientDataChanged = registryChanged || defaultChanged || tagRulesChanged;
            // applyConfigReload performs the single cache rebuild after a registry commit.
            if (!registryChanged) CacheRefreshCoordinator.coordinateRefresh();
            if (clientDataChanged && !registryChanged) SyncManager.bumpConfigVersion();

            if (!isStartup && clientDataChanged) {
                SyncManager.syncRarityToClientsWithRetry(RarityRegistry.getItemRarityMap(),
                        RarityRegistry.getAutoRarityMap(), TagRarityConfigManager.getSyncedRules());
            }

            if (source != null) sendCompletionMessage(source);
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.post(
                    new org.yanbwe.raritycore.event.RarityConfigReloadEvent.Server(isStartup, source));
            RarityCore.LOGGER.info("Config reload process completed (registryChanged={}, defaultChanged={}, tagRulesChanged={})",
                    registryChanged, defaultChanged, tagRulesChanged);
        } catch (Exception e) {
            RarityCore.LOGGER.error("Error occurred during config reload process", e);
            if (source != null) {
                source.sendFailure(Component.translatable("rarity.core.config_reload_failed", e.getMessage())
                        .withStyle(ChatFormatting.RED));
            }
        }
    }

    private static void sendProgressMessage(CommandSourceStack source, Component message) {
        source.sendSuccess(() -> message.copy().withStyle(ChatFormatting.YELLOW), false);
    }

    private static void sendCompletionMessage(CommandSourceStack source) {
        source.sendSuccess(() -> Component.translatable("rarity.core.config_reload_complete")
                .withStyle(ChatFormatting.GREEN), false);
    }

    public static void reloadOnStartup() {
        reloadAllConfigs(null, true);
    }

    public static void reloadFromCommand(CommandSourceStack source) {
        reloadAllConfigs(source, false);
    }
}
