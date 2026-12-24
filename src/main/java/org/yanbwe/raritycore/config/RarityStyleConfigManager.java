package org.yanbwe.raritycore.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import net.minecraftforge.common.MinecraftForge;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.util.RarityColorUtil;
import org.yanbwe.raritycore.util.RarityConstants;

import java.io.BufferedReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 稀有度视觉表现配置管理器（V14）
 * 集中管理 RarityStyle.json 中的全部视觉表现配置，支持字段级继承
 *
 * <p>线程模型：全部配置数据存放在不可变的 {@link StyleState} 中，由单个 volatile 字段发布。
 * 渲染线程每次读取都会先取一次快照引用，因此重载期间不会看到一半新、一半旧的字段。
 * 合并后的边框/提示缓存挂在快照自身，随快照整体替换；不存在跨代共享的可变缓存。
 * 所有 setter 都在写时复制出的草稿上修改，只有成功写入磁盘后才发布新快照。</p>
 */
public class RarityStyleConfigManager {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_DIR = Paths.get(RarityConstants.CONFIG_DIR_PARENT).resolve(RarityConstants.CONFIG_DIR_NAME);
    private static final Path CONFIG_FILE = CONFIG_DIR.resolve(RarityConstants.RARITY_STYLE_CONFIG_FILE_NAME);

    /**
     * V14 起已由 RarityStyle.json（defaults 段）接管、需要从 client.json 中剔除的旧总开关键
     * 仅收录"删除后不改变任何行为"的键：这两个旧键与新键 enableBorder / enableTooltip 的
     * 默认值一致（都为 true），且已无任何读取方，属于纯粹的死键
     *
     * 刻意不收录 itemBorderStyle / useTextureBorder / enableItemNameColor / skipUnconfiguredItems /
     * starDisplay 等旧键：迁移逻辑并不读取它们的值来实现迁移，直接删除等于静默丢弃用户的设置
     * （例如用户手动设过 useTextureBorder=true 时会因删键而回退）。将它们原样保留，零副作用
     */
    private static final String[] LEGACY_CLIENT_KEYS = {
        "enableItemBorderRendering",
        "enableTooltipInsert"
    };

    /** 串行化所有写入、加载与快照发布；读路径不加锁，只读 volatile 快照。 */
    private static final Object STYLE_LOCK = new Object();

    private static final AtomicLong GENERATION = new AtomicLong();

    private static volatile StyleState state = new StyleState(GENERATION.incrementAndGet(), new StyleData());

    // ── 批量写入状态（仅由持有 STYLE_LOCK 的线程读写） ──
    private static int batchDepth = 0;
    private static StyleData batchWorking = null;
    private static final Set<BatchChange> batchTouched = new HashSet<>();

    /**
     * 边框配置
     */
    public static class BorderConfig {
        public boolean useTexture = true;
        public String defaultTexture = RarityConstants.BORDER_TEXTURE_PATH + "rarity_{level}.png";
        public int style = 1; // 1=实心, 0=空心
        public boolean show = true;
        // 未显式配置边框的等级的纹理回退："inherit"=沿用最高已配置档位纹理；否则为具体纹理路径（支持 {level}）
        public String fallback = "inherit";
        // 显式指定标记（用于继承判断）
        public boolean useTextureSpecified;
        public boolean defaultTextureSpecified;
        public boolean styleSpecified;
        public boolean showSpecified;
        public boolean fallbackSpecified;
    }

    /**
     * 工具提示 level 段配置
     */
    public static class LevelSegmentConfig {
        public boolean colored = true;
        public String translationKey = "$(rarity.core.{level})";
        public String fallback = "$(rarity.core.special.rarity.prefix)";
        public boolean coloredSpecified;
        public boolean translationKeySpecified;
        public boolean fallbackSpecified;
    }

    /**
     * 工具提示 star 段配置
     */
    public static class StarSegmentConfig {
        public boolean colored = true;
        public String mode = "repeat"; // repeat / custom
        public String repeatChar = "★";
        public String custom = "";
        public boolean coloredSpecified;
        public boolean modeSpecified;
        public boolean repeatCharSpecified;
        public boolean customSpecified;
    }

    /**
     * 工具提示配置
     */
    public static class TooltipConfig {
        public boolean show = true;
        public String content = "[@{level}] @{star}";
        public boolean colored = true; // 对整个工具提示行染色
        public LevelSegmentConfig level = new LevelSegmentConfig();
        public StarSegmentConfig star = new StarSegmentConfig();
        public boolean showSpecified;
        public boolean contentSpecified;
        public boolean coloredSpecified;
    }

    /**
     * 无稀有度物品配置
     */
    public static class NoRarityConfig {
        public boolean skip = false;
        public int defaultRarity = 1;
    }

    /**
     * 默认值根配置
     */
    public static class DefaultsConfig {
        public String color = "inherit";
        public BorderConfig border = new BorderConfig();
        public TooltipConfig tooltip = new TooltipConfig();
        public boolean itemNameColor = true;
        public NoRarityConfig noRarity = new NoRarityConfig();
    }

    /**
     * 单级覆盖配置（仅记录显式指定的字段）
     */
    public static class LevelOverride {
        public String color; // null = 继承；"inherit" = 继承；"#RRGGBB" = 指定
        public boolean colorSpecified;
        public BorderConfig border;
        public TooltipConfig tooltip;
        public Boolean itemNameColor;
    }

    /** 内部可变配置数据；只允许在尚未发布的新副本上修改。 */
    private static final class StyleData {
        boolean enableBorder = true;
        boolean enableTooltip = true;
        boolean tooltipColorEnabled = true;
        DefaultsConfig defaults = new DefaultsConfig();
        Map<Integer, LevelOverride> rarities = new HashMap<>();

        StyleData() {
            for (int i = 1; i <= RarityConstants.MAX_RARITY; i++) {
                rarities.put(i, new LevelOverride());
            }
        }
    }

    /** 一次发布的完整不可变视图；合并缓存归属于该快照。 */
    private static final class StyleState {
        final long generation;
        final StyleData data;
        final Map<Integer, BorderConfig> borderCache = new ConcurrentHashMap<>();
        final Map<Integer, TooltipConfig> tooltipCache = new ConcurrentHashMap<>();

        StyleState(long generation, StyleData data) {
            this.generation = generation;
            this.data = data;
        }
    }

    @FunctionalInterface
    private interface StyleMutation {
        void apply(StyleData data);
    }

    // ───────────────────────── 深拷贝（写时复制 / 对外返回防御副本） ─────────────────────────

    private static BorderConfig copyBorder(BorderConfig s) {
        if (s == null) return null;
        BorderConfig c = new BorderConfig();
        c.useTexture = s.useTexture;
        c.defaultTexture = s.defaultTexture;
        c.style = s.style;
        c.show = s.show;
        c.fallback = s.fallback;
        c.useTextureSpecified = s.useTextureSpecified;
        c.defaultTextureSpecified = s.defaultTextureSpecified;
        c.styleSpecified = s.styleSpecified;
        c.showSpecified = s.showSpecified;
        c.fallbackSpecified = s.fallbackSpecified;
        return c;
    }

    private static LevelSegmentConfig copyLevelSegment(LevelSegmentConfig s) {
        LevelSegmentConfig c = new LevelSegmentConfig();
        if (s == null) return c;
        c.colored = s.colored;
        c.translationKey = s.translationKey;
        c.fallback = s.fallback;
        c.coloredSpecified = s.coloredSpecified;
        c.translationKeySpecified = s.translationKeySpecified;
        c.fallbackSpecified = s.fallbackSpecified;
        return c;
    }

    private static StarSegmentConfig copyStar(StarSegmentConfig s) {
        StarSegmentConfig c = new StarSegmentConfig();
        if (s == null) return c;
        c.colored = s.colored;
        c.mode = s.mode;
        c.repeatChar = s.repeatChar;
        c.custom = s.custom;
        c.coloredSpecified = s.coloredSpecified;
        c.modeSpecified = s.modeSpecified;
        c.repeatCharSpecified = s.repeatCharSpecified;
        c.customSpecified = s.customSpecified;
        return c;
    }

    /** 深拷贝（含 *Specified 标记） */
    private static TooltipConfig deepCopyTooltip(TooltipConfig s) {
        if (s == null) return null;
        TooltipConfig c = new TooltipConfig();
        c.show = s.show;
        c.content = s.content;
        c.colored = s.colored;
        c.showSpecified = s.showSpecified;
        c.contentSpecified = s.contentSpecified;
        c.coloredSpecified = s.coloredSpecified;
        c.level = copyLevelSegment(s.level);
        c.star = copyStar(s.star);
        return c;
    }

    private static DefaultsConfig copyDefaults(DefaultsConfig s) {
        DefaultsConfig c = new DefaultsConfig();
        c.color = s.color;
        c.border = copyBorder(s.border);
        c.tooltip = deepCopyTooltip(s.tooltip);
        c.itemNameColor = s.itemNameColor;
        c.noRarity.skip = s.noRarity.skip;
        c.noRarity.defaultRarity = s.noRarity.defaultRarity;
        return c;
    }

    private static LevelOverride copyOverride(LevelOverride s) {
        LevelOverride c = new LevelOverride();
        c.color = s.color;
        c.colorSpecified = s.colorSpecified;
        c.border = copyBorder(s.border);
        c.tooltip = deepCopyTooltip(s.tooltip);
        c.itemNameColor = s.itemNameColor;
        return c;
    }

    private static StyleData copyData(StyleData s) {
        StyleData c = new StyleData();
        c.enableBorder = s.enableBorder;
        c.enableTooltip = s.enableTooltip;
        c.tooltipColorEnabled = s.tooltipColorEnabled;
        c.defaults = copyDefaults(s.defaults);
        c.rarities.clear();
        for (Map.Entry<Integer, LevelOverride> e : s.rarities.entrySet()) {
            if (e.getValue() != null) {
                c.rarities.put(e.getKey(), copyOverride(e.getValue()));
            }
        }
        return c;
    }

    // ───────────────────────── 初始化与加载 ─────────────────────────

    public static void initialize() {
        try {
            Files.createDirectories(CONFIG_DIR);
        } catch (Exception e) {
            RarityCore.LOGGER.error("Cannot create config directory: {}", CONFIG_DIR, e);
            return;
        }
        // 顺序很重要：先清理 client.json 的旧键，再加载 RarityStyle 配置，
        // 最后重新加载客户端配置，确保补入的开关（如 enableIronSpellsAdapter）当次启动即生效
        handleLegacyFiles();
        loadConfig();
        ClientConfigManager.loadClientConfig();
    }

    public static void loadConfig() {
        synchronized (STYLE_LOCK) {
            try {
                if (!Files.exists(CONFIG_FILE)) {
                    generateDefaultConfigFile();
                }
                loadFromFile();
            } catch (Exception e) {
                RarityCore.LOGGER.error("Error loading RarityStyle config, using defaults", e);
                resetToDefaults();
            }
        }
    }

    private static void resetToDefaults() {
        StyleData d = new StyleData();
        injectColors(d);
        state = new StyleState(GENERATION.incrementAndGet(), d);
    }

    private static void loadFromFile() throws Exception {
        StyleData d = new StyleData();
        try (BufferedReader reader = Files.newBufferedReader(CONFIG_FILE)) {
            JsonObject json = GSON.fromJson(reader, JsonObject.class);
            if (json == null) {
                RarityCore.LOGGER.warn("RarityStyle config is empty, using defaults");
                resetToDefaults();
                return;
            }

            // 全局主开关
            if (json.has("enableBorder")) d.enableBorder = json.get("enableBorder").getAsBoolean();
            if (json.has("enableTooltip")) d.enableTooltip = json.get("enableTooltip").getAsBoolean();
            if (json.has("tooltipColorEnabled")) d.tooltipColorEnabled = json.get("tooltipColorEnabled").getAsBoolean();

            // defaults
            d.defaults = json.has("defaults") ? parseDefaults(json.getAsJsonObject("defaults")) : new DefaultsConfig();

            // rarities
            d.rarities.clear();
            for (int i = 1; i <= RarityConstants.MAX_RARITY; i++) {
                d.rarities.put(i, new LevelOverride());
            }
            if (json.has("rarities")) {
                JsonObject rarities = json.getAsJsonObject("rarities");
                for (String key : rarities.keySet()) {
                    try {
                        int level = Integer.parseInt(key);
                        if (level < 1) continue;
                        d.rarities.put(level, parseLevelOverride(rarities.getAsJsonObject(key)));
                    } catch (NumberFormatException e) {
                        RarityCore.LOGGER.warn("Invalid rarity key in RarityStyle: {}", key);
                    }
                }
            }
        }

        // 只有完整解析成功后才一次性发布，避免读取线程看到半成品
        injectColors(d);
        state = new StyleState(GENERATION.incrementAndGet(), d);
        RarityCore.LOGGER.info("RarityStyle config loaded: enableBorder={}, enableTooltip={}, tooltipColorEnabled={}",
            d.enableBorder, d.enableTooltip, d.tooltipColorEnabled);
    }

    private static DefaultsConfig parseDefaults(JsonObject obj) {
        DefaultsConfig d = new DefaultsConfig();
        if (obj.has("color")) d.color = obj.get("color").getAsString();
        if (obj.has("border")) d.border = parseBorder(obj.getAsJsonObject("border"), d.border);
        if (obj.has("tooltip")) d.tooltip = parseTooltip(obj.getAsJsonObject("tooltip"), d.tooltip);
        if (obj.has("itemNameColor")) d.itemNameColor = obj.get("itemNameColor").getAsBoolean();
        if (obj.has("noRarity")) {
            JsonObject nr = obj.getAsJsonObject("noRarity");
            if (nr.has("skip")) d.noRarity.skip = nr.get("skip").getAsBoolean();
            if (nr.has("defaultRarity")) d.noRarity.defaultRarity = nr.get("defaultRarity").getAsInt();
        }
        return d;
    }

    private static BorderConfig parseBorder(JsonObject obj, BorderConfig base) {
        BorderConfig b = new BorderConfig();
        b.useTexture = base.useTexture;
        b.defaultTexture = base.defaultTexture;
        b.style = base.style;
        b.show = base.show;
        b.fallback = base.fallback;
        if (obj.has("useTexture")) { b.useTexture = obj.get("useTexture").getAsBoolean(); b.useTextureSpecified = true; }
        if (obj.has("defaultTexture")) { b.defaultTexture = obj.get("defaultTexture").getAsString(); b.defaultTextureSpecified = true; }
        if (obj.has("style")) { b.style = obj.get("style").getAsInt(); b.styleSpecified = true; }
        if (obj.has("show")) { b.show = obj.get("show").getAsBoolean(); b.showSpecified = true; }
        if (obj.has("fallback")) { b.fallback = obj.get("fallback").getAsString(); b.fallbackSpecified = true; }
        return b;
    }

    private static TooltipConfig parseTooltip(JsonObject obj, TooltipConfig base) {
        TooltipConfig t = new TooltipConfig();
        t.show = base.show;
        t.content = base.content;
        t.colored = base.colored;
        t.level = copyLevelSegment(base.level);
        t.star = copyStar(base.star);
        if (obj.has("show")) { t.show = obj.get("show").getAsBoolean(); t.showSpecified = true; }
        if (obj.has("content")) { t.content = obj.get("content").getAsString(); t.contentSpecified = true; }
        if (obj.has("colored")) { t.colored = obj.get("colored").getAsBoolean(); t.coloredSpecified = true; }
        if (obj.has("level")) {
            JsonObject l = obj.getAsJsonObject("level");
            if (l.has("colored")) { t.level.colored = l.get("colored").getAsBoolean(); t.level.coloredSpecified = true; }
            if (l.has("translationKey")) { t.level.translationKey = l.get("translationKey").getAsString(); t.level.translationKeySpecified = true; }
            if (l.has("fallback")) { t.level.fallback = l.get("fallback").getAsString(); t.level.fallbackSpecified = true; }
        }
        if (obj.has("star")) {
            JsonObject s = obj.getAsJsonObject("star");
            if (s.has("colored")) { t.star.colored = s.get("colored").getAsBoolean(); t.star.coloredSpecified = true; }
            if (s.has("mode")) { t.star.mode = s.get("mode").getAsString(); t.star.modeSpecified = true; }
            if (s.has("repeatChar")) { t.star.repeatChar = s.get("repeatChar").getAsString(); t.star.repeatCharSpecified = true; }
            if (s.has("custom")) { t.star.custom = s.get("custom").getAsString(); t.star.customSpecified = true; }
        }
        return t;
    }

    private static LevelOverride parseLevelOverride(JsonObject obj) {
        LevelOverride o = new LevelOverride();
        if (obj.has("color")) {
            String c = obj.get("color").getAsString();
            o.color = c == null || c.isEmpty() ? "inherit" : c;
            o.colorSpecified = true;
        }
        if (obj.has("border")) o.border = parseBorder(obj.getAsJsonObject("border"), new BorderConfig());
        if (obj.has("tooltip")) o.tooltip = parseTooltip(obj.getAsJsonObject("tooltip"), new TooltipConfig());
        if (obj.has("itemNameColor")) o.itemNameColor = obj.get("itemNameColor").getAsBoolean();
        return o;
    }

    // ───────────────────────── 继承解析（仅读快照） ─────────────────────────

    /**
     * 获取某稀有度最终生效的颜色（含继承与内置兜底）
     */
    public static int getColor(int rarity) {
        return getColor(state.data, rarity);
    }

    private static int getColor(StyleData data, int rarity) {
        Integer explicit = findExplicitColor(data, rarity);
        if (explicit != null) {
            if (explicit == -1) return RarityColorUtil.getRarityRgbColor(rarity);
            return explicit;
        }
        return RarityColorUtil.getRarityRgbColor(rarity);
    }

    /**
     * 向上查找首个显式指定的颜色
     * @return 指定色返回 0xRRGGBB；inherit 返回 -1；全无返回 null
     */
    private static Integer findExplicitColor(StyleData data, int rarity) {
        for (int l = rarity; l >= 1; l--) {
            LevelOverride o = data.rarities.get(l);
            if (o != null && o.colorSpecified) {
                if ("inherit".equalsIgnoreCase(o.color)) return -1;
                return RarityColorUtil.parseRgbColor(o.color);
            }
        }
        if (data.defaults.color != null) {
            if ("inherit".equalsIgnoreCase(data.defaults.color)) return -1;
            if (!data.defaults.color.isEmpty()) return RarityColorUtil.parseRgbColor(data.defaults.color);
        }
        return null;
    }

    /**
     * 获取某稀有度最终生效的边框配置（含逐级继承）；返回防御副本，调用方可自由修改
     */
    public static BorderConfig getBorder(int rarity) {
        StyleState s = state;
        return copyBorder(cachedBorder(s, rarity));
    }

    /** 内部只读视图：缓存对象属于快照，绝不可返回给外部或修改。 */
    private static BorderConfig cachedBorder(StyleState s, int rarity) {
        return s.borderCache.computeIfAbsent(rarity, r -> computeBorder(s.data, r));
    }

    private static BorderConfig computeBorder(StyleData data, int rarity) {
        BorderConfig acc = new BorderConfig();
        BorderConfig db = data.defaults.border;
        acc.useTexture = db.useTexture;
        acc.defaultTexture = db.defaultTexture;
        acc.style = db.style;
        acc.show = db.show;
        acc.fallback = db.fallback;
        for (Map.Entry<Integer, LevelOverride> e : new TreeMap<>(data.rarities).entrySet()) {
            if (e.getKey() > rarity) break;
            LevelOverride o = e.getValue();
            if (o != null && o.border != null) {
                if (o.border.useTextureSpecified) {
                    acc.useTexture = o.border.useTexture;
                    acc.useTextureSpecified = true;
                }
                if (o.border.defaultTextureSpecified) {
                    acc.defaultTexture = o.border.defaultTexture;
                    acc.defaultTextureSpecified = true;
                }
                if (o.border.styleSpecified) {
                    acc.style = o.border.style;
                    acc.styleSpecified = true;
                }
                if (o.border.showSpecified) {
                    acc.show = o.border.show;
                    acc.showSpecified = true;
                }
                if (o.border.fallbackSpecified) {
                    acc.fallback = o.border.fallback;
                    acc.fallbackSpecified = true;
                }
            }
        }
        return acc;
    }

    /**
     * 获取某稀有度最终生效的工具提示配置（含逐级继承）；返回防御副本
     */
    public static TooltipConfig getTooltip(int rarity) {
        StyleState s = state;
        return deepCopyTooltip(cachedTooltip(s, rarity));
    }

    private static TooltipConfig cachedTooltip(StyleState s, int rarity) {
        return s.tooltipCache.computeIfAbsent(rarity, r -> computeTooltip(s.data, r));
    }

    private static TooltipConfig computeTooltip(StyleData data, int rarity) {
        TooltipConfig acc = new TooltipConfig();
        copyTooltip(data.defaults.tooltip, acc);
        for (Map.Entry<Integer, LevelOverride> e : new TreeMap<>(data.rarities).entrySet()) {
            if (e.getKey() > rarity) break;
            LevelOverride o = e.getValue();
            if (o != null && o.tooltip != null) mergeTooltip(o.tooltip, acc);
        }
        return acc;
    }

    public static boolean isItemNameColorEnabled(int rarity) {
        StyleData data = state.data;
        boolean acc = data.defaults.itemNameColor;
        // 找 <= rarity 且最近的显式覆盖；直接遍历条目，不复制 TreeMap，也不随 rarity 数值增大而线性膨胀。
        int bestLevel = Integer.MIN_VALUE;
        for (Map.Entry<Integer, LevelOverride> e : data.rarities.entrySet()) {
            int level = e.getKey();
            LevelOverride o = e.getValue();
            if (level <= rarity && level > bestLevel && o != null && o.itemNameColor != null) {
                bestLevel = level;
                acc = o.itemNameColor;
            }
        }
        return acc;
    }

    public static boolean isBorderEnabled() { return state.data.enableBorder; }
    public static boolean isTooltipEnabled() { return state.data.enableTooltip; }
    public static boolean isTooltipColorEnabled() { return state.data.tooltipColorEnabled; }

    public static boolean isLevelTooltipEnabled(int rarity) {
        StyleState s = state;
        return s.data.enableTooltip && cachedTooltip(s, rarity).show;
    }

    public static boolean isLevelRendererEnabled(int rarity) {
        StyleState s = state;
        return s.data.enableBorder && cachedBorder(s, rarity).show;
    }

    public static boolean isLevelNameColorEnabled(int rarity) {
        return isItemNameColorEnabled(rarity);
    }

    // ── 旧 client.json 全局开关委托入口 ──

    public static boolean getDefaultsNoRaritySkip() {
        return state.data.defaults.noRarity.skip;
    }

    public static int getDefaultsNoRarityDefaultRarity() {
        return state.data.defaults.noRarity.defaultRarity;
    }

    public static boolean getDefaultUseTexture() {
        return state.data.defaults.border.useTexture;
    }

    public static int getDefaultBorderStyle() {
        return state.data.defaults.border.style;
    }

    public static void setDefaultUseTexture(boolean useTexture) {
        synchronized (STYLE_LOCK) {
            StyleData next;
            if (batchDepth > 0) {
                next = ensureBatchWorking();
                next.defaults.border.useTexture = useTexture;
                next.defaults.border.useTextureSpecified = true;
                return;
            }
            next = copyData(state.data);
            next.defaults.border.useTexture = useTexture;
            next.defaults.border.useTextureSpecified = true;
            if (!writeStyleData(next)) return;
            injectColors(next);
            state = new StyleState(GENERATION.incrementAndGet(), next);
        }
    }

    public static void setDefaultItemNameColor(boolean enable) {
        synchronized (STYLE_LOCK) {
            StyleData next;
            if (batchDepth > 0) {
                next = ensureBatchWorking();
                next.defaults.itemNameColor = enable;
                return;
            }
            next = copyData(state.data);
            next.defaults.itemNameColor = enable;
            if (!writeStyleData(next)) return;
            state = new StyleState(GENERATION.incrementAndGet(), next);
        }
    }

    public static String getLevelTranslationKey(int rarity) {
        return cachedTooltip(state, rarity).level.translationKey;
    }

    public static String getLevelFallbackKey(int rarity) {
        return cachedTooltip(state, rarity).level.fallback;
    }

    public static String getTooltipContent(int rarity) {
        return cachedTooltip(state, rarity).content;
    }

    /**
     * 依据 content 模板构建无样式工具提示文本（供 API 与渲染共用）
     * 按 @{level}/@{star} 占位符替换，并对模板中的 $(key) 嵌入键做翻译解析
     */
    public static String buildTooltipText(int rarity) {
        StyleState s = state;
        String content = cachedTooltip(s, rarity).content;
        String levelText = buildLevelText(s, rarity);
        String starText = org.yanbwe.raritycore.util.ComponentBuilder.getStars(rarity);
        final String levelToken = "@{level}";
        final String starToken = "@{star}";
        int idxLevel = content.indexOf(levelToken);
        int idxStar = content.indexOf(starToken);
        if (idxLevel < 0 && idxStar < 0) {
            return org.yanbwe.raritycore.util.StringResolver.resolveEmbeddedKeys(content);
        }
        StringBuilder sb = new StringBuilder();
        int cursor = 0;
        while (cursor < content.length()) {
            int nextLevel = content.indexOf(levelToken, cursor);
            int nextStar = content.indexOf(starToken, cursor);
            int next = content.length();
            boolean isLevel = false;
            boolean isStar = false;
            if (nextLevel >= 0) {
                next = nextLevel;
                isLevel = true;
            }
            if (nextStar >= 0 && nextStar < next) {
                next = nextStar;
                isLevel = false;
                isStar = true;
            }
            if (next == cursor) {
                if (isLevel) {
                    sb.append(levelText);
                    cursor += levelToken.length();
                } else {
                    sb.append(starText);
                    cursor += starToken.length();
                }
                continue;
            }
            sb.append(org.yanbwe.raritycore.util.StringResolver.resolveEmbeddedKeys(content.substring(cursor, next)));
            cursor = next;
        }
        return sb.toString();
    }

    /**
     * 构建 level 段文本（翻译键解析 + 缺失回退），与渲染路径行为一致
     */
    private static String buildLevelText(StyleState s, int rarity) {
        TooltipConfig t = cachedTooltip(s, rarity);
        String keyTemplate = t.level.translationKey;
        String key = keyTemplate.replace("{level}", String.valueOf(rarity));
        if (org.yanbwe.raritycore.util.StringResolver.isTranslationKey(key)) {
            String realKey = org.yanbwe.raritycore.util.StringResolver.extractKey(key);
            if (org.yanbwe.raritycore.util.StringResolver.isKeyMissing(realKey)) {
                String fb = t.level.fallback.replace("{level}", String.valueOf(rarity));
                if (org.yanbwe.raritycore.util.StringResolver.isTranslationKey(fb)) {
                    return org.yanbwe.raritycore.util.StringResolver.translateAsString(
                            org.yanbwe.raritycore.util.StringResolver.extractKey(fb));
                }
                return org.yanbwe.raritycore.util.StringResolver.resolveEmbeddedKeys(fb);
            }
            return org.yanbwe.raritycore.util.StringResolver.translateAsString(realKey);
        }
        return org.yanbwe.raritycore.util.StringResolver.resolveEmbeddedKeys(key);
    }

    /** 返回星星配置的深拷贝，调用方修改不会污染已发布快照 */
    public static StarSegmentConfig getStarConfig(int rarity) {
        return copyStar(cachedTooltip(state, rarity).star);
    }

    /**
     * 获取边框纹理路径
     * 内置档位（rarity ≤ MAX_RARITY）直接使用各自 {level} 模板解析出的纹理；
     * 超出内置档位且未显式配置边框纹理的等级按逐级回退值（getBorder 合并结果）回退：
     * inherit 复用最高已配置档位（MAX_RARITY）纹理，具体路径则使用该路径（支持 {level}）
     */
    public static String getBorderTexture(int rarity) {
        StyleState s = state;
        BorderConfig b = cachedBorder(s, rarity);
        String path = b.defaultTexture.replace("{level}", String.valueOf(rarity));
        if (rarity <= RarityConstants.MAX_RARITY) {
            return path;
        }
        if (b.defaultTextureSpecified) {
            return path;
        }
        String fb = b.fallback;
        if (fb != null && fb.equalsIgnoreCase("inherit")) {
            return cachedBorder(s, RarityConstants.MAX_RARITY).defaultTexture
                .replace("{level}", String.valueOf(RarityConstants.MAX_RARITY));
        }
        if (fb != null && !fb.isEmpty()) {
            return fb.replace("{level}", String.valueOf(rarity));
        }
        return path;
    }

    // ───────────────────────── 公共读写接口 ─────────────────────────

    /** 边框回退纹理（defaults.border.fallback） */
    public static String getBorderFallback() {
        return state.data.defaults.border.fallback;
    }

    /** 逐级边框是否使用纹理 */
    public static boolean isBorderUseTexture(int rarity) {
        return cachedBorder(state, rarity).useTexture;
    }

    /** 逐级边框样式（1=实心，0=空心） */
    public static int getBorderStyle(int rarity) {
        return cachedBorder(state, rarity).style;
    }

    /**
     * 某等级的完整生效视觉表现快照（border/tooltip/star 合并结果）
     * 便于运行时诊断，不反映写入未保存的缓冲状态
     */
    public static StyleSnapshot getStyleSnapshot(int rarity) {
        StyleState s = state;
        BorderConfig b = cachedBorder(s, rarity);
        TooltipConfig t = cachedTooltip(s, rarity);
        return new StyleSnapshot(rarity, b.useTexture, b.style, b.fallback, t.show, t.content,
                t.colored, t.star.mode, t.star.repeatChar, t.star.custom, t.star.colored);
    }

    // ── 批量写入（防抖） ──

    /** 批量写入的单个变更标记：等级 + 变更项 */
    private static final class BatchChange {
        final int rarity;
        final org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget target;

        BatchChange(int rarity, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget target) {
            this.rarity = rarity;
            this.target = target;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof BatchChange other)) return false;
            return rarity == other.rarity && target == other.target;
        }

        @Override
        public int hashCode() {
            return 31 * rarity + target.hashCode();
        }
    }

    /** 调用方必须已持有 STYLE_LOCK */
    private static StyleData ensureBatchWorking() {
        if (batchWorking == null) {
            batchWorking = copyData(state.data);
        }
        return batchWorking;
    }

    /** 开始批量写入，期间 setter 只在草稿上修改，不写盘、不发布、不发事件 */
    public static void beginStyleBatch() {
        synchronized (STYLE_LOCK) {
            if (batchDepth == 0) {
                batchWorking = copyData(state.data);
                batchTouched.clear();
            }
            batchDepth++;
        }
    }

    /** 结束批量写入：成功写盘后才发布一次新快照，并发布聚合事件 */
    public static void endStyleBatch() {
        List<BatchChange> touched;
        synchronized (STYLE_LOCK) {
            if (batchDepth <= 0) {
                return;
            }
            batchDepth--;
            if (batchDepth > 0) {
                return;
            }
            StyleData working = batchWorking;
            batchWorking = null;
            touched = new ArrayList<>(batchTouched);
            batchTouched.clear();
            if (working == null) {
                return;
            }
            if (!writeStyleData(working)) {
                // 持久化失败：不发布草稿，避免内存与磁盘不一致
                return;
            }
            state = new StyleState(GENERATION.incrementAndGet(), working);
        }
        for (BatchChange c : touched) {
            notifyStyleChanged(c.rarity, c.target);
        }
    }

    /**
     * 以单个数据对象整体写入某等级的视觉表现配置
     * 未设置的字段（null/未设置）保留现有值；整次补丁作为一次批量写入持久化
     */
    public static void setStyle(StylePatch patch) {
        if (patch == null) {
            return;
        }
        beginStyleBatch();
        try {
            if (patch.borderUseTexture != null) {
                setBorderUseTexture(patch.rarity, patch.borderUseTexture);
            }
            if (patch.borderStyle != null) {
                setBorderStyle(patch.rarity, patch.borderStyle);
            }
            if (patch.tooltipContent != null) {
                setTooltipContent(patch.rarity, patch.tooltipContent);
            }
            if (patch.starMode != null) {
                setStarMode(patch.rarity, patch.starMode);
            }
            if (patch.starRepeatChar != null) {
                setStarRepeatChar(patch.rarity, patch.starRepeatChar);
            }
        } finally {
            endStyleBatch();
        }
    }

    /** 某等级生效视觉表现的不可变快照 */
    public static class StyleSnapshot {
        public final int rarity;
        public final boolean borderUseTexture;
        public final int borderStyle;
        public final String borderFallback;
        public final boolean tooltipShow;
        public final String tooltipContent;
        public final boolean tooltipColored;
        public final String starMode;
        public final String starRepeatChar;
        public final String starCustom;
        public final boolean starColored;

        StyleSnapshot(int rarity, boolean borderUseTexture, int borderStyle, String borderFallback,
                      boolean tooltipShow, String tooltipContent, boolean tooltipColored, String starMode,
                      String starRepeatChar, String starCustom, boolean starColored) {
            this.rarity = rarity;
            this.borderUseTexture = borderUseTexture;
            this.borderStyle = borderStyle;
            this.borderFallback = borderFallback;
            this.tooltipShow = tooltipShow;
            this.tooltipContent = tooltipContent;
            this.tooltipColored = tooltipColored;
            this.starMode = starMode;
            this.starRepeatChar = starRepeatChar;
            this.starCustom = starCustom;
            this.starColored = starColored;
        }
    }

    /** 结构化视觉表现写入补丁；null 字段表示保留现有值 */
    public static class StylePatch {
        public int rarity;
        public Boolean borderUseTexture;
        public Integer borderStyle;
        public String tooltipContent;
        public String starMode;
        public String starRepeatChar;
    }

    // ── 主开关写入 ──

    public static void setBorderEnabled(boolean enable) {
        mutateAndPublish(0, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.BORDER_ENABLED,
                d -> d.enableBorder = enable);
    }

    public static void setTooltipEnabled(boolean enable) {
        mutateAndPublish(0, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.TOOLTIP_ENABLED,
                d -> d.enableTooltip = enable);
    }

    public static void setTooltipColorEnabled(boolean enable) {
        mutateAndPublish(0, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.TOOLTIP_COLOR_ENABLED,
                d -> d.tooltipColorEnabled = enable);
    }

    // ── 无稀有度回退写入 ──

    public static void setNoRaritySkip(boolean skip) {
        mutateAndPublish(0, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.NO_RARITY_SKIP,
                d -> d.defaults.noRarity.skip = skip);
    }

    public static void setNoRarityDefaultRarity(int rarity) {
        requireValidRarity(rarity);
        mutateAndPublish(0, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.NO_RARITY_DEFAULT_RARITY,
                d -> d.defaults.noRarity.defaultRarity = rarity);
    }

    // ── 逐级边框写入（只改目标字段，兄弟字段原样保留） ──

    public static void setBorderUseTexture(int rarity, boolean useTexture) {
        requireValidRarity(rarity);
        mutateAndPublish(rarity, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.BORDER_USE_TEXTURE, d -> {
            LevelOverride o = ensureOverride(d, rarity);
            if (o.border == null) o.border = new BorderConfig();
            o.border.useTexture = useTexture;
            o.border.useTextureSpecified = true;
        });
    }

    public static void setBorderStyle(int rarity, int style) {
        requireValidRarity(rarity);
        mutateAndPublish(rarity, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.BORDER_STYLE, d -> {
            LevelOverride o = ensureOverride(d, rarity);
            if (o.border == null) o.border = new BorderConfig();
            o.border.style = style;
            o.border.styleSpecified = true;
        });
    }

    // ── 工具提示内容写入 ──

    public static void setTooltipContent(int rarity, String content) {
        requireValidRarity(rarity);
        if (content == null) throw new IllegalArgumentException("tooltip content must not be null");
        mutateAndPublish(rarity, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.TOOLTIP_CONTENT, d -> {
            LevelOverride o = ensureOverride(d, rarity);
            if (o.tooltip == null) o.tooltip = new TooltipConfig();
            o.tooltip.content = content;
            o.tooltip.contentSpecified = true;
        });
    }

    // ── 星星写入 ──

    public static void setStarMode(int rarity, String mode) {
        requireValidRarity(rarity);
        if (mode == null) throw new IllegalArgumentException("star mode must not be null");
        mutateAndPublish(rarity, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.STAR_MODE, d -> {
            LevelOverride o = ensureOverride(d, rarity);
            if (o.tooltip == null) o.tooltip = new TooltipConfig();
            o.tooltip.star.mode = mode;
            o.tooltip.star.modeSpecified = true;
        });
    }

    public static void setStarRepeatChar(int rarity, String repeatChar) {
        requireValidRarity(rarity);
        if (repeatChar == null) throw new IllegalArgumentException("star repeatChar must not be null");
        mutateAndPublish(rarity, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget.STAR_REPEAT_CHAR, d -> {
            LevelOverride o = ensureOverride(d, rarity);
            if (o.tooltip == null) o.tooltip = new TooltipConfig();
            o.tooltip.star.repeatChar = repeatChar;
            o.tooltip.star.repeatCharSpecified = true;
        });
    }

    private static void requireValidRarity(int rarity) {
        if (rarity < RarityConstants.MIN_RARITY) {
            throw new IllegalArgumentException("rarity must be >= " + RarityConstants.MIN_RARITY + ", got " + rarity);
        }
    }

    private static void notifyStyleChanged(int rarity, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget target) {
        MinecraftForge.EVENT_BUS.post(
            new org.yanbwe.raritycore.event.RarityStyleChangedEvent(rarity, target));
    }

    /**
     * 在写时复制草稿上应用单个变更：批量中只改草稿；否则校验通过并成功写盘后才发布新快照并通知。
     */
    private static void mutateAndPublish(int rarity, org.yanbwe.raritycore.event.RarityStyleChangedEvent.ChangeTarget target,
                                         StyleMutation mutation) {
        synchronized (STYLE_LOCK) {
            if (batchDepth > 0) {
                StyleData working = ensureBatchWorking();
                mutation.apply(working);
                batchTouched.add(new BatchChange(rarity, target));
                return;
            }
            StyleData next = copyData(state.data);
            mutation.apply(next);
            if (!writeStyleData(next)) {
                return; // 持久化失败：内存保持旧快照，事件不发布
            }
            state = new StyleState(GENERATION.incrementAndGet(), next);
        }
        notifyStyleChanged(rarity, target);
    }

    // ── 逐级覆盖辅助 ──

    private static LevelOverride ensureOverride(StyleData d, int rarity) {
        LevelOverride o = d.rarities.get(rarity);
        if (o == null) {
            o = new LevelOverride();
            d.rarities.put(rarity, o);
        }
        return o;
    }

    // ───────────────────────── 内部工具 ─────────────────────────

    /** 仅复制生效值（不带 *Specified 标记），用于合并默认值进累计结果 */
    private static void copyTooltip(TooltipConfig src, TooltipConfig dst) {
        dst.show = src.show;
        dst.content = src.content;
        dst.colored = src.colored;
        dst.level.colored = src.level.colored;
        dst.level.translationKey = src.level.translationKey;
        dst.level.fallback = src.level.fallback;
        dst.star.colored = src.star.colored;
        dst.star.mode = src.star.mode;
        dst.star.repeatChar = src.star.repeatChar;
        dst.star.custom = src.star.custom;
    }

    private static void mergeTooltip(TooltipConfig src, TooltipConfig acc) {
        if (src.showSpecified) acc.show = src.show;
        if (src.contentSpecified) acc.content = src.content;
        if (src.coloredSpecified) acc.colored = src.colored;
        if (src.level.coloredSpecified) acc.level.colored = src.level.colored;
        if (src.level.translationKeySpecified) acc.level.translationKey = src.level.translationKey;
        if (src.level.fallbackSpecified) acc.level.fallback = src.level.fallback;
        if (src.star.coloredSpecified) acc.star.colored = src.star.colored;
        if (src.star.modeSpecified) acc.star.mode = src.star.mode;
        if (src.star.repeatCharSpecified) acc.star.repeatChar = src.star.repeatChar;
        if (src.star.customSpecified) acc.star.custom = src.star.custom;
    }

    // ── 逐级序列化（只写显式指定的字段，保住"未指定即向低等级继承"语义）──

    /** 按 *Specified 标记精确写 border 段；无任何显式字段时返回 null（不写出该键） */
    private static JsonObject writeBorder(BorderConfig b) {
        if (b == null) {
            return null;
        }
        JsonObject o = new JsonObject();
        if (b.useTextureSpecified) o.addProperty("useTexture", b.useTexture);
        if (b.defaultTextureSpecified) o.addProperty("defaultTexture", b.defaultTexture);
        if (b.styleSpecified) o.addProperty("style", b.style);
        if (b.showSpecified) o.addProperty("show", b.show);
        if (b.fallbackSpecified) o.addProperty("fallback", b.fallback);
        return o.size() == 0 ? null : o;
    }

    /** 按 *Specified 标记精确写 tooltip 段（含 level / star 子段）；无显式字段时返回 null */
    private static JsonObject writeTooltip(TooltipConfig t) {
        if (t == null) {
            return null;
        }
        JsonObject o = new JsonObject();
        if (t.showSpecified) o.addProperty("show", t.show);
        if (t.contentSpecified) o.addProperty("content", t.content);
        if (t.coloredSpecified) o.addProperty("colored", t.colored);

        JsonObject level = new JsonObject();
        if (t.level.coloredSpecified) level.addProperty("colored", t.level.colored);
        if (t.level.translationKeySpecified) level.addProperty("translationKey", t.level.translationKey);
        if (t.level.fallbackSpecified) level.addProperty("fallback", t.level.fallback);
        if (level.size() > 0) o.add("level", level);

        JsonObject star = new JsonObject();
        if (t.star.coloredSpecified) star.addProperty("colored", t.star.colored);
        if (t.star.modeSpecified) star.addProperty("mode", t.star.mode);
        if (t.star.repeatCharSpecified) star.addProperty("repeatChar", t.star.repeatChar);
        if (t.star.customSpecified) star.addProperty("custom", t.star.custom);
        if (star.size() > 0) o.add("star", star);

        return o.size() == 0 ? null : o;
    }

    private static void injectColors(StyleData data) {
        Map<Integer, Integer> colors = new HashMap<>();
        for (int i = 1; i <= RarityConstants.MAX_RARITY; i++) {
            colors.put(i, getColor(data, i));
        }
        RarityColorUtil.setCustomColors(colors);
    }

    // ───────────────────────── 持久化 ─────────────────────────

    /** 把当前已发布快照（或批量中的草稿）写入磁盘；不改变已发布状态 */
    public static void saveToFile() {
        synchronized (STYLE_LOCK) {
            StyleData d = (batchDepth > 0 && batchWorking != null) ? batchWorking : state.data;
            writeStyleData(d);
        }
    }

    /** 仅写盘，成功返回 true；调用方决定是否发布新快照 */
    private static boolean writeStyleData(StyleData data) {
        JsonObject root = buildCurrentConfigJson(data);
        try (OutputStreamWriter writer = new OutputStreamWriter(Files.newOutputStream(CONFIG_FILE), StandardCharsets.UTF_8)) {
            GSON.toJson(root, writer);
            return true;
        } catch (Exception e) {
            RarityCore.LOGGER.error("Cannot save RarityStyle config: {}", CONFIG_FILE, e);
            return false;
        }
    }

    private static JsonObject buildCurrentConfigJson(StyleData data) {
        JsonObject root = createDefaultConfigJson();
        root.addProperty("enableBorder", data.enableBorder);
        root.addProperty("enableTooltip", data.enableTooltip);
        root.addProperty("tooltipColorEnabled", data.tooltipColorEnabled);
        // defaults
        JsonObject d = new JsonObject();
        d.addProperty("color", data.defaults.color);
        JsonObject border = new JsonObject();
        border.addProperty("useTexture", data.defaults.border.useTexture);
        border.addProperty("defaultTexture", data.defaults.border.defaultTexture);
        border.addProperty("style", data.defaults.border.style);
        border.addProperty("show", data.defaults.border.show);
        border.addProperty("fallback", data.defaults.border.fallback);
        d.add("border", border);
        JsonObject tooltip = new JsonObject();
        tooltip.addProperty("show", data.defaults.tooltip.show);
        tooltip.addProperty("content", data.defaults.tooltip.content);
        tooltip.addProperty("colored", data.defaults.tooltip.colored);
        JsonObject level = new JsonObject();
        level.addProperty("colored", data.defaults.tooltip.level.colored);
        level.addProperty("translationKey", data.defaults.tooltip.level.translationKey);
        level.addProperty("fallback", data.defaults.tooltip.level.fallback);
        tooltip.add("level", level);
        JsonObject star = new JsonObject();
        star.addProperty("colored", data.defaults.tooltip.star.colored);
        star.addProperty("mode", data.defaults.tooltip.star.mode);
        star.addProperty("repeatChar", data.defaults.tooltip.star.repeatChar);
        star.addProperty("custom", data.defaults.tooltip.star.custom);
        tooltip.add("star", star);
        d.add("tooltip", tooltip);
        d.addProperty("itemNameColor", data.defaults.itemNameColor);
        JsonObject noRarity = new JsonObject();
        noRarity.addProperty("skip", data.defaults.noRarity.skip);
        noRarity.addProperty("defaultRarity", data.defaults.noRarity.defaultRarity);
        d.add("noRarity", noRarity);
        root.add("defaults", d);
        // rarities：只写显式指定的字段，未指定的字段保持缺省以便向低等级继承
        JsonObject rarities = new JsonObject();
        for (Map.Entry<Integer, LevelOverride> e : new TreeMap<>(data.rarities).entrySet()) {
            LevelOverride o = e.getValue();
            JsonObject entry = new JsonObject();
            if (o.colorSpecified) entry.addProperty("color", o.color);
            if (o.itemNameColor != null) entry.addProperty("itemNameColor", o.itemNameColor);
            JsonObject b = writeBorder(o.border);
            if (b != null) entry.add("border", b);
            JsonObject t = writeTooltip(o.tooltip);
            if (t != null) entry.add("tooltip", t);
            rarities.add(String.valueOf(e.getKey()), entry);
        }
        root.add("rarities", rarities);
        return root;
    }

    private static void generateDefaultConfigFile() {
        JsonObject root = createDefaultConfigJson();
        try {
            try (OutputStreamWriter writer = new OutputStreamWriter(Files.newOutputStream(CONFIG_FILE), StandardCharsets.UTF_8)) {
                GSON.toJson(root, writer);
                RarityCore.LOGGER.info("Created default RarityStyle config: {}", CONFIG_FILE);
            }
        } catch (Exception e) {
            RarityCore.LOGGER.error("Cannot create default RarityStyle config: {}", CONFIG_FILE, e);
        }
    }

    public static JsonObject createDefaultConfigJson() {
        JsonObject root = new JsonObject();
        root.addProperty("enableBorder", true);
        root.addProperty("enableTooltip", true);
        root.addProperty("tooltipColorEnabled", true);

        JsonObject defaults = new JsonObject();
        defaults.addProperty("color", "inherit");

        JsonObject border = new JsonObject();
        border.addProperty("useTexture", true);
        border.addProperty("defaultTexture", "raritycore:textures/border/rarity_{level}.png");
        border.addProperty("fallback", "inherit");
        border.addProperty("style", 1);
        border.addProperty("show", true);
        defaults.add("border", border);

        JsonObject tooltip = new JsonObject();
        tooltip.addProperty("show", true);
        tooltip.addProperty("content", "[@{level}] @{star}");
        tooltip.addProperty("colored", true);

        JsonObject level = new JsonObject();
        level.addProperty("colored", true);
        level.addProperty("translationKey", "$(rarity.core.{level})");
        level.addProperty("fallback", "{level}$(rarity.core.special.rarity.prefix)");
        tooltip.add("level", level);

        JsonObject star = new JsonObject();
        star.addProperty("colored", true);
        star.addProperty("mode", "repeat");
        star.addProperty("repeatChar", "★");
        star.addProperty("custom", "");
        tooltip.add("star", star);
        defaults.add("tooltip", tooltip);

        defaults.addProperty("itemNameColor", true);

        JsonObject noRarity = new JsonObject();
        noRarity.addProperty("skip", false);
        noRarity.addProperty("defaultRarity", 1);
        defaults.add("noRarity", noRarity);

        root.add("defaults", defaults);

        JsonObject rarities = new JsonObject();
        String[] colors = {"#CCCCCC", "#55FF55", "#55FFFF", "#FF55FF", "#FFCC00", "#FF6666", "#FF3333"};
        for (int i = 1; i <= 7; i++) {
            JsonObject entry = new JsonObject();
            entry.addProperty("color", colors[i - 1]);
            rarities.add(String.valueOf(i), entry);
        }
        root.add("rarities", rarities);

        return root;
    }

    // ───────────────────────── 旧文件处理 ─────────────────────────

    private static void handleLegacyFiles() {
        // client.json：清除 V14 已迁入 RarityStyle.json 的旧总开关键
        // 注意：这里只做"定向剔除"——仅删除下面 LEGACY_CLIENT_KEYS 中列出的键，
        // 文件中其余任何键（enableCacheSystem、enableIronSpellsAdapter 等本模组开关，
        // 以及用户自定义键）一律原样保留。
        //
        // 历史缺陷：本方法曾把 client.json 整体重写为"只含 enableCacheSystem"的对象，
        // 导致 1201.14.1 新增的 enableIronSpellsAdapter 每次启动都被删除，
        // 用户手动添加该键也会被吞掉，铁魔法动态映射因此永远无法关闭。
        Path clientFile = CONFIG_DIR.resolve(RarityConstants.CLIENT_CONFIG_FILE_NAME);
        try {
            if (Files.exists(clientFile)) {
                JsonObject existing;
                try (BufferedReader r = Files.newBufferedReader(clientFile)) {
                    existing = GSON.fromJson(r, JsonObject.class);
                }

                if (existing != null) {
                    boolean changed = false;
                    for (String legacyKey : LEGACY_CLIENT_KEYS) {
                        if (existing.has(legacyKey)) {
                            existing.remove(legacyKey);
                            changed = true;
                            RarityCore.LOGGER.info("Removed legacy client.json option '{}' (migrated to RarityStyle.json)", legacyKey);
                        }
                    }
                    if (changed) {
                        try (OutputStreamWriter w = new OutputStreamWriter(Files.newOutputStream(clientFile), StandardCharsets.UTF_8)) {
                            GSON.toJson(existing, w);
                        }
                    }
                }
            }
        } catch (Exception e) {
            RarityCore.LOGGER.error("Failed to clean legacy client.json options", e);
        }

        // RarityClientConfig.json：检测即直接删除（V14 已迁移至 RarityStyle.json）
        Path legacyFile = CONFIG_DIR.resolve(RarityConstants.RARITY_CLIENT_CONFIG_FILE_NAME);
        try {
            if (Files.exists(legacyFile)) {
                Files.deleteIfExists(legacyFile);
                RarityCore.LOGGER.info("Removed legacy RarityClientConfig.json (config migrated to RarityStyle.json)");
            }
        } catch (Exception e) {
            RarityCore.LOGGER.error("Failed to remove legacy RarityClientConfig.json", e);
        }
    }
}
