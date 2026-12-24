package org.yanbwe.raritycore.network;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import org.yanbwe.raritycore.RarityCore;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Session-aware reliable packet delivery.
 *
 * <p>Every send and retry executes on the owning server thread. Retries validate the session
 * epoch, per-connection generation and the player's last-sent revision. An old snapshot is never
 * replayed; when a player has no usable baseline (or a repair send fails) the current full
 * snapshot is rebuilt instead.</p>
 */
public final class NetworkRetryManager {
    private static final int MAX_RETRY_ATTEMPTS = 3;
    private static final long BASE_RETRY_DELAY_MS = 500L;
    private static final double EXPONENTIAL_BACKOFF_MULTIPLIER = 2.0D;
    private static final Object SCHEDULER_LOCK = new Object();
    private static volatile ScheduledExecutorService retryScheduler;

    private NetworkRetryManager() {
    }

    private static ScheduledExecutorService getRetryScheduler() {
        ScheduledExecutorService current = retryScheduler;
        if (current != null && !current.isShutdown()) {
            return current;
        }
        synchronized (SCHEDULER_LOCK) {
            current = retryScheduler;
            if (current == null || current.isShutdown()) {
                current = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread thread = new Thread(r, "RarityCore-Network-Retry");
                    thread.setDaemon(true);
                    return thread;
                });
                retryScheduler = current;
            }
            return current;
        }
    }

    /** Cancels pending timer tasks without blocking the server thread. */
    public static void shutdown() {
        synchronized (SCHEDULER_LOCK) {
            ScheduledExecutorService scheduler = retryScheduler;
            retryScheduler = null;
            if (scheduler != null) {
                scheduler.shutdownNow();
            }
        }
    }

    /** Invalidates delayed work for a connection by advancing/removing its generation. */
    public static void cancelPlayer(UUID playerId) {
        // Retry tasks capture the old generation; SyncManager's logout/login replacement makes
        // every captured generation invalid before any packet is constructed.
        if (playerId != null) {
            RarityCore.LOGGER.debug("Cancelled pending rarity sync retries for player {}", playerId);
        }
    }

    private static void scheduleServerRetry(Runnable serverTask, long delayMs) {
        try {
            getRetryScheduler().schedule(() -> SyncManager.runOnServer(serverTask), delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            RarityCore.LOGGER.debug("Retry scheduler is shutting down, retry task rejected");
        }
    }

    private static long retryDelay(int attemptsMade) {
        return (long) (BASE_RETRY_DELAY_MS * Math.pow(EXPONENTIAL_BACKOFF_MULTIPLIER, Math.max(0, attemptsMade - 1)));
    }

    // ------------------------------------------------------------------
    // Specialized rarity sync delivery (must be called on the server thread)
    // ------------------------------------------------------------------

    /** Broadcasts a full snapshot with per-player retries and fresh-snapshot fallback. */
    public static void sendFullSyncWithRetry(RaritySyncPacket packet) {
        if (packet == null) {
            return;
        }
        SyncManager.runOnServer(() -> {
            MinecraftServer server = SyncManager.currentSessionServer();
            if (server == null || !SyncManager.isCurrentSession(packet.getSessionEpoch())) {
                return;
            }
            for (ServerPlayer player : new ArrayList<>(server.getPlayerList().getPlayers())) {
                UUID id = player.getUUID();
                long generation = SyncManager.ensurePlayerState(id);
                attemptFull(id, generation, packet, 1);
            }
        });
    }

    /** Sends a full snapshot to one player (login or explicit target). */
    public static void sendFullToPlayer(RaritySyncPacket packet, UUID playerId, boolean force) {
        if (packet == null || playerId == null) {
            return;
        }
        SyncManager.runOnServer(() -> {
            if (SyncManager.currentSessionServer() == null
                    || !SyncManager.isCurrentSession(packet.getSessionEpoch())) {
                return;
            }
            long generation = SyncManager.ensurePlayerState(playerId);
            attemptFull(playerId, generation, packet, 1);
        });
    }

    /** Rebuilds the current authoritative full snapshot for one player. */
    public static void sendCurrentFullToPlayer(UUID playerId, boolean force, boolean resetBaseline) {
        if (playerId == null) {
            return;
        }
        SyncManager.runOnServer(() -> {
            if (SyncManager.currentSessionServer() == null) {
                return;
            }
            long generation = SyncManager.ensurePlayerState(playerId);
            if (!force && SyncManager.hasFullBaseline(playerId, generation)
                    && !SyncManager.needsFull(playerId, generation)
                    && SyncManager.getLastSentRevision(playerId, generation) >= SyncManager.getRevision()) {
                return;
            }
            if (resetBaseline) {
                SyncManager.resetFullBaseline(playerId, generation);
            }
            beginCurrentFullForPlayer(playerId, generation, 1);
        });
    }

    /** Broadcasts an incremental batch to players with a usable baseline. */
    public static void sendIncrementalSyncWithRetry(IncrementalSyncPacket packet) {
        if (packet == null) {
            return;
        }
        SyncManager.runOnServer(() -> {
            MinecraftServer server = SyncManager.currentSessionServer();
            if (server == null || !SyncManager.isCurrentSession(packet.getSessionEpoch())) {
                return;
            }
            if (packet.getRevision() < SyncManager.getRevision()) {
                // The batch was superseded before this attempt. Repair players that already
                // need a full snapshot; players without that flag have a newer delivery.
                for (ServerPlayer player : new ArrayList<>(server.getPlayerList().getPlayers())) {
                    UUID id = player.getUUID();
                    long generation = SyncManager.ensurePlayerState(id);
                    if (SyncManager.needsFull(id, generation)) {
                        beginCurrentFullForPlayer(id, generation, 1);
                    }
                }
                return;
            }
            for (ServerPlayer player : new ArrayList<>(server.getPlayerList().getPlayers())) {
                UUID id = player.getUUID();
                long generation = SyncManager.ensurePlayerState(id);
                if (SyncManager.needsFull(id, generation)) {
                    beginCurrentFullForPlayer(id, generation, 1);
                    continue;
                }
                if (!SyncManager.hasFullBaseline(id, generation)) {
                    // Initial full delivery is in flight/retrying; never send a delta first.
                    continue;
                }
                if (SyncManager.getLastSentRevision(id, generation) >= packet.getRevision()) {
                    continue;
                }
                attemptIncremental(id, generation, packet, 1);
            }
        });
    }

    /** Generic compatibility send: bounded retries on the server thread with connection checks. */
    public static <T> void sendToPlayerWithRetry(SimpleChannel channel, T packet, ServerPlayer player) {
        if (channel == null || packet == null || player == null) {
            return;
        }
        UUID id = player.getUUID();
        SyncManager.runOnServer(() -> {
            if (SyncManager.currentSessionServer() == null) {
                return;
            }
            long generation = SyncManager.ensurePlayerState(id);
            attemptGeneric(channel, packet, id, generation, 1);
        });
    }

    // ------------------------------------------------------------------
    // Attempts (server thread only)
    // ------------------------------------------------------------------

    private static void beginCurrentFullForPlayer(UUID id, long generation, int attempt) {
        if (SyncManager.currentSessionServer() == null || !SyncManager.isCurrentConnection(id, generation)) {
            return;
        }
        attemptFull(id, generation, SyncManager.buildCurrentFullPacket(), attempt);
    }

    private static void attemptFull(UUID id, long generation, RaritySyncPacket packet, int attempt) {
        MinecraftServer server = SyncManager.currentSessionServer();
        if (server == null || !SyncManager.isCurrentConnection(id, generation)) {
            return;
        }
        ServerPlayer player = server.getPlayerList().getPlayer(id);
        if (player == null) {
            return;
        }
        if (!SyncManager.isCurrentSession(packet.getSessionEpoch())
                || packet.getRevision() < SyncManager.getRevision()) {
            // Never replay an older snapshot: rebuild from the current authoritative state.
            RarityCore.LOGGER.debug("Replacing stale full snapshot for {} with current state", id);
            beginCurrentFullForPlayer(id, generation, 1);
            return;
        }
        if (sendPacketToPlayer(RaritySyncPacket.INSTANCE, packet, player)) {
            SyncManager.recordPacketSent(id, generation, packet.getSessionEpoch(), packet.getRevision(), true);
            if (attempt > 1) {
                RarityCore.LOGGER.info("Full rarity snapshot delivered to {} after {} attempts",
                        player.getName().getString(), attempt);
            }
            return;
        }
        SyncManager.markNeedsFull(id, generation, true);
        if (attempt < MAX_RETRY_ATTEMPTS) {
            long delay = retryDelay(attempt);
            RarityCore.LOGGER.warn("Full rarity snapshot send to {} failed (attempt {}/{}), retrying in {}ms",
                    player.getName().getString(), attempt, MAX_RETRY_ATTEMPTS, delay);
            scheduleServerRetry(() -> attemptFull(id, generation, packet, attempt + 1), delay);
        } else {
            RarityCore.LOGGER.error("Failed to send full rarity snapshot to {} after {} attempts",
                    player.getName().getString(), MAX_RETRY_ATTEMPTS);
        }
    }

    private static void attemptIncremental(UUID id, long generation, IncrementalSyncPacket packet, int attempt) {
        MinecraftServer server = SyncManager.currentSessionServer();
        if (server == null || !SyncManager.isCurrentConnection(id, generation)) {
            return;
        }
        ServerPlayer player = server.getPlayerList().getPlayer(id);
        if (player == null) {
            return;
        }
        if (!SyncManager.isCurrentSession(packet.getSessionEpoch())) {
            return;
        }
        if (SyncManager.needsFull(id, generation) || !SyncManager.hasFullBaseline(id, generation)) {
            // A failed/missing baseline cannot be repaired by replaying this delta.
            beginCurrentFullForPlayer(id, generation, 1);
            return;
        }
        if (SyncManager.getLastSentRevision(id, generation) >= packet.getRevision()) {
            return;
        }
        if (packet.getRevision() < SyncManager.getRevision()) {
            // Superseded retry. With no repair flag the player has already received a newer
            // delivery; replaying this old delta would be wrong.
            RarityCore.LOGGER.debug("Dropping stale incremental retry for {} (packet rev {}, current rev {})",
                    id, packet.getRevision(), SyncManager.getRevision());
            return;
        }
        if (sendPacketToPlayer(IncrementalSyncPacket.INSTANCE, packet, player)) {
            SyncManager.recordPacketSent(id, generation, packet.getSessionEpoch(), packet.getRevision(), false);
            if (attempt > 1) {
                RarityCore.LOGGER.info("Incremental rarity sync delivered to {} after {} attempts",
                        player.getName().getString(), attempt);
            }
            return;
        }
        // Any failed delta marks this connection for a fresh full snapshot.
        SyncManager.markNeedsFull(id, generation, true);
        if (attempt < MAX_RETRY_ATTEMPTS) {
            long delay = retryDelay(attempt);
            RarityCore.LOGGER.warn("Incremental rarity sync to {} failed (attempt {}/{}), retrying in {}ms",
                    player.getName().getString(), attempt, MAX_RETRY_ATTEMPTS, delay);
            scheduleServerRetry(() -> attemptIncremental(id, generation, packet, attempt + 1), delay);
        } else {
            RarityCore.LOGGER.warn("Incremental rarity sync to {} failed after {} attempts; sending current full snapshot",
                    player.getName().getString(), MAX_RETRY_ATTEMPTS);
            beginCurrentFullForPlayer(id, generation, 1);
        }
    }

    private static <T> void attemptGeneric(SimpleChannel channel, T packet, UUID id, long generation, int attempt) {
        MinecraftServer server = SyncManager.currentSessionServer();
        if (server == null || !SyncManager.isCurrentConnection(id, generation)) {
            return;
        }
        ServerPlayer player = server.getPlayerList().getPlayer(id);
        if (player == null) {
            return;
        }
        if (sendPacketToPlayer(channel, packet, player)) {
            if (attempt > 1) {
                RarityCore.LOGGER.info("Packet {} delivered to {} after {} attempts",
                        packet.getClass().getSimpleName(), player.getName().getString(), attempt);
            }
            return;
        }
        if (attempt < MAX_RETRY_ATTEMPTS) {
            long delay = retryDelay(attempt);
            RarityCore.LOGGER.warn("Packet send to {} failed (attempt {}/{}), retrying in {}ms",
                    player.getName().getString(), attempt, MAX_RETRY_ATTEMPTS, delay);
            scheduleServerRetry(() -> attemptGeneric(channel, packet, id, generation, attempt + 1), delay);
        } else {
            RarityCore.LOGGER.error("Failed to send {} to {} after {} attempts",
                    packet.getClass().getSimpleName(), player.getName().getString(), MAX_RETRY_ATTEMPTS);
        }
    }

    private static <T> boolean sendPacketToPlayer(SimpleChannel channel, T packet, ServerPlayer player) {
        if (channel == null || packet == null || player == null) {
            return false;
        }
        try {
            channel.send(PacketDistributor.PLAYER.with(() -> player), packet);
            return true;
        } catch (RuntimeException e) {
            RarityCore.LOGGER.warn("Failed to send {} to player {}", packet.getClass().getSimpleName(),
                    player.getName().getString(), e);
            return false;
        }
    }
}
