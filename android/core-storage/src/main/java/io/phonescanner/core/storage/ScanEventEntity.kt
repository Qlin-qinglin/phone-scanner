package io.phonescanner.core.storage

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import io.phonescanner.core.model.BarcodeSymbology
import io.phonescanner.core.model.OutputMode
import io.phonescanner.core.model.OutputStatus
import io.phonescanner.core.model.ScanEvent

@Entity(tableName = "scan_events")
data class ScanEventEntity(
    @PrimaryKey
    @ColumnInfo(name = "event_id")
    val eventId: String,
    @ColumnInfo(name = "raw_text")
    val rawText: String,
    @ColumnInfo(name = "raw_bytes", typeAffinity = ColumnInfo.BLOB)
    val rawBytes: ByteArray? = null,
    @ColumnInfo(name = "symbology")
    val symbology: String,
    @ColumnInfo(name = "captured_at")
    val capturedAt: Long,
    @ColumnInfo(name = "output_mode")
    val outputMode: String,
    @ColumnInfo(name = "output_status")
    val outputStatus: String,
    @ColumnInfo(name = "device_id")
    val deviceId: String,
    @ColumnInfo(name = "sequence")
    val sequence: Long? = null,
    @ColumnInfo(name = "error_code")
    val errorCode: String? = null,
    @ColumnInfo(name = "append_enter")
    val appendEnter: Boolean? = null,
    @ColumnInfo(name = "target_peer_address")
    val targetPeerAddress: String? = null
) {
    fun toDomain(): ScanEvent = ScanEvent(
        eventId = eventId,
        rawText = rawText,
        rawBytes = rawBytes,
        symbology = BarcodeSymbology.fromWireName(symbology),
        capturedAtMs = capturedAt,
        outputMode = runCatching { OutputMode.valueOf(outputMode) }.getOrDefault(OutputMode.AUTO),
        outputStatus = runCatching { OutputStatus.valueOf(outputStatus) }.getOrDefault(OutputStatus.DECODED),
        deviceId = deviceId,
        sequence = sequence,
        errorCode = errorCode,
        appendEnter = appendEnter
    )

    companion object {
        fun fromDomain(e: ScanEvent): ScanEventEntity = ScanEventEntity(
            eventId = e.eventId,
            rawText = e.rawText,
            rawBytes = e.rawBytes,
            symbology = e.symbology.wireName,
            capturedAt = e.capturedAtMs,
            outputMode = e.outputMode.name,
            outputStatus = e.outputStatus.name,
            deviceId = e.deviceId,
            sequence = e.sequence,
            errorCode = e.errorCode,
            appendEnter = e.appendEnter
        )
    }
}
