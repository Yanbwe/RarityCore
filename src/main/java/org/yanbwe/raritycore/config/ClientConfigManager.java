package org.yanbwe.raritycore.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.util.RarityConstants;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 客户端配置管理器（V14 裁剪版）
 * 仅保留缓存系统总开关、铁魔法联动显示开关与缓存容量配置；其余视觉表现配置已迁移至 RarityStyleConfigManager
 *
 * <p><b>本文件是纯粹的客户端显示配置。</b>它位于 {@code config/raritycore/client.json}，
 * 而该文件在服务端与每个玩家客户端上各存一份、互不相同。因此这里的开关只能影响
 * <b>本地显示</b>，不得参与稀有度解析——否则服务端与客户端会算出不同稀有度且无法对齐。
 * {@code enableIronSpellsAdapter} 正是按此语义处理的：解析链两端一致地解析铁魔法物品，
 * 关闭该开关仅表示本地不显示（见 {@link org.yanbwe.raritycore.client.IronSpellsDisplaySwitch}）。</p>
 *
 * <p>线程模型：配置值全部保存在不可变的 {@link Settings} 中，通过单个 volatile 字段发布；
 * 读取方每次都看到一份完整一致的快照。文件读写与缺键补写由 {@link #CONFIG_LOCK} 串行化。</p>
 */
public class ClientConfigManager {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Object CONFIG_LOCK = new Object();

    private static final Path CONFIG_DIR = Paths.get(RarityConstants.CONFIG_DIR_PARENT).resolve(RarityConstants.CONFIG_DIR_NAME);
    private static final Path CLIENT_CONFIG_FILE = CONFIG_DIR.resolve(RarityConstants.CLIENT_CONFIG_FILE_NAME);

    /** 缓存容量相关默认值（与文档/计划一致） */
    private static final boolean DEFAULT_NBT_CACHE_ENABLED = true;
    private static final int DEFAULT_MAX_NBT_CACHE_SIZE = 10000;
    private static final boolean DEFAULT_DYNAMIC_CAPACITY_ENABLED = true;
    private static final double DEFAULT_DYNAMIC_CAPACITY_MULTIPLIER = 2.0;
    private static final int DEFAULT_DYNAMIC_CAPACITY_MIN = 1000;
    private static final int DEFAULT_DYNAMIC_CAPACITY_MAX = 999999;

    private static final double MIN_DYNAMIC_CAPACITY_MULTIPLIER = 0.1;

    /** 一份完整、已钳制的客户端配置快照 */
    private record Settings(
            boolean enableCacheSystem,
            boolean enableIronSpellsAdapter,
            boolean nbtCacheEnabled,
            int maxNbtCacheSize,
            boolean dynamicCapacityEnabled,
            double dynamicCapacityMultiplier,
            int dynamicCapacityMin,
            int dynamicCapacityMax) {

        static Settings defaults() {
            return new Settings(
                    RarityConstants.DEFAULT_ENABLE_CACHE_SYSTEM,
                    RarityConstants.DEFAULT_ENABLE_IRON_SPELLS_ADAPTER,
                    DEFAULT_NBT_CACHE_ENABLED,
                    DEFAULT_MAX_NBT_CACHE_SIZE,
                    DEFAULT_DYNAMIC_CAPACITY_ENABLED,
                    DEFAULT_DYNAMIC_CAPACITY_MULTIPLIER,
                    DEFAULT_DYNAMIC_CAPACITY_MIN,
                    DEFAULT_DYNAMIC_CAPACITY_MAX);
        }
    }

    private static volatile Settings settings = Settings.defaults();

    public static Path getClientConfigPath() {
        return CLIENT_CONFIG_FILE;
    }

    public static void initialize() {
        synchronized (CONFIG_LOCK) {
            try {
                Files.createDirectories(CONFIG_DIR);
            } catch (Exception e) {
                RarityCore.LOGGER.error("Cannot create config directory: {}", CONFIG_DIR, e);
                return;
            }
            loadClientConfig();
        }
    }

    public static void loadClientConfig() {
        synchronized (CONFIG_LOCK) {
            try {
                if (!Files.exists(CLIENT_CONFIG_FILE)) {
                    createDefaultClientConfig();
                }
                JsonObject jsonObject;
                try (BufferedReader reader = Files.newBufferedReader(CLIENT_CONFIG_FILE)) {
                    jsonObject = GSON.fromJson(reader, JsonObject.class);
                }
                if (jsonObject == null) {
                    jsonObject = new JsonObject();
                }

                Settings loaded = fromJson(jsonObject);
                settings = loaded;

                // 自愈：旧版本生成的 client.json 可能缺键，或键曾被旧版迁移逻辑误删。
                // 这里把本管理器负责的键补进文件，保留文件中其余的既有键，避免用户手动添加的
                // 配置项因键缺失而静默回退到默认值（表现为"改了配置不生效"）。
                JsonObject healed = new JsonObject();
                writeSettings(healed, loaded);
                int addedKeys = writeMissingKnownKeys(healed);
                if (addedKeys > 0) {
                    RarityCore.LOGGER.warn("client.json 缺少 {} 个配置项并已自动补入（原文件其余内容保留）: {}", addedKeys, CLIENT_CONFIG_FILE);
                }
                RarityCore.LOGGER.info("Client config loaded: enableCacheSystem={}, enableIronSpellsAdapter={}, nbtCacheEnabled={}, maxNbtCacheSize={}, dynamicCapacityEnabled={}, dynamicCapacityMultiplier={}, dynamicCapacityMin={}, dynamicCapacityMax={}",
                        loaded.enableCacheSystem(), loaded.enableIronSpellsAdapter(), loaded.nbtCacheEnabled(),
                        loaded.maxNbtCacheSize(), loaded.dynamicCapacityEnabled(), loaded.dynamicCapacityMultiplier(),
                        loaded.dynamicCapacityMin(), loaded.dynamicCapacityMax());
            } catch (Exception e) {
                RarityCore.LOGGER.error("Error loading client config, using defaults", e);
                settings = Settings.defaults();
                // 不覆盖可能只是临时语法错误的用户文件；仅在文件缺失时创建默认文件。
                if (!Files.exists(CLIENT_CONFIG_FILE)) {
                    createDefaultClientConfig();
                }
            }
        }
    }

    private static Settings fromJson(JsonObject json) {
        boolean cache = readBoolean(json, "enableCacheSystem", RarityConstants.DEFAULT_ENABLE_CACHE_SYSTEM);
        boolean iron = readBoolean(json, "enableIronSpellsAdapter", RarityConstants.DEFAULT_ENABLE_IRON_SPELLS_ADAPTER);
        boolean nbtEnabled = readBoolean(json, "nbtCacheEnabled", DEFAULT_NBT_CACHE_ENABLED);
        int maxNbt = Math.max(1, readInt(json, "maxNbtCacheSize", DEFAULT_MAX_NBT_CACHE_SIZE));
        boolean dynEnabled = readBoolean(json, "dynamicCapacityEnabled", DEFAULT_DYNAMIC_CAPACITY_ENABLED);
        double multiplier = sanitizeMultiplier(readDouble(json, "dynamicCapacityMultiplier", DEFAULT_DYNAMIC_CAPACITY_MULTIPLIER));
        int min = Math.max(1, readInt(json, "dynamicCapacityMin", DEFAULT_DYNAMIC_CAPACITY_MIN));
        int max = Math.max(min, readInt(json, "dynamicCapacityMax", DEFAULT_DYNAMIC_CAPACITY_MAX));
        return new Settings(cache, iron, nbtEnabled, maxNbt, dynEnabled, multiplier, min, max);
    }

    private static double sanitizeMultiplier(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return DEFAULT_DYNAMIC_CAPACITY_MULTIPLIER;
        return Math.max(MIN_DYNAMIC_CAPACITY_MULTIPLIER, v);
    }

    private static boolean readBoolean(JsonObject json, String key, boolean fallback) {
        if (!json.has(key)) return fallback;
        try {
            JsonElement e = json.get(key);
            return e != null && !e.isJsonNull() && e.getAsBoolean();
        } catch (Exception e) {
            RarityCore.LOGGER.warn("Invalid boolean client config '{}', using default {}", key, fallback);
            return fallback;
        }
    }

    private static int readInt(JsonObject json, String key, int fallback) {
        if (!json.has(key)) return fallback;
        try {
            JsonElement e = json.get(key);
            return e != null && !e.isJsonNull() ? e.getAsInt() : fallback;
        } catch (Exception e) {
            RarityCore.LOGGER.warn("Invalid integer client config '{}', using default {}", key, fallback);
            return fallback;
        }
    }

    private static double readDouble(JsonObject json, String key, double fallback) {
        if (!json.has(key)) return fallback;
        try {
            JsonElement e = json.get(key);
            return e != null && !e.isJsonNull() ? e.getAsDouble() : fallback;
        } catch (Exception e) {
            RarityCore.LOGGER.warn("Invalid numeric client config '{}', using default {}", key, fallback);
            return fallback;
        }
    }

    /** 把快照中的全部已知键写入 JSON 对象（完整 schema）。 */
    private static void writeSettings(JsonObject target, Settings s) {
        target.addProperty("enableCacheSystem", s.enableCacheSystem());
        target.addProperty("enableIronSpellsAdapter", s.enableIronSpellsAdapter());
        target.addProperty("nbtCacheEnabled", s.nbtCacheEnabled());
        target.addProperty("maxNbtCacheSize", s.maxNbtCacheSize());
        target.addProperty("dynamicCapacityEnabled", s.dynamicCapacityEnabled());
        target.addProperty("dynamicCapacityMultiplier", s.dynamicCapacityMultiplier());
        target.addProperty("dynamicCapacityMin", s.dynamicCapacityMin());
        target.addProperty("dynamicCapacityMax", s.dynamicCapacityMax());
    }

    /** 调用方必须持有 CONFIG_LOCK */
    private static void createDefaultClientConfig() {
        JsonObject configObject = new JsonObject();
        writeSettings(configObject, settings);
        try (OutputStreamWriter writer = new OutputStreamWriter(Files.newOutputStream(CLIENT_CONFIG_FILE), StandardCharsets.UTF_8)) {
            GSON.toJson(configObject, writer);
            RarityCore.LOGGER.info("Created default client config file: {}", CLIENT_CONFIG_FILE);
        } catch (IOException e) {
            RarityCore.LOGGER.error("Cannot create default client config file: {}", CLIENT_CONFIG_FILE, e);
        }
    }

    /**
     * 把已知配置项中缺失的键补写进 client.json，保留文件中其余既有键
     * 与 {@link #createDefaultClientConfig()} 不同：本方法不重建文件，
     * 只做"缺什么补什么"，因此用户自定义键与既有配置值不会被丢弃
     *
     * @param knownConfig 已知配置项（键 + 缺失时的回退值）
     * @return 实际补入的键数量，未发生写入时返回 0
     */
    private static int writeMissingKnownKeys(JsonObject knownConfig) {
        synchronized (CONFIG_LOCK) {
            try {
                JsonObject existing = new JsonObject();
                if (Files.exists(CLIENT_CONFIG_FILE)) {
                    try (BufferedReader reader = Files.newBufferedReader(CLIENT_CONFIG_FILE)) {
                        JsonObject loaded = GSON.fromJson(reader, JsonObject.class);
                        if (loaded != null) {
                            existing = loaded;
                        }
                    }
                }

                int added = 0;
                for (String key : knownConfig.keySet()) {
                    if (!existing.has(key)) {
                        existing.add(key, knownConfig.get(key));
                        added++;
                    }
                }

                if (added > 0) {
                    try (OutputStreamWriter writer = new OutputStreamWriter(Files.newOutputStream(CLIENT_CONFIG_FILE), StandardCharsets.UTF_8)) {
                        GSON.toJson(existing, writer);
                    }
                }
                return added;
            } catch (Exception e) {
                RarityCore.LOGGER.error("Cannot sync known keys into client config: {}", CLIENT_CONFIG_FILE, e);
                return 0;
            }
        }
    }

    /**
     * 保存当前完整配置。写回前先读取现有文件，未知键原样保留；全部已知键都按 schema 写出。
     */
    public static void saveClientConfig() {
        synchronized (CONFIG_LOCK) {
            JsonObject configObject = new JsonObject();
            if (Files.exists(CLIENT_CONFIG_FILE)) {
                try (BufferedReader reader = Files.newBufferedReader(CLIENT_CONFIG_FILE)) {
                    JsonObject existing = GSON.fromJson(reader, JsonObject.class);
                    if (existing != null) {
                        configObject = existing;
                    }
                } catch (Exception e) {
                    RarityCore.LOGGER.error("Cannot read existing client config, rewriting known schema: {}", CLIENT_CONFIG_FILE, e);
                    configObject = new JsonObject();
                }
            }
            writeSettings(configObject, settings);
            try (OutputStreamWriter writer = new OutputStreamWriter(Files.newOutputStream(CLIENT_CONFIG_FILE), StandardCharsets.UTF_8)) {
                GSON.toJson(configObject, writer);
            } catch (IOException e) {
                RarityCore.LOGGER.error("Cannot save client config file: {}", CLIENT_CONFIG_FILE, e);
            }
        }
    }

    public static boolean isEnableCacheSystem() {
        return settings.enableCacheSystem();
    }

    public static void setEnableCacheSystem(boolean enable) {
        synchronized (CONFIG_LOCK) {
            Settings s = settings;
            settings = new Settings(enable, s.enableIronSpellsAdapter(), s.nbtCacheEnabled(), s.maxNbtCacheSize(),
                    s.dynamicCapacityEnabled(), s.dynamicCapacityMultiplier(), s.dynamicCapacityMin(), s.dynamicCapacityMax());
        }
        notifyCacheConfigChanged();
    }

    /** 铁魔法联动的客户端显示开关是否开启（默认开启） */
    public static boolean isEnableIronSpellsAdapter() {
        return settings.enableIronSpellsAdapter();
    }

    /**
     * 设置铁魔法联动的客户端显示开关。
     * 仅影响本地显示；解析链不受影响，故不会导致服务端/客户端稀有度分歧。
     */
    public static void setEnableIronSpellsAdapter(boolean enable) {
        synchronized (CONFIG_LOCK) {
            Settings s = settings;
            settings = new Settings(s.enableCacheSystem(), enable, s.nbtCacheEnabled(), s.maxNbtCacheSize(),
                    s.dynamicCapacityEnabled(), s.dynamicCapacityMultiplier(), s.dynamicCapacityMin(), s.dynamicCapacityMax());
        }
        notifyCacheConfigChanged();
    }

    private static void notifyCacheConfigChanged() {
        try {
            org.yanbwe.raritycore.client.CacheInvalidationListener.onClientConfigChange();
        } catch (Exception e) {
            RarityCore.LOGGER.warn("Failed to notify cache of config change", e);
        }
    }

    // ───────────────────────── 缓存容量配置（client.json） ─────────────────────────

    public static boolean isNbtCacheEnabled() {
        return settings.nbtCacheEnabled();
    }

    public static int getMaxNbtCacheSize() {
        return settings.maxNbtCacheSize();
    }

    public static boolean isDynamicCapacityEnabled() {
        return settings.dynamicCapacityEnabled();
    }

    public static double getDynamicCapacityMultiplier() {
        return settings.dynamicCapacityMultiplier();
    }

    public static int getDynamicCapacityMin() {
        return settings.dynamicCapacityMin();
    }

    /** 动态容量上限（计划命名） */
    public static int getDynamicCacheMax() {
        return settings.dynamicCapacityMax();
    }

    /** 动态容量上限（与 CacheConfig#getDynamicCapacityMax 命名对齐的别名） */
    public static int getDynamicCapacityMax() {
        return settings.dynamicCapacityMax();
    }

    // ───────────────────────── 旧 API 兼容委托 ─────────────────────────
    // 以下方法代理到 RarityStyleConfigManager，保持外部调用与公共 API 不变

    @Deprecated
    public static boolean isEnableItemBorderRendering() {
        return RarityStyleConfigManager.isBorderEnabled();
    }

    @Deprecated
    public static boolean isEnableTooltipInsert() {
        return RarityStyleConfigManager.isTooltipEnabled();
    }

    @Deprecated
    public static boolean isEnableTooltipColor() {
        return RarityStyleConfigManager.isTooltipColorEnabled();
    }

    @Deprecated
    public static boolean isEnableItemNameColor() {
        return RarityStyleConfigManager.isItemNameColorEnabled(RarityConstants.MIN_RARITY);
    }

    @Deprecated
    public static boolean isSkipUnconfiguredItems() {
        return RarityStyleConfigManager.getDefaultsNoRaritySkip();
    }

    @Deprecated
    public static boolean isUseTextureBorder() {
        return RarityStyleConfigManager.getDefaultUseTexture();
    }

    @Deprecated
    public static int getItemBorderStyle() {
        return RarityStyleConfigManager.getDefaultBorderStyle();
    }

    @Deprecated
    public static void setUseTextureBorder(boolean useTexture) {
        RarityStyleConfigManager.setDefaultUseTexture(useTexture);
    }

    @Deprecated
    public static void setEnableItemNameColor(boolean enable) {
        RarityStyleConfigManager.setDefaultItemNameColor(enable);
    }
}
