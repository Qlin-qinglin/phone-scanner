package io.phonescanner.transport.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SbpProtocolTest {

    @Test
    fun chunksAndReassemblesUtf8AtMtu23() {
        val raw = "Phone Scanner Stage 1.1 中文 🚀 日本語 000123"
        val payload = SbpProtocol.buildScan("evt-1", "dev-1", 10L, 1734250000000L, "QR_CODE", raw)
        val frames = SbpProtocol.encodeFrames(5, payload, 23)
        assertTrue(frames.size > 10)
        val r = SbpProtocol.FrameReassembler()
        var out: org.json.JSONObject? = null
        for (f in frames) {
            val res = r.pushFrame(f)
            assertTrue(res.isSuccess)
            res.getOrNull()?.let { out = it }
        }
        assertEquals(raw, out?.getString("raw_text"))
    }

    @Test
    fun detectsCrc32Mismatch() {
        val payload = SbpProtocol.buildScan("evt-2", "dev-1", 1L, 0L, "CODE_128", "ABC")
        val frames = SbpProtocol.encodeFrames(6, payload, 247)
        frames[0][frames[0].lastIndex] = (frames[0].last().toInt() xor 0xFF).toByte()
        val r = SbpProtocol.FrameReassembler()
        val res = r.pushFrame(frames[0])
        assertTrue(res.isFailure)
        assertEquals("CRC_MISMATCH", (res.exceptionOrNull() as SbpProtocol.ProtocolException).errorCode)
    }

    @Test
    fun rejectsInconsistentChunkTotalOrCrcForSameMsgId() {
        val payload = SbpProtocol.buildScan("evt-3", "dev-1", 1L, 0L, "QR_CODE", "ABCDEFGH12345678")
        val frames = SbpProtocol.encodeFrames(7, payload, 23)
        assertTrue(frames.size >= 2)
        // Corrupt chunk_total in second chunk
        val tampered = frames[1].copyOf()
        tampered[7] = (tampered[7].toInt() + 1).toByte()

        val r = SbpProtocol.FrameReassembler()
        assertTrue(r.pushFrame(frames[0]).isSuccess)
        val res = r.pushFrame(tampered)
        assertTrue(res.isFailure)
        assertEquals("CHUNK_META_MISMATCH", (res.exceptionOrNull() as SbpProtocol.ProtocolException).errorCode)
    }

    @Test
    fun rejectsMessageExceedingMaxBytesAndInFlightLimit() {
        val r = SbpProtocol.FrameReassembler(maxMessageBytes = 32, maxInFlight = 2)
        val bigPayload = ByteArray(40) { 'A'.code.toByte() }
        val bigFrames = SbpProtocol.encodeFrames(10, bigPayload, 247)
        val resBig = r.pushFrame(bigFrames[0])
        assertTrue(resBig.isFailure)
        assertEquals("MESSAGE_TOO_LARGE", (resBig.exceptionOrNull() as SbpProtocol.ProtocolException).errorCode)

        // Fill 2 in-flight partial messages, 3rd must fail with TOO_MANY_IN_FLIGHT
        val p1 = SbpProtocol.encodeFrames(21, "hello world 1234567890".toByteArray(), 23)
        val p2 = SbpProtocol.encodeFrames(22, "hello world 1234567890".toByteArray(), 23)
        val p3 = SbpProtocol.encodeFrames(23, "hello world 1234567890".toByteArray(), 23)
        assertTrue(r.pushFrame(p1[0]).isSuccess)
        assertTrue(r.pushFrame(p2[0]).isSuccess)
        val res3 = r.pushFrame(p3[0])
        assertTrue(res3.isFailure)
        assertEquals("TOO_MANY_IN_FLIGHT", (res3.exceptionOrNull() as SbpProtocol.ProtocolException).errorCode)
    }

    @Test
    fun rejectsInvalidUtf8StrictlyWithoutSilentReplacement() {
        // Invalid UTF-8 byte sequence 0xFF 0xFE inside valid CRC32 frame
        val badBytes = byteArrayOf('{'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), '}'.code.toByte())
        val crc = SbpProtocol.crc32(badBytes).toInt()
        val buf = ByteBuffer.allocate(SbpProtocol.HEADER_LEN + badBytes.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(SbpProtocol.MAGIC_0)
        buf.put(SbpProtocol.MAGIC_1)
        buf.putShort(99)
        buf.putShort(0)
        buf.putShort(1)
        buf.putInt(crc)
        buf.put(badBytes)

        val r = SbpProtocol.FrameReassembler()
        val res = r.pushFrame(buf.array())
        assertTrue(res.isFailure)
        assertEquals("INVALID_UTF8", (res.exceptionOrNull() as SbpProtocol.ProtocolException).errorCode)
    }

    @Test
    fun ackTrackerRequiresDualMatchAndIsIdempotentOnDuplicates() {
        val tracker = AckTracker(maxRetries = 5)
        tracker.beginAwait("evt-100", 42L)

        // Wrong sequence must fail
        assertFalse(tracker.onAckReceived("evt-100", 41L, persisted = true))
        // Wrong event_id must fail
        assertFalse(tracker.onAckReceived("evt-999", 42L, persisted = true))
        // persisted == false must fail
        assertFalse(tracker.onAckReceived("evt-100", 42L, persisted = false))

        // Exact match succeeds once
        assertTrue(tracker.onAckReceived("evt-100", 42L, persisted = true))
        assertTrue(tracker.isAlreadyConfirmed("evt-100"))

        // Duplicate ACK is ignored idempotently
        assertFalse(tracker.onAckReceived("evt-100", 42L, persisted = true))
    }

    @Test
    fun retryBudgetPausesAtMaxRetriesAndDisconnectOutcomeIsDistinct() {
        val tracker = AckTracker(maxRetries = 5)
        assertFalse(tracker.shouldPauseAfterFailure(1))
        assertFalse(tracker.shouldPauseAfterFailure(4))
        assertTrue(tracker.shouldPauseAfterFailure(5))
        assertTrue(AckOutcome.DISCONNECTED != AckOutcome.ACKED)
        assertTrue(AckOutcome.TIMEOUT != AckOutcome.ACKED)
    }

    @Test
    fun rejectsExcessiveChunkCountLimitZeroLengthDoS() {
        val r = SbpProtocol.FrameReassembler(maxChunksPerMessage = 8)
        val buf = ByteBuffer.allocate(SbpProtocol.HEADER_LEN).order(ByteOrder.BIG_ENDIAN)
        buf.put(SbpProtocol.MAGIC_0)
        buf.put(SbpProtocol.MAGIC_1)
        buf.putShort(50)
        buf.putShort(0)
        buf.putShort(513) // exceeds limit 8
        buf.putInt(0)

        val res = r.pushFrame(buf.array())
        assertTrue(res.isFailure)
        assertEquals("TOO_MANY_CHUNKS", (res.exceptionOrNull() as SbpProtocol.ProtocolException).errorCode)
    }

    @Test
    fun ackBeforeDisconnectCannotBeOverwrittenByDisconnect() {
        val tracker = AckTracker(maxRetries = 5)
        val f = tracker.beginAwait("evt-race-1", 10L)
        assertTrue(tracker.onAckReceived("evt-race-1", 10L, persisted = true))
        tracker.onDisconnect()
        assertEquals(AckOutcome.ACKED, f.get())
        assertTrue(tracker.isAlreadyConfirmed("evt-race-1"))
    }

    @Test
    fun disconnectBeforeLateAckPreventsPollutionAndAllowsCleanRetry() {
        val tracker = AckTracker(maxRetries = 5)
        val f1 = tracker.beginAwait("evt-race-2", 11L)
        tracker.onDisconnect()
        assertEquals(AckOutcome.DISCONNECTED, f1.get())
        // Late ACK after disconnect must be ignored
        assertFalse(tracker.onAckReceived("evt-race-2", 11L, persisted = true))
        assertFalse(tracker.isAlreadyConfirmed("evt-race-2"))

        // Subsequent retry on reconnect can still be validly ACKed
        val f2 = tracker.beginAwait("evt-race-2", 11L)
        assertTrue(tracker.onAckReceived("evt-race-2", 11L, persisted = true))
        assertEquals(AckOutcome.ACKED, f2.get())
    }

    @Test
    fun bleAuthorizationRequiresBondAndAllowlistAndBlocksPreemption() {
        val allow = setOf("02:00:00:00:00:01")
        // Unbonded device rejected even if in allowlist
        assertFalse(BleAuthorizationPolicy.isAuthorized("02:00:00:00:00:01", isBonded = false, allowlist = allow, activeAuthorizedAddress = null))
        // Bonded device NOT in allowlist rejected
        assertFalse(BleAuthorizationPolicy.isAuthorized("AA:BB:CC:DD:EE:FF", isBonded = true, allowlist = allow, activeAuthorizedAddress = null))
        // Bonded + allowlisted device succeeds when no other active Central
        assertTrue(BleAuthorizationPolicy.isAuthorized("02:00:00:00:00:01", isBonded = true, allowlist = allow, activeAuthorizedAddress = null))
        // Second allowlisted device rejected while first is active
        assertFalse(
            BleAuthorizationPolicy.isAuthorized(
                "11:22:33:44:55:66",
                isBonded = true,
                allowlist = setOf("02:00:00:00:00:01", "11:22:33:44:55:66"),
                activeAuthorizedAddress = "02:00:00:00:00:01"
            )
        )
    }

    @Test
    fun buildScanIncludesOptionalAppendEnterHintWithoutModifyingRawText() {
        val raw = "0012345 ABC "
        val withHint = String(
            SbpProtocol.buildScan("ev-1", "dev-1", 1L, 100L, "CODE_128", raw, appendEnter = true),
            Charsets.UTF_8
        )
        assertTrue(withHint.contains("\"raw_text\":\"0012345 ABC \""))
        assertTrue(withHint.contains("\"append_enter\":true"))

        val withoutHint = String(
            SbpProtocol.buildScan("ev-2", "dev-1", 2L, 101L, "CODE_128", raw, appendEnter = null),
            Charsets.UTF_8
        )
        assertTrue(withoutHint.contains("\"raw_text\":\"0012345 ABC \""))
        assertFalse(withoutHint.contains("append_enter"))
    }
}
