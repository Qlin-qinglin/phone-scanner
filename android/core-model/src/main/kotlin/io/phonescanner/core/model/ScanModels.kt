package io.phonescanner.core.model

import java.util.UUID

enum class PerformanceMode(
    val targetWidth: Int,
    val targetHeight: Int,
    val enableAutoZoom: Boolean
) {
    FAST_720P(1280, 720, false),
    ENHANCED_1080P(1920, 1080, true)
}

enum class BarcodeSymbology(val wireName: String, val is2D: Boolean, val defaultInFast: Boolean) {
    QR_CODE("QR_CODE", true, true),
    EAN_13("EAN_13", false, true),
    EAN_8("EAN_8", false, true),
    UPC_A("UPC_A", false, true),
    UPC_E("UPC_E", false, false),
    CODE_128("CODE_128", false, true),
    CODE_39("CODE_39", false, false),
    CODE_93("CODE_93", false, false),
    DATA_MATRIX("DATA_MATRIX", true, true),
    PDF417("PDF417", true, false),
    AZTEC("AZTEC", true, false),
    ITF("ITF", false, false),
    CODABAR("CODABAR", false, false),
    UNKNOWN("UNKNOWN", false, false);

    companion object {
        val ALL_SELECTABLE: Set<BarcodeSymbology> = values().filter { it != UNKNOWN }.toSet()
        val DEFAULT_FAST: Set<BarcodeSymbology> = values().filter { it.defaultInFast }.toSet()

        fun fromWireName(name: String): BarcodeSymbology =
            values().firstOrNull { it.wireName == name } ?: UNKNOWN
    }
}

enum class OverlayBoxState {
    DETECTED,    // Yellow/Amber: potential barcode candidate, decoding in progress
    DECODED,     // Green: decoded successfully
    SENT_ACK,    // Blue: output completed (ACK / HID submitted / copied)
    ERROR        // Red: output or mapping error
}

data class BoxPoint(val x: Int, val y: Int)
data class BoxRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

data class DetectedBarcodeUi(
    val trackingId: String,
    val boundingBox: BoxRect?,
    val cornerPoints: List<BoxPoint>?,
    val rawValue: String?,
    val symbology: BarcodeSymbology,
    val state: OverlayBoxState
)

enum class OutputMode {
    AUTO,
    HID_ONLY,
    DATA_ONLY,
    CLIPBOARD_ONLY
}

enum class ScanTriggerMode {
    HOLD_TO_SCAN,
    TAP_TO_SCAN,
    CONTINUOUS
}

enum class TriggerButtonSide {
    RIGHT,
    LEFT
}

enum class AutoEnterMode {
    OFF,
    SMART,
    ALWAYS
}

/**
 * Pure policy for Stage 1.2 Auto Enter After Scan (Task A.2).
 * Never calls trim()/trimEnd(); preserves raw text verbatim.
 * Empty strings never trigger Enter under any mode.
 */
object AutoEnterPolicy {
    fun endsWithLineBreak(rawText: String): Boolean {
        if (rawText.isEmpty()) return false
        val last = rawText[rawText.length - 1]
        return last == '\n' || last == '\r'
    }

    fun shouldAppendEnter(rawText: String, mode: AutoEnterMode): Boolean {
        if (rawText.isEmpty()) return false
        return when (mode) {
            AutoEnterMode.OFF -> false
            AutoEnterMode.ALWAYS -> true
            AutoEnterMode.SMART -> !endsWithLineBreak(rawText)
        }
    }
}

enum class TransportPriority {
    GATT_FIRST,
    HID_FIRST
}

enum class OutputStatus {
    DECODED,
    PENDING,
    SENT_HID,
    SENT_DATA,
    ACKNOWLEDGED,
    COPIED_TO_CLIPBOARD,
    FAILED
}

enum class ThemePreference {
    SYSTEM,
    DARK,
    LIGHT
}

enum class LanguagePreference(val languageTag: String) {
    SYSTEM(""),
    ZH_CN("zh-CN"),
    EN("en")
}

enum class BleFaultCode {
    MIC_FAILURE,
    AUTHENTICATION_FAILURE,
    ENCRYPTION_FAILURE,
    REMOTE_DISCONNECT,
    CONNECTION_TIMEOUT,
    ADAPTER_UNAVAILABLE,
    SERVICE_DISCOVERY_FAILURE,
    GATT_ERROR,
    UNKNOWN_DISCONNECT,
    USER_DISCONNECT,
    PROTOCOL_REJECTED,
    AUTHORIZATION_DENIED
}

enum class FaultConfirmationLevel {
    CONFIRMED,
    OBSERVED,
    INFERRED
}

data class BleFaultIncident(
    val incidentId: String = UUID.randomUUID().toString(),
    val deviceId: String,
    val sessionId: String,
    val faultCode: BleFaultCode,
    val faultSource: String,
    val occurredAt: Long = System.currentTimeMillis(),
    val platformStatus: String? = null,
    val hciStatus: Int? = null,
    val diagnosticDetails: String = "",
    val confirmationLevel: FaultConfirmationLevel = FaultConfirmationLevel.OBSERVED,
    val syncedToPeer: Boolean = false,
    val peerAddress: String? = null
)

data class TransportAvailability(
    val bleStorageReady: Boolean = true,
    val hidRegistered: Boolean = false,
    val hidConnected: Boolean = false,
    val hidHostName: String? = null,
    val hidHostAddress: String? = null,
    val bleAdvertising: Boolean = false,
    val gattConnected: Boolean = false,
    val gattHandshakeComplete: Boolean = false,
    val gattDeviceName: String? = null,
    val gattMtu: Int = 23,
    val gattPendingQueue: Int = 0,
    val gattAckedCount: Int = 0,
    val gattLastCommMs: Long = 0L,
    val bleFaultActive: Boolean = false,
    val bleDegradedQueueOnly: Boolean = false,
    val bleOutboxFrozenForOtherPeer: Boolean = false,
    val bleTargetPeerAddress: String? = null,
    val bleLinkState: String = "IDLE",
    val activeBleFault: BleFaultIncident? = null,
    val lastBleFault: BleFaultIncident? = null
)

data class AppSettings(
    val performanceMode: PerformanceMode = PerformanceMode.FAST_720P,
    val enabledFormats: Set<BarcodeSymbology> = BarcodeSymbology.DEFAULT_FAST,
    val outputMode: OutputMode = OutputMode.AUTO,
    val transportPriority: TransportPriority = TransportPriority.GATT_FIRST,
    val autoClipboardWhenDisconnected: Boolean = true,
    val dedupWindowMs: Long = 1500L,
    val vibrateOnOutput: Boolean = true,
    val soundOnOutput: Boolean = false,
    val keepScreenOn: Boolean = true,
    val torchDefaultOn: Boolean = true,
    val theme: ThemePreference = ThemePreference.SYSTEM,
    val language: LanguagePreference = LanguagePreference.SYSTEM,
    val authorizedBleAddresses: Set<String> = emptySet(),
    val scanTriggerMode: ScanTriggerMode = ScanTriggerMode.HOLD_TO_SCAN,
    val triggerButtonSide: TriggerButtonSide = TriggerButtonSide.RIGHT,
    val autoEnterMode: AutoEnterMode = AutoEnterMode.SMART
)

/**
 * Unified ScanEvent model decoupled from CameraX/ML Kit and Bluetooth transports.
 * T0: image capture, T1: candidate box, T2: decoded, T3: route+feedback complete,
 * T4: transport-specific completion (Clipboard write / HID submit / BLE ACK).
 */
data class ScanEvent(
    val eventId: String = UUID.randomUUID().toString(),
    val rawText: String,
    val rawBytes: ByteArray? = null,
    val symbology: BarcodeSymbology,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val outputMode: OutputMode = OutputMode.AUTO,
    val outputStatus: OutputStatus = OutputStatus.DECODED,
    val deviceId: String = "",
    val sequence: Long? = null,
    val errorCode: String? = null,
    val appendEnter: Boolean? = null,
    val t0CaptureMs: Long = 0L,
    val t1CandidateMs: Long = 0L,
    val t2DecodedMs: Long = 0L,
    val t3RoutedMs: Long = 0L,
    val t4CompletedMs: Long = 0L
)

data class DiagnosticMetrics(
    val analysisFps: Double = 0.0,
    val lastFrameMs: Long = 0L,
    val p50DecodeMs: Long = 0L,
    val p95DecodeMs: Long = 0L,
    val p50EndToEndMs: Long = 0L,
    val p95EndToEndMs: Long = 0L,
    val thermalStatusLabel: String = "NONE",
    val batteryTempC: Float = 0f,
    val throttleIntervalMs: Long = 0L,
    val pssMb: Double = 0.0
)
