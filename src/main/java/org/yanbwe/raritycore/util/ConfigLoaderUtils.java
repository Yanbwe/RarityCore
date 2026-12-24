package org.yanbwe.raritycore.util;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraftforge.registries.ForgeRegistries;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.registry.RarityManualLayer;

import java.io.BufferedReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Shared parsers for JSON rarity configuration files. */
public final class ConfigLoaderUtils {
    private static final Gson GSON = new Gson();

    private ConfigLoaderUtils() {}

    /** Production entry point: only registered, non-air items are accepted. */
    public static boolean loadIntoManualLayer(Path configFile, String fileName, RarityManualLayer.Builder sink) {
        return parseFile(configFile, fileName, sink, ConfigLoaderUtils::isRegisteredItem);
    }

    public static boolean isRegisteredItem(ResourceLocation itemId) {
        Item item = ForgeRegistries.ITEMS.getValue(itemId);
        return item != null && !itemId.equals(ForgeRegistries.ITEMS.getDefaultKey());
    }

    /**
     * Pure file parser with an injectable item predicate. Used by production loaders and the
     * runtime fixture, so candidate atomicity and value rules can be tested without booting Forge.
     */
    public static boolean parseFile(Path configFile, String fileName, RarityManualLayer.Builder sink,
                                    java.util.function.Predicate<ResourceLocation> validItem) {
        if (configFile == null || sink == null || validItem == null) return false;
        RarityManualLayer.Builder local = RarityManualLayer.builder();
        try (BufferedReader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            JsonElement parsed = GSON.fromJson(reader, JsonElement.class);
            if (parsed == null || !parsed.isJsonObject()) {
                RarityCore.LOGGER.warn("Config file {} is empty or not a JSON object", fileName);
                return false;
            }
            JsonObject jsonObject = parsed.getAsJsonObject();
            int loaded = 0;
            for (String itemIdString : jsonObject.keySet()) {
                JsonElement rarityElement = jsonObject.get(itemIdString);
                if (rarityElement == null || !rarityElement.isJsonPrimitive() || !rarityElement.getAsJsonPrimitive().isNumber()) {
                    RarityCore.LOGGER.warn("Invalid rarity data format for item '{}' in file '{}'", itemIdString, fileName);
                    continue;
                }
                int rarity;
                try {
                    BigDecimal decimal = rarityElement.getAsJsonPrimitive().getAsBigDecimal();
                    rarity = decimal.intValueExact();
                } catch (ArithmeticException | NumberFormatException e) {
                    RarityCore.LOGGER.warn("Invalid rarity value '{}' for item '{}' in file '{}'", rarityElement, itemIdString, fileName);
                    continue;
                }
                if (rarity < 0) {
                    RarityCore.LOGGER.warn("Invalid negative rarity {} for item '{}' in file '{}'", rarity, itemIdString, fileName);
                    continue;
                }
                ResourceLocation itemId = ResourceLocation.tryParse(itemIdString);
                if (itemId == null) {
                    RarityCore.LOGGER.warn("Invalid item id '{}' in file '{}'", itemIdString, fileName);
                    continue;
                }
                if (!validItem.test(itemId)) {
                    RarityCore.LOGGER.warn("Unknown item '{}' in file '{}'", itemIdString, fileName);
                    continue;
                }
                if (rarity == 0) local.remove(itemId); else local.put(itemId, rarity);
                loaded++;
            }
            sink.merge(local.build());
            RarityCore.LOGGER.info("Loaded {} entries from config file: {}", loaded, fileName);
            return true;
        } catch (IOException | JsonParseException | IllegalStateException e) {
            RarityCore.LOGGER.error("Cannot read or parse config file {}; its entries were not applied", configFile, e);
            return false;
        }
    }
}