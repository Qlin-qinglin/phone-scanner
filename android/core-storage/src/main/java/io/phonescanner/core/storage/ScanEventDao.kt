package io.phonescanner.core.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ScanEventDao {
    @Query("SELECT * FROM scan_events ORDER BY captured_at DESC LIMIT 500")
    fun observeAll(): Flow<List<ScanEventEntity>>

    @Query("SELECT * FROM scan_events WHERE raw_text LIKE '%' || :query || '%' OR symbology LIKE '%' || :query || '%' ORDER BY captured_at DESC LIMIT 500")
    fun search(query: String): Flow<List<ScanEventEntity>>

    @Query("SELECT * FROM scan_events ORDER BY captured_at DESC")
    suspend fun getAllSnapshot(): List<ScanEventEntity>

    // P0-2: Persistent BLE outbox queries (synchronous for BLE worker / init thread)
    @Query(
        "SELECT * FROM scan_events " +
            "WHERE output_mode = 'DATA_ONLY' " +
            "AND output_status IN ('PENDING', 'SENT_DATA', 'FAILED') " +
            "AND sequence IS NOT NULL " +
            "ORDER BY sequence ASC"
    )
    fun getPendingBleEventsSync(): List<ScanEventEntity>

    @Query("SELECT MAX(sequence) FROM scan_events WHERE sequence IS NOT NULL")
    fun getMaxBleSequenceSync(): Long?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertIgnoreSync(entity: ScanEventEntity): Long

    @Query(
        "UPDATE scan_events SET " +
            "output_mode = :outputMode, " +
            "output_status = :outputStatus, " +
            "sequence = COALESCE(:sequence, sequence), " +
            "error_code = :errorCode " +
            "WHERE event_id = :eventId AND output_status != 'ACKNOWLEDGED'"
    )
    fun updateIfNotAcknowledgedSync(
        eventId: String,
        outputMode: String,
        outputStatus: String,
        sequence: Long?,
        errorCode: String?
    )

    /**
     * P0-2.9: Guarantees an async history save NEVER regresses an ACKNOWLEDGED row back to SENT_DATA.
     */
    @Transaction
    fun upsertPreservingAckSync(entity: ScanEventEntity) {
        val inserted = insertIgnoreSync(entity)
        if (inserted == -1L) {
            updateIfNotAcknowledgedSync(
                eventId = entity.eventId,
                outputMode = entity.outputMode,
                outputStatus = entity.outputStatus,
                sequence = entity.sequence,
                errorCode = entity.errorCode
            )
        }
    }

    @Query("UPDATE scan_events SET output_status = 'ACKNOWLEDGED', error_code = NULL WHERE event_id = :eventId")
    fun markAcknowledgedSync(eventId: String)

    @Query("UPDATE scan_events SET output_status = 'FAILED', error_code = :errorCode WHERE event_id = :eventId AND output_status != 'ACKNOWLEDGED'")
    fun markFailedIfNotAcknowledgedSync(eventId: String, errorCode: String)

    /**
     * R2: Explicit user-confirmed reassignment of frozen pending BLE outbox to a newly authorized PC.
     */
    @Query(
        "UPDATE scan_events SET target_peer_address = :newPeerAddress " +
            "WHERE output_mode = 'DATA_ONLY' " +
            "AND output_status IN ('PENDING', 'SENT_DATA', 'FAILED')"
    )
    fun reassignPendingTargetPeerSync(newPeerAddress: String): Int

    @Query("UPDATE scan_events SET output_status = :status, error_code = :errorCode WHERE event_id = :eventId AND output_status != 'ACKNOWLEDGED'")
    suspend fun updateStatus(eventId: String, status: String, errorCode: String?)

    // P0-1 (Stage 1.1.1): DAO-level protection — un-ACKed BLE Outbox events CANNOT be deleted
    // by single-item delete or Clear History; ACKNOWLEDGED / HID / Clipboard rows delete normally.
    @Query(
        "DELETE FROM scan_events WHERE event_id = :eventId " +
            "AND NOT (output_mode = 'DATA_ONLY' AND output_status IN ('PENDING', 'SENT_DATA', 'FAILED'))"
    )
    suspend fun deleteById(eventId: String): Int

    @Query(
        "DELETE FROM scan_events WHERE " +
            "NOT (output_mode = 'DATA_ONLY' AND output_status IN ('PENDING', 'SENT_DATA', 'FAILED'))"
    )
    suspend fun clearAll(): Int
}
