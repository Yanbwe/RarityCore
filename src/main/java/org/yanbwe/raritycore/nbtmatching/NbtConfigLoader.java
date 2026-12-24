package org.yanbwe.raritycore.nbtmatching;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.util.profiling.ProfilerFiller;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.config.ConfigManager;
import org.yanbwe.raritycore.registry.RarityRegistry;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * NBT匹配配置加载器
 * 支持从数据包和config目录加载NBT匹配规则
 */
public class NbtConfigLoader extends SimpleJsonResourceReloadListener {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String DATA_PACK_FOLDER = "nbt_matches"; // 数据包中的文件夹名

    /** 数据包来源的规则；volatile 不可变列表，整体替换。 */
    private static volatile List<NbtMatchRule> DATA_PACK_RULES = List.of();
    /** 本地 config/nbt_matches 来源的规则；volatile 不可变列表，整体替换。 */
    private static volatile List<NbtMatchRule> LOCAL_RULES = List.of();

    public NbtConfigLoader() {
        super(GSON, DATA_PACK_FOLDER);
    }

    /**
     * 从数据包加载配置(由Minecraft资源系统调用)。
     * 独立客户端处于服务器同步状态时不应用本地数据包规则，
     * 避免覆盖服务端下发的规则表。
     */
    @Override
    protected void apply(Map<ResourceLocation, JsonElement> jsons, ResourceManager resourceManager, ProfilerFiller profiler) {
        if (RarityRegistry.isClientSyncActive()) {
            RarityCore.LOGGER.debug("客户端处于服务器同步状态，跳过来自数据包的 NBT 规则重载");
            return;
        }

        RarityCore.LOGGER.info("开始从数据包加载NBT匹配配置,找到 {} 个配置文件", jsons.size());

        List<NbtMatchRule> loaded = new ArrayList<>();
        for (Map.Entry<ResourceLocation, JsonElement> entry : jsons.entrySet()) {
            try {
                if (!entry.getValue().isJsonObject()) {
                    continue;
                }
                JsonObject config = entry.getValue().getAsJsonObject();
                NbtMatchRule rule = SimpleConfigValidator.parseRule(config);
                if (rule != null && NbtRarityMatcher.validateRule(rule)) {
                    loaded.add(rule);
                    RarityCore.LOGGER.debug("从数据包加载规则: {} -> 稀有度{}",
                        rule.getItemId(), rule.getRarity());
                }
            } catch (Exception e) {
                RarityCore.LOGGER.warn("Invalid NBT rule {}: {}", entry.getKey(), e.getMessage());
            }
        }

        DATA_PACK_RULES = List.copyOf(loaded);
        rebuildMergedRules();
        RarityCore.LOGGER.info("从数据包成功加载 {} 个NBT匹配规则", loaded.size());
    }

    /**
     * 重新加载本地 config/nbt_matches 下的所有配置，并与已加载的数据包规则合并。
     */
    public static void loadAllConfigs() {
        if (RarityRegistry.isClientSyncActive()) {
            RarityCore.LOGGER.debug("客户端处于服务器同步状态，跳过本地 NBT 规则重载");
            return;
        }

        Path configDir = ConfigManager.getConfigDirPath().resolve("nbt_matches");
        List<NbtMatchRule> loaded = new ArrayList<>();
        try {
            Files.createDirectories(configDir);
            RarityCore.LOGGER.info("NBT local config directory: {}", configDir.toAbsolutePath());
            try (Stream<Path> stream = Files.walk(configDir)) {
                stream.filter(path -> path.toString().endsWith(".json"))
                      .filter(Files::isRegularFile)
                      .sorted()
                      .forEach(path -> loadLocalConfigFile(path, loaded));
            }
        } catch (IOException e) {
            RarityCore.LOGGER.error("Failed to read local NBT rules", e);
            return;
        }

        LOCAL_RULES = List.copyOf(loaded);
        rebuildMergedRules();
        RarityCore.LOGGER.info("Loaded {} NBT matching rules from local config directory", loaded.size());
    }

    /**
     * 合并本地与数据包规则：本地在前、数据包在后，按 priority 降序稳定排序，
     * 因此同优先级时本地规则先匹配。然后一次性替换匹配器快照。
     */
    private static void rebuildMergedRules() {
        List<NbtMatchRule> merged = new ArrayList<>(LOCAL_RULES.size() + DATA_PACK_RULES.size());
        merged.addAll(LOCAL_RULES);
        merged.addAll(DATA_PACK_RULES);
        merged.sort(Comparator.comparingInt(NbtMatchRule::getPriority).reversed());
        NbtRarityMatcher.replaceRules(merged);
        SimpleNbtCache.reinitializeCache();
    }

    /**
     * 加载单个本地配置文件，解析结果加入 loaded。
     */
    private static void loadLocalConfigFile(Path configFile, List<NbtMatchRule> loaded) {
        try (BufferedReader reader = Files.newBufferedReader(configFile)) {
            JsonObject config = GSON.fromJson(reader, JsonObject.class);
            if (config == null) {
                RarityCore.LOGGER.warn("Local config file {} is empty", configFile.getFileName());
                return;
            }
            NbtMatchRule rule = SimpleConfigValidator.parseRule(config);
            if (rule != null && NbtRarityMatcher.validateRule(rule)) {
                loaded.add(rule);
                RarityCore.LOGGER.info("Successfully loaded local NBT matching rule: {} -> rarity {} (file: {})",
                    rule.getItemId(), rule.getRarity(), configFile.getFileName());
            } else {
                RarityCore.LOGGER.debug("Rule in local config file {} is invalid or validation failed, skipped", configFile.getFileName());
            }
        } catch (IOException e) {
            RarityCore.LOGGER.error("Failed to read local config file: {}", configFile, e);
        } catch (JsonParseException | IllegalArgumentException e) {
            RarityCore.LOGGER.warn("Local config file {} has invalid format: {}", configFile.getFileName(), e.getMessage());
        }
    }
}
