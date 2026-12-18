package io.phonescanner.core.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import io.phonescanner.core.model.DetectedBarcodeUi
import io.phonescanner.core.model.OverlayBoxState
import kotlin.math.max

/**
 * Lightweight zero-allocation Canvas overlay inherited from Stage 0:
 * - Subtle dashed scan-assist guide (distinct from live dynamic barcode boxes).
 * - Pixel-accurate FILL_CENTER coordinate transform accounting for rotation & crop.
 * - 2D codes render 4-corner polygons; 1D codes render bounding rectangles.
 * - 4 distinct status colors: Amber (DETECTED), Green (DECODED), Blue (SENT/ACK), Red (ERROR).
 */
class BarcodeOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var imageWidth: Int = 1280
    private var imageHeight: Int = 720
    private var rotationDegrees: Int = 90
    private var boxes: List<DetectedBarcodeUi> = emptyList()

    private val assistPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(100, 255, 255, 255)
        pathEffect = DashPathEffect(floatArrayOf(18f, 14f), 0f)
    }

    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(195, 16, 16, 20)
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 32f
    }

    private val polyPath = Path()
    private val mappedRect = RectF()
    private val assistRect = RectF()

    fun updateDetections(
        detections: List<DetectedBarcodeUi>,
        srcWidth: Int,
        srcHeight: Int,
        rotationDeg: Int
    ) {
        boxes = detections
        imageWidth = srcWidth
        imageHeight = srcHeight
        rotationDegrees = rotationDeg
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        val guideW = vw * 0.72f
        val guideH = vh * 0.28f
        assistRect.set(
            (vw - guideW) / 2f,
            (vh - guideH) / 2f,
            (vw + guideW) / 2f,
            (vh + guideH) / 2f
        )
        canvas.drawRoundRect(assistRect, 20f, 20f, assistPaint)

        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val uprightW = (if (rotated) imageHeight else imageWidth).toFloat().coerceAtLeast(1f)
        val uprightH = (if (rotated) imageWidth else imageHeight).toFloat().coerceAtLeast(1f)

        val scale = max(vw / uprightW, vh / uprightH)
        val offsetX = (vw - uprightW * scale) / 2f
        val offsetY = (vh - uprightH * scale) / 2f

        for (item in boxes) {
            val baseColor = when (item.state) {
                OverlayBoxState.DETECTED -> Color.rgb(255, 193, 7)  // Amber
                OverlayBoxState.DECODED -> Color.rgb(76, 175, 80)   // Green
                OverlayBoxState.SENT_ACK -> Color.rgb(33, 150, 243) // Blue
                OverlayBoxState.ERROR -> Color.rgb(244, 67, 54)     // Red
            }
            boxStrokePaint.color = baseColor
            boxFillPaint.color = Color.argb(40, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))

            val pts = item.cornerPoints
            var labelX = 0f
            var labelY = 0f
            var drew = false

            val r = item.boundingBox
            if (item.symbology.is2D && pts != null && pts.size >= 4) {
                polyPath.reset()
                pts.forEachIndexed { idx, pt ->
                    val vx = pt.x * scale + offsetX
                    val vy = pt.y * scale + offsetY
                    if (idx == 0) {
                        polyPath.moveTo(vx, vy)
                        labelX = vx
                        labelY = vy - 12f
                    } else {
                        polyPath.lineTo(vx, vy)
                    }
                }
                polyPath.close()
                canvas.drawPath(polyPath, boxFillPaint)
                canvas.drawPath(polyPath, boxStrokePaint)
                drew = true
            } else if (r != null) {
                mappedRect.set(
                    r.left * scale + offsetX,
                    r.top * scale + offsetY,
                    r.right * scale + offsetX,
                    r.bottom * scale + offsetY
                )
                canvas.drawRoundRect(mappedRect, 10f, 10f, boxFillPaint)
                canvas.drawRoundRect(mappedRect, 10f, 10f, boxStrokePaint)
                labelX = mappedRect.left
                labelY = mappedRect.top - 12f
                drew = true
            }

            if (drew) {
                val tag = when (item.state) {
                    OverlayBoxState.DETECTED -> "…"
                    OverlayBoxState.ERROR -> "! ${item.symbology.wireName}"
                    else -> {
                        val preview = item.rawValue.orEmpty().let {
                            if (it.length > 22) it.take(22) + "…" else it
                        }
                        "[${item.symbology.wireName}] $preview"
                    }
                }
                val textW = labelTextPaint.measureText(tag)
                val bgTop = (labelY - 36f).coerceAtLeast(8f)
                val left = labelX.coerceIn(8f, (vw - textW - 24f).coerceAtLeast(8f))
                canvas.drawRoundRect(
                    left,
                    bgTop,
                    (left + textW + 20f).coerceAtMost(vw - 8f),
                    bgTop + 42f,
                    8f,
                    8f,
                    labelBgPaint
                )
                canvas.drawText(tag, left + 10f, bgTop + 30f, labelTextPaint)
            }
        }
    }
}
