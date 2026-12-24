package org.yanbwe.raritycore.network;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.config.TagRarityConfigManager;
import org.yanbwe.raritycore.registry.RarityRegistry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Full rarity snapshot. A snapshot is tied to the server session epoch and a monotonically
 * increasing revision, and carries the server-authoritative no-rarity fallback value.
 */
public class RaritySyncPacket {
    public static SimpleChannel INSTANCE;

    private final long sessionEpoch;
    private final long revision;
    private final int noRarityDefault;
    private final Map<ResourceLocation, Integer> rarityData;
    private final Map<ResourceLocation, Integer> autoRarityData;
    private final List<TagRuleEntry> tagRarityRules;

    public static void initialize() {
        INSTANCE = NetworkRegistry.newSimpleChannel(
                ResourceLocation.fromNamespaceAndPath(RarityCore.MODID, NetworkConstants.RARITY_SYNC_CHANNEL),
                () -> NetworkConstants.PROTOCOL_VERSION,
                NetworkConstants.PROTOCOL_VERSION::equals,
                NetworkConstants.PROTOCOL_VERSION::equals
        );
        INSTANCE.messageBuilder(RaritySyncPacket.class, 0)
                .encoder(RaritySyncPacket::encode)
                .decoder(RaritySyncPacket::new)
                .consumerMainThread(RaritySyncPacket::handle)
                .add();
    }

    /**
     * @param sessionEpoch   服务端本次会话的 epoch
     * @param revision       本次全量快照对应的服务端 revision
     * @param rarityData     手动稀有度有效层 (FinalRarity.json)
     * @param autoRarityData 自动计算的稀有度映射 (auto_rarity.json)
     * @param tagRarityRules TagRarity 规则 (TagRarity.json)
     * @param noRarityDefault 服务端权威无稀有度兜底等级
     */
    public RaritySyncPacket(long sessionEpoch, long revision,
                            Map<ResourceLocation, Integer> rarityData,
                            Map<ResourceLocation, Integer> autoRarityData,
                            List<TagRuleEntry> tagRarityRules,
                            int noRarityDefault) {
        this.sessionEpoch = sessionEpoch;
        this.revision = revision;
        this.noRarityDefault = noRarityDefault;
        this.rarityData = copyMap(rarityData);
        this.autoRarityData = copyMap(autoRarityData);
        this.tagRarityRules = tagRarityRules == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(tagRarityRules));
    }

    /** 兼容旧调用方的四参构造器；新网络路径使用带 epoch/revision 的主构造器。 */
    public RaritySyncPacket(int configVersion,
                            Map<ResourceLocation, Integer> rarityData,
                            Map<ResourceLocation, Integer> autoRarityData,
                            List<TagRuleEntry> tagRarityRules) {
        this(SyncManager.getServerSessionEpoch(), configVersion, rarityData, autoRarityData,
                tagRarityRules, RarityRegistry.getNoRarityDefault());
    }

    /** 兼容旧调用方的五参构造器。 */
    public RaritySyncPacket(int configVersion,
                            Map<ResourceLocation, Integer> rarityData,
                            Map<ResourceLocation, Integer> autoRarityData,
                            List<TagRuleEntry> tagRarityRules,
                            int noRarityDefault) {
        this(SyncManager.getServerSessionEpoch(), configVersion, rarityData, autoRarityData,
                tagRarityRules, noRarityDefault);
    }

    /** 在客户端解码数据包。格式：[long epoch] [long revision] [varInt default] [NBT manual] [NBT auto] [tag rules]。 */
    public RaritySyncPacket(FriendlyByteBuf buf) {
        this.sessionEpoch = buf.readLong();
        this.revision = buf.readLong();
        this.noRarityDefault = buf.readVarInt();
        this.rarityData = decodeRarityMap(buf);
        this.autoRarityData = decodeRarityMap(buf);
        this.tagRarityRules = decodeTagRules(buf);
    }

    public void encode(FriendlyByteBuf buf) {
        buf.writeLong(sessionEpoch);
        buf.writeLong(revision);
        buf.writeVarInt(noRarityDefault);
        encodeRarityMap(buf, rarityData);
        encodeRarityMap(buf, autoRarityData);
        encodeTagRules(buf, tagRarityRules);
    }

    private static Map<ResourceLocation, Integer> copyMap(Map<ResourceLocation, Integer> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    // -- 序列化辅助方法 -------------------------------------------------

    private static Map<ResourceLocation, Integer> decodeRarityMap(FriendlyByteBuf buf) {
        CompoundTag nbt = buf.readNbt();
        if (nbt == null || nbt.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<ResourceLocation, Integer> map = new LinkedHashMap<>();
        for (String key : nbt.getAllKeys()) {
            Tag tag = nbt.get(key);
            if (tag instanceof IntTag intTag) {
                map.put(ResourceLocation.parse(key), intTag.getAsInt());
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static void encodeRarityMap(FriendlyByteBuf buf, Map<ResourceLocation, Integer> map) {
        CompoundTag nbt = new CompoundTag();
        for (Map.Entry<ResourceLocation, Integer> entry : map.entrySet()) {
            nbt.putInt(entry.getKey().toString(), entry.getValue());
        }
        buf.writeNbt(nbt);
    }

    private static List<TagRuleEntry> decodeTagRules(FriendlyByteBuf buf) {
        int count = buf.readVarInt();
        if (count <= 0) return Collections.emptyList();
        List<TagRuleEntry> rules = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            rules.add(new TagRuleEntry(buf.readUtf(), buf.readVarInt()));
        }
        return Collections.unmodifiableList(rules);
    }

    private static void encodeTagRules(FriendlyByteBuf buf, List<TagRuleEntry> rules) {
        buf.writeVarInt(rules.size());
        for (TagRuleEntry rule : rules) {
            buf.writeUtf(rule.tagLocation());
            buf.writeVarInt(rule.rarity());
        }
    }

    public long getSessionEpoch() { return sessionEpoch; }
    public long getRevision() { return revision; }
    public int getNoRarityDefault() { return noRarityDefault; }
    public Map<ResourceLocation, Integer> getRarityData() { return rarityData; }
    public Map<ResourceLocation, Integer> getAutoRarityData() { return autoRarityData; }
    public List<TagRuleEntry> getTagRarityRules() { return tagRarityRules; }

    /** 旧 API 兼容视图：revision 超出 int 范围时饱和，不作为协议字段使用。 */
    public int getConfigVersion() {
        return revision > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) revision;
    }

    // -- TagRarity 规则传输条目 -----------------------------------------

    /** TagRarity 规则数据传输条目。 */
    public static class TagRuleEntry {
        private final String tagLocation;
        private final int rarity;

        public TagRuleEntry(String tagLocation, int rarity) {
            if (tagLocation == null) throw new IllegalArgumentException("tagLocation must not be null");
            if (rarity < 1) throw new IllegalArgumentException("rarity must be >= 1, got " + rarity);
            this.tagLocation = tagLocation;
            this.rarity = rarity;
        }

        public String tagLocation() { return tagLocation; }
        public int rarity() { return rarity; }

        @SuppressWarnings("deprecation")
        public net.minecraft.tags.TagKey<net.minecraft.world.item.Item> toTagKey() {
            return net.minecraft.tags.TagKey.create(
                net.minecraftforge.registries.ForgeRegistries.ITEMS.getRegistryKey(),
                new ResourceLocation(tagLocation));
        }
    }

    // -- 客户端处理器 ---------------------------------------------------

    public boolean handle(Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_CLIENT) {
                RarityCore.LOGGER.warn("RaritySyncPacket received on wrong side, ignoring");
                return;
            }
            if (!ClientSyncState.canAcceptFull(sessionEpoch, revision)) {
                RarityCore.LOGGER.debug("Ignored stale/full-less rarity snapshot: epoch={}, revision={}", sessionEpoch, revision);
                return;
            }
            if (noRarityDefault < 1) {
                RarityCore.LOGGER.warn("Rejected full rarity snapshot with invalid noRarityDefault={}", noRarityDefault);
                RequestFullRaritySyncPacket.sendToServer();
                return;
            }

            MinecraftServer integratedServer = ServerLifecycleHooks.getCurrentServer();
            if (integratedServer != null) {
                // Integrated host shares the static registry with its server: acknowledge the
                // sequence only, never overwrite or clear authoritative server state/defaults.
                ClientSyncState.markFull(sessionEpoch, revision);
                org.yanbwe.raritycore.client.CacheInvalidationListener.onNetworkSync();
                return;
            }

            try {
                RarityRegistry.replaceSyncedManualRarities(rarityData);
                RarityRegistry.applySyncedAutoRarity(autoRarityData);
                TagRarityConfigManager.applySyncedRules(tagRarityRules);
                RarityRegistry.applySyncedNoRarityDefault(noRarityDefault);
                ClientSyncState.markFull(sessionEpoch, revision);
            } catch (RuntimeException e) {
                RarityCore.LOGGER.error("Failed to apply full rarity snapshot, requesting recovery snapshot", e);
                RequestFullRaritySyncPacket.sendToServer();
                return;
            }
            org.yanbwe.raritycore.client.CacheInvalidationListener.onNetworkSync();
            RarityCore.LOGGER.debug("Rarity snapshot accepted: epoch={}, revision={}, {} manual, {} auto, {} tags",
                sessionEpoch, revision, rarityData.size(), autoRarityData.size(), tagRarityRules.size());
        });
        ctx.get().setPacketHandled(true);
        return true;
    }

    /** 重置客户端网络 baseline，强制下次登录重新建立全量快照。 */
    public static void resetClientVersion() {
        ClientSyncState.reset();
        RarityCore.LOGGER.debug("Client rarity sync baseline reset");
    }
}
