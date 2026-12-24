package org.yanbwe.raritycore.cache;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.cache.CacheMetrics.CacheType;
import org.yanbwe.raritycore.nbtmatching.NbtRarityMatcher;
import org.yanbwe.raritycore.registry.RarityRegistry;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Two-level rarity cache. Every entry is tagged with the generation it was computed for.
 * Invalidating publishes a new generation; a slow renderer holding an old generation can
 * never make its result visible in the new cache.
 */
public class DualCacheManager {
    private static final AtomicLong GENERATION = new AtomicLong();
    private static final Object REFRESH_LOCK = new Object();
    private static boolean refreshing = false;
    private static boolean refreshPending = false;

    private static volatile Cache<ResourceLocation, TaggedValue> idCache;
    private static volatile Cache<String, TaggedValue> nbtCache;
    private static volatile CacheConfig config = new CacheConfig();

    private record TaggedValue(long generation, int rarity) {}

    public static CacheConfig getConfig() {
        return config;
    }

    /** Capture before computing a rarity; pass it back to cacheRarity so stale computations are dropped. */
    public static long currentGeneration() {
        return GENERATION.get();
    }

    public static void initialize() {
        reloadOnce();
        RarityCore.LOGGER.info("Dual cache system initialized - ID cache: {}, NBT cache: {}",
                idCache.size(), nbtCache.size());
    }

    private static Cache<String, TaggedValue> createNbtCache(CacheConfig cfg) {
        int actualNbtCacheSize = cfg.getActualMaxNbtCacheSize();
        RarityCore.LOGGER.info("NBT cache created with dynamic capacity: {} entries", actualNbtCacheSize);
        return CacheBuilder.newBuilder()
                .maximumSize(actualNbtCacheSize)
                .expireAfterWrite(60, TimeUnit.MINUTES)
                .expireAfterAccess(30, TimeUnit.MINUTES)
                .build();
    }

    private static void reloadOnce() {
        long generation = GENERATION.incrementAndGet();
        CacheConfig nextConfig = new CacheConfig();
        nextConfig.loadFromConfig();
        Cache<ResourceLocation, TaggedValue> nextId = CacheBuilder.newBuilder().build();
        Cache<String, TaggedValue> nextNbt = createNbtCache(nextConfig);

        int loaded = 0;
        for (Map.Entry<ResourceLocation, Integer> entry : RarityRegistry.getItemRarityMap().entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                nextId.put(entry.getKey(), new TaggedValue(generation, entry.getValue()));
                loaded++;
            }
        }
        idCache = nextId;
        nbtCache = nextNbt;
        config = nextConfig;
        RarityCore.LOGGER.info("ID cache preloaded: {} items", loaded);
    }

    /**
     * Serialized, coalescing refresh. Concurrent requests during a rebuild set refreshPending and
     * are guaranteed one more rebuild after the current one; no request is silently dropped.
     */
    public static void handleConfigReload() {
        synchronized (REFRESH_LOCK) {
            if (refreshing) {
                refreshPending = true;
                return;
            }
            refreshing = true;
        }
        try {
            while (true) {
                synchronized (REFRESH_LOCK) {
                    refreshPending = false;
                }
                try {
                    reloadOnce();
                } catch (Throwable t) {
                    RarityCore.LOGGER.error("Failed to rebuild rarity cache", t);
                }
                synchronized (REFRESH_LOCK) {
                    if (!refreshPending) {
                        refreshing = false;
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            synchronized (REFRESH_LOCK) {
                refreshing = false;
                refreshPending = false;
            }
            throw t;
        }
    }

    private static Integer unwrap(TaggedValue value, long generation) {
        return value != null && value.generation == generation ? value.rarity : null;
    }

    public static Integer getCachedRarity(ItemStack itemStack) {
        if (itemStack == null || itemStack.isEmpty()) return null;
        CacheConfig cfg = config;
        Cache<ResourceLocation, TaggedValue> ids = idCache;
        Cache<String, TaggedValue> nbts = nbtCache;
        long generation = GENERATION.get();

        CompoundTag tag = itemStack.hasTag() ? itemStack.getTag() : null;
        boolean hasNbtData = tag != null;
        if (cfg.isNbtCacheEnabled() && hasNbtData && nbts != null) {
            Integer result = unwrap(nbts.getIfPresent(generateNbtKey(itemStack)), generation);
            if (result != null) {
                CacheMetrics.recordHit(CacheType.NBT);
                return result;
            }
        }

        if (hasNbtData && tag.contains("affix_data")) {
            CacheMetrics.recordMiss();
            return null;
        }
        if (hasNbtData && tag.contains("irons_spellbooks:spell_container")) {
            CacheMetrics.recordMiss();
            return null;
        }

        ResourceLocation idKey = generateIdKey(itemStack);
        if (idKey == null) {
            CacheMetrics.recordMiss();
            return null;
        }
        if (NbtRarityMatcher.hasRulesForItem(idKey)) {
            CacheMetrics.recordMiss();
            return null;
        }

        Integer idResult = ids != null ? unwrap(ids.getIfPresent(idKey), generation) : null;
        if (idResult != null) {
            CacheMetrics.recordHit(CacheType.ID);
            return idResult;
        }
        CacheMetrics.recordMiss();
        return null;
    }

    /** Compatibility entry point; captures the generation at call time. */
    public static void cacheRarity(ItemStack itemStack, Integer rarity) {
        cacheRarity(itemStack, rarity, GENERATION.get());
    }

    /** Writes only if the generation captured before computation is still current. */
    public static void cacheRarity(ItemStack itemStack, Integer rarity, long generation) {
        if (itemStack == null || itemStack.isEmpty() || rarity == null || generation != GENERATION.get()) return;
        CacheConfig cfg = config;
        Cache<ResourceLocation, TaggedValue> ids = idCache;
        Cache<String, TaggedValue> nbts = nbtCache;
        CompoundTag tag = itemStack.hasTag() ? itemStack.getTag() : null;
        boolean hasApotheosisData = tag != null && tag.contains("affix_data");
        boolean hasIronsData = tag != null && tag.contains("irons_spellbooks:spell_container");
        TaggedValue tagged = new TaggedValue(generation, rarity);

        if (hasApotheosisData || hasIronsData) {
            if (cfg.isNbtCacheEnabled() && nbts != null) nbts.put(generateNbtKey(itemStack), tagged);
        } else {
            ResourceLocation idKey = generateIdKey(itemStack);
            if (idKey != null && ids != null) ids.put(idKey, tagged);
            if (cfg.isNbtCacheEnabled() && tag != null && nbts != null) nbts.put(generateNbtKey(itemStack), tagged);
        }
    }

    private static ResourceLocation generateIdKey(ItemStack itemStack) {
        return ForgeRegistries.ITEMS.getKey(itemStack.getItem());
    }

    private static boolean shouldSkipNbtKeyGeneration(ItemStack itemStack) {
        if (itemStack == null || itemStack.isEmpty() || itemStack.getItem() == null) return true;
        ResourceLocation itemId = ForgeRegistries.ITEMS.getKey(itemStack.getItem());
        if (itemId == null) return true;
        if (NbtRarityMatcher.hasRulesForItem(itemId)) return false;
        if (itemStack.hasTag()) {
            CompoundTag tag = itemStack.getTag();
            if (tag != null && (tag.contains("affix_data") || tag.contains("irons_spellbooks:spell_container"))) return false;
        }
        return true;
    }

    private static String generateNbtKey(ItemStack itemStack) {
        ResourceLocation itemId = generateIdKey(itemStack);
        if (itemId == null) return "unknown:item";
        if (shouldSkipNbtKeyGeneration(itemStack)) return itemId.toString();
        StringBuilder key = new StringBuilder(itemId.toString());
        if (itemStack.hasTag()) {
            CompoundTag tag = itemStack.getTag();
            if (tag != null) key.append("|nbt:").append(tag.hashCode());
        }
        return key.toString();
    }

    public static Integer getCachedRarityByItem(Item item) {
        if (item == null) return null;
        ResourceLocation idKey = ForgeRegistries.ITEMS.getKey(item);
        if (idKey == null || idKey.equals(ForgeRegistries.ITEMS.getDefaultKey())) return null;
        if (NbtRarityMatcher.hasRulesForItem(idKey)) {
            CacheMetrics.recordMiss();
            return null;
        }
        Cache<ResourceLocation, TaggedValue> ids = idCache;
        Integer idResult = ids != null ? unwrap(ids.getIfPresent(idKey), GENERATION.get()) : null;
        if (idResult != null) {
            CacheMetrics.recordHit(CacheType.ID);
            return idResult;
        }
        CacheMetrics.recordMiss();
        return null;
    }

    public static Integer getCachedNbtRarity(String nbtKey) {
        Cache<String, TaggedValue> nbts = nbtCache;
        if (nbtKey == null || nbtKey.isEmpty() || nbts == null) return null;
        return unwrap(nbts.getIfPresent(nbtKey), GENERATION.get());
    }

    public static void cacheNbtRarity(String nbtKey, Integer rarity) {
        cacheNbtRarity(nbtKey, rarity, GENERATION.get());
    }

    /** Generation-checked write for computations that captured their generation before computing. */
    public static void cacheNbtRarity(String nbtKey, Integer rarity, long generation) {
        Cache<String, TaggedValue> nbts = nbtCache;
        if (nbtKey == null || nbtKey.isEmpty() || rarity == null || nbts == null || generation != GENERATION.get()) return;
        nbts.put(nbtKey, new TaggedValue(generation, rarity));
    }

    public static void invalidateNbtCacheEntry(String nbtKey) {
        invalidateAllGenerations();
    }

    /** Clearing NBT entries also invalidates old-generation ID entries, so bump generation once. */
    public static void invalidateAllNbtCache() {
        invalidateAllGenerations();
    }

    public static void invalidate(ResourceLocation itemId) {
        invalidateAllGenerations();
    }

    public static void invalidate(ItemStack itemStack) {
        if (itemStack == null || itemStack.isEmpty()) return;
        invalidateAllGenerations();
    }

    /** Every invalidation advances the generation, so a computation from before it can never write back. */
    private static void invalidateAllGenerations() {
        GENERATION.incrementAndGet();
        Cache<String, TaggedValue> nbts = nbtCache;
        Cache<ResourceLocation, TaggedValue> ids = idCache;
        if (nbts != null) nbts.invalidateAll();
        if (ids != null) ids.invalidateAll();
    }

    public static long getNbtCacheSize() {
        Cache<String, TaggedValue> nbts = nbtCache;
        return nbts != null ? nbts.size() : 0;
    }

    public static CacheStatistics getStatistics() {
        Cache<ResourceLocation, TaggedValue> ids = idCache;
        Cache<String, TaggedValue> nbts = nbtCache;
        return new CacheStatistics(ids != null ? ids.size() : 0, nbts != null ? nbts.size() : 0,
                CacheMetrics.getIdHitRate(), CacheMetrics.getNbtHitRate(), CacheMetrics.getOverallHitRate());
    }

    public static class CacheStatistics {
        private final long idCacheSize;
        private final long nbtCacheSize;
        private final double idHitRate;
        private final double nbtHitRate;
        private final double overallHitRate;

        public CacheStatistics(long idCacheSize, long nbtCacheSize, double idHitRate, double nbtHitRate, double overallHitRate) {
            this.idCacheSize = idCacheSize;
            this.nbtCacheSize = nbtCacheSize;
            this.idHitRate = idHitRate;
            this.nbtHitRate = nbtHitRate;
            this.overallHitRate = overallHitRate;
        }

        public long getIdCacheSize() { return idCacheSize; }
        public long getNbtCacheSize() { return nbtCacheSize; }
        public double getIdHitRate() { return idHitRate; }
        public double getNbtHitRate() { return nbtHitRate; }
        public double getOverallHitRate() { return overallHitRate; }

        @Override
        public String toString() {
            return String.format("CacheStats{ID: %d/%.1f%%, NBT: %d/%.1f%%, Overall: %.1f%%}",
                    idCacheSize, idHitRate, nbtCacheSize, nbtHitRate, overallHitRate);
        }
    }
}