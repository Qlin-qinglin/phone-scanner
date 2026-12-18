package io.phonescanner.core.routing

import io.phonescanner.core.model.AppSettings
import io.phonescanner.core.model.BarcodeSymbology
import io.phonescanner.core.model.OutputMode
import io.phonescanner.core.model.OutputStatus
import io.phonescanner.core.model.ScanEvent
import io.phonescanner.core.model.TransportAvailability
import io.phonescanner.core.model.TransportPriority
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

sealed class OutputDispatchResult {
    data class Success(val status: OutputStatus, val sequence: Long? = null) : OutputDispatchResult()
    data class Failure(val errorCode: String, val reason: String) : OutputDispatchResult()
}

interface OutputSink {
    fun sendHid(event: ScanEvent): OutputDispatchResult
    fun sendGatt(event: ScanEvent): OutputDispatchResult
    fun copyClipboard(rawText: String): OutputDispatchResult
    fun onOutputFeedback(vibrate: Boolean, sound: Boolean)
}

/**
 * Smart Output Routing (Stage 1 v1.0):
 * - Single output destination per ScanEvent (never duplicates across transports).
 * - Multi-barcode TTL deduplication keyed by (symbology, rawText).
 * - Candidate/empty-string guard prevents empty-text false output.
 * - Strict failure isolation (Section 6.3): if GATT or HID is chosen and fails mid-transmission,
 *   NEVER silently falls back to clipboard (records FAILED + errorCode, preserves eventId).
 * - Automatic clipboard fallback ONLY triggers in AUTO mode when NO valid desktop transport is active.
 */
class SmartOutputRouter(
    private val sink: OutputSink,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
) {
    @Volatile
    var settings: AppSettings = AppSettings()

    @Volatile
    var transportState: TransportAvailability = TransportAvailability()

    private val recentAccepted = ConcurrentHashMap<String, Long>()

    fun clearDedupState() {
        recentAccepted.clear()
    }

    enum class RouteDecision {
        USE_GATT,
        USE_HID,
        USE_CLIPBOARD,
        UNAVAILABLE
    }

    fun decideRoute(
        mode: OutputMode = settings.outputMode,
        availability: TransportAvailability = transportState,
        priority: TransportPriority = settings.transportPriority,
        autoClipboard: Boolean = settings.autoClipboardWhenDisconnected
    ): RouteDecision {
        return when (mode) {
            OutputMode.CLIPBOARD_ONLY -> RouteDecision.USE_CLIPBOARD
            OutputMode.HID_ONLY -> if (availability.hidConnected) RouteDecision.USE_HID else RouteDecision.UNAVAILABLE
            // Stage 2.0.1 Task B: In DATA_ONLY mode, ALWAYS persist & queue into BLE Outbox even when
            // BLE is disconnected or faulted — NEVER auto-copy to clipboard.
            OutputMode.DATA_ONLY -> RouteDecision.USE_GATT
            OutputMode.AUTO -> {
                // R1: Conservative startup barrier — never auto-copy or send before Room & settings finish loading.
                if (!availability.bleStorageReady) {
                    return RouteDecision.UNAVAILABLE
                }
                val gattOk = availability.gattHandshakeComplete
                val hidOk = availability.hidConnected
                when {
                    // R1: Persisted QUEUE_ONLY or active BLE fault takes precedence over HID in AUTO mode!
                    // Never silently switch to HID or clipboard when BLE is faulted.
                    // (Users who explicitly choose HID_ONLY or CLIPBOARD_ONLY above continue independently.)
                    !gattOk && (availability.bleDegradedQueueOnly || availability.bleFaultActive) -> RouteDecision.USE_GATT
                    gattOk && hidOk -> {
                        if (priority == TransportPriority.HID_FIRST) RouteDecision.USE_HID else RouteDecision.USE_GATT
                    }
                    gattOk -> RouteDecision.USE_GATT
                    hidOk -> RouteDecision.USE_HID
                    availability.bleAdvertising -> RouteDecision.USE_GATT
                    autoClipboard -> RouteDecision.USE_CLIPBOARD
                    else -> RouteDecision.UNAVAILABLE
                }
            }
        }
    }

    fun isDuplicate(symbology: BarcodeSymbology, rawText: String, nowMs: Long = clockMs()): Boolean {
        val window = settings.dedupWindowMs
        if (window <= 0L) return false
        val key = "${symbology.wireName}\u0000$rawText"
        recentAccepted.entries.removeIf { (nowMs - it.value) >= window }
        val prev = recentAccepted[key] ?: return false
        return (nowMs - prev) < window
    }

    /**
     * Routes a decoded ScanEvent asynchronously (off main/camera threads).
     * Returns false if rejected as candidate/empty or suppressed by multi-barcode TTL dedup.
     */
    fun routeAsync(event: ScanEvent, onCompleted: (ScanEvent) -> Unit): Boolean {
        if (event.rawText.isEmpty() || event.symbology == BarcodeSymbology.UNKNOWN) {
            return false
        }
        val now = clockMs()
        if (isDuplicate(event.symbology, event.rawText, now)) {
            return false
        }
        if (settings.dedupWindowMs > 0L) {
            recentAccepted["${event.symbology.wireName}\u0000${event.rawText}"] = now
        }
        executor.execute {
            val completed = routeSync(event)
            onCompleted(completed)
        }
        return true
    }

    fun routeSync(event: ScanEvent): ScanEvent {
        if (event.rawText.isEmpty() || event.symbology == BarcodeSymbology.UNKNOWN) {
            return event.copy(
                outputStatus = OutputStatus.FAILED,
                errorCode = "CANDIDATE_OR_EMPTY"
            )
        }

        val currentMode = settings.outputMode
        val decision = decideRoute(
            mode = currentMode,
            availability = transportState,
            priority = settings.transportPriority,
            autoClipboard = settings.autoClipboardWhenDisconnected
        )

        return when (decision) {
            RouteDecision.USE_GATT -> {
                when (val res = sink.sendGatt(event)) {
                    is OutputDispatchResult.Success -> {
                        val t4 = clockMs()
                        sink.onOutputFeedback(settings.vibrateOnOutput, settings.soundOnOutput)
                        val t3 = clockMs()
                        event.copy(
                            outputMode = OutputMode.DATA_ONLY,
                            outputStatus = res.status,
                            sequence = res.sequence,
                            t3RoutedMs = t3,
                            t4CompletedMs = t4
                        )
                    }
                    is OutputDispatchResult.Failure -> {
                        // Section 6.3: NEVER auto-fallback to clipboard on mid-transmission GATT failure
                        event.copy(
                            outputMode = OutputMode.DATA_ONLY,
                            outputStatus = OutputStatus.FAILED,
                            errorCode = res.errorCode,
                            t3RoutedMs = clockMs()
                        )
                    }
                }
            }
            RouteDecision.USE_HID -> {
                when (val res = sink.sendHid(event)) {
                    is OutputDispatchResult.Success -> {
                        val t4 = clockMs()
                        sink.onOutputFeedback(settings.vibrateOnOutput, settings.soundOnOutput)
                        val t3 = clockMs()
                        event.copy(
                            outputMode = OutputMode.HID_ONLY,
                            outputStatus = OutputStatus.SENT_HID,
                            t3RoutedMs = t3,
                            t4CompletedMs = t4
                        )
                    }
                    is OutputDispatchResult.Failure -> {
                        // Section 6.3: NEVER auto-fallback to clipboard on HID mapping/link failure
                        event.copy(
                            outputMode = OutputMode.HID_ONLY,
                            outputStatus = OutputStatus.FAILED,
                            errorCode = res.errorCode,
                            t3RoutedMs = clockMs()
                        )
                    }
                }
            }
            RouteDecision.USE_CLIPBOARD -> {
                when (val res = sink.copyClipboard(event.rawText)) {
                    is OutputDispatchResult.Success -> {
                        val t4 = clockMs()
                        sink.onOutputFeedback(settings.vibrateOnOutput, settings.soundOnOutput)
                        val t3 = clockMs()
                        event.copy(
                            outputMode = OutputMode.CLIPBOARD_ONLY,
                            outputStatus = OutputStatus.COPIED_TO_CLIPBOARD,
                            t3RoutedMs = t3,
                            t4CompletedMs = t4
                        )
                    }
                    is OutputDispatchResult.Failure -> {
                        event.copy(
                            outputMode = OutputMode.CLIPBOARD_ONLY,
                            outputStatus = OutputStatus.FAILED,
                            errorCode = res.errorCode,
                            t3RoutedMs = clockMs()
                        )
                    }
                }
            }
            RouteDecision.UNAVAILABLE -> {
                event.copy(
                    outputMode = currentMode,
                    outputStatus = OutputStatus.PENDING,
                    errorCode = "NO_ACTIVE_TRANSPORT",
                    t3RoutedMs = clockMs()
                )
            }
        }
    }

    fun shutdown() {
        executor.shutdown()
    }
}
