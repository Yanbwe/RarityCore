package org.yanbwe.raritycore.util;

import net.minecraft.server.MinecraftServer;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.yanbwe.raritycore.RarityCore;

import java.util.concurrent.RejectedExecutionException;

/** Small helper for work that must be serialized with the logical server thread. */
public final class ServerThreadExecutor {
    private ServerThreadExecutor() {}

    public static MinecraftServer currentServer() {
        return ServerLifecycleHooks.getCurrentServer();
    }

    public static boolean isServerThread() {
        MinecraftServer server = currentServer();
        return server != null && server.isSameThread();
    }

    /**
     * Run inline when already on the server thread or when no server exists (startup).
     * Otherwise enqueue onto the server executor. Returns true when the task was executed
     * inline, false when it was queued or could not be dispatched.
     */
    public static boolean run(Runnable task) {
        MinecraftServer server = currentServer();
        if (server == null || server.isSameThread()) {
            task.run();
            return true;
        }
        try {
            server.execute(task);
            return false;
        } catch (RejectedExecutionException e) {
            RarityCore.LOGGER.warn("Server executor rejected a RarityCore task: {}", e.getMessage());
            return false;
        }
    }
}
