package org.yanbwe.raritycore.compat.kubejs;

import dev.latvian.mods.kubejs.event.EventHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.event.RarityChangeEvent;
import org.yanbwe.raritycore.event.RarityQueryEvent;
import org.yanbwe.raritycore.event.RarityTooltipEvent;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bridges Forge events to the KubeJS script event handlers.
 *
 * <p>Registry/query events are server-authoritative: they are dispatched only while a logical
 * server exists and only on its owning thread. The tooltip event is client-render only.</p>
 */
public final class RarityCoreKubeJSBridge {
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private RarityCoreKubeJSBridge() {
    }

    /** Idempotent; called from the KubeJS plugin init. */
    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        MinecraftForge.EVENT_BUS.addListener(RarityCoreKubeJSBridge::onRarityChange);
        MinecraftForge.EVENT_BUS.addListener(RarityCoreKubeJSBridge::onRarityQuery);
        MinecraftForge.EVENT_BUS.addListener(RarityCoreKubeJSBridge::onRarityTooltip);
        RarityCore.LOGGER.info("RarityCore KubeJS event bridge registered");
    }

    private static boolean onServerThread() {
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        return server != null && server.isSameThread();
    }

    private static void onRarityChange(RarityChangeEvent event) {
        if (!onServerThread()) {
            return;
        }
        EventHandler handler = RarityCoreKubeJSEvents.RARITY_CHANGED;
        if (handler.hasListeners()) {
            handler.post(new RarityChangeEventJS(event));
        }
    }

    private static void onRarityQuery(RarityQueryEvent event) {
        if (!onServerThread()) {
            return;
        }
        EventHandler handler = RarityCoreKubeJSEvents.RARITY_QUERY;
        if (handler.hasListeners()) {
            handler.post(new RarityQueryEventJS(event));
        }
    }

    private static void onRarityTooltip(RarityTooltipEvent event) {
        EventHandler handler = RarityCoreKubeJSEvents.RARITY_TOOLTIP;
        if (handler.hasListeners()) {
            handler.post(new RarityTooltipEventJS(event));
        }
    }
}
