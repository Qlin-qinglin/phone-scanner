package io.phonescanner.core.routing

import io.phonescanner.core.model.AppSettings
import io.phonescanner.core.model.BarcodeSymbology
import io.phonescanner.core.model.OutputMode
import io.phonescanner.core.model.OutputStatus
import io.phonescanner.core.model.ScanEvent
import io.phonescanner.core.model.TransportAvailability
import io.phonescanner.core.model.TransportPriority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SmartOutputRouterTest {

    private class FakeSink(
        var gattResult: OutputDispatchResult = OutputDispatchResult.Success(OutputStatus.SENT_DATA, 1L),
        var hidResult: OutputDispatchResult = OutputDispatchResult.Success(OutputStatus.SENT_HID)
    ) : OutputSink {
        val hidSent = mutableListOf<String>()
        val gattSent = mutableListOf<String>()
        val clipCopied = mutableListOf<String>()

        override fun sendHid(event: ScanEvent): OutputDispatchResult {
            hidSent.add(event.rawText)
            return hidResult
        }

        override fun sendGatt(event: ScanEvent): OutputDispatchResult {
            gattSent.add(event.rawText)
            return gattResult
        }

        override fun copyClipboard(rawText: String): OutputDispatchResult {
            clipCopied.add(rawText)
            return OutputDispatchResult.Success(OutputStatus.COPIED_TO_CLIPBOARD)
        }

        override fun onOutputFeedback(vibrate: Boolean, sound: Boolean) {}
    }

    @Test
    fun autoModeCopiesToClipboardWhenDisconnectedAndPreservesVerbatim() {
        val sink = FakeSink()
        val router = SmartOutputRouter(sink)
        val raw = "  000123 AbC 中文 🚀  "
        val res = router.routeSync(ScanEvent(rawText = raw, symbology = BarcodeSymbology.QR_CODE))
        assertEquals(OutputStatus.COPIED_TO_CLIPBOARD, res.outputStatus)
        assertEquals(listOf(raw), sink.clipCopied)
    }

    @Test
    fun autoModeUsesHidWhenConnectedAndSkipsClipboard() {
        val sink = FakeSink()
        val router = SmartOutputRouter(sink)
        router.transportState = TransportAvailability(hidConnected = true)
        val res = router.routeSync(ScanEvent(rawText = "ABC123", symbology = BarcodeSymbology.CODE_128))
        assertEquals(OutputStatus.SENT_HID, res.outputStatus)
        assertEquals(listOf("ABC123"), sink.hidSent)
        assertTrue(sink.clipCopied.isEmpty())
    }

    @Test
    fun autoModeUsesGattOnlyAfterHandshakeComplete() {
        val sink = FakeSink()
        val router = SmartOutputRouter(sink)
        // Connected BLE without SBP handshake must NOT suppress clipboard fallback
        router.transportState = TransportAvailability(gattConnected = true, gattHandshakeComplete = false)
        val res1 = router.routeSync(ScanEvent(rawText = "NO-HELLO", symbology = BarcodeSymbology.QR_CODE))
        assertEquals(OutputStatus.COPIED_TO_CLIPBOARD, res1.outputStatus)

        router.transportState = TransportAvailability(gattConnected = true, gattHandshakeComplete = true)
        val res2 = router.routeSync(ScanEvent(rawText = "HELLO-OK", symbology = BarcodeSymbology.QR_CODE))
        assertEquals(OutputStatus.SENT_DATA, res2.outputStatus)
        assertEquals(listOf("HELLO-OK"), sink.gattSent)
    }

    @Test
    fun bothTransportsAvailableOutputsOnlyOnceUsingPriority() {
        val sink = FakeSink()
        val router = SmartOutputRouter(sink)
        router.transportState = TransportAvailability(hidConnected = true, gattHandshakeComplete = true)
        router.settings = AppSettings(transportPriority = TransportPriority.GATT_FIRST)

        val res = router.routeSync(ScanEvent(rawText = "ONCE", symbology = BarcodeSymbology.EAN_13))
        assertEquals(OutputStatus.SENT_DATA, res.outputStatus)
        assertEquals(1, sink.gattSent.size)
        assertEquals(0, sink.hidSent.size)
        assertEquals(0, sink.clipCopied.size)
    }

    @Test
    fun midTransmissionGattFailureNeverSilentlyFallsBackToClipboard() {
        val sink = FakeSink(gattResult = OutputDispatchResult.Failure("GATT_ACK_TIMEOUT", "ACK timeout"))
        val router = SmartOutputRouter(sink)
        router.transportState = TransportAvailability(gattConnected = true, gattHandshakeComplete = true)

        val res = router.routeSync(ScanEvent(rawText = "CRITICAL-01", symbology = BarcodeSymbology.QR_CODE))
        assertEquals(OutputStatus.FAILED, res.outputStatus)
        assertEquals("GATT_ACK_TIMEOUT", res.errorCode)
        assertTrue("Must NOT copy to clipboard on mid-flight GATT failure", sink.clipCopied.isEmpty())
    }

    @Test
    fun manualModesDoNotSilentlyFallbackWhenUnavailable() {
        val sink = FakeSink()
        val router = SmartOutputRouter(sink)
        router.settings = AppSettings(outputMode = OutputMode.HID_ONLY)
        val hidRes = router.routeSync(ScanEvent(rawText = "A", symbology = BarcodeSymbology.CODE_128))
        assertEquals(OutputStatus.PENDING, hidRes.outputStatus)
        assertTrue(sink.clipCopied.isEmpty())

        router.settings = AppSettings(outputMode = OutputMode.DATA_ONLY)
        val dataRes = router.routeSync(ScanEvent(rawText = "B", symbology = BarcodeSymbology.QR_CODE))
        assertEquals(OutputStatus.PENDING, dataRes.outputStatus)
        assertTrue(sink.clipCopied.isEmpty())
    }

    @Test
    fun emptyOrUnknownCandidateNeverTriggersOutput() {
        val sink = FakeSink()
        val router = SmartOutputRouter(sink)
        assertFalse(router.routeAsync(ScanEvent(rawText = "", symbology = BarcodeSymbology.QR_CODE)) {})
        assertFalse(router.routeAsync(ScanEvent(rawText = "123", symbology = BarcodeSymbology.UNKNOWN)) {})
        assertTrue(sink.clipCopied.isEmpty())
        router.shutdown()
    }

    @Test
    fun multiBarcodeSameFrameDeduplicatesIndependentlyWithoutAlternatingBypass() {
        var now = 1000L
        val sink = FakeSink()
        val router = SmartOutputRouter(sink, clockMs = { now })

        val l1 = CountDownLatch(2)
        assertTrue(router.routeAsync(ScanEvent(rawText = "QR-A", symbology = BarcodeSymbology.QR_CODE)) { l1.countDown() })
        assertTrue(router.routeAsync(ScanEvent(rawText = "6951957218533", symbology = BarcodeSymbology.EAN_13)) { l1.countDown() })
        assertTrue(l1.await(2, TimeUnit.SECONDS))

        // 200ms later: both must be suppressed even though they alternate
        now = 1200L
        assertFalse(router.routeAsync(ScanEvent(rawText = "QR-A", symbology = BarcodeSymbology.QR_CODE)) {})
        assertFalse(router.routeAsync(ScanEvent(rawText = "6951957218533", symbology = BarcodeSymbology.EAN_13)) {})

        // Different symbology with same text must NOT be merged
        val l2 = CountDownLatch(1)
        assertTrue(router.routeAsync(ScanEvent(rawText = "6951957218533", symbology = BarcodeSymbology.CODE_128)) { l2.countDown() })
        assertTrue(l2.await(2, TimeUnit.SECONDS))

        assertEquals(3, sink.clipCopied.size)
        router.shutdown()
    }

    @Test
    fun bleDegradedQueueOnlyNeverFallsBackToClipboardEvenAfterRestart() {
        val sink = FakeSink(gattResult = OutputDispatchResult.Success(OutputStatus.PENDING, 42L))
        val router = SmartOutputRouter(sink)
        // Simulate app restart after BLE fault: advertising=false, handshake=false, degradedQueueOnly=true
        router.transportState = TransportAvailability(
            bleAdvertising = false,
            gattConnected = false,
            gattHandshakeComplete = false,
            bleDegradedQueueOnly = true,
            bleFaultActive = true
        )

        val res = router.routeSync(ScanEvent(rawText = "QUEUED-AFTER-FAULT", symbology = BarcodeSymbology.QR_CODE))
        assertEquals(OutputStatus.PENDING, res.outputStatus)
        assertEquals(listOf("QUEUED-AFTER-FAULT"), sink.gattSent)
        assertTrue("QUEUE_ONLY must NEVER auto-copy to phone clipboard", sink.clipCopied.isEmpty())
    }

    @Test
    fun hidRemainsIndependentDuringBleFault() {
        val sink = FakeSink()
        val router = SmartOutputRouter(sink)
        router.settings = AppSettings(outputMode = OutputMode.HID_ONLY)
        router.transportState = TransportAvailability(
            hidConnected = true,
            bleDegradedQueueOnly = true,
            bleFaultActive = true
        )

        val res = router.routeSync(ScanEvent(rawText = "HID-OK", symbology = BarcodeSymbology.CODE_128))
        assertEquals(OutputStatus.SENT_HID, res.outputStatus)
        assertEquals(listOf("HID-OK"), sink.hidSent)
        assertTrue(sink.clipCopied.isEmpty())
    }

    @Test
    fun startupBarrierBlocksAutoClipboardBeforeRoomHydration() {
        val sink = FakeSink()
        val router = SmartOutputRouter(sink)
        router.transportState = TransportAvailability(bleStorageReady = false, hidConnected = true)
        val decision = router.decideRoute()
        assertEquals(SmartOutputRouter.RouteDecision.UNAVAILABLE, decision)
        assertTrue(sink.clipCopied.isEmpty())
        assertTrue(sink.hidSent.isEmpty())
    }

    @Test
    fun autoModeDoesNotSwitchToHidWhenBleFaulted() {
        val sink = FakeSink(gattResult = OutputDispatchResult.Success(OutputStatus.PENDING, 77L))
        val router = SmartOutputRouter(sink)
        // R1: Even if HID is connected simultaneously, faulted BLE in AUTO must stay in QUEUE_ONLY (USE_GATT)
        router.transportState = TransportAvailability(
            bleStorageReady = true,
            hidConnected = true,
            gattHandshakeComplete = false,
            bleDegradedQueueOnly = true,
            bleFaultActive = true
        )
        val res = router.routeSync(ScanEvent(rawText = "STAY-IN-BLE-OUTBOX", symbology = BarcodeSymbology.QR_CODE))
        assertEquals(OutputStatus.PENDING, res.outputStatus)
        assertEquals(listOf("STAY-IN-BLE-OUTBOX"), sink.gattSent)
        assertTrue("AUTO must NOT silently switch to HID during BLE fault", sink.hidSent.isEmpty())
        assertTrue("AUTO must NOT copy to clipboard during BLE fault", sink.clipCopied.isEmpty())
    }
}
