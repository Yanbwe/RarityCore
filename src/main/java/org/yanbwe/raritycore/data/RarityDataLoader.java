package org.yanbwe.raritycore.data;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.item.Item;
import net.minecraftforge.registries.ForgeRegistries;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.registry.RarityRegistry;

import javax.annotation.Nonnull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads item rarities from data packs as a complete candidate. Manual layers are applied later
 * and always win; this class never reads the manual mirror to decide precedence.
 */
public class RarityDataLoader extends SimpleJsonResourceReloadListener {
    public static final RarityDataLoader INSTANCE = new RarityDataLoader();

    public RarityDataLoader() {
        super(new Gson(), "rarity");
    }

    @Override
    protected void apply(@Nonnull Map<ResourceLocation, JsonElement> jsons, @Nonnull ResourceManager resourceManager, @Nonnull ProfilerFiller profiler) {
        Map<ResourceLocation, Integer> candidate = new LinkedHashMap<>();
        List<ResourceLocation> files = new ArrayList<>(jsons.keySet());
        files.sort(Comparator.comparing(ResourceLocation::toString));
        for (ResourceLocation location : files) {
            JsonElement element = jsons.get(location);
            if (element == null || !element.isJsonObject()) {
                RarityCore.LOGGER.warn("Invalid format in rarity data file '{}', expected JSON object", location);
                continue;
            }
            JsonObject jsonObject = element.getAsJsonObject();
            for (Map.Entry<String, JsonElement> itemEntry : jsonObject.entrySet()) {
                String itemIdString = itemEntry.getKey();
                JsonElement rarityElement = itemEntry.getValue();
                if (rarityElement == null || !rarityElement.isJsonPrimitive() || !rarityElement.getAsJsonPrimitive().isNumber()) {
                    RarityCore.LOGGER.warn("Invalid rarity data format for item '{}' in rarity data file '{}'", itemIdString, location);
                    continue;
                }
                try {
                    int rarity = rarityElement.getAsBigDecimal().intValueExact();
                    ResourceLocation itemId = ResourceLocation.tryParse(itemIdString);
                    if (itemId == null) {
                        RarityCore.LOGGER.warn("Invalid item id '{}' in rarity data file '{}'", itemIdString, location);
                        continue;
                    }
                    Item item = ForgeRegistries.ITEMS.getValue(itemId);
                    if (item == null || itemId.equals(ForgeRegistries.ITEMS.getDefaultKey())) {
                        RarityCore.LOGGER.warn("Unknown item '{}' in rarity data file '{}'", itemIdString, location);
                        continue;
                    }
                    if (rarity < 1) {
                        RarityCore.LOGGER.warn("Invalid rarity value {} for item '{}' in rarity data file '{}'", rarity, itemIdString, location);
                        continue;
                    }
                    candidate.put(itemId, rarity);
                } catch (ArithmeticException | NumberFormatException e) {
                    RarityCore.LOGGER.warn("Invalid rarity value for item '{}' in rarity data file '{}'", itemIdString, location);
                }
            }
        }
        RarityRegistry.replaceDataPackRarities(candidate);
        RarityCore.LOGGER.info("Prepared {} item rarity entries from {} data pack files", candidate.size(), files.size());
    }
}
