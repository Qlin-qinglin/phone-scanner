package io.phonescanner.transport.ble

import io.phonescanner.core.model.BleFaultCode
import io.phonescanner.core.model.BleFaultIncident
import io.phonescanner.core.model.FaultConfirmationLevel
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.zip.CRC32

/**
 * ScanBridge Protocol (SBP 1.0) codec with Stage 1.1 FrameReassembler hardening (P1-3):
 * - Enforces consistent chunkTotal & expectedCrc per msgId
 * - Caps MAX_MESSAGE_BYTES (64 KB) and MAX_IN_FLIGHT_MESSAGES (16)
 * - Strict UTF-8 decoding (CodingErrorAction.REPORT — never silently replaces invalid bytes)
 * - Structured error codes for NACK reporting
 */
object SbpProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("7e4a0001-8b2d-4c1f-9a3e-5f6c7d8e9a00")
    val SCAN_DATA_UUID: UUID = UUID.fromString("7e4a0002-8b2d-4c1f-9a3e-5f6c7d8e9a00")
    val CONTROL_UUID: UUID = UUID.fromString("7e4a0003-8b2d-4c1f-9a3e-5f6c7d8e9a00")
    val STATUS_UUID: UUID = UUID.fromString("7e4a0004-8b2d-4c1f-9a3e-5f6c7d8e9a00")
    val DEVICE_INFO_UUID: UUID = UUID.fromString("7e4a0005-8b2d-4c1f-9a3e-5f6c7d8e9a00")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val PROTOCOL_VERSION = "1.0"
    const val MAGIC_0: Byte = 0x53
    const val MAGIC_1: Byte = 0x42
    const val HEADER_LEN = 12

    const val MAX_MESSAGE_BYTES = 65_536
    const val MAX_IN_FLIGHT_MESSAGES = 16
    const val MAX_CHUNKS_PER_MESSAGE = 512
    const val REASSEMBLY_TTL_MS = 5_000L

    class ProtocolException(val errorCode: String, message: String) : Exception(message)

    fun crc32(data: ByteArray): Long {
        val crc = CRC32()
        crc.update(data)
        return crc.value
    }

    fun encodeFrames(msgId: Int, payload: ByteArray, attMtu: Int): List<ByteArray> {
        if (payload.size > MAX_MESSAGE_BYTES) {
            throw ProtocolException(
                "MESSAGE_TOO_LARGE_FOR_MTU",
                "Payload ${payload.size} bytes exceeds MAX_MESSAGE_BYTES=$MAX_MESSAGE_BYTES"
            )
        }
        val attPayload = (attMtu - 3).coerceAtLeast(20)
        val maxChunk = (attPayload - HEADER_LEN).coerceAtLeast(8)
        val expectedCrc = crc32(payload).toInt()
        val total = if (payload.isEmpty()) 1 else ((payload.size + maxChunk - 1) / maxChunk)
        if (total > MAX_CHUNKS_PER_MESSAGE) {
            throw ProtocolException(
                "MESSAGE_TOO_LARGE_FOR_MTU",
                "Encoded chunk count $total at MTU=$attMtu exceeds MAX_CHUNKS_PER_MESSAGE=$MAX_CHUNKS_PER_MESSAGE"
            )
        }
        val result = ArrayList<ByteArray>(total)
        for (idx in 0 until total) {
            val start = idx * maxChunk
            val end = (start + maxChunk).coerceAtMost(payload.size)
            val sliceLen = (end - start).coerceAtLeast(0)
            val buf = ByteBuffer.allocate(HEADER_LEN + sliceLen).order(ByteOrder.BIG_ENDIAN)
            buf.put(MAGIC_0)
            buf.put(MAGIC_1)
            buf.putShort(msgId.toShort())
            buf.putShort(idx.toShort())
            buf.putShort(total.toShort())
            buf.putInt(expectedCrc)
            if (sliceLen > 0) buf.put(payload, start, sliceLen)
            result.add(buf.array())
        }
        return result
    }

    fun parseStatusFaultIncident(statusJson: JSONObject): BleFaultIncident? {
        val obj = statusJson.optJSONObject("fault_incident") ?: return null
        val incidentId = obj.optString("incident_id").ifBlank { return null }
        val faultCode = runCatching {
            BleFaultCode.valueOf(obj.optString("fault_code", "UNKNOWN_DISCONNECT"))
        }.getOrDefault(BleFaultCode.UNKNOWN_DISCONNECT)
        val confirmation = runCatching {
            FaultConfirmationLevel.valueOf(obj.optString("confirmation_level", "OBSERVED"))
        }.getOrDefault(FaultConfirmationLevel.OBSERVED)
        val hciStatus = if (obj.has("hci_status") && !obj.isNull("hci_status")) obj.optInt("hci_status") else null
        return BleFaultIncident(
            incidentId = incidentId,
            deviceId = obj.optString("device_id", ""),
            sessionId = obj.optString("session_id", ""),
            faultCode = faultCode,
            faultSource = obj.optString("fault_source", "WINDOWS_DESKTOP"),
            occurredAt = obj.optLong("occurred_at", System.currentTimeMillis()),
            platformStatus = obj.optString("platform_status").ifBlank { null },
            hciStatus = hciStatus,
            diagnosticDetails = obj.optString("diagnostic_details", ""),
            confirmationLevel = confirmation,
            syncedToPeer = true
        )
    }

    fun parseStatusFaultAckId(statusJson: JSONObject): String? {
        val ack = statusJson.optString("fault_ack_incident_id", "")
        return ack.ifBlank { null }
    }

    fun decodeStrictUtf8(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }

    class FrameReassembler(
        private val maxMessageBytes: Int = MAX_MESSAGE_BYTES,
        private val maxInFlight: Int = MAX_IN_FLIGHT_MESSAGES,
        private val maxChunksPerMessage: Int = MAX_CHUNKS_PER_MESSAGE
    ) {
        private data class Partial(
            val total: Int,
            val expectedCrc: Long,
            val createdMs: Long,
            var accumulatedBytes: Int = 0,
            val chunks: MutableMap<Int, ByteArray> = HashMap()
        )

        private val inFlight = HashMap<Int, Partial>()

        @Synchronized
        fun clear() {
            inFlight.clear()
        }

        @Synchronized
        fun pushFrame(frame: ByteArray): Result<JSONObject?> {
            val now = System.currentTimeMillis()
            inFlight.entries.removeIf { now - it.value.createdMs > REASSEMBLY_TTL_MS }

            if (frame.size < HEADER_LEN || frame[0] != MAGIC_0 || frame[1] != MAGIC_1) {
                return Result.failure(ProtocolException("BAD_HEADER", "Invalid SBP magic or header length"))
            }
            val bb = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
            bb.position(2)
            val msgId = bb.short.toInt() and 0xFFFF
            val chunkIdx = bb.short.toInt() and 0xFFFF
            val chunkTotal = bb.short.toInt() and 0xFFFF
            val expectedCrc = bb.int.toLong() and 0xFFFFFFFFL

            if (chunkTotal <= 0 || chunkIdx >= chunkTotal) {
                return Result.failure(ProtocolException("BAD_CHUNK_INDEX", "chunkIdx=$chunkIdx out of bounds for total=$chunkTotal"))
            }
            if (chunkTotal > maxChunksPerMessage) {
                return Result.failure(ProtocolException("TOO_MANY_CHUNKS", "chunkTotal=$chunkTotal exceeds limit $maxChunksPerMessage"))
            }

            val data = frame.copyOfRange(HEADER_LEN, frame.size)
            val existing = inFlight[msgId]
            val partial = if (existing == null) {
                if (inFlight.size >= maxInFlight) {
                    return Result.failure(ProtocolException("TOO_MANY_IN_FLIGHT", "In-flight limit ($maxInFlight) exceeded"))
                }
                Partial(chunkTotal, expectedCrc, now).also { inFlight[msgId] = it }
            } else {
                if (existing.total != chunkTotal || existing.expectedCrc != expectedCrc) {
                    inFlight.remove(msgId)
                    return Result.failure(ProtocolException("CHUNK_META_MISMATCH", "Inconsistent total/CRC for msgId=$msgId"))
                }
                existing
            }

            val previousSize = partial.chunks[chunkIdx]?.size ?: 0
            val newAccumulated = partial.accumulatedBytes - previousSize + data.size
            if (newAccumulated > maxMessageBytes) {
                inFlight.remove(msgId)
                return Result.failure(ProtocolException("MESSAGE_TOO_LARGE", "Message exceeds $maxMessageBytes bytes"))
            }
            partial.chunks[chunkIdx] = data
            partial.accumulatedBytes = newAccumulated

            if (partial.chunks.size < partial.total) return Result.success(null)

            inFlight.remove(msgId)
            val assembled = ByteArray(partial.accumulatedBytes)
            var offset = 0
            for (i in 0 until partial.total) {
                val part = partial.chunks[i]
                    ?: return Result.failure(ProtocolException("MISSING_CHUNK", "Missing chunk $i for msgId=$msgId"))
                System.arraycopy(part, 0, assembled, offset, part.size)
                offset += part.size
            }

            val actualCrc = crc32(assembled)
            if (actualCrc != partial.expectedCrc) {
                return Result.failure(ProtocolException("CRC_MISMATCH", "Expected 0x${partial.expectedCrc.toString(16)} got 0x${actualCrc.toString(16)}"))
            }

            val utf8Text = try {
                decodeStrictUtf8(assembled)
            } catch (e: CharacterCodingException) {
                return Result.failure(ProtocolException("INVALID_UTF8", "Strict UTF-8 decode failed: ${e.message}"))
            }

            return try {
                Result.success(JSONObject(utf8Text))
            } catch (e: Exception) {
                Result.failure(ProtocolException("INVALID_JSON", "JSON parse failed: ${e.message}"))
            }
        }
    }

    fun buildHelloAck(deviceId: String, deviceName: String, negotiatedMtu: Int): ByteArray =
        JSONObject().apply {
            put("type", "HELLO_ACK")
            put("protocol_version", PROTOCOL_VERSION)
            put("device_id", deviceId)
            put("device_name", deviceName)
            put("negotiated_mtu", negotiatedMtu)
            put("accepted", true)
            put("timestamp_ms", System.currentTimeMillis())
        }.toString().toByteArray(Charsets.UTF_8)

    fun buildScan(
        eventId: String,
        deviceId: String,
        sequence: Long,
        capturedAt: Long,
        symbology: String,
        rawText: String,
        appendEnter: Boolean? = null
    ): ByteArray = JSONObject().apply {
        put("type", "SCAN")
        put("protocol_version", PROTOCOL_VERSION)
        put("event_id", eventId)
        put("device_id", deviceId)
        put("sequence", sequence)
        put("captured_at", capturedAt)
        put("symbology", symbology)
        put("raw_text", rawText)
        if (appendEnter != null) {
            put("append_enter", appendEnter)
        }
    }.toString().toByteArray(Charsets.UTF_8)

    fun buildNack(errorCode: String, reason: String, eventId: String = "", sequence: Long = 0L): ByteArray =
        JSONObject().apply {
            put("type", "NACK")
            put("protocol_version", PROTOCOL_VERSION)
            put("event_id", eventId)
            put("sequence", sequence)
            put("error_code", errorCode)
            put("reason", reason)
        }.toString().toByteArray(Charsets.UTF_8)

    fun buildPong(nonce: Long): ByteArray = JSONObject().apply {
        put("type", "PONG")
        put("protocol_version", PROTOCOL_VERSION)
        put("nonce", nonce)
        put("timestamp_ms", System.currentTimeMillis())
    }.toString().toByteArray(Charsets.UTF_8)

    fun buildDeviceInfo(deviceName: String, model: String, appVersion: String): ByteArray =
        JSONObject().apply {
            put("device_name", deviceName)
            put("model", model)
            put("protocol_version", PROTOCOL_VERSION)
            put("app_version", appVersion)
        }.toString().toByteArray(Charsets.UTF_8)

    fun buildStatus(
        deviceId: String,
        handshakeComplete: Boolean,
        pendingQueueSize: Int,
        faultIncident: BleFaultIncident? = null,
        faultAckIncidentId: String? = null
    ): ByteArray =
        JSONObject().apply {
            put("type", "STATUS")
            put("protocol_version", PROTOCOL_VERSION)
            put("device_id", deviceId)
            put("handshake_complete", handshakeComplete)
            put("pending_queue_size", pendingQueueSize)
            put("battery_pct", -1)
            put("thermal_status", "NONE")
            put("timestamp_ms", System.currentTimeMillis())
            if (faultIncident != null) {
                put("fault_incident", JSONObject().apply {
                    put("incident_id", faultIncident.incidentId)
                    put("device_id", faultIncident.deviceId)
                    put("session_id", faultIncident.sessionId)
                    put("fault_code", faultIncident.faultCode.name)
                    put("fault_source", faultIncident.faultSource)
                    put("occurred_at", faultIncident.occurredAt)
                    if (faultIncident.platformStatus != null) put("platform_status", faultIncident.platformStatus)
                    if (faultIncident.hciStatus != null) put("hci_status", faultIncident.hciStatus)
                    put("diagnostic_details", faultIncident.diagnosticDetails)
                    put("confirmation_level", faultIncident.confirmationLevel.name)
                    put("synced_to_peer", faultIncident.syncedToPeer)
                })
            }
            if (!faultAckIncidentId.isNullOrBlank()) {
                put("fault_ack_incident_id", faultAckIncidentId)
            }
        }.toString().toByteArray(Charsets.UTF_8)
}
