package org.yanbwe.raritycore.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;
import org.yanbwe.raritycore.RarityCore;

import java.util.function.Supplier;

/** Client-to-server recovery request used when an incremental packet cannot be applied. */
public class RequestFullRaritySyncPacket {
    public static SimpleChannel INSTANCE;

    public static void initialize() {
        INSTANCE = NetworkRegistry.newSimpleChannel(
                ResourceLocation.fromNamespaceAndPath(RarityCore.MODID, NetworkConstants.FULL_SYNC_REQUEST_CHANNEL),
                () -> NetworkConstants.PROTOCOL_VERSION,
                NetworkConstants.PROTOCOL_VERSION::equals,
                NetworkConstants.PROTOCOL_VERSION::equals
        );
        INSTANCE.messageBuilder(RequestFullRaritySyncPacket.class, 1)
                .encoder(RequestFullRaritySyncPacket::encode)
                .decoder(RequestFullRaritySyncPacket::new)
                .consumerMainThread(RequestFullRaritySyncPacket::handle)
                .add();
    }

    public RequestFullRaritySyncPacket() {
    }

    public RequestFullRaritySyncPacket(FriendlyByteBuf buf) {
    }

    public void encode(FriendlyByteBuf buf) {
    }

    public boolean handle(Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_SERVER) {
                RarityCore.LOGGER.warn("RequestFullRaritySyncPacket received on wrong side, ignoring");
                return;
            }
            ServerPlayer sender = ctx.get().getSender();
            if (sender != null) {
                SyncManager.requestFullSync(sender);
            }
        });
        ctx.get().setPacketHandled(true);
        return true;
    }

    /** Client-only recovery call. The caller has already observed a usable packet gate. */
    public static void sendToServer() {
        if (INSTANCE == null || !ClientSyncState.tryBeginFullRequest()) {
            return;
        }
        try {
            INSTANCE.sendToServer(new RequestFullRaritySyncPacket());
        } catch (RuntimeException e) {
            RarityCore.LOGGER.debug("Unable to send full rarity sync request: {}", e.getMessage());
        }
    }
}
