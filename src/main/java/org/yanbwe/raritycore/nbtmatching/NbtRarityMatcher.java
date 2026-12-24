package org.yanbwe.raritycore.nbtmatching;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;
import org.yanbwe.raritycore.RarityCore;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * NBT稀有度匹配器核心类
 * 负责根据物品的NBT标签匹配对应的稀有度配置
 */
public class NbtRarityMatcher {

    /**
     * 规则版本号——规则变更时递增
     * 供 NbtSyncManager 判断是否需要重建缓存
     */
    private static final AtomicInteger RULE_VERSION = new AtomicInteger(0);

    /**
     * 物品ID到匹配规则的映射缓存。整个 Map 与每个列表都不可变，
     * 写操作在 RULE_LOCK 内构建新快照后一次性替换，读取无需加锁。
     */
    private static volatile Map<ResourceLocation, List<NbtMatchRule>> RULES_CACHE = Map.of();
    private static final Object RULE_LOCK = new Object();

    /**
     * 获取物品的NBT匹配稀有度(带缓存)
     * @param itemStack 要检查的物品堆
     * @return 匹配的稀有度等级,如果没有匹配则返回null
     */
    @Nullable
    public static Integer getNbtMatchedRarity(ItemStack itemStack) {
        if (itemStack == null || itemStack.isEmpty() || !itemStack.hasTag()) {
            return null;
        }

        // 使用缓存获取结果
        return SimpleNbtCache.getCachedRarity(itemStack);
    }

    /**
     * 直接计算稀有度(不使用缓存,供缓存内部调用)
     * @param itemStack 物品堆
     * @return 计算的稀有度
     */
    public static Integer calculateWithoutCache(ItemStack itemStack) {
        if (itemStack == null || itemStack.isEmpty() || !itemStack.hasTag()) {
            return null;
        }

        Item item = itemStack.getItem();
        if (item == null) {
            return null;
        }

        ResourceLocation itemId = ForgeRegistries.ITEMS.getKey(item);
        if (itemId == null || itemId.equals(ForgeRegistries.ITEMS.getDefaultKey())) {
            return null;
        }

        Map<ResourceLocation, List<NbtMatchRule>> snapshot = RULES_CACHE;
        List<NbtMatchRule> rules = snapshot.getOrDefault(itemId, List.of());
        if (rules.isEmpty()) {
            return null;
        }

        for (NbtMatchRule rule : rules) {
            if (rule != null && rule.isEnabled() && rule.matches(itemStack)) {
                return rule.getRarity();
            }
        }

        return null;
    }

    /**
     * 用给定规则整体替换规则表。传入列表的顺序决定同优先级规则的匹配顺序；
     * 每个物品内部仍会按 priority 降序稳定排序。
     */
    public static void replaceRules(List<NbtMatchRule> rules) {
        // 与 registerRule/clear* 共用同一把锁：构建与发布必须在临界区内，
        // 否则并发注册可能在整体替换之后用旧快照覆盖新规则。
        synchronized (RULE_LOCK) {
            Map<ResourceLocation, List<NbtMatchRule>> next = new HashMap<>();
            if (rules != null) {
                for (NbtMatchRule rule : rules) {
                    if (rule == null || rule.getItemId() == null) {
                        continue;
                    }
                    next.computeIfAbsent(rule.getItemId(), key -> new ArrayList<>()).add(rule);
                }
            }

            Map<ResourceLocation, List<NbtMatchRule>> immutable = new HashMap<>();
            next.forEach((id, list) -> {
                list.sort(Comparator.comparingInt(NbtMatchRule::getPriority).reversed());
                immutable.put(id, List.copyOf(list));
            });
            RULES_CACHE = Collections.unmodifiableMap(immutable);
            RULE_VERSION.incrementAndGet();
        }
    }

    /**
     * 注册匹配规则
     * @param rule 要注册的匹配规则
     */
    public static void registerRule(NbtMatchRule rule) {
        if (rule == null || rule.getItemId() == null) {
            RarityCore.LOGGER.warn("尝试注册无效的NBT匹配规则");
            return;
        }

        synchronized (RULE_LOCK) {
            Map<ResourceLocation, List<NbtMatchRule>> next = new HashMap<>(RULES_CACHE);
            List<NbtMatchRule> rules = new ArrayList<>(next.getOrDefault(rule.getItemId(), List.of()));
            rules.add(rule);
            // 按优先级降序排序(数值大的优先级高)
            rules.sort(Comparator.comparingInt(NbtMatchRule::getPriority).reversed());
            next.put(rule.getItemId(), List.copyOf(rules));
            RULES_CACHE = Collections.unmodifiableMap(next);
            RULE_VERSION.incrementAndGet();
        }

        RarityCore.LOGGER.debug("注册NBT匹配规则: {} -> 稀有度{} (优先级:{})",
            rule.getItemId(), rule.getRarity(), rule.getPriority());
    }

    /**
     * 为指定物品ID清除所有规则
     * @param itemId 物品ID
     */
    public static void clearRulesForResource(ResourceLocation itemId) {
        synchronized (RULE_LOCK) {
            if (!RULES_CACHE.containsKey(itemId)) {
                return;
            }
            Map<ResourceLocation, List<NbtMatchRule>> next = new HashMap<>(RULES_CACHE);
            next.remove(itemId);
            RULES_CACHE = Collections.unmodifiableMap(next);
            RULE_VERSION.incrementAndGet();
        }
        RarityCore.LOGGER.debug("清除物品 {} 的所有NBT匹配规则", itemId);
    }

    /**
     * 重新加载所有规则(通常在配置文件更改后调用)
     */
    public static void reloadRules() {
        NbtConfigLoader.loadAllConfigs();
    }

    /**
     * 获取当前缓存的规则数量统计
     * @return 各物品ID的规则数量映射
     */
    public static Map<ResourceLocation, Integer> getRuleStatistics() {
        Map<ResourceLocation, Integer> stats = new HashMap<>();
        for (Map.Entry<ResourceLocation, List<NbtMatchRule>> entry : RULES_CACHE.entrySet()) {
            stats.put(entry.getKey(), entry.getValue().size());
        }
        return stats;
    }

    /**
     * 验证规则的有效性
     * @param rule 要验证的规则
     * @return 是否有效
     */
    public static boolean validateRule(NbtMatchRule rule) {
        if (rule == null) {
            return false;
        }

        if (rule.getItemId() == null) {
            RarityCore.LOGGER.warn("规则缺少物品ID");
            return false;
        }

        if (rule.getConditions() == null || rule.getConditions().isEmpty()) {
            RarityCore.LOGGER.warn("规则 {} 缺少匹配条件", rule.getItemId());
            return false;
        }

        if (rule.getRarity() < 1) {
            RarityCore.LOGGER.warn("规则 {} 的稀有度值 {} 无效（必须 >= 1）",
                rule.getItemId(), rule.getRarity());
            return false;
        }

        return true;
    }

    /**
     * 检查指定物品是否有匹配的NBT规则
     * @param itemId 物品资源位置
     * @return 如果有规则返回true
     */
    public static boolean hasRulesForItem(ResourceLocation itemId) {
        if (itemId == null) {
            return false;
        }
        List<NbtMatchRule> rules = RULES_CACHE.get(itemId);
        return rules != null && !rules.isEmpty();
    }

    /**
     * 获取规则总数
     * @return 规则数量
     */
    public static int getRuleCount() {
        return RULES_CACHE.values().stream()
            .mapToInt(List::size)
            .sum();
    }

    /**
     * 获取规则缓存(仅供同步使用)
     * 返回深拷贝以避免并发修改问题
     * @return 规则缓存的深拷贝副本
     */
    public static Map<ResourceLocation, List<NbtMatchRule>> getRulesCacheForSync() {
        Map<ResourceLocation, List<NbtMatchRule>> deepCopy = new HashMap<>();
        for (Map.Entry<ResourceLocation, List<NbtMatchRule>> entry : RULES_CACHE.entrySet()) {
            deepCopy.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        }
        return deepCopy;
    }

    /**
     * 清空所有规则(仅供同步使用)
     */
    public static void clearAllRules() {
        synchronized (RULE_LOCK) {
            RULES_CACHE = Map.of();
            RULE_VERSION.incrementAndGet();
        }
        RarityCore.LOGGER.debug("已清空所有NBT匹配规则");
    }

    /**
     * 获取当前规则版本号
     */
    public static int getRuleVersion() {
        return RULE_VERSION.get();
    }
}
