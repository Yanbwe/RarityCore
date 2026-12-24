package org.yanbwe.raritycore.registry;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.registries.ForgeRegistries;
import org.jetbrains.annotations.NotNull;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.compat.CompatibilityChecker;
import org.yanbwe.raritycore.event.RarityChangeEvent;
import org.yanbwe.raritycore.event.RarityQueryEvent;
import org.yanbwe.raritycore.event.RarityRegistryChangedEvent;
import org.yanbwe.raritycore.network.ChangeOperation;
import org.yanbwe.raritycore.network.DelayedSyncManager;
import org.yanbwe.raritycore.network.SyncBatchManager;
import org.yanbwe.raritycore.network.SyncManager;
import org.yanbwe.raritycore.util.RarityConstants;
import org.yanbwe.raritycore.util.ServerThreadExecutor;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class RarityRegistry {

    // 兼容镜像：仅供仍直接读取旧字段的外部代码使用，内部读取一律使用不可变快照。
    public static final ConcurrentHashMap<ResourceLocation, Integer> ITEM_RARITY_MAP = new ConcurrentHashMap<>();

    private static volatile Map<ResourceLocation, Integer> DATA_PACK_RARITIES = Map.of();
    private static volatile RarityManualLayer manualLayer = RarityManualLayer.empty();
    private static volatile Map<ResourceLocation, Integer> EFFECTIVE_MANUAL = Map.of();
    private static volatile Map<ResourceLocation, Integer> AUTO_RARITIES = Map.of();
    private static volatile boolean CLIENT_SYNC_ACTIVE = false;
    /** Client-side default override from the latest authoritative full packet; null means use local style. */
    private static volatile Integer syncedNoRarityDefaultOverride = null;
    private static final Object LAYER_LOCK = new Object();

    private static boolean isValidItemId(ResourceLocation itemId) {
        if (itemId == null || itemId.equals(ForgeRegistries.ITEMS.getDefaultKey())) return false;
        Item item = ForgeRegistries.ITEMS.getValue(itemId);
        return item != null;
    }

    /** Compatibility wrapper; auto-layer writers publish one authoritative commit. */
    public static void putAutoRarity(ResourceLocation itemId, int rarity) {
        if (itemId == null || rarity < RarityConstants.MIN_RARITY) return;
        Map<ResourceLocation, Integer> next = new HashMap<>(AUTO_RARITIES);
        next.put(itemId, rarity);
        replaceAutoRarities(next);
    }

    public static void removeAutoRarity(ResourceLocation itemId) {
        if (itemId == null || !AUTO_RARITIES.containsKey(itemId)) return;
        Map<ResourceLocation, Integer> next = new HashMap<>(AUTO_RARITIES);
        next.remove(itemId);
        replaceAutoRarities(next);
    }

    public static void register(@Nullable Item item, int rarity) {
        register(item, rarity, true);
    }

    public static void register(@Nullable Item item, int rarity, boolean syncToClients) {
        if (item == null) return;
        if (rarity < RarityConstants.MIN_RARITY) {
            RarityCore.LOGGER.warn("Ignored invalid rarity {} for item {}", rarity, item);
            return;
        }
        ResourceLocation itemId = ForgeRegistries.ITEMS.getKey(item);
        if (itemId == null || itemId.equals(ForgeRegistries.ITEMS.getDefaultKey())) return;
        ServerThreadExecutor.run(() -> commitSingleRegister(item, itemId, rarity, syncToClients));
    }

    private static void commitSingleRegister(Item item, ResourceLocation itemId, int rarity, boolean syncToClients) {
        Integer oldRarity;
        boolean visibleChanged;
        synchronized (LAYER_LOCK) {
            oldRarity = EFFECTIVE_MANUAL.get(itemId);
            manualLayer = manualLayer.toBuilder().put(itemId, rarity).build();
            rebuildEffectiveManual();
            visibleChanged = !Objects.equals(oldRarity, rarity);
        }
        if (!visibleChanged) return;

        org.yanbwe.raritycore.cache.DualCacheManager.handleConfigReload();
        SyncManager.bumpConfigVersion();
        RarityChangeEvent.ChangeType changeType = oldRarity == null
                ? RarityChangeEvent.ChangeType.REGISTER : RarityChangeEvent.ChangeType.UPDATE;
        MinecraftForge.EVENT_BUS.post(new RarityChangeEvent(item, oldRarity, rarity, changeType));
        if (syncToClients) {
            enqueueChange(new ChangeOperation(oldRarity == null
                    ? ChangeOperation.OperationType.ADD : ChangeOperation.OperationType.UPDATE, itemId, rarity));
        }
    }

    public static void unregister(@Nullable Item item, boolean syncToClients) {
        if (item == null) return;
        ResourceLocation itemId = ForgeRegistries.ITEMS.getKey(item);
        if (itemId == null || itemId.equals(ForgeRegistries.ITEMS.getDefaultKey())) return;
        ServerThreadExecutor.run(() -> commitSingleUnregister(item, itemId, syncToClients));
    }

    private static void commitSingleUnregister(Item item, ResourceLocation itemId, boolean syncToClients) {
        Integer oldRarity;
        Integer newRarity;
        synchronized (LAYER_LOCK) {
            // 只删除显式手工条目；数据包层与墓碑不动。移除后可能回退到数据包稀有度。
            if (!manualLayer.entries().containsKey(itemId)) return;
            oldRarity = EFFECTIVE_MANUAL.get(itemId);
            manualLayer = manualLayer.toBuilder().remove(itemId).build();
            rebuildEffectiveManual();
            newRarity = EFFECTIVE_MANUAL.get(itemId);
        }
        if (Objects.equals(oldRarity, newRarity)) return;

        org.yanbwe.raritycore.cache.DualCacheManager.handleConfigReload();
        SyncManager.bumpConfigVersion();
        MinecraftForge.EVENT_BUS.post(new RarityChangeEvent(
                item, oldRarity, newRarity, newRarity == null
                        ? RarityChangeEvent.ChangeType.REMOVE : RarityChangeEvent.ChangeType.UPDATE));
        if (syncToClients) {
            ChangeOperation.OperationType type = newRarity == null
                    ? ChangeOperation.OperationType.DELETE
                    : oldRarity == null ? ChangeOperation.OperationType.ADD : ChangeOperation.OperationType.UPDATE;
            enqueueChange(new ChangeOperation(type, itemId, newRarity));
        }
    }

    /**
     * Atomically applies a batch of manual changes. Zero is a tombstone; any negative value rejects
     * the complete batch before anything is published. Off-thread callers are queued to the server thread.
     * @return false when the batch is null or invalid and was not scheduled
     */
    public static boolean registerBatch(Map<ResourceLocation, Integer> rarities, boolean syncToClients) {
        if (rarities == null) return false;
        Map<ResourceLocation, Integer> copy = new LinkedHashMap<>();
        for (Map.Entry<ResourceLocation, Integer> entry : rarities.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || entry.getValue() < 0
                    || !isValidItemId(entry.getKey())) {
                RarityCore.LOGGER.warn("Rejected invalid rarity batch entry {}={}", entry.getKey(), entry.getValue());
                return false;
            }
            copy.put(entry.getKey(), entry.getValue());
        }
        return ServerThreadExecutor.run(() -> commitManualBatch(copy, syncToClients));
    }

    private static void commitManualBatch(Map<ResourceLocation, Integer> rarities, boolean syncToClients) {
        Map<ResourceLocation, RarityRegistryChangedEvent.RarityChange> changes = new LinkedHashMap<>();
        synchronized (LAYER_LOCK) {
            Map<ResourceLocation, Integer> before = EFFECTIVE_MANUAL;
            RarityManualLayer.Builder builder = manualLayer.toBuilder();
            for (Map.Entry<ResourceLocation, Integer> entry : rarities.entrySet()) {
                builder.put(entry.getKey(), entry.getValue());
            }
            manualLayer = builder.build();
            rebuildEffectiveManual();
            for (ResourceLocation id : rarities.keySet()) {
                Integer oldValue = before.get(id);
                Integer newValue = EFFECTIVE_MANUAL.get(id);
                if (!Objects.equals(oldValue, newValue)) {
                    changes.put(id, new RarityRegistryChangedEvent.RarityChange(oldValue, newValue));
                }
            }
        }
        if (changes.isEmpty()) return;

        org.yanbwe.raritycore.cache.DualCacheManager.handleConfigReload();
        SyncManager.bumpConfigVersion();
        MinecraftForge.EVENT_BUS.post(new RarityRegistryChangedEvent(
                Collections.unmodifiableMap(new LinkedHashMap<>(changes))));
        if (syncToClients) {
            for (Map.Entry<ResourceLocation, RarityRegistryChangedEvent.RarityChange> entry : changes.entrySet()) {
                RarityRegistryChangedEvent.RarityChange change = entry.getValue();
                ChangeOperation.OperationType type = change.oldRarity == null
                        ? ChangeOperation.OperationType.ADD
                        : change.newRarity == null ? ChangeOperation.OperationType.DELETE : ChangeOperation.OperationType.UPDATE;
                SyncBatchManager.addOperation(new ChangeOperation(type, entry.getKey(), change.newRarity));
            }
            DelayedSyncManager.flushPendingOperations();
        }
    }

    /**
     * Puts a validated change into the batch buffer and reacts to its immediate-flush signal.
     */
    private static void enqueueChange(ChangeOperation operation) {
        if (SyncBatchManager.addOperation(operation)) {
            DelayedSyncManager.flushPendingOperations();
        }
    }

    private static void rebuildEffectiveManual() {
        Map<ResourceLocation, Integer> next = new HashMap<>(DATA_PACK_RARITIES);
        next.putAll(manualLayer.entries());
        for (ResourceLocation removed : manualLayer.tombstones()) {
            next.remove(removed);
        }
        Map<ResourceLocation, Integer> snapshot = Collections.unmodifiableMap(next);
        EFFECTIVE_MANUAL = snapshot;
        // Legacy mirror only. External readers may observe the two CHM mutations; never read it internally.
        ITEM_RARITY_MAP.clear();
        ITEM_RARITY_MAP.putAll(snapshot);
    }

    public static RarityManualLayer getManualLayer() {
        return manualLayer;
    }

    /** Server-thread data-pack commit: snapshot is already validated; publishes one revision + full sync. */
    public static boolean replaceDataPackRarities(Map<ResourceLocation, Integer> rarities) {
        Map<ResourceLocation, Integer> copy = new LinkedHashMap<>();
        if (rarities != null) {
            rarities.forEach((id, value) -> {
                if (isValidItemId(id) && value != null && value >= RarityConstants.MIN_RARITY) copy.put(id, value);
            });
        }
        final Map<ResourceLocation, Integer> snapshot = Collections.unmodifiableMap(copy);
        ServerThreadExecutor.run(() -> commitDataPackRarities(snapshot));
        return true;
    }

    private static void commitDataPackRarities(Map<ResourceLocation, Integer> next) {
        if (CLIENT_SYNC_ACTIVE) return;
        Map<ResourceLocation, Integer> before;
        Map<ResourceLocation, Integer> after;
        synchronized (LAYER_LOCK) {
            if (next.equals(DATA_PACK_RARITIES)) return;
            before = EFFECTIVE_MANUAL;
            DATA_PACK_RARITIES = next;
            rebuildEffectiveManual();
            after = EFFECTIVE_MANUAL;
        }
        Map<ResourceLocation, RarityRegistryChangedEvent.RarityChange> changes = effectiveDiff(before, after);
        org.yanbwe.raritycore.cache.DualCacheManager.handleConfigReload();
        SyncManager.bumpConfigVersion();
        MinecraftForge.EVENT_BUS.post(new RarityRegistryChangedEvent(changes));
        syncRarityToClients();
    }

    private static Map<ResourceLocation, RarityRegistryChangedEvent.RarityChange> effectiveDiff(
            Map<ResourceLocation, Integer> before, Map<ResourceLocation, Integer> after) {
        Map<ResourceLocation, RarityRegistryChangedEvent.RarityChange> changes = new LinkedHashMap<>();
        java.util.Set<ResourceLocation> ids = new java.util.HashSet<>(before.keySet());
        ids.addAll(after.keySet());
        for (ResourceLocation id : ids) {
            Integer oldValue = before.get(id);
            Integer newValue = after.get(id);
            if (!Objects.equals(oldValue, newValue)) {
                changes.put(id, new RarityRegistryChangedEvent.RarityChange(oldValue, newValue));
            }
        }
        return changes;
    }

    private static Map<ResourceLocation, Integer> sanitizeAuto(Map<ResourceLocation, Integer> rarities) {
        Map<ResourceLocation, Integer> auto = new LinkedHashMap<>();
        if (rarities != null) {
            rarities.forEach((id, value) -> {
                if (isValidItemId(id) && value != null && value >= RarityConstants.MIN_RARITY) auto.put(id, value);
            });
        }
        return Collections.unmodifiableMap(auto);
    }

    /**
     * Server-side auto-layer commit. Routes to the owning server thread; the whole map is replaced
     * atomically and clients get an authoritative full snapshot because incremental ops carry only manual changes.
     */
    public static boolean replaceAutoRarities(Map<ResourceLocation, Integer> rarities) {
        Map<ResourceLocation, Integer> snapshot = sanitizeAuto(rarities);
        ServerThreadExecutor.run(() -> commitAutoRarities(snapshot, true));
        return true;
    }

    private static void commitAutoRarities(Map<ResourceLocation, Integer> next, boolean publish) {
        if (publish && CLIENT_SYNC_ACTIVE) return;
        synchronized (LAYER_LOCK) {
            if (next.equals(AUTO_RARITIES)) return;
            AUTO_RARITIES = next;
        }
        if (!publish) return;
        org.yanbwe.raritycore.cache.DualCacheManager.handleConfigReload();
        SyncManager.bumpConfigVersion();
        syncRarityToClients();
    }

    public static boolean applyConfigReload(RarityManualLayer nextManual, Map<ResourceLocation, Integer> nextAuto) {
        final RarityManualLayer manualCandidate = nextManual;
        final Map<ResourceLocation, Integer> autoCandidate = nextAuto == null ? null : sanitizeAuto(nextAuto);
        final boolean[] changed = {false};
        ServerThreadExecutor.run(() -> changed[0] = commitConfigReload(manualCandidate, autoCandidate));
        return changed[0];
    }

    private static boolean commitConfigReload(RarityManualLayer nextManual, Map<ResourceLocation, Integer> nextAuto) {
        if (CLIENT_SYNC_ACTIVE) return false;
        Map<ResourceLocation, Integer> before;
        Map<ResourceLocation, Integer> after;
        synchronized (LAYER_LOCK) {
            RarityManualLayer manual = nextManual != null ? nextManual : manualLayer;
            Map<ResourceLocation, Integer> auto = nextAuto != null ? nextAuto : AUTO_RARITIES;
            boolean changed = !manual.entries().equals(manualLayer.entries())
                    || !manual.tombstones().equals(manualLayer.tombstones())
                    || !auto.equals(AUTO_RARITIES);
            if (!changed) return false;
            before = EFFECTIVE_MANUAL;
            manualLayer = manual;
            AUTO_RARITIES = auto;
            rebuildEffectiveManual();
            after = EFFECTIVE_MANUAL;
        }
        Map<ResourceLocation, RarityRegistryChangedEvent.RarityChange> changes = effectiveDiff(before, after);
        org.yanbwe.raritycore.cache.DualCacheManager.handleConfigReload();
        SyncManager.bumpConfigVersion();
        MinecraftForge.EVENT_BUS.post(new RarityRegistryChangedEvent(changes));
        return true;
    }

    public static Map<ResourceLocation, Integer> getItemRarityMap() {
        return EFFECTIVE_MANUAL;
    }

    public static Integer getEffectiveManualRarity(ResourceLocation itemId) {
        return itemId == null ? null : EFFECTIVE_MANUAL.get(itemId);
    }

    public static Integer getManualRarity(ResourceLocation itemId) {
        return itemId == null ? null : manualLayer.entries().get(itemId);
    }

    public static void replaceSyncedManualRarities(Map<ResourceLocation, Integer> data) {
        synchronized (LAYER_LOCK) {
            CLIENT_SYNC_ACTIVE = true;
            DATA_PACK_RARITIES = Map.of();
            RarityManualLayer.Builder builder = RarityManualLayer.builder();
            if (data != null) {
                data.forEach((id, value) -> {
                    if (isValidItemId(id) && value != null && value >= RarityConstants.MIN_RARITY) builder.put(id, value);
                });
            }
            manualLayer = builder.build();
            rebuildEffectiveManual();
        }
    }

    public static boolean isClientSyncActive() {
        return CLIENT_SYNC_ACTIVE;
    }

    public static void clearClientSyncState() {
        synchronized (LAYER_LOCK) {
            if (!CLIENT_SYNC_ACTIVE) return;
            CLIENT_SYNC_ACTIVE = false;
            DATA_PACK_RARITIES = Map.of();
            AUTO_RARITIES = Map.of();
            manualLayer = RarityManualLayer.empty();
            syncedNoRarityDefaultOverride = null;
            rebuildEffectiveManual();
        }
    }

    /** Remote-client override applied only by a verified full snapshot; integrated hosts keep their server authority. */
    public static void applySyncedNoRarityDefault(int value) {
        if (value >= RarityConstants.MIN_RARITY) syncedNoRarityDefaultOverride = value;
    }

    public static void clearSyncedNoRarityDefault() {
        syncedNoRarityDefaultOverride = null;
    }

    public static boolean applySyncedIncrementalChanges(List<ChangeOperation> operations) {
        if (operations == null || operations.isEmpty()) return false;
        synchronized (LAYER_LOCK) {
            RarityManualLayer.Builder builder = manualLayer.toBuilder();
            for (ChangeOperation op : operations) {
                if (op == null || op.getItemId() == null) continue;
                switch (op.getType()) {
                    case ADD, UPDATE -> {
                        if (isValidItemId(op.getItemId()) && op.getRarity() != null && op.getRarity() >= RarityConstants.MIN_RARITY) {
                            builder.put(op.getItemId(), op.getRarity());
                        }
                    }
                    case DELETE -> { if (isValidItemId(op.getItemId())) builder.remove(op.getItemId()); }
                }
            }
            RarityManualLayer next = builder.build();
            boolean changed = !next.entries().equals(manualLayer.entries()) || !next.tombstones().equals(manualLayer.tombstones());
            manualLayer = next;
            rebuildEffectiveManual();
            return changed;
        }
    }

    // 获取物品的稀有度等级（标准化版本，小于 1 钳制为 1）
    public static @NotNull Integer getNormalizedRarity(@Nullable Item item) {
        Integer rawRarity = getRarity(item);
        return org.yanbwe.raritycore.util.RarityValidator.normalizeRarity(rawRarity);
    }

    // 获取物品栈的稀有度等级（标准化版本，支持 NBT 匹配，小于 1 钳制为 1）
    public static @NotNull Integer getNormalizedRarity(@Nullable ItemStack itemStack) {
        Integer rawRarity = getRarity(itemStack);
        return org.yanbwe.raritycore.util.RarityValidator.normalizeRarity(rawRarity);
    }

    // 获取物品的完整稀有度工具提示字符串（仅客户端，基于 Item）
    @OnlyIn(Dist.CLIENT)
    public static @NotNull String getLocalizedRarityTooltip(@Nullable Item item) {
        if (item == null) {
            return org.yanbwe.raritycore.config.RarityStyleConfigManager.buildTooltipText(RarityConstants.MIN_RARITY);
        }
        Integer rarity = getRarity(item);
        if (rarity == null) rarity = RarityConstants.MIN_RARITY;
        return org.yanbwe.raritycore.config.RarityStyleConfigManager.buildTooltipText(
                org.yanbwe.raritycore.util.RarityValidator.normalizeRarity(rarity));
    }

    // 获取物品栈的完整稀有度工具提示字符串（支持神化 NBT 稀有度检测，仅客户端）
    @OnlyIn(Dist.CLIENT)
    public static @NotNull String getLocalizedRarityTooltip(@Nullable ItemStack itemStack) {
        if (itemStack == null || itemStack.isEmpty()) {
            return org.yanbwe.raritycore.config.RarityStyleConfigManager.buildTooltipText(RarityConstants.MIN_RARITY);
        }
        Integer rarity = getRarity(itemStack);
        if (rarity == null) rarity = RarityConstants.MIN_RARITY;
        return org.yanbwe.raritycore.config.RarityStyleConfigManager.buildTooltipText(
                org.yanbwe.raritycore.util.RarityValidator.normalizeRarity(rarity));
    }



    // 获取物品栈的稀有度等级（支持 NBT 数据）
    public static @NotNull Integer getRarity(@Nullable ItemStack itemStack) {
        if (itemStack == null || itemStack.isEmpty()) {
            return getNoRarityDefault();
        }

        Item item = itemStack.getItem();
        ResourceLocation itemId = ForgeRegistries.ITEMS.getKey(item);
        if (itemId == null || itemId.equals(ForgeRegistries.ITEMS.getDefaultKey())) {
            return getNoRarityDefault();
        }

        return getRarityInternal(itemId, itemStack, item);
    }

    // 获取物品的稀有度等级
    public static @NotNull Integer getRarity(@Nullable Item item) {
        if (item != null) {
            ResourceLocation itemId = ForgeRegistries.ITEMS.getKey(item);
            if (itemId != null && !itemId.equals(ForgeRegistries.ITEMS.getDefaultKey())) {
                return getRarityFromItemId(itemId, item);
            }
        }
        return getNoRarityDefault();
    }

    // 获取未配置稀有度物品的默认等级（来自 RarityStyle 配置 defaults.noRarity.defaultRarity）
    public static int getNoRarityDefault() {
        Integer synced = syncedNoRarityDefaultOverride;
        if (synced != null) return synced;
        try {
            return org.yanbwe.raritycore.config.RarityStyleConfigManager.getDefaultsNoRarityDefaultRarity();
        } catch (Exception ignored) {
            return 1;
        }
    }

    // 从物品 ID 解析稀有度（注册表 > 自动计算 > 原版映射）
    private static @NotNull Integer getRarityFromItemId(ResourceLocation itemId, Item item) {
        Integer rarity = EFFECTIVE_MANUAL.get(itemId);
        if (rarity != null) {
            return rarity;
        }

        rarity = AUTO_RARITIES.get(itemId);
        if (rarity != null) {
            return rarity;
        }

        if (org.yanbwe.raritycore.config.ServerConfigManager.isCheckVanillaRarity()) {
            if (CompatibilityChecker.isVanillaRarityApiAvailable()) {
                try {
                    net.minecraft.world.item.ItemStack stackForRarity = item.getDefaultInstance();
                    Rarity vanillaRarity = stackForRarity.getRarity();
                    Integer mappedVanilla = mapVanillaRarity(vanillaRarity);
                    if (mappedVanilla > 1) {
                        return mappedVanilla;
                    }
                } catch (Throwable e) {
                    RarityCore.LOGGER.debug("Error checking vanilla rarity for item: {}", itemId, e);
                }
            }
        }

        return getNoRarityDefault();
    }

    // 统一的稀有度获取逻辑，按优先级依次尝试各来源
    private static @NotNull Integer getRarityInternal(ResourceLocation itemId, @Nullable ItemStack itemStack, Item item) {
        int result;
        String source = "vanilla";

        // 预读取 NBT tag 一次，避免后续各检测重复调用 hasTag/getTag
        CompoundTag tag = (itemStack != null && itemStack.hasTag()) ? itemStack.getTag() : null;

        if (tag != null) {

            if (org.yanbwe.raritycore.config.ServerConfigManager.isEnableNbtRarityControl()
                    && tag.contains("raritycore", CompoundTag.TAG_COMPOUND)) {
                CompoundTag data = tag.getCompound("raritycore");
                if (data.contains("Level", CompoundTag.TAG_INT)) {
                    // 钳制下限，避免负值/0 进入颜色与样式解析产生异常回退
                    result = org.yanbwe.raritycore.util.RarityValidator.normalizeRarity(data.getInt("Level"));
                    source = "nbt_control";
                    return fireQueryEvent(itemStack, result, source);
                }
            }

            Integer rarity = checkNbtRarity(itemStack);
            if (rarity != null) {
                result = rarity;
                source = "nbt";
                return fireQueryEvent(itemStack, result, source);
            }

            rarity = checkApotheosisRarityWithTag(itemStack, tag);
            if (rarity != null) {
                result = rarity;
                source = "apotheosis";
                return fireQueryEvent(itemStack, result, source);
            }

            rarity = checkIronSpellbooksRarity(itemStack);
            if (rarity != null) {
                result = rarity;
                source = "irons_spellbooks";
                return fireQueryEvent(itemStack, result, source);
            }
        }

        Integer rarity = EFFECTIVE_MANUAL.get(itemId);
        if (rarity != null) {
            result = rarity;
            source = "registry";
            return fireQueryEvent(itemStack, result, source);
        }

        int tagRarity = org.yanbwe.raritycore.config.TagRarityConfigManager.getHighestTagRarity(item);
        if (tagRarity > 1) {
            result = tagRarity;
            source = "tag";
            return fireQueryEvent(itemStack, result, source);
        }

        rarity = AUTO_RARITIES.get(itemId);
        if (rarity != null) {
            result = rarity;
            source = "auto";
            return fireQueryEvent(itemStack, result, source);
        }

        rarity = checkVanillaRarity(itemStack, item);
        if (rarity != null) {
            result = rarity;
            source = "vanilla";
            return fireQueryEvent(itemStack, result, source);
        }

        result = getNoRarityDefault();
        return fireQueryEvent(itemStack, result, source);
    }



    // 触发 RarityQueryEvent 并返回最终稀有度
    private static int fireQueryEvent(@Nullable ItemStack itemStack, int rarity, String source) {
        RarityQueryEvent event = new RarityQueryEvent(
            itemStack != null ? itemStack : ItemStack.EMPTY, rarity, source);
        MinecraftForge.EVENT_BUS.post(event);
        return event.getRarity();
    }



    // 检查 NBT 匹配稀有度
    private static Integer checkNbtRarity(@Nullable ItemStack itemStack) {
        if (itemStack != null && itemStack.hasTag()) {
            return org.yanbwe.raritycore.nbtmatching.NbtRarityMatcher.getNbtMatchedRarity(itemStack);
        }
        return null;
    }

    // 获取物品的神化稀有度（公共入口，供外部直接调用）
    @Nullable
    public static Integer getDirectApotheosisRarity(@Nullable ItemStack itemStack) {
        return checkApotheosisRarity(itemStack);
    }

    // 检查物品是否有配置的稀有度（含神化 NBT 检测）
    public static boolean hasConfiguredRarity(@Nullable Item item, @Nullable ItemStack itemStack) {
        if (item == null) {
            return false;
        }


        ResourceLocation itemId = ForgeRegistries.ITEMS.getKey(item);
        if (itemId == null || itemId.equals(ForgeRegistries.ITEMS.getDefaultKey())) {
            return false;
        }

        if (EFFECTIVE_MANUAL.containsKey(itemId)) {
            return true;
        }

        if (itemStack != null && itemStack.hasTag()) {
            Integer apothRarity = getDirectApotheosisRarity(itemStack);
            if (apothRarity != null) {
                return true;
            }
        }

        return false;
    }



    // 检查神化模组稀有度（不应缓存，依赖物品实时 NBT 数据）
    @Nullable
    private static Integer checkApotheosisRarity(@Nullable ItemStack itemStack) {
        if (!org.yanbwe.raritycore.config.ServerConfigManager.isCheckApotheosisRarity() || itemStack == null || itemStack.isEmpty()) {
            return null;
        }

        return org.yanbwe.raritycore.compat.apotheosis.ApotheosisAdapter.getMappedRarity(itemStack);
    }

    // 检查神化模组稀有度（使用已读取的 CompoundTag，避免重复 getTag()）
    @Nullable
    private static Integer checkApotheosisRarityWithTag(@Nullable ItemStack itemStack, @Nullable CompoundTag tag) {
        if (!org.yanbwe.raritycore.config.ServerConfigManager.isCheckApotheosisRarity() || itemStack == null || itemStack.isEmpty() || tag == null) {
            return null;
        }

        return org.yanbwe.raritycore.compat.apotheosis.ApotheosisAdapter.calculateApotheosisRarityFromTag(tag);
    }



    // 检查 Iron's Spellbooks 稀有度
    //
    // 注意：这里刻意不读 ClientConfigManager.isEnableIronSpellsAdapter()。
    // 该开关语义是"仅客户端显示开关"，若在此处读取，服务端进程也会读到 config/raritycore/client.json，
    // 于是同一物品在客户端与服务端可以解析出不同稀有度（多人游戏下服务器与玩家各自的
    // client.json 相互独立，无法对齐）。现在本方法在两端一致地把铁魔法物品解析为法术等级对应稀有度，
    // 显示与否由客户端渲染链路（IronSpellsDisplaySwitch）决定。
    @Nullable
    private static Integer checkIronSpellbooksRarity(@Nullable ItemStack itemStack) {
        if (itemStack == null || itemStack.isEmpty() || !itemStack.hasTag()) {
            return null;
        }
        return org.yanbwe.raritycore.compat.ironsspellbooks.IronSpellbooksAdapter.getMappedRarity(itemStack);
    }



    // 检查原版稀有度
    private static Integer checkVanillaRarity(@Nullable ItemStack itemStack, Item item) {
        if (org.yanbwe.raritycore.config.ServerConfigManager.isCheckVanillaRarity()) {
            if (CompatibilityChecker.isVanillaRarityApiAvailable()) {
                try {
                    Rarity vanillaRarity;
                    if (itemStack != null) {
                        vanillaRarity = itemStack.getRarity();
                    } else if (item != null) {
                        vanillaRarity = item.getDefaultInstance().getRarity();
                    } else {
                        return null;
                    }
                    Integer mappedVanilla = mapVanillaRarity(vanillaRarity);
                    if (mappedVanilla > 1) {
                        return mappedVanilla;
                    }
                } catch (Throwable e) {
                    RarityCore.LOGGER.debug("Error checking vanilla rarity", e);
                }
            }
        }
        return null;
    }



    // 映射原版稀有度到本模组稀有度等级
    private static Integer mapVanillaRarity(Rarity vanillaRarity) {
        if (vanillaRarity == Rarity.UNCOMMON) {
            return 3;
        } else if (vanillaRarity == Rarity.RARE) {
            return 4;
        } else if (vanillaRarity == Rarity.EPIC) {
            return 5;
        } else {
            return 1;
        }
    }


    // 返回所有被解析为指定稀有度等级的物品
    public static java.util.List<Item> getItemsByRarity(int rarity) {
        java.util.List<Item> result = new java.util.ArrayList<>();
        for (Item item : ForgeRegistries.ITEMS.getValues()) {
            if (getRarity(item) == rarity) {
                result.add(item);
            }
        }
        return java.util.Collections.unmodifiableList(result);
    }

    public static java.util.List<ResourceLocation> getItemIdsByRarity(int rarity) {
        java.util.List<ResourceLocation> result = new java.util.ArrayList<>();
        for (Item item : ForgeRegistries.ITEMS.getValues()) {
            if (getRarity(item) == rarity) {
                result.add(ForgeRegistries.ITEMS.getKey(item));
            }
        }
        return java.util.Collections.unmodifiableList(result);
    }

    public static java.util.Set<Integer> getConfiguredRarities() {
        java.util.Set<Integer> result = new java.util.HashSet<>();
        result.addAll(EFFECTIVE_MANUAL.values());
        result.addAll(AUTO_RARITIES.values());
        result.add(getNoRarityDefault());
        return java.util.Collections.unmodifiableSet(result);
    }

    public static java.util.List<Item> getItemsByRarities(java.util.Set<Integer> rarities) {
        java.util.List<Item> result = new java.util.ArrayList<>();
        if (rarities == null || rarities.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        for (Item item : ForgeRegistries.ITEMS.getValues()) {
            if (rarities.contains(getRarity(item))) {
                result.add(item);
            }
        }
        return java.util.Collections.unmodifiableList(result);
    }

    public static int getRarityCount(int rarity) {
        int count = 0;
        for (Item item : ForgeRegistries.ITEMS.getValues()) {
            if (getRarity(item) == rarity) {
                count++;
            }
        }
        return count;
    }

    // 返回当前全部已解析稀有度等级的快照（显式配置与自动计算合并，含无稀有度默认等级）
    public static java.util.Map<ResourceLocation, Integer> getAllRarityEntries() {
        java.util.Map<ResourceLocation, Integer> result = new java.util.HashMap<>(AUTO_RARITIES);
        result.putAll(EFFECTIVE_MANUAL);
        return java.util.Collections.unmodifiableMap(result);
    }

    // 获取自动计算的稀有度映射（不可变快照）
    public static java.util.Map<ResourceLocation, Integer> getAutoRarityMap() {
        return AUTO_RARITIES;
    }

    // 应用来自服务端同步的自动稀有度映射（仅客户端）
    public static void applySyncedAutoRarity(java.util.Map<ResourceLocation, Integer> autoRarityMap) {
        synchronized (LAYER_LOCK) {
            AUTO_RARITIES = sanitizeAuto(autoRarityMap);
        }
    }

    // 同步稀有度数据到客户端
    public static void syncRarityToClients() {
        SyncManager.syncRarityToClients(getItemRarityMap(), getAutoRarityMap(),
            org.yanbwe.raritycore.config.TagRarityConfigManager.getSyncedRules());
    }

    public static void syncRarityToClientsWithRetry() {
        SyncManager.syncRarityToClientsWithRetry(getItemRarityMap(), getAutoRarityMap(),
            org.yanbwe.raritycore.config.TagRarityConfigManager.getSyncedRules());
    }

    // 同步增量变更到客户端
    public static void syncIncrementalChangesToClients() {
        SyncManager.syncIncrementalChangesToClients();
    }

    // 同步增量变更到客户端（带重试机制）
    public static void syncIncrementalChangesToClientsWithRetry() {
        SyncManager.syncIncrementalChangesToClientsWithRetry();
    }

    // 获取待处理的变更操作数量
    public static int getPendingChangeCount() {
        return SyncManager.getPendingChangeCount();
    }
}
