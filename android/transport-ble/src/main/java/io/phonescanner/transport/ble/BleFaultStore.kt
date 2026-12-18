package io.phonescanner.transport.ble

import io.phonescanner.core.model.BleFaultIncident
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistence contract for Android BLE fault incidents and cross-restart QUEUE_ONLY state (R1, R2, R3).
 * Implemented by Room in app layer; mockable in unit tests.
 */
interface BleFaultStore {
    fun saveIncident(incident: BleFaultIncident): Result<Unit>
    fun recordFaultAndEnterQueueOnly(incident: BleFaultIncident, targetPeerAddress: String?): Result<Unit> {
        val r = saveIncident(incident)
        if (r.isSuccess) setDegradedQueueOnly(true, incident.incidentId, targetPeerAddress)
        return r
    }
    fun getUnsyncedIncidents(limit: Int = 20): List<BleFaultIncident>
    fun getUnsyncedIncidentsForPeer(peerAddress: String, limit: Int = 20): List<BleFaultIncident>
    fun getRecentIncidents(limit: Int = 50): List<BleFaultIncident>
    fun getIncidentById(incidentId: String): BleFaultIncident?
    fun markSynced(incidentId: String)
    fun markSyncedForPeer(incidentId: String, peerAddress: String): Boolean
    fun isDegradedQueueOnly(): Boolean
    fun getActiveFaultId(): String?
    fun getTargetPeerAddress(): String?
    fun setDegradedQueueOnly(degraded: Boolean, activeFaultId: String?, targetPeerAddress: String? = null)
}

/**
 * Task A.2: Deterministic, peer-scoped, paginated BLE fault sync coordinator with bounded retries.
 * Shared directly by SbpGattServer production code and unit tests.
 * - Batch size: 20 incidents per page.
 * - Max attempts per incident per secure session: 3.
 * - Tracks both lost ACKs AND initial send failures so retry scheduling never drops an un-ACKed batch.
 */
class FaultSyncCoordinator(
    private val batchSize: Int = 20,
    private val maxRetriesPerSession: Int = 3
) {
    private val attempts = ConcurrentHashMap<String, Int>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    fun resetSession() {
        attempts.clear()
        inFlight.clear()
    }

    /**
     * Dispatches up to [batchSize] unsynced incidents for [peerAddr] via [sendFn].
     * Returns true if a retry timer should be armed (either in-flight awaiting ACK or a send failed
     * and still has remaining retry budget).
     */
    fun dispatchBatch(
        store: BleFaultStore,
        peerAddr: String,
        sendFn: (BleFaultIncident) -> Boolean
    ): Boolean {
        val batch = store.getUnsyncedIncidentsForPeer(peerAddr, batchSize)
        var retryNeeded = false
        for (inc in batch) {
            val prev = attempts.getOrDefault(inc.incidentId, 0)
            if (prev >= maxRetriesPerSession) continue
            attempts[inc.incidentId] = prev + 1
            inFlight.add(inc.incidentId)
            val sentOk = sendFn(inc)
            if (!sentOk) {
                inFlight.remove(inc.incidentId)
                if (prev + 1 < maxRetriesPerSession) {
                    retryNeeded = true
                }
                break
            }
            if (prev + 1 < maxRetriesPerSession) {
                retryNeeded = true
            }
        }
        return retryNeeded || inFlight.isNotEmpty()
    }

    /**
     * Processes a peer-scoped Fault ACK. Returns true if the incident belonged to [peerAddr] and was marked synced.
     */
    fun onAckReceived(store: BleFaultStore, incidentId: String, peerAddr: String): Boolean {
        val marked = store.markSyncedForPeer(incidentId, peerAddr)
        if (marked) {
            inFlight.remove(incidentId)
            attempts.remove(incidentId)
        }
        return marked
    }

    fun isBatchDrained(): Boolean = inFlight.isEmpty()

    /**
     * Called on retry timeout: clears stale in-flight markers and retries eligible unsynced incidents
     * up to [maxRetriesPerSession]. Returns true if another retry cycle is still needed.
     */
    fun onRetryTimeout(
        store: BleFaultStore,
        peerAddr: String,
        sendFn: (BleFaultIncident) -> Boolean
    ): Boolean {
        inFlight.clear()
        return dispatchBatch(store, peerAddr, sendFn)
    }
}
