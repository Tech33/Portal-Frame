package com.portalhacks.frame

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight, frameless Sonos-style floating tick-ring volume overlay used exclusively
 * by the 2-finger twist gesture. Draws a subtle full-screen dark scrim, a rotating ring
 * of rounded white radial ticks, the active room/speaker label above the ring, and the
 * bold volume readout centered inside the ring.
 */
class SonosTwistRingView(context: Context) : View(context) {

    var roomName: String = "Sonos"
        private set
    var volume: Int = 0
        private set
    var isMuted: Boolean = false
        private set
    var ringRotationDeg: Float = 0f
        private set
    var centerX: Float = 0f
        private set
    var centerY: Float = 0f
        private set
    var ringRadiusPx: Float = Ui.dp(context, 110f).toFloat()
        private set

    private val minRadiusPx = Ui.dp(context, 85f).toFloat()
    private val maxRadiusPx = Ui.dp(context, 145f).toFloat()
    private val edgePaddingPx = Ui.dp(context, 24f).toFloat()
    private val labelGapPx = Ui.dp(context, 22f).toFloat()
    private val tickCount = 36
    private val tickLengthPx = Ui.dp(context, 12f).toFloat()
    private val tickStrokePx = Ui.dp(context, 3.5f).toFloat()

    private val scrimPaint = Paint().apply {
        color = 0xB3000000.toInt() // ~70% black
        style = Paint.Style.FILL
    }

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = tickStrokePx
        strokeCap = Paint.Cap.ROUND
    }

    private val roomPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Ui.medium(context)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18f, context.resources.displayMetrics)
    }

    private val volumePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Ui.bold(context)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 58f, context.resources.displayMetrics)
    }

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
    }

    fun updateFromTwist(
        pivotX: Float,
        pivotY: Float,
        spanPx: Float,
        angleDeg: Float,
        volume: Int,
        isMuted: Boolean,
        roomName: String
    ) {
        this.volume = volume.coerceIn(0, 100)
        this.isMuted = isMuted
        this.roomName = roomName.ifBlank { "Sonos" }
        this.ringRotationDeg = angleDeg

        val targetRadius = (spanPx * 0.5f).coerceIn(minRadiusPx, maxRadiusPx)
        this.ringRadiusPx = targetRadius

        val w = width.toFloat()
        val h = height.toFloat()
        if (w > 0f && h > 0f) {
            val labelClearance = roomPaint.textSize + labelGapPx
            val minCx = targetRadius + edgePaddingPx
            val maxCx = (w - targetRadius - edgePaddingPx).coerceAtLeast(minCx)
            val minCy = targetRadius + edgePaddingPx + labelClearance
            val maxCy = (h - targetRadius - edgePaddingPx).coerceAtLeast(minCy)
            centerX = pivotX.coerceIn(minCx, maxCx)
            centerY = pivotY.coerceIn(minCy, maxCy)
        } else {
            centerX = pivotX
            centerY = pivotY
        }

        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Full-screen subtle dark scrim
        canvas.drawRect(0f, 0f, w, h, scrimPaint)

        val cx = if (centerX > 0f) centerX else w * 0.5f
        val cy = if (centerY > 0f) centerY else h * 0.5f
        val outerR = ringRadiusPx
        val innerR = outerR - tickLengthPx

        // Rotating radial rounded white tick marks
        val stepDeg = 360f / tickCount
        for (i in 0 until tickCount) {
            val deg = i * stepDeg + ringRotationDeg
            val rad = Math.toRadians(deg.toDouble())
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            canvas.drawLine(
                cx + innerR * cosA,
                cy + innerR * sinA,
                cx + outerR * cosA,
                cy + outerR * sinA,
                tickPaint
            )
        }

        // Room / speaker name centered just above the ring
        val maxLabelW = (w - edgePaddingPx * 2f).coerceAtLeast(Ui.dp(context, 120f).toFloat())
        val ellipsized = TextUtils.ellipsize(roomName, roomPaint, maxLabelW, TextUtils.TruncateAt.END).toString()
        val labelY = cy - outerR - labelGapPx
        canvas.drawText(ellipsized, cx, labelY, roomPaint)

        // Large bold volume number centered inside the ring
        val volText = if (isMuted || volume == 0) "0" else volume.toString()
        val fm = volumePaint.fontMetrics
        val textBaselineY = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(volText, cx, textBaselineY, volumePaint)
    }
}
