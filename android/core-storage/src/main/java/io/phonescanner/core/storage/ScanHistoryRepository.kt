package io.phonescanner.core.storage

import android.content.Context
import io.phonescanner.core.model.OutputStatus
import io.phonescanner.core.model.ScanEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CsvSanitizer {
    private val DANGEROUS_PREFIXES = setOf('=', '+', '-', '@')

    /**
     * P1-4: Neutralizes spreadsheet formula injection in CSV exports ONLY (never mutates DB raw_text).
     * Handles leading spaces, tabs, and CR/LF before =, +, -, @.
     */
    fun escapeCsvCell(raw: String): String {
        val firstNonWs = raw.firstOrNull { it != ' ' && it != '\t' && it != '\r' && it != '\n' }
        val neutralized = if (firstNonWs != null && firstNonWs in DANGEROUS_PREFIXES) {
            "'$raw"
        } else {
            raw
        }
        return "\"" + neutralized.replace("\"", "\"\"") + "\""
    }
}

object OutboxProtection {
    private val UNACKED_STATUSES = setOf(
        OutputStatus.PENDING,
        OutputStatus.SENT_DATA,
        OutputStatus.FAILED
    )

    fun isProtectedUnackedBleEvent(event: ScanEvent): Boolean =
        event.outputMode == io.phonescanner.core.model.OutputMode.DATA_ONLY &&
            event.outputStatus in UNACKED_STATUSES
}

class ScanHistoryRepository(private val context: Context) {
    private val db: PhoneScannerDatabase = PhoneScannerDatabase.getInstance(context)
    val dao: ScanEventDao = db.scanEventDao()
    val bleFaultDao: BleFaultDao = db.bleFaultDao()

    fun observeHistory(query: String = ""): Flow<List<ScanEvent>> {
        val src = if (query.isBlank()) dao.observeAll() else dao.search(query.trim())
        return src.map { list -> list.map { it.toDomain() } }
    }

    suspend fun saveEvent(event: ScanEvent): Result<Unit> = runCatching {
        dao.upsertPreservingAckSync(ScanEventEntity.fromDomain(event))
    }

    suspend fun updateEventStatus(eventId: String, status: OutputStatus, errorCode: String? = null): Result<Unit> = runCatching {
        if (status == OutputStatus.ACKNOWLEDGED) {
            dao.markAcknowledgedSync(eventId)
        } else {
            dao.updateStatus(eventId, status.name, errorCode)
        }
    }

    suspend fun deleteEvent(eventId: String): Result<Unit> = runCatching {
        dao.deleteById(eventId)
    }

    suspend fun clearAll(): Result<Unit> = runCatching {
        dao.clearAll()
    }

    suspend fun exportCsv(): Result<File> = runCatching {
        val rows = dao.getAllSnapshot()
        val exportDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "exports").apply { mkdirs() }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outFile = File(exportDir, "phone_scanner_history_$ts.csv")
        val sb = StringBuilder()
        sb.appendLine("event_id,captured_at,symbology,output_mode,output_status,sequence,error_code,raw_text")
        for (r in rows) {
            val escaped = CsvSanitizer.escapeCsvCell(r.rawText)
            sb.appendLine("${r.eventId},${r.capturedAt},${r.symbology},${r.outputMode},${r.outputStatus},${r.sequence ?: ""},${r.errorCode ?: ""},$escaped")
        }
        outFile.writeText(sb.toString(), Charsets.UTF_8)
        outFile
    }
}
