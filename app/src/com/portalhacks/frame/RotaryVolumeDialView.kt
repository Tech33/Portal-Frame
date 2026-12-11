package com.portalhacks.frame

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Hardware-style circular rotary volume dial drawn purely with pre-allocated Paints.
 * Supports smooth radial drag (270-degree sweep from -135 deg to +135 deg) with zero bitmaps.
 */
class RotaryVolumeDialView(context: Context) : View(context) {

    companion object {
        internal const val START_DEG = -135f
        internal const val SWEEP_DEG = 270f

        /** Maps a 0..100 volume to a dial angle in [-135, +135] where 0 deg is 12 o'clock. */
        internal fun volumeToAngleDeg(volume: Int): Float {
            val v = volume.coerceIn(0, 100)
            return START_DEG + (v / 100f) * SWEEP_DEG
        }

        /** Maps pointer vector (dx, dy from dial center) to a clamped 0..100 volume. */
        internal fun pointToVolume(dx: Float, dy: Float): Int {
            // atan2(dy, dx) is 0 deg at 3 o'clock; +90 shifts 0 deg to 12 o'clock
            var deg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat() + 90f
            if (deg > 180f) deg -= 360f
            val clamped = when {
                deg < START_DEG -> START_DEG
                deg > 135f -> 135f
                else -> deg
            }
            return (((clamped - START_DEG) / SWEEP_DEG) * 100f).roundToInt().coerceIn(0, 100)
        }

        /** Computes the (x, y) center of the glowing outer thumb dot on the arc radius [arcR]. */
        internal fun thumbPointForVolume(cx: Float, cy: Float, arcR: Float, volume: Int): Pair<Float, Float> {
            val curDeg = volumeToAngleDeg(volume)
            val dotRad = ((curDeg - 90f) * PI / 180.0)
            val dx = cx + (arcR * cos(dotRad)).toFloat()
            val dy = cy + (arcR * sin(dotRad)).toFloat()
            return dx to dy
        }

        internal fun formatDialLabel(origin: MediaMonitor.PlaybackOrigin): String = when (origin) {
            MediaMonitor.PlaybackOrigin.SONOS -> "SONOS DIAL"
            MediaMonitor.PlaybackOrigin.SENDSPIN -> "MA VOLUME"
            MediaMonitor.PlaybackOrigin.AIRPLAY -> "AIRPLAY VOL"
            MediaMonitor.PlaybackOrigin.SPOTIFY -> "SPOTIFY VOL"
            MediaMonitor.PlaybackOrigin.OTHER -> "PORTAL VOL"
        }
    }

    var onVolumeScrub: ((Int) -> Unit)? = null
    var onVolumeCommit: ((Int) -> Unit)? = null

    private var volume: Int = 30
    private var muted: Boolean = false
    private var accentColor: Int = 0xFFFF9F43.toInt()
    private var dialLabel: String = "PORTAL VOL"
    private var dragging: Boolean = false

    private val density = context.resources.displayMetrics.density
    private val arcRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 10f * density
        color = 0x22FFFFFF
    }

    private val activeArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 10f * density
        color = accentColor
    }

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val coreFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF1F232C.toInt()
    }

    private val coreRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0x2EFFFFFF
    }

    private val dotGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x55FF9F43
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentColor
    }

    private val dotRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = Color.WHITE
    }

    private val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Ui.bold(context)
        textSize = 42f * context.resources.displayMetrics.scaledDensity
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFAD5C.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Ui.bold(context)
        textSize = 12.5f * context.resources.displayMetrics.scaledDensity
        letterSpacing = 0.08f
    }

    fun setState(vol: Int, isMuted: Boolean, accent: Int = accentColor, label: String = dialLabel) {
        val clamped = vol.coerceIn(0, 100)
        accentColor = accent
        dialLabel = label
        if (volume != clamped || muted != isMuted) {
            volume = clamped
            muted = isMuted
            invalidate()
        } else {
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val radius = min(width, height) * 0.5f - 18f * density
        if (radius <= 0f) return

        val effectiveVol = if (muted) 0 else volume
        val activeCol = if (muted) 0xFFFF6961.toInt() else accentColor
        val arcR = radius - 14f * density
        arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)

        // Background track arc (-135 to +135: Android Canvas 0 deg = 3 o'clock, so 135 deg = 7:30)
        canvas.drawArc(arcRect, 135f, SWEEP_DEG, false, trackPaint)

        // Active glowing progress arc
        if (effectiveVol > 0) {
            activeArcPaint.color = activeCol
            val sweep = (effectiveVol / 100f) * SWEEP_DEG
            canvas.drawArc(arcRect, 135f, sweep.coerceAtLeast(1f), false, activeArcPaint)
        }

        // Precision outer LED ticks
        val totalTicks = 36
        for (i in 0..totalTicks) {
            val deg = START_DEG + (i.toFloat() / totalTicks) * SWEEP_DEG
            val rad = ((deg - 90f) * PI / 180.0)
            val isMajor = i % 6 == 0
            val rIn = radius - 3f * density
            val rOut = radius + (if (isMajor) 7f else 3f) * density
            val x1 = cx + (rIn * cos(rad)).toFloat()
            val y1 = cy + (rIn * sin(rad)).toFloat()
            val x2 = cx + (rOut * cos(rad)).toFloat()
            val y2 = cy + (rOut * sin(rad)).toFloat()
            val lit = (i.toFloat() / totalTicks) * 100f <= effectiveVol && !muted
            tickPaint.color = if (lit) activeCol else 0x38FFFFFF
            tickPaint.strokeWidth = (if (isMajor) 2.5f else 1.5f) * density
            canvas.drawLine(x1, y1, x2, y2, tickPaint)
        }

        // Inner metallic dial core
        val coreR = radius * 0.65f
        canvas.drawCircle(cx, cy, coreR, coreFillPaint)
        canvas.drawCircle(cx, cy, coreR, coreRimPaint)

        // Centered volume percentage + state label (unobstructed inside core)
        val pctText = if (muted) "Mute" else "$volume%"
        pctPaint.color = if (muted) 0xFFFF8A80.toInt() else Color.WHITE
        val textMetrics = pctPaint.fontMetrics
        val textBaseY = cy - (textMetrics.ascent + textMetrics.descent) * 0.5f - 6f * density
        canvas.drawText(pctText, cx, textBaseY, pctPaint)

        labelPaint.color = if (muted) 0xFFFF8A80.toInt() else ((activeCol and 0x00FFFFFF) or 0xEE000000.toInt())
        canvas.drawText(if (muted) "MUTED" else dialLabel, cx, textBaseY + 24f * density, labelPaint)

        // Rotating thumb dot rides directly on the outer glowing progress arc so it never overlaps text
        val (dx, dy) = thumbPointForVolume(cx, cy, arcR, effectiveVol)
        dotGlowPaint.color = (activeCol and 0x00FFFFFF) or 0x66000000
        dotPaint.color = activeCol
        canvas.drawCircle(dx, dy, 14f * density, dotGlowPaint)
        canvas.drawCircle(dx, dy, 8.2f * density, dotPaint)
        canvas.drawCircle(dx, dy, 8.2f * density, dotRimPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val cx = width * 0.5f
        val cy = height * 0.5f
        val dx = event.x - cx
        val dy = event.y - cy
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val r = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                if (r > min(width, height) * 0.6f) return false
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                val v = pointToVolume(dx, dy)
                volume = v
                muted = false
                invalidate()
                onVolumeScrub?.invoke(v)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val v = pointToVolume(dx, dy)
                if (v != volume || muted) {
                    volume = v
                    muted = false
                    invalidate()
                    onVolumeScrub?.invoke(v)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                val v = pointToVolume(dx, dy)
                volume = v
                muted = false
                invalidate()
                onVolumeCommit?.invoke(v)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
