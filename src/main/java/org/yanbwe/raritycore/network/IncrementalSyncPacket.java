package org.yanbwe.raritycore.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.registry.RarityRegistry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

public class IncrementalSyncPacket {
    public static SimpleChannel INSTANCE;

    /** 单次增量同步包允许的最大操作数，防止恶意数据包导致 OOM */
    private static final int MAX_OPERATIONS = 10000;

    private final long sessionEpoch;
    private final long revision;
    private final List<ChangeOperation> changeOperations;

    public static void initialize() {
        INSTANCE = NetworkRegistry.newSimpleChannel(
                ResourceLocation.fromNamespaceAndPath(RarityCore.MODID, NetworkConstants.INCREMENTAL_SYNC_CHANNEL),
                () -> NetworkConstants.PROTOCOL_VERSION,
                NetworkConstants.PROTOCOL_VERSION::equals,
                NetworkConstants.PROTOCOL_VERSION::equals
        );
        INSTANCE.messageBuilder(IncrementalSyncPacket.class, 0)
                .encoder(IncrementalSyncPacket::encode)
                .decoder(IncrementalSyncPacket::new)
                .consumerMainThread(IncrementalSyncPacket::handle)
                .add();
    }

    public IncrementalSyncPacket(long sessionEpoch, long revision, List<ChangeOperation> changeOperations) {
        this.sessionEpoch = sessionEpoch;
        this.revision = revision;
        this.changeOperations = changeOperations == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(changeOperations));
    }

    /** 兼容旧调用方；正式发送路径显式携带当前会话 epoch/revision。 */
    public IncrementalSyncPacket(List<ChangeOperation> changeOperations) {
        this(SyncManager.getServerSessionEpoch(), SyncManager.getRevision(), changeOperations);
    }

    public IncrementalSyncPacket(FriendlyByteBuf buf) {
        this.sessionEpoch = buf.readLong();
        this.revision = buf.readLong();
        int size = buf.readInt();
        if (size < 0 || size > MAX_OPERATIONS) {
            RarityCore.LOGGER.warn("IncrementalSyncPacket received with invalid size: {}, discarding packet", size);
            this.changeOperations = Collections.emptyList();
            return;
        }
        List<ChangeOperation> decoded = new ArrayList<>(size);
        ChangeOperation.OperationType[] allTypes = ChangeOperation.OperationType.values();
        for (int i = 0; i < size; i++) {
            int opType = buf.readInt();
            if (opType < 0 || opType >= allTypes.length) {
                RarityCore.LOGGER.warn("IncrementalSyncPacket received invalid operation type: {}, skipping entry", opType);
                buf.readUtf();
                if (buf.readBoolean()) {
                    buf.readInt();
                }
                continue;
            }
            String itemIdStr = buf.readUtf();
            ResourceLocation itemId = ResourceLocation.parse(itemIdStr);
            Integer rarity = null;
            if (buf.readBoolean()) {
                rarity = buf.readInt();
            }
            decoded.add(new ChangeOperation(allTypes[opType], itemId, rarity));
        }
        this.changeOperations = Collections.unmodifiableList(decoded);
    }

    public void encode(FriendlyByteBuf buf) {
        buf.writeLong(sessionEpoch);
        buf.writeLong(revision);
        buf.writeInt(changeOperations.size());
        for (ChangeOperation op : changeOperations) {
            buf.writeInt(op.getType().ordinal());
            buf.writeUtf(op.getItemId().toString());
            buf.writeBoolean(op.getRarity() != null);
            if (op.getRarity() != null) {
                buf.writeInt(op.getRarity());
            }
        }
    }

    public boolean handle(Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_CLIENT) {
                RarityCore.LOGGER.warn("IncrementalSyncPacket received on wrong side, ignoring");
                return;
            }
            if (!ClientSyncState.canAcceptIncremental(sessionEpoch, revision)) {
                if (!ClientSyncState.isSameEpoch(sessionEpoch)) {
                    // No usable baseline for this session: ask the server for a full snapshot.
                    RarityCore.LOGGER.debug("Incremental packet lacks baseline (epoch={}, revision={}), requesting full sync",
                            sessionEpoch, revision);
                    RequestFullRaritySyncPacket.sendToServer();
                }
                return;
            }

            MinecraftServer integratedServer = ServerLifecycleHooks.getCurrentServer();
            if (integratedServer != null) {
                // Integrated host shares the authoritative server registry. Acknowledge only.
                ClientSyncState.markIncremental(sessionEpoch, revision);
                org.yanbwe.raritycore.client.CacheInvalidationListener.onNetworkSync();
                return;
            }

            try {
                RarityRegistry.applySyncedIncrementalChanges(changeOperations);
                ClientSyncState.markIncremental(sessionEpoch, revision);
            } catch (RuntimeException e) {
                RarityCore.LOGGER.error("Failed to apply incremental rarity snapshot, requesting full recovery", e);
                RequestFullRaritySyncPacket.sendToServer();
                return;
            }
            org.yanbwe.raritycore.client.CacheInvalidationListener.onNetworkSync();
            RarityCore.LOGGER.debug("Applied incremental rarity snapshot: epoch={}, revision={}, {} operations",
                    sessionEpoch, revision, changeOperations.size());
        });
        ctx.get().setPacketHandled(true);
        return true;
    }

    public long getSessionEpoch() { return sessionEpoch; }
    public long getRevision() { return revision; }
    public List<ChangeOperation> getChangeOperations() { return changeOperations; }
}
