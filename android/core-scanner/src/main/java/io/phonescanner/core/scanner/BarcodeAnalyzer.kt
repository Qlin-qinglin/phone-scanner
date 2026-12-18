package io.phonescanner.core.scanner

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.ZoomSuggestionOptions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import io.phonescanner.core.model.BarcodeSymbology
import io.phonescanner.core.model.BoxPoint
import io.phonescanner.core.model.BoxRect
import io.phonescanner.core.model.DetectedBarcodeUi
import io.phonescanner.core.model.OverlayBoxState
import io.phonescanner.core.model.PerformanceMode
import io.phonescanner.core.model.ScanEvent
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CameraX ImageAnalysis.Analyzer backed by offline bundled ML Kit Barcode Scanning.
 * Preserves Stage 0 verified pipeline:
 * - Native YUV_420_888 (zero Bitmap allocation)
 * - AtomicBoolean in-flight guard + STRATEGY_KEEP_ONLY_LATEST
 * - enableAllPotentialBarcodes() with Stage 0 empty-rawValue candidate guard
 * - Zero dependency on Bluetooth or UI layers
 */
class BarcodeAnalyzer(
    private val performanceMode: PerformanceMode,
    private val enabledFormats: Set<BarcodeSymbology>,
    private val onAutoZoomSuggested: ((Float) -> Boolean)?,
    private val throttleIntervalProvider: () -> Long,
    private val onFrameResult: (
        detections: List<DetectedBarcodeUi>,
        decodedEvents: List<ScanEvent>,
        srcWidth: Int,
        srcHeight: Int,
        rotationDeg: Int,
        metrics: AnalyzerMetrics
    ) -> Unit
) : ImageAnalysis.Analyzer {

    data class AnalyzerMetrics(
        val analysisFps: Double,
        val lastFrameMs: Long,
        val p50DecodeMs: Long,
        val p95DecodeMs: Long
    )

    private val isProcessing = AtomicBoolean(false)
    private var lastProcessedWallMs = 0L
    private val decodeLatencies = ArrayDeque<Long>(128)
    private val frameTimestamps = ArrayDeque<Long>(64)
    private var lastCandidateLatencyMs = 0L

    private val scanner: BarcodeScanner = buildScanner()

    private fun buildScanner(): BarcodeScanner {
        val mlFormats = enabledFormats.mapNotNull { toMlKitFormat(it) }
        val builder = BarcodeScannerOptions.Builder()
        if (mlFormats.isNotEmpty()) {
            val first = mlFormats.first()
            val rest = mlFormats.drop(1).toIntArray()
            builder.setBarcodeFormats(first, *rest)
        } else {
            builder.setBarcodeFormats(Barcode.FORMAT_QR_CODE, Barcode.FORMAT_EAN_13, Barcode.FORMAT_CODE_128)
        }

        builder.enableAllPotentialBarcodes()

        if (performanceMode.enableAutoZoom && onAutoZoomSuggested != null) {
            builder.setZoomSuggestionOptions(
                ZoomSuggestionOptions.Builder { zoomRatio ->
                    onAutoZoomSuggested.invoke(zoomRatio)
                }.setMaxSupportedZoomRatio(4.0f).build()
            )
        }
        return BarcodeScanning.getClient(builder.build())
    }

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        val nowMs = SystemClock.elapsedRealtime()
        val throttleMs = throttleIntervalProvider()
        if (throttleMs > 0 && nowMs - lastProcessedWallMs < throttleMs) {
            imageProxy.close()
            return
        }
        if (!isProcessing.compareAndSet(false, true)) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            isProcessing.set(false)
            imageProxy.close()
            return
        }

        val t0CaptureMs = SystemClock.elapsedRealtime()
        val startNs = SystemClock.elapsedRealtimeNanos()
        val rotationDeg = imageProxy.imageInfo.rotationDegrees
        val srcW = imageProxy.width
        val srcH = imageProxy.height
        val inputImage = InputImage.fromMediaImage(mediaImage, rotationDeg)

        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                val t2NowMs = SystemClock.elapsedRealtime()
                val elapsedMs = ((SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L).coerceAtLeast(1L)
                lastProcessedWallMs = t2NowMs
                recordFrameTimestamp(t2NowMs)

                val uiBoxes = ArrayList<DetectedBarcodeUi>(barcodes.size)
                val decodedEvents = ArrayList<ScanEvent>()

                for ((idx, b) in barcodes.withIndex()) {
                    val sym = fromMlKitFormat(b.format)
                    val rawText = b.rawValue
                    val box = b.boundingBox?.let { BoxRect(it.left, it.top, it.right, it.bottom) }
                    val pts = b.cornerPoints?.map { BoxPoint(it.x, it.y) }

                    // Stage 0 verified guard: ML Kit returns empty rawValue ("") + FORMAT_UNKNOWN
                    // for potential undecoded candidates; NEVER emit a ScanEvent for candidates!
                    val isDecoded = !rawText.isNullOrEmpty() && b.format != Barcode.FORMAT_UNKNOWN
                    if (!isDecoded) {
                        lastCandidateLatencyMs = elapsedMs
                        uiBoxes.add(
                            DetectedBarcodeUi(
                                trackingId = "cand_$idx",
                                boundingBox = box,
                                cornerPoints = pts,
                                rawValue = null,
                                symbology = sym,
                                state = OverlayBoxState.DETECTED
                            )
                        )
                    } else {
                        val decodedText = rawText!!
                        recordDecodeLatency(elapsedMs)
                        uiBoxes.add(
                            DetectedBarcodeUi(
                                trackingId = "dec_${sym.wireName}_${decodedText.hashCode()}",
                                boundingBox = box,
                                cornerPoints = pts,
                                rawValue = decodedText,
                                symbology = sym,
                                state = OverlayBoxState.DECODED
                            )
                        )
                        decodedEvents.add(
                            ScanEvent(
                                rawText = decodedText,
                                rawBytes = b.rawBytes,
                                symbology = sym,
                                t0CaptureMs = t0CaptureMs,
                                t1CandidateMs = if (lastCandidateLatencyMs > 0) t0CaptureMs + lastCandidateLatencyMs else t2NowMs,
                                t2DecodedMs = t2NowMs
                            )
                        )
                    }
                }

                val metrics = computeMetrics(elapsedMs)
                if (decodedEvents.isNotEmpty()) {
                    // Privacy rule (Section 11): never log full raw scan content by default
                    Log.i(
                        TAG,
                        "DECODE mode=${performanceMode.name} count=${decodedEvents.size} " +
                            "ms=$elapsedMs p50=${metrics.p50DecodeMs} p95=${metrics.p95DecodeMs} " +
                            "fps=${String.format("%.1f", metrics.analysisFps)}"
                    )
                }
                onFrameResult(uiBoxes, decodedEvents, srcW, srcH, rotationDeg, metrics)
            }
            .addOnFailureListener { err ->
                Log.e(TAG, "ML Kit analysis error", err)
            }
            .addOnCompleteListener {
                isProcessing.set(false)
                imageProxy.close()
            }
    }

    fun close() {
        scanner.close()
    }

    private fun recordFrameTimestamp(tsMs: Long) {
        frameTimestamps.addLast(tsMs)
        while (frameTimestamps.size > 30) frameTimestamps.removeFirst()
    }

    private fun recordDecodeLatency(ms: Long) {
        decodeLatencies.addLast(ms)
        while (decodeLatencies.size > 100) decodeLatencies.removeFirst()
    }

    private fun computeMetrics(lastFrameMs: Long): AnalyzerMetrics {
        val fps = if (frameTimestamps.size >= 2) {
            val span = (frameTimestamps.last() - frameTimestamps.first()).coerceAtLeast(1L)
            (frameTimestamps.size - 1) * 1000.0 / span
        } else 0.0
        val sorted = decodeLatencies.sorted()
        val p50 = if (sorted.isNotEmpty()) sorted[sorted.size / 2] else 0L
        val p95 = if (sorted.isNotEmpty()) sorted[((sorted.size - 1) * 95) / 100] else 0L
        return AnalyzerMetrics(fps, lastFrameMs, p50, p95)
    }

    companion object {
        private const val TAG = "PhoneScannerAnalyzer"

        fun toMlKitFormat(sym: BarcodeSymbology): Int? = when (sym) {
            BarcodeSymbology.QR_CODE -> Barcode.FORMAT_QR_CODE
            BarcodeSymbology.EAN_13 -> Barcode.FORMAT_EAN_13
            BarcodeSymbology.EAN_8 -> Barcode.FORMAT_EAN_8
            BarcodeSymbology.UPC_A -> Barcode.FORMAT_UPC_A
            BarcodeSymbology.UPC_E -> Barcode.FORMAT_UPC_E
            BarcodeSymbology.CODE_128 -> Barcode.FORMAT_CODE_128
            BarcodeSymbology.CODE_39 -> Barcode.FORMAT_CODE_39
            BarcodeSymbology.CODE_93 -> Barcode.FORMAT_CODE_93
            BarcodeSymbology.DATA_MATRIX -> Barcode.FORMAT_DATA_MATRIX
            BarcodeSymbology.PDF417 -> Barcode.FORMAT_PDF417
            BarcodeSymbology.AZTEC -> Barcode.FORMAT_AZTEC
            BarcodeSymbology.ITF -> Barcode.FORMAT_ITF
            BarcodeSymbology.CODABAR -> Barcode.FORMAT_CODABAR
            BarcodeSymbology.UNKNOWN -> null
        }

        fun fromMlKitFormat(format: Int): BarcodeSymbology = when (format) {
            Barcode.FORMAT_QR_CODE -> BarcodeSymbology.QR_CODE
            Barcode.FORMAT_EAN_13 -> BarcodeSymbology.EAN_13
            Barcode.FORMAT_EAN_8 -> BarcodeSymbology.EAN_8
            Barcode.FORMAT_UPC_A -> BarcodeSymbology.UPC_A
            Barcode.FORMAT_UPC_E -> BarcodeSymbology.UPC_E
            Barcode.FORMAT_CODE_128 -> BarcodeSymbology.CODE_128
            Barcode.FORMAT_CODE_39 -> BarcodeSymbology.CODE_39
            Barcode.FORMAT_CODE_93 -> BarcodeSymbology.CODE_93
            Barcode.FORMAT_DATA_MATRIX -> BarcodeSymbology.DATA_MATRIX
            Barcode.FORMAT_PDF417 -> BarcodeSymbology.PDF417
            Barcode.FORMAT_AZTEC -> BarcodeSymbology.AZTEC
            Barcode.FORMAT_ITF -> BarcodeSymbology.ITF
            Barcode.FORMAT_CODABAR -> BarcodeSymbology.CODABAR
            else -> BarcodeSymbology.UNKNOWN
        }
    }
}
