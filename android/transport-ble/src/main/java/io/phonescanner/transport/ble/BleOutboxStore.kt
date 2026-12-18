package io.phonescanner.transport.ble

import java.util.concurrent.CompletableFuture

/**
 * Persistence contract for the BLE outbound queue (P0-2).
 */
data class PersistedBleEvent(
    val eventId: String,
    val sequence: Long,
    val capturedAt: Long,
    val symbology: String,
    val rawText: String,
    val appendEnter: Boolean? = null,
    val targetPeerAddress: String? = null
)

interface BleOutboxStore {
    fun loadPendingEvents(): List<PersistedBleEvent>
    fun getMaxSequence(): Long
    fun persistPending(event: PersistedBleEvent): Result<Unit>
    fun markAcknowledged(eventId: String, sequence: Long): Result<Unit>
    fun markFailed(eventId: String, errorCode: String): Result<Unit>
    fun reassignPendingTargetPeer(newPeerAddress: String): Result<Unit> = Result.success(Unit)
}

enum class AckOutcome {
    ACKED,
    DISCONNECTED,
    TIMEOUT,
    NACKED
}

/**
 * Stage 1.1.1 P1-1: Atomic ACK / Disconnect / Timeout coordinator.
 * Owns both matching metadata AND the in-flight CompletableFuture under a single monitor lock
 * so ACK and Disconnect can NEVER race or overwrite each other's terminal result.
 */
class AckTracker(private val maxRetries: Int = 5) {
    private val confirmedEventIds = HashSet<String>()
    private var awaitingEventId: String? = null
    private var awaitingSequence: Long = -1L
    private var activeFuture: CompletableFuture<AckOutcome>? = null

    @Synchronized
    fun beginAwait(eventId: String, sequence: Long): CompletableFuture<AckOutcome> {
        val future = CompletableFuture<AckOutcome>()
        awaitingEventId = eventId
        awaitingSequence = sequence
        activeFuture = future
        return future
    }

    /**
     * Validates ACK strictly against event_id + sequence + persisted==true under lock.
     * Atomically completes the active future with ACKED. If already disconnected/timed out,
     * late ACK is ignored and cannot pollute future retry attempts.
     */
    @Synchronized
    fun onAckReceived(eventId: String, sequence: Long, persisted: Boolean): Boolean {
        if (!persisted) return false
        if (confirmedEventIds.contains(eventId)) return false
        val f = activeFuture ?: return false
        if (awaitingEventId == eventId && awaitingSequence == sequence && !f.isDone) {
            confirmedEventIds.add(eventId)
            awaitingEventId = null
            awaitingSequence = -1L
            activeFuture = null
            f.complete(AckOutcome.ACKED)
            return true
        }
        return false
    }

    /**
     * Atomically cancels any uncompleted await as DISCONNECTED.
     * If ACK already succeeded, the future is already completed with ACKED and is NOT overwritten.
     */
    @Synchronized
    fun onDisconnect() {
        val f = activeFuture
        awaitingEventId = null
        awaitingSequence = -1L
        activeFuture = null
        if (f != null && !f.isDone) {
            f.complete(AckOutcome.DISCONNECTED)
        }
    }

    @Synchronized
    fun onNack() {
        val f = activeFuture
        awaitingEventId = null
        awaitingSequence = -1L
        activeFuture = null
        if (f != null && !f.isDone) {
            f.complete(AckOutcome.NACKED)
        }
    }

    @Synchronized
    fun onTimeout(expectedFuture: CompletableFuture<AckOutcome>) {
        if (activeFuture === expectedFuture) {
            awaitingEventId = null
            awaitingSequence = -1L
            activeFuture = null
            if (!expectedFuture.isDone) {
                expectedFuture.complete(AckOutcome.TIMEOUT)
            }
        }
    }

    @Synchronized
    fun isAlreadyConfirmed(eventId: String): Boolean = confirmedEventIds.contains(eventId)

    fun shouldPauseAfterFailure(attempts: Int): Boolean = attempts >= maxRetries
}

/**
 * Stage 1.1.1 P0-2: Pure JVM BLE authorization & single-active-Central policy evaluator.
 * - Requires BOTH system bond AND user allowlist membership.
 * - Unauthorized/unbonded temporary connections NEVER occupy the active authorized Central slot.
 */
object BleAuthorizationPolicy {
    fun isAuthorized(
        deviceAddress: String,
        isBonded: Boolean,
        allowlist: Set<String>,
        activeAuthorizedAddress: String?
    ): Boolean {
        if (!isBonded) return false
        val norm = deviceAddress.trim().uppercase()
        val allowed = allowlist.any { it.trim().uppercase() == norm }
        if (!allowed) return false
        return activeAuthorizedAddress == null || activeAuthorizedAddress.equals(norm, ignoreCase = true)
    }
}
