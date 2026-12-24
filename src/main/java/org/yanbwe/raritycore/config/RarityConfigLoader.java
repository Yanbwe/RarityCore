package org.yanbwe.raritycore.config;

import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.registry.RarityManualLayer;
import org.yanbwe.raritycore.util.ConfigLoaderUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Loads the highest-priority manual source, FinalRarity.json, into a candidate layer. */
public class RarityConfigLoader {

    /** @return false when the directory/file could not be prepared or parsed; sink is unchanged on failure */
    public static boolean loadInto(RarityManualLayer.Builder sink) {
        Path configDir = ConfigManager.getConfigDirPath();
        try {
            Files.createDirectories(configDir);
        } catch (IOException e) {
            RarityCore.LOGGER.error("Cannot create config directory {}", configDir, e);
            return false;
        }
        Path configFile = ConfigManager.getFinalRarityConfigPath();
        if (!Files.exists(configFile)) {
            try {
                Files.writeString(configFile, "{}", StandardCharsets.UTF_8);
                RarityCore.LOGGER.info("Created default rarity config {}", configFile);
            } catch (IOException e) {
                RarityCore.LOGGER.error("Cannot create default rarity config {}", configFile, e);
                return false;
            }
        }
        return ConfigLoaderUtils.loadIntoManualLayer(configFile, configFile.getFileName().toString(), sink);
    }
}
