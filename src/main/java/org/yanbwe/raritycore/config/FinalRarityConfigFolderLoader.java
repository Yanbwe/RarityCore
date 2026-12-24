package org.yanbwe.raritycore.config;

import net.minecraft.resources.ResourceLocation;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.registry.RarityManualLayer;
import org.yanbwe.raritycore.util.ConfigLoaderUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Loads FinalRarityConfig/*.json in stable filename order into a candidate layer.
 * Malformed individual files are skipped; failure to list or create the directory fails the call.
 */
public class FinalRarityConfigFolderLoader {

    public static boolean loadInto(RarityManualLayer.Builder sink) {
        return loadInto(sink, ConfigManager.getFinalRarityConfigFolderPath(), ConfigLoaderUtils::isRegisteredItem);
    }

    /** Testable form with an explicit directory and item predicate; production uses the configured folder. */
    public static boolean loadInto(RarityManualLayer.Builder sink, Path folder, java.util.function.Predicate<ResourceLocation> validItem) {
        if (sink == null || folder == null || validItem == null) return false;
        try {
            Files.createDirectories(folder);
        } catch (IOException e) {
            RarityCore.LOGGER.error("Cannot create FinalRarityConfig directory {}", folder, e);
            return false;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(folder)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            RarityCore.LOGGER.error("Cannot list FinalRarityConfig directory {}; keeping previous manual layer", folder, e);
            return false;
        }
        RarityCore.LOGGER.info("Found {} JSON files in FinalRarityConfig folder", files.size());
        for (Path file : files) {
            if (!ConfigLoaderUtils.parseFile(file, file.getFileName().toString(), sink, validItem)) {
                RarityCore.LOGGER.warn("Skipped invalid FinalRarityConfig file {}", file);
            }
        }
        return true;
    }
}