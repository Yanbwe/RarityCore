package org.yanbwe.raritycore.network;

/**
 * Client-side sequence gate for rarity snapshots.
 *
 * <p>The server session epoch isolates reconnects/restarts; within one epoch every accepted
 * packet must carry a strictly newer revision than the last accepted snapshot. This state
 * deliberately contains no registry data: integrated hosts accept a server snapshot only as
 * a baseline acknowledgement and never let it overwrite the shared authoritative registry.</p>
 */
final class ClientSyncState {
    private static long epoch;
    private static long revision;
    private static boolean hasBaseline;
    private static long lastFullRequestMillis;

    private ClientSyncState() {
    }

    static synchronized boolean canAcceptFull(long incomingEpoch, long incomingRevision) {
        if (incomingEpoch <= 0L || incomingRevision <= 0L) {
            return false;
        }
        if (!hasBaseline) {
            return true;
        }
        if (incomingEpoch != epoch) {
            // Epochs are monotonic within a JVM; a reconnect resets the baseline before a
            // fresh server process is trusted. Never let a delayed packet revive an old epoch.
            return incomingEpoch > epoch;
        }
        return incomingRevision > revision;
    }

    static synchronized void markFull(long incomingEpoch, long incomingRevision) {
        epoch = incomingEpoch;
        revision = incomingRevision;
        hasBaseline = true;
    }

    static synchronized boolean canAcceptIncremental(long incomingEpoch, long incomingRevision) {
        return hasBaseline && incomingEpoch > 0L && incomingEpoch == epoch
            && incomingRevision > revision;
    }

    static synchronized void markIncremental(long incomingEpoch, long incomingRevision) {
        if (hasBaseline && incomingEpoch == epoch && incomingRevision > revision) {
            revision = incomingRevision;
        }
    }

    static synchronized boolean isSameEpoch(long incomingEpoch) {
        return hasBaseline && incomingEpoch == epoch;
    }

    /** Client-side throttle: at most one full snapshot request per 500 ms. */
    static synchronized boolean tryBeginFullRequest() {
        long now = System.currentTimeMillis();
        if (now - lastFullRequestMillis < 500L) {
            return false;
        }
        lastFullRequestMillis = now;
        return true;
    }

    static synchronized void reset() {
        epoch = 0L;
        revision = 0L;
        hasBaseline = false;
        lastFullRequestMillis = 0L;
    }
}
