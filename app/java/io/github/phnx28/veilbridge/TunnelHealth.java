package io.github.phnx28.veilbridge;

/**
 * Pure health evaluator for an active WireGuard-over-Aether tunnel session.
 * Detects dead Aether children, missing initial handshakes, and unanswered outbound
 * traffic after a handshake goes stale — without false positives when idle.
 */
final class TunnelHealth {
    enum Status { OK, DEAD_AETHER, STALE_HANDSHAKE }

    static final long INITIAL_HANDSHAKE_GRACE_MS = 35_000L;
    static final long HANDSHAKE_STALE_MS = 180_000L;
    static final long UNANSWERED_TX_GRACE_MS = 45_000L;
    static final int MAX_CONSECUTIVE_RECOVERIES = 3;

    private long connectedAtMs;
    private long lastTxBytes;
    private long lastRxBytes;
    private long unansweredTxSinceMs;
    private int consecutiveRecoveries;

    void onTunnelUp(long nowMs) {
        connectedAtMs = nowMs;
        lastTxBytes = 0L;
        lastRxBytes = 0L;
        unansweredTxSinceMs = 0L;
    }

    void resetRecoveries() {
        consecutiveRecoveries = 0;
    }

    int recordRecoveryAttempt() {
        consecutiveRecoveries++;
        return consecutiveRecoveries;
    }

    boolean canRecover() {
        return consecutiveRecoveries < MAX_CONSECUTIVE_RECOVERIES;
    }

    int consecutiveRecoveries() {
        return consecutiveRecoveries;
    }

    /** Evaluates current health snapshot and updates outbound/inbound progress tracking. */
    Status check(boolean aetherAlive, long latestHandshakeMs, long txBytes, long rxBytes, long nowMs) {
        if (!aetherAlive) return Status.DEAD_AETHER;

        if (rxBytes > lastRxBytes) {
            lastRxBytes = rxBytes;
            unansweredTxSinceMs = 0L;
        }
        if (txBytes > lastTxBytes) {
            lastTxBytes = txBytes;
            if (unansweredTxSinceMs == 0L) unansweredTxSinceMs = nowMs;
        }

        if (latestHandshakeMs <= 0L) {
            if (connectedAtMs > 0L && (nowMs - connectedAtMs) >= INITIAL_HANDSHAKE_GRACE_MS) {
                return Status.STALE_HANDSHAKE;
            }
            return Status.OK;
        }

        long hsAge = nowMs - latestHandshakeMs;
        if (hsAge >= HANDSHAKE_STALE_MS
                && unansweredTxSinceMs > 0L
                && (nowMs - unansweredTxSinceMs) >= UNANSWERED_TX_GRACE_MS) {
            return Status.STALE_HANDSHAKE;
        }
        if (hsAge < HANDSHAKE_STALE_MS && rxBytes > 0L) {
            consecutiveRecoveries = 0;
        }
        return Status.OK;
    }
}
