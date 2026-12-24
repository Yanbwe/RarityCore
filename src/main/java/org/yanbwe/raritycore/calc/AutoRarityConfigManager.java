package org.yanbwe.raritycore.calc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraftforge.registries.ForgeRegistries;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.registry.RarityRegistry;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Loads and writes the automatic rarity layer without clearing valid previous data. */
public class AutoRarityConfigManager {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path AUTO_CONFIG_DIR = Paths.get("config/raritycore/auto");
    private static final Path AUTO_RARITY_FILE = AUTO_CONFIG_DIR.resolve("auto_rarity.json");

    public static Path getAutoConfigDirPath() { return AUTO_CONFIG_DIR; }
    public static Path getAutoRarityFilePath() { return AUTO_RARITY_FILE; }

    /**
     * Parses a complete candidate map without touching the registry.
     * Missing/empty means an intentional empty layer; read/parse failure returns null (retain old layer).
     */
    public static Map<ResourceLocation, Integer> parseAutoRarityConfig() {
        try {
            if (!Files.exists(AUTO_RARITY_FILE)) return Map.of();
            String content = Files.readString(AUTO_RARITY_FILE, StandardCharsets.UTF_8);
            if (content.trim().isEmpty()) return Map.of();
            JsonElement parsed = JsonParser.parseString(content);
            if (!parsed.isJsonObject()) {
                RarityCore.LOGGER.error("Auto rarity config {} is not a JSON object; keeping previous auto layer", AUTO_RARITY_FILE);
                return null;
            }
            JsonObject json = parsed.getAsJsonObject();
            Map<ResourceLocation, Integer> next = new HashMap<>();
            for (String key : json.keySet()) {
                try {
                    JsonElement value = json.get(key);
                    if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) continue;
                    ResourceLocation itemId = ResourceLocation.tryParse(key);
                    int rarity = value.getAsBigDecimal().intValueExact();
                    if (itemId == null || rarity < 1) continue;
                    Item item = ForgeRegistries.ITEMS.getValue(itemId);
                    if (item == null || itemId.equals(ForgeRegistries.ITEMS.getDefaultKey())) continue;
                    next.put(itemId, rarity);
                } catch (Exception e) {
                    RarityCore.LOGGER.warn("Invalid auto rarity entry '{}'; skipped", key);
                }
            }
            RarityCore.LOGGER.info("Parsed {} auto rarity entries from {}", next.size(), AUTO_RARITY_FILE);
            return next;
        } catch (Exception e) {
            RarityCore.LOGGER.error("Failed to parse auto rarity config; keeping previous auto layer", e);
            return null;
        }
    }

    /** Standalone loader wrapper; the full reload pipeline commits manual + auto in one candidate transaction. */
    public static boolean loadAutoRarityConfig() {
        Map<ResourceLocation, Integer> next = parseAutoRarityConfig();
        if (next == null) return false;
        RarityRegistry.replaceAutoRarities(next);
        return true;
    }

    public static void cleanupAutoNbtFiles() {
        if (!Files.exists(AUTO_CONFIG_DIR)) return;
        try (Stream<Path> stream = Files.list(AUTO_CONFIG_DIR)) {
            stream.filter(p -> p.getFileName().toString().startsWith("auto_")
                    && !p.getFileName().toString().equals("auto_rarity.json"))
                    .forEach(p -> {
                        try { Files.delete(p); } catch (IOException e) { RarityCore.LOGGER.debug("Failed to delete old auto file {}", p, e); }
                    });
        } catch (Exception e) {
            RarityCore.LOGGER.error("Failed to cleanup auto NBT files", e);
        }
    }

    public static List<ResourceLocation> deleteAutoRarityFile() {
        List<ResourceLocation> removedIds = new ArrayList<>();
        try {
            if (!Files.exists(AUTO_RARITY_FILE)) return removedIds;
            String content = Files.readString(AUTO_RARITY_FILE, StandardCharsets.UTF_8);
            if (!content.trim().isEmpty()) {
                JsonElement parsed = JsonParser.parseString(content);
                if (parsed.isJsonObject()) {
                    for (String key : parsed.getAsJsonObject().keySet()) {
                        ResourceLocation id = ResourceLocation.tryParse(key);
                        if (id != null) removedIds.add(id);
                    }
                }
            }
            Files.delete(AUTO_RARITY_FILE);
            RarityCore.LOGGER.info("Deleted auto rarity file: {}", AUTO_RARITY_FILE);
        } catch (Exception e) {
            RarityCore.LOGGER.error("Failed to delete auto rarity file", e);
        }
        return removedIds;
    }

    public static void writeAutoRarityJson(Map<Item, Integer> computedRarities) {
        try {
            Files.createDirectories(AUTO_CONFIG_DIR);
            if (computedRarities == null || computedRarities.isEmpty()) {
                RarityCore.LOGGER.warn("No items to write in auto_rarity.json!");
                return;
            }
            JsonObject jsonObject = new JsonObject();
            int writtenCount = 0;
            for (Map.Entry<Item, Integer> entry : computedRarities.entrySet()) {
                if (entry.getValue() == null || entry.getValue() < 1) continue;
                ResourceLocation itemId = ForgeRegistries.ITEMS.getKey(entry.getKey());
                if (itemId != null) {
                    jsonObject.addProperty(itemId.toString(), entry.getValue());
                    writtenCount++;
                }
            }
            try (OutputStreamWriter writer = new OutputStreamWriter(Files.newOutputStream(AUTO_RARITY_FILE), StandardCharsets.UTF_8)) {
                GSON.toJson(jsonObject, writer);
            }
            RarityCore.LOGGER.info("Wrote auto rarity config: {} items to {}", writtenCount, AUTO_RARITY_FILE);
        } catch (IOException e) {
            RarityCore.LOGGER.error("Failed to write auto rarity config", e);
        }
    }
}