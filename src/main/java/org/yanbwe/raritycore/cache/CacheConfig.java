package org.yanbwe.raritycore.cache;

import net.minecraftforge.registries.ForgeRegistries;
import org.yanbwe.raritycore.config.ClientConfigManager;

/**
 * 缓存系统配置（由 client.json 的缓存容量配置驱动）
 */
public class CacheConfig {
    // NBT缓存开关
    private boolean nbtCacheEnabled = true;

    // NBT缓存最大条目数（固定模式）
    private int maxNbtCacheSize = 10000;

    // 是否启用动态容量
    private boolean dynamicCapacityEnabled = true;

    // 动态容量倍数（当前物品数量的倍数）
    private double dynamicCapacityMultiplier = 2.0;

    // 动态容量最小值
    private int dynamicCapacityMin = 1000;

    // 动态容量最大值
    private int dynamicCapacityMax = 999999;

    /**
     * 缓存清理阈值（0.0-1.0）
     * @deprecated 已无调用方，仅为公开 API 兼容保留；新代码不要使用。
     */
    @Deprecated
    private double cleanupThreshold = 0.9;

    public CacheConfig() {
        loadFromConfig();
    }

    /**
     * 从 ClientConfigManager 的当前快照读取缓存容量配置并钳制到合法范围。
     * 公开供 DualCacheManager 在初始化/重载重建 NBT 缓存前调用。
     */
    public void loadFromConfig() {
        nbtCacheEnabled = ClientConfigManager.isNbtCacheEnabled();
        maxNbtCacheSize = Math.max(1, ClientConfigManager.getMaxNbtCacheSize());
        dynamicCapacityEnabled = ClientConfigManager.isDynamicCapacityEnabled();
        double multiplier = ClientConfigManager.getDynamicCapacityMultiplier();
        dynamicCapacityMultiplier = (Double.isNaN(multiplier) || Double.isInfinite(multiplier))
                ? 2.0 : Math.max(0.1, multiplier);
        dynamicCapacityMin = Math.max(1, ClientConfigManager.getDynamicCapacityMin());
        dynamicCapacityMax = Math.max(dynamicCapacityMin, ClientConfigManager.getDynamicCapacityMax());
    }

    /**
     * 获取NBT缓存的实际最大容量（动态计算）
     * @return 计算后的最大容量
     */
    public int getActualMaxNbtCacheSize() {
        if (!dynamicCapacityEnabled) {
            return maxNbtCacheSize;
        }

        // 获取当前物品总数
        int itemCount = getCurrentItemCount();

        // 计算动态容量
        int dynamicSize = (int) (itemCount * dynamicCapacityMultiplier);

        // 应用最小值和最大值限制
        dynamicSize = Math.max(dynamicCapacityMin, dynamicSize);
        dynamicSize = Math.min(dynamicCapacityMax, dynamicSize);

        return dynamicSize;
    }

    /**
     * 获取当前注册的物品总数
     * @return 物品注册表中的物品数量
     */
    private int getCurrentItemCount() {
        try {
            return ForgeRegistries.ITEMS.getValues().size();
        } catch (Exception | LinkageError e) {
            // Registry unavailable (for example before bootstrap in a tooling runtime): keep a safe fixed count.
            return 1000;
        }
    }

    // getter/setter方法
    public boolean isNbtCacheEnabled() {
        return nbtCacheEnabled;
    }

    public void setNbtCacheEnabled(boolean nbtCacheEnabled) {
        this.nbtCacheEnabled = nbtCacheEnabled;
    }

    public int getMaxNbtCacheSize() {
        return maxNbtCacheSize;
    }

    public void setMaxNbtCacheSize(int maxNbtCacheSize) {
        this.maxNbtCacheSize = Math.max(1, maxNbtCacheSize);
    }

    public boolean isDynamicCapacityEnabled() {
        return dynamicCapacityEnabled;
    }

    public void setDynamicCapacityEnabled(boolean dynamicCapacityEnabled) {
        this.dynamicCapacityEnabled = dynamicCapacityEnabled;
    }

    public double getDynamicCapacityMultiplier() {
        return dynamicCapacityMultiplier;
    }

    public void setDynamicCapacityMultiplier(double dynamicCapacityMultiplier) {
        this.dynamicCapacityMultiplier = Math.max(0.1, dynamicCapacityMultiplier);
    }

    public int getDynamicCapacityMin() {
        return dynamicCapacityMin;
    }

    public void setDynamicCapacityMin(int dynamicCapacityMin) {
        this.dynamicCapacityMin = Math.max(1, dynamicCapacityMin);
    }

    public int getDynamicCapacityMax() {
        return dynamicCapacityMax;
    }

    public void setDynamicCapacityMax(int dynamicCapacityMax) {
        this.dynamicCapacityMax = Math.max(this.dynamicCapacityMin, Math.max(1, dynamicCapacityMax));
    }

    /**
     * @deprecated 已无调用方，仅为公开 API 兼容保留。
     */
    @Deprecated
    public double getCleanupThreshold() {
        return cleanupThreshold;
    }

    /**
     * @deprecated 已无调用方，仅为公开 API 兼容保留。
     */
    @Deprecated
    public void setCleanupThreshold(double cleanupThreshold) {
        this.cleanupThreshold = Math.max(0.0, Math.min(1.0, cleanupThreshold));
    }
}