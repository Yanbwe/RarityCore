package org.yanbwe.raritycore.network;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.config.RarityStyleConfigManager;
import org.yanbwe.raritycore.config.TagRarityConfigManager;
import org.yanbwe.raritycore.network.RaritySyncPacket.TagRuleEntry;
import org.yanbwe.raritycore.registry.RarityRegistry;
import org.yanbwe.raritycore.util.RarityConstants;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-authoritative rarity sync coordinator.
 *
 * <p>Every server lifecycle gets a fresh session epoch and revision counter. All draining,
 * packet construction, sends and retry attempts run on the owning server thread. Per-player
 * baselines are tracked so stale retries are dropped and missing baselines fall back to a
 * current full snapshot.</p>
 */
public class SyncManager {
    private static final AtomicLong REVISION = new AtomicLong(0L);
    private static final AtomicLong SESSION_SEQUENCE = new AtomicLong(System.currentTimeMillis());
    private static final AtomicLong CONNECTION_SEQUENCE = new AtomicLong(0L);
    private static final Object SESSION_LOCK = new Object();
    private static final Object PLAYER_LOCK = new Object();
    private static final Map<UUID, PlayerSyncState> PLAYER_STATES = new HashMap<>();

    private static volatile boolean serverSessionActive;
    private static volatile long serverSessionEpoch;
    private static volatile MinecraftServer sessionServer;

    private static final class PlayerSyncState {
        final long connectionGeneration;
        long lastSentRevision = -1L;
        long lastFullRevision = -1L;
        long lastFullRequestMillis;
        boolean needsFull = true;

        PlayerSyncState(long connectionGeneration) {
            this.connectionGeneration = connectionGeneration;
        }
    }

    private SyncManager() {
    }

    // ------------------------------------------------------------------
    // Session lifecycle
    // ------------------------------------------------------------------

    /** Starts a brand-new server sync session (called on ServerStarting). */
    public static void beginServerSession(MinecraftServer server) {
        if (server == null) {
            return;
        }
        synchronized (SESSION_LOCK) {
            if (serverSessionActive) {
                endServerSessionLocked();
            }
            serverSessionEpoch = SESSION_SEQUENCE.incrementAndGet();
            REVISION.set(1L);
            sessionServer = server;
            serverSessionActive = true;
            synchronized (PLAYER_LOCK) {
                PLAYER_STATES.clear();
            }
            SyncBatchManager.clearAllOperations();
            ClientSyncState.reset();
            // A new authoritative session must not inherit a previous remote-client override.
            if (RarityRegistry.isClientSyncActive()) {
                RarityRegistry.clearClientSyncState();
            }
            RarityRegistry.clearSyncedNoRarityDefault();
        }
        RarityCore.LOGGER.debug("Rarity sync server session started: epoch={}", serverSessionEpoch);
    }

    /** Ends the active server session and cancels every pending network timer/task. */
    public static void endServerSession() {
        synchronized (SESSION_LOCK) {
            if (!serverSessionActive && sessionServer == null) {
                return;
            }
            endServerSessionLocked();
        }
        RarityCore.LOGGER.debug("Rarity sync server session ended");
    }

    private static void endServerSessionLocked() {
        serverSessionActive = false;
        serverSessionEpoch = 0L;
        REVISION.set(0L);
        sessionServer = null;
        synchronized (PLAYER_LOCK) {
            PLAYER_STATES.clear();
        }
        NetworkRetryManager.shutdown();
        DelayedSyncManager.shutdown();
        SyncBatchManager.clearAllOperations();
        ClientSyncState.reset();
        if (RarityRegistry.isClientSyncActive()) {
            RarityRegistry.clearClientSyncState();
        }
        RarityRegistry.clearSyncedNoRarityDefault();
    }

    /** Resets the per-connection baseline before the login full snapshot is sent. */
    public static void onPlayerLogin(ServerPlayer player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUUID();
        NetworkRetryManager.cancelPlayer(id);
        synchronized (PLAYER_LOCK) {
            PLAYER_STATES.put(id, new PlayerSyncState(CONNECTION_SEQUENCE.incrementAndGet()));
        }
    }

    /** Drops the player's baseline and cancels all delayed sends for that connection. */
    public static void onPlayerLogout(ServerPlayer player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUUID();
        NetworkRetryManager.cancelPlayer(id);
        synchronized (PLAYER_LOCK) {
            PLAYER_STATES.remove(id);
        }
    }

    /** Handles a client recovery request on the server thread. */
    public static void requestFullSync(ServerPlayer player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUUID();
        runOnServer(() -> {
            MinecraftServer server = currentSessionServer();
            if (server == null) {
                return;
            }
            ServerPlayer current = server.getPlayerList().getPlayer(id);
            if (current == null) {
                return;
            }
            long now = System.currentTimeMillis();
            synchronized (PLAYER_LOCK) {
                PlayerSyncState state = PLAYER_STATES.get(id);
                if (state != null) {
                    if (now - state.lastFullRequestMillis < 250L) {
                        return;
                    }
                    state.lastFullRequestMillis = now;
                }
            }
            NetworkRetryManager.sendCurrentFullToPlayer(id, true, true);
        });
    }

    // ------------------------------------------------------------------
    // Public sync entry points
    // ------------------------------------------------------------------

    /** 获取当前配置版本号（兼容 int API；协议使用 {@link #getRevision()}）。 */
    public static int getConfigVersion() {
        long value = REVISION.get();
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    /** 递增服务端 revision。调用方负责在服务端线程调用（Registry 的提交路径已经保证）。 */
    public static void bumpConfigVersion() {
        REVISION.updateAndGet(value -> value < Long.MAX_VALUE ? value + 1L : value);
    }

    public static long getRevision() {
        return REVISION.get();
    }

    public static long getServerSessionEpoch() {
        return serverSessionEpoch;
    }

    /**
     * 发送调用方提供的全量快照（不额外递增 revision）。调用方负责在服务端线程先 bump。
     */
    public static void syncRarityToClients(Map<ResourceLocation, Integer> itemRarityMap,
                                            Map<ResourceLocation, Integer> autoRarityMap,
                                            List<TagRuleEntry> tagRules) {
        if (itemRarityMap == null) {
            return;
        }
        Map<ResourceLocation, Integer> itemSnapshot = new LinkedHashMap<>(itemRarityMap);
        Map<ResourceLocation, Integer> autoSnapshot = autoRarityMap == null
                ? Collections.emptyMap() : new LinkedHashMap<>(autoRarityMap);
        List<TagRuleEntry> tagSnapshot = tagRules == null
                ? Collections.emptyList() : new ArrayList<>(tagRules);
        runOnServer(() -> {
            if (!serverSessionActive) {
                return;
            }
            RaritySyncPacket packet = new RaritySyncPacket(serverSessionEpoch, REVISION.get(),
                    itemSnapshot, autoSnapshot, tagSnapshot, authoritativeNoRarityDefault());
            NetworkRetryManager.sendFullSyncWithRetry(packet);
        });
    }

    /** 带重试的全量同步；与普通入口共用同一条会话/修订感知发送路径。 */
    public static void syncRarityToClientsWithRetry(Map<ResourceLocation, Integer> itemRarityMap,
                                                     Map<ResourceLocation, Integer> autoRarityMap,
                                                     List<TagRuleEntry> tagRules) {
        syncRarityToClients(itemRarityMap, autoRarityMap, tagRules);
    }

    /** 向单个玩家发送全量快照（登录、显式定向同步）。 */
    public static void syncRarityToPlayer(ServerPlayer player,
                                           Map<ResourceLocation, Integer> itemRarityMap,
                                           Map<ResourceLocation, Integer> autoRarityMap,
                                           List<TagRuleEntry> tagRules) {
        if (player == null || itemRarityMap == null) {
            return;
        }
        UUID id = player.getUUID();
        Map<ResourceLocation, Integer> itemSnapshot = new LinkedHashMap<>(itemRarityMap);
        Map<ResourceLocation, Integer> autoSnapshot = autoRarityMap == null
                ? Collections.emptyMap() : new LinkedHashMap<>(autoRarityMap);
        List<TagRuleEntry> tagSnapshot = tagRules == null
                ? Collections.emptyList() : new ArrayList<>(tagRules);
        runOnServer(() -> {
            MinecraftServer server = currentSessionServer();
            if (server == null || server.getPlayerList().getPlayer(id) == null) {
                return;
            }
            RaritySyncPacket packet = new RaritySyncPacket(serverSessionEpoch, REVISION.get(),
                    itemSnapshot, autoSnapshot, tagSnapshot, authoritativeNoRarityDefault());
            NetworkRetryManager.sendFullToPlayer(packet, id, true);
        });
    }

    /** 服务端线程：bump revision 后发布当前注册表权威全量快照。 */
    public static void publishAuthoritativeFullSync() {
        runOnServer(() -> {
            if (!serverSessionActive) {
                return;
            }
            bumpConfigVersion();
            RaritySyncPacket packet = buildCurrentFullPacket();
            NetworkRetryManager.sendFullSyncWithRetry(packet);
        });
    }

    /** 服务端线程：排空增量缓冲，分配新 revision 并带重试发送。 */
    public static void syncIncrementalChangesToClients() {
        runOnServer(SyncManager::flushPendingIncrementalOnServer);
    }

    /** 与 {@link #syncIncrementalChangesToClients()} 共用同一可靠发送路径。 */
    public static void syncIncrementalChangesToClientsWithRetry() {
        runOnServer(SyncManager::flushPendingIncrementalOnServer);
    }

    private static void flushPendingIncrementalOnServer() {
        if (!serverSessionActive) {
            return;
        }
        List<ChangeOperation> pending = SyncBatchManager.getAndClearPendingOperations();
        if (pending.isEmpty()) {
            return;
        }
        List<ChangeOperation> optimized = SyncBatchManager.optimizeOperations(pending);
        if (optimized.isEmpty()) {
            return;
        }
        // Direct edit paths may enqueue without a registry bump. Every wire batch gets its
        // own strictly newer revision so clients can always gate it against their baseline.
        bumpConfigVersion();
        IncrementalSyncPacket packet = new IncrementalSyncPacket(serverSessionEpoch, REVISION.get(), optimized);
        NetworkRetryManager.sendIncrementalSyncWithRetry(packet);
    }

    /** 获取当前变更缓冲区中的操作数量。 */
    public static int getPendingChangeCount() {
        return SyncBatchManager.getPendingOperationCount();
    }

    /** 清空变更缓冲区。 */
    public static void clearChangeBuffer() {
        SyncBatchManager.clearAllOperations();
    }

    /** 添加变更操作到缓冲区（不直接发包；由 DelayedSyncManager/SyncManager 排空）。 */
    public static void addChangeOperation(ChangeOperation operation) {
        SyncBatchManager.addOperation(operation);
    }

    // ------------------------------------------------------------------
    // Server-thread and per-player baseline helpers
    // ------------------------------------------------------------------

    static boolean runOnServer(Runnable task) {
        if (task == null) {
            return false;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) {
            return false;
        }
        if (server.isSameThread()) {
            try {
                task.run();
            } catch (RuntimeException e) {
                RarityCore.LOGGER.error("Rarity sync task failed on server thread", e);
            }
            return true;
        }
        try {
            server.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    RarityCore.LOGGER.error("Queued rarity sync task failed on server thread", e);
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            RarityCore.LOGGER.debug("Rarity sync task rejected: server executor is stopping");
            return false;
        }
    }

    static MinecraftServer currentSessionServer() {
        MinecraftServer server = sessionServer;
        if (!serverSessionActive || server == null) {
            return null;
        }
        if (ServerLifecycleHooks.getCurrentServer() != server) {
            return null;
        }
        return server;
    }

    static boolean isCurrentSession(long epoch) {
        return serverSessionActive && epoch > 0L && epoch == serverSessionEpoch;
    }

    static boolean isServerSessionActive() {
        return serverSessionActive && serverSessionEpoch > 0L;
    }

    static long ensurePlayerState(UUID playerId) {
        synchronized (PLAYER_LOCK) {
            PlayerSyncState state = PLAYER_STATES.computeIfAbsent(playerId,
                    id -> new PlayerSyncState(CONNECTION_SEQUENCE.incrementAndGet()));
            return state.connectionGeneration;
        }
    }

    static boolean isCurrentConnection(UUID playerId, long generation) {
        synchronized (PLAYER_LOCK) {
            PlayerSyncState state = PLAYER_STATES.get(playerId);
            return state != null && state.connectionGeneration == generation;
        }
    }

    static boolean hasFullBaseline(UUID playerId, long generation) {
        synchronized (PLAYER_LOCK) {
            PlayerSyncState state = PLAYER_STATES.get(playerId);
            return state != null && state.connectionGeneration == generation
                    && state.lastFullRevision >= 0L;
        }
    }

    static long getLastSentRevision(UUID playerId, long generation) {
        synchronized (PLAYER_LOCK) {
            PlayerSyncState state = PLAYER_STATES.get(playerId);
            return state != null && state.connectionGeneration == generation
                    ? state.lastSentRevision : -1L;
        }
    }

    static boolean needsFull(UUID playerId, long generation) {
        synchronized (PLAYER_LOCK) {
            PlayerSyncState state = PLAYER_STATES.get(playerId);
            return state != null && state.connectionGeneration == generation && state.needsFull;
        }
    }

    static void markNeedsFull(UUID playerId, long generation, boolean value) {
        synchronized (PLAYER_LOCK) {
            PlayerSyncState state = PLAYER_STATES.get(playerId);
            if (state != null && state.connectionGeneration == generation) {
                state.needsFull = value;
            }
        }
    }

    static void resetFullBaseline(UUID playerId, long generation) {
        synchronized (PLAYER_LOCK) {
            PlayerSyncState state = PLAYER_STATES.get(playerId);
            if (state != null && state.connectionGeneration == generation) {
                state.lastFullRevision = -1L;
                state.needsFull = true;
            }
        }
    }

    static void recordPacketSent(UUID playerId, long generation, long epoch,
                                 long revision, boolean full) {
        if (!isCurrentSession(epoch)) {
            return;
        }
        synchronized (PLAYER_LOCK) {
            PlayerSyncState state = PLAYER_STATES.get(playerId);
            if (state == null || state.connectionGeneration != generation) {
                return;
            }
            if (revision > state.lastSentRevision) {
                state.lastSentRevision = revision;
            }
            if (full && revision > state.lastFullRevision) {
                state.lastFullRevision = revision;
                state.needsFull = false;
            }
        }
    }

    static RaritySyncPacket buildCurrentFullPacket() {
        return new RaritySyncPacket(serverSessionEpoch, REVISION.get(),
                RarityRegistry.getItemRarityMap(), RarityRegistry.getAutoRarityMap(),
                TagRarityConfigManager.getSyncedRules(), authoritativeNoRarityDefault());
    }

    private static int authoritativeNoRarityDefault() {
        try {
            return RarityStyleConfigManager.getDefaultsNoRarityDefaultRarity();
        } catch (RuntimeException e) {
            RarityCore.LOGGER.warn("Failed to read authoritative no-rarity default; using minimum rarity", e);
            return RarityConstants.MIN_RARITY;
        }
    }
}
