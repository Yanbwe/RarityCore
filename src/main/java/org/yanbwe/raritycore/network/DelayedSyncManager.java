package org.yanbwe.raritycore.network;

import org.yanbwe.raritycore.RarityCore;

import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Coalesces incremental change operations into a single delayed flush.
 * The timer thread never touches registry state or network channels; it only posts a
 * token-checked task to the server thread via {@link SyncManager}.
 */
public class DelayedSyncManager {
    private static final long SYNC_DELAY_MS = 1000L;
    private static final long MAX_BATCH_WAIT_MS = 5000L;
    private static final Object LOCK = new Object();

    private static ScheduledExecutorService syncExecutor;
    private static ScheduledFuture<?> pendingTask;
    private static long scheduleToken;
    private static volatile boolean syncScheduled;
    private static volatile long lastScheduleTime;

    private DelayedSyncManager() {
    }

    private static ScheduledExecutorService getSyncExecutor() {
        if (syncExecutor == null || syncExecutor.isShutdown()) {
            syncExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "RarityCore-Delayed-Sync");
                thread.setDaemon(true);
                return thread;
            });
        }
        return syncExecutor;
    }

    /** Schedules one coalesced flush; repeated calls while a flush is pending are no-ops. */
    public static void scheduleDelayedSync() {
        if (!SyncManager.isServerSessionActive()) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            if (pendingTask != null && !pendingTask.isDone()) {
                return;
            }
            long token = ++scheduleToken;
            syncScheduled = true;
            lastScheduleTime = now;
            try {
                pendingTask = getSyncExecutor().schedule(() -> postScheduledFlush(token),
                        SYNC_DELAY_MS, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                syncScheduled = false;
                pendingTask = null;
                RarityCore.LOGGER.debug("Delayed sync scheduler is shutting down, schedule rejected");
                return;
            }
        }
        RarityCore.LOGGER.debug("Scheduled delayed sync in {}ms", SYNC_DELAY_MS);
    }

    private static void postScheduledFlush(long token) {
        boolean posted = SyncManager.runOnServer(() -> runScheduledFlush(token));
        if (!posted) {
            synchronized (LOCK) {
                if (token == scheduleToken) {
                    syncScheduled = false;
                    pendingTask = null;
                }
            }
        }
    }

    private static void runScheduledFlush(long token) {
        boolean current;
        synchronized (LOCK) {
            current = token == scheduleToken && SyncManager.isServerSessionActive();
            if (!current && token == scheduleToken) {
                syncScheduled = false;
                pendingTask = null;
            }
        }
        if (!current) {
            return;
        }
        try {
            SyncManager.syncIncrementalChangesToClients();
        } finally {
            synchronized (LOCK) {
                if (token == scheduleToken) {
                    syncScheduled = false;
                    pendingTask = null;
                }
            }
        }
    }

    /** Forces an immediate flush on the server thread. */
    public static void forceImmediateSync() {
        flushPendingOperations();
    }

    /**
     * Cancels any pending timer and drains/sends the current batch immediately. If called off the
     * server thread the send is queued there; registry commits already run on the server thread.
     */
    public static void flushPendingOperations() {
        synchronized (LOCK) {
            scheduleToken++;
            syncScheduled = false;
            if (pendingTask != null) {
                pendingTask.cancel(false);
                pendingTask = null;
            }
        }
        if (!SyncManager.isServerSessionActive()) {
            return;
        }
        SyncManager.syncIncrementalChangesToClients();
    }

    /** Cancels timer work and shuts the daemon scheduler down without blocking. */
    public static void shutdown() {
        ScheduledExecutorService executor;
        synchronized (LOCK) {
            scheduleToken++;
            syncScheduled = false;
            if (pendingTask != null) {
                pendingTask.cancel(false);
                pendingTask = null;
            }
            executor = syncExecutor;
            syncExecutor = null;
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    public static boolean hasPendingOperations() {
        return SyncBatchManager.getPendingOperationCount() > 0;
    }

    public static SyncStatus getStatus() {
        return new SyncStatus(
                syncScheduled,
                SyncBatchManager.getPendingOperationCount(),
                System.currentTimeMillis() - lastScheduleTime
        );
    }

    /** Snapshot of delayed-sync state for commands/diagnostics. */
    public static class SyncStatus {
        private final boolean scheduled;
        private final int pendingOperations;
        private final long timeSinceLastSchedule;

        public SyncStatus(boolean scheduled, int pendingOperations, long timeSinceLastSchedule) {
            this.scheduled = scheduled;
            this.pendingOperations = pendingOperations;
            this.timeSinceLastSchedule = timeSinceLastSchedule;
        }

        public boolean isScheduled() { return scheduled; }
        public int getPendingOperations() { return pendingOperations; }
        public long getTimeSinceLastSchedule() { return timeSinceLastSchedule; }

        @Override
        public String toString() {
            return String.format("SyncStatus{scheduled=%s, pending=%d, sinceLast=%dms}",
                    scheduled, pendingOperations, timeSinceLastSchedule);
        }
    }
}
