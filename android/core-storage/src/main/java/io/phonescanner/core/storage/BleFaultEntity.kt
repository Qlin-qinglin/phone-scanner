package io.phonescanner.core.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import io.phonescanner.core.model.BleFaultCode
import io.phonescanner.core.model.BleFaultIncident
import io.phonescanner.core.model.FaultConfirmationLevel

@Entity(tableName = "ble_fault_incidents")
data class BleFaultIncidentEntity(
    @PrimaryKey
    @ColumnInfo(name = "incident_id")
    val incidentId: String,
    @ColumnInfo(name = "device_id")
    val deviceId: String,
    @ColumnInfo(name = "session_id")
    val sessionId: String,
    @ColumnInfo(name = "fault_code")
    val faultCode: String,
    @ColumnInfo(name = "fault_source")
    val faultSource: String,
    @ColumnInfo(name = "occurred_at")
    val occurredAt: Long,
    @ColumnInfo(name = "platform_status")
    val platformStatus: String?,
    @ColumnInfo(name = "hci_status")
    val hciStatus: Int?,
    @ColumnInfo(name = "diagnostic_details")
    val diagnosticDetails: String,
    @ColumnInfo(name = "confirmation_level")
    val confirmationLevel: String,
    @ColumnInfo(name = "synced_to_peer")
    val syncedToPeer: Boolean,
    @ColumnInfo(name = "peer_address")
    val peerAddress: String? = null
) {
    fun toModel(): BleFaultIncident = BleFaultIncident(
        incidentId = incidentId,
        deviceId = deviceId,
        sessionId = sessionId,
        faultCode = runCatching { BleFaultCode.valueOf(faultCode) }.getOrDefault(BleFaultCode.UNKNOWN_DISCONNECT),
        faultSource = faultSource,
        occurredAt = occurredAt,
        platformStatus = platformStatus,
        hciStatus = hciStatus,
        diagnosticDetails = diagnosticDetails,
        confirmationLevel = runCatching { FaultConfirmationLevel.valueOf(confirmationLevel) }
            .getOrDefault(FaultConfirmationLevel.OBSERVED),
        syncedToPeer = syncedToPeer,
        peerAddress = peerAddress
    )

    companion object {
        fun fromModel(m: BleFaultIncident): BleFaultIncidentEntity = BleFaultIncidentEntity(
            incidentId = m.incidentId,
            deviceId = m.deviceId,
            sessionId = m.sessionId,
            faultCode = m.faultCode.name,
            faultSource = m.faultSource,
            occurredAt = m.occurredAt,
            platformStatus = m.platformStatus,
            hciStatus = m.hciStatus,
            diagnosticDetails = m.diagnosticDetails,
            confirmationLevel = m.confirmationLevel.name,
            syncedToPeer = m.syncedToPeer,
            peerAddress = m.peerAddress
        )
    }
}

/**
 * Single-row persistent BLE fault degradation state (R1 / Task D).
 * Survives force-stop and device reboot; cleared ONLY after encrypted BLE reconnect + SBP HELLO_ACK
 * or explicit user exit.
 */
@Entity(tableName = "ble_fault_state")
data class BleFaultStateEntity(
    @PrimaryKey
    val id: Int = 1,
    @ColumnInfo(name = "degraded_queue_only")
    val degradedQueueOnly: Boolean = false,
    @ColumnInfo(name = "active_fault_id")
    val activeFaultId: String? = null,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "target_peer_address")
    val targetPeerAddress: String? = null
)

@Dao
interface BleFaultDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertIncident(entity: BleFaultIncidentEntity)

    /**
     * R1: Atomic single-transaction persistence of both the fault incident AND QUEUE_ONLY state
     * so process death between writes can never lose the degraded flag.
     */
    @Transaction
    fun recordFaultAndEnterQueueOnly(incident: BleFaultIncidentEntity, state: BleFaultStateEntity) {
        upsertIncident(incident)
        upsertFaultState(state)
    }

    @Query("SELECT * FROM ble_fault_incidents WHERE synced_to_peer = 0 ORDER BY occurred_at ASC LIMIT :limit")
    fun getUnsyncedIncidents(limit: Int = 20): List<BleFaultIncidentEntity>

    /**
     * R2 & R3: Strict per-peer paginated unsynced query. Peer B NEVER receives Peer A's faults.
     */
    @Query(
        "SELECT * FROM ble_fault_incidents " +
            "WHERE synced_to_peer = 0 AND peer_address = :peerAddress " +
            "ORDER BY occurred_at ASC LIMIT :limit"
    )
    fun getUnsyncedIncidentsForPeer(peerAddress: String, limit: Int = 20): List<BleFaultIncidentEntity>

    @Query("SELECT * FROM ble_fault_incidents ORDER BY occurred_at DESC LIMIT :limit")
    fun getRecentIncidents(limit: Int = 50): List<BleFaultIncidentEntity>

    @Query("SELECT * FROM ble_fault_incidents WHERE incident_id = :incidentId LIMIT 1")
    fun getIncidentById(incidentId: String): BleFaultIncidentEntity?

    @Query("UPDATE ble_fault_incidents SET synced_to_peer = 1 WHERE incident_id = :incidentId")
    fun markIncidentSynced(incidentId: String)

    /**
     * R2: Peer-scoped Fault ACK — Peer B CANNOT mark Peer A's fault incident as synced.
     */
    @Query("UPDATE ble_fault_incidents SET synced_to_peer = 1 WHERE incident_id = :incidentId AND peer_address = :peerAddress")
    fun markIncidentSyncedForPeer(incidentId: String, peerAddress: String): Int

    @Query("SELECT * FROM ble_fault_state WHERE id = 1 LIMIT 1")
    fun getFaultState(): BleFaultStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertFaultState(state: BleFaultStateEntity)
}
