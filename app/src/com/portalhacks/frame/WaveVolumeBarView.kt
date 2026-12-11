package com.portalhacks.frame

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Sleek translucent capsule volume scrubber with a subtle animated sine-wave ripple
 * while dragging (eliminating chunky Android 9 SeekBar tracks and square thumbs).
 * Uses only pre-allocated Paint/Path objects for zero-allocation 300-day runtime safety.
 */
class WaveVolumeBarView(context: Context) : View(context) {

    companion object {
        internal fun fractionToPercent(fraction: Float): Int {
            return (fraction.coerceIn(0f, 1f) * 100f).roundToInt().coerceIn(0, 100)
        }
    }

    var onStartDrag: (() -> Unit)? = null
    var onVolumeScrub: ((Int) -> Unit)? = null
    var onVolumeCommit: ((Int) -> Unit)? = null

    private var volumePercent: Int = 50
    private var isMutedState: Boolean = false
    private var accentColor: Int = 0xFFFF9F43.toInt()
    private var dragging: Boolean = false

    private var wavePhase: Float = 0f
    private var waveAmpFactor: Float = 0f
    private var animScheduled: Boolean = false

    private val density = context.resources.displayMetrics.density
    private val padH = 8f * density
    private val trackRect = RectF()
    private val fillRect = RectF()
    private val thumbRect = RectF()
    private val wavePath = Path()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x33FFFFFF
    }

    private val trackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x22FFFFFF
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentColor
    }

    private val waveStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3f * density
        color = Color.WHITE
    }

    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val frameRunnable = object : Runnable {
        override fun run() {
            animScheduled = false
            val target = if (dragging && isShown) 1f else 0f
            waveAmpFactor += (target - waveAmpFactor) * 0.25f
            if (kotlin.math.abs(target - waveAmpFactor) < 0.02f) {
                waveAmpFactor = target
            }
            if (dragging && isShown) {
                wavePhase = ((wavePhase + 0.20f) % (2f * PI.toFloat()))
            }
            invalidate()
            if ((dragging || waveAmpFactor > 0.01f) && isAttachedToWindow && isShown) {
                animScheduled = true
                postOnAnimation(this)
            }
        }
    }

    fun setState(vol: Int, muted: Boolean = false, accent: Int = accentColor) {
        val safe = vol.coerceIn(0, 100)
        accentColor = accent
        if (volumePercent != safe || isMutedState != muted) {
            volumePercent = safe
            isMutedState = muted
            invalidate()
        } else {
            invalidate()
        }
    }

    fun getVolume(): Int = volumePercent

    private fun syncWaveAnimation() {
        val shouldRun = (dragging || waveAmpFactor > 0.01f) && isAttachedToWindow && isShown
        if (shouldRun && !animScheduled) {
            animScheduled = true
            postOnAnimation(frameRunnable)
        } else if (!shouldRun && animScheduled) {
            animScheduled = false
            removeCallbacks(frameRunnable)
        }
    }

    override fun onDetachedFromWindow() {
        animScheduled = false
        removeCallbacks(frameRunnable)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            animScheduled = false
            removeCallbacks(frameRunnable)
        } else {
            syncWaveAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val cy = height * 0.5f
        val trackW = (w - 2f * padH).coerceAtLeast(1f)
        val trackH = if (dragging) 9f * density else 7f * density
        val radius = trackH * 0.5f

        trackRect.set(padH, cy - trackH * 0.5f, w - padH, cy + trackH * 0.5f)
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)
        canvas.drawRoundRect(trackRect, radius, radius, trackStrokePaint)

        val effVol = if (isMutedState) 0 else volumePercent
        val fillX = padH + (effVol / 100f) * trackW
        val activeCol = if (isMutedState) 0x66FF6961 else accentColor

        if (effVol > 0) {
            fillPaint.color = activeCol
            if (waveAmpFactor > 0.04f && fillX > padH + 10f * density) {
                // Draw subtle glowing pill + crisp sine wave along filled edge while dragging
                fillPaint.alpha = 110
                fillRect.set(padH, cy - trackH * 0.5f, fillX, cy + trackH * 0.5f)
                canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
                fillPaint.alpha = 255

                waveStrokePaint.color = activeCol
                wavePath.reset()
                val amp = 3.2f * density * waveAmpFactor
                val freq = (2.0 * PI / (18f * density)).toFloat()
                wavePath.moveTo(padH, cy)
                var x = padH + 2.5f * density
                while (x < fillX - 2f * density) {
                    val taper = min(1f, (fillX - x) / (10f * density))
                    val y = cy + sin((x * freq - wavePhase).toDouble()).toFloat() * amp * taper
                    wavePath.lineTo(x, y)
                    x += 2.5f * density
                }
                wavePath.lineTo(fillX, cy)
                canvas.drawPath(wavePath, waveStrokePaint)
            } else {
                fillRect.set(padH, cy - trackH * 0.5f, fillX.coerceAtLeast(padH + trackH), cy + trackH * 0.5f)
                canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
            }
        }

        // Sleek minimal vertical pill thumb (zero chunky Material circle)
        val thumbHalfW = if (dragging) 2.8f * density else 2.1f * density
        val thumbHalfH = if (dragging) 10.5f * density else 7.5f * density
        thumbPaint.color = if (isMutedState) 0xB3FFFFFF.toInt() else Color.WHITE
        thumbRect.set(fillX - thumbHalfW, cy - thumbHalfH, fillX + thumbHalfW, cy + thumbHalfH)
        canvas.drawRoundRect(thumbRect, thumbHalfW, thumbHalfW, thumbPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val trackW = (width - 2f * padH).coerceAtLeast(1f)
        val pct = fractionToPercent(((event.x - padH) / trackW).coerceIn(0f, 1f))
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                volumePercent = pct
                isMutedState = false
                invalidate()
                syncWaveAnimation()
                onStartDrag?.invoke()
                onVolumeScrub?.invoke(pct)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                if (pct != volumePercent || isMutedState) {
                    volumePercent = pct
                    isMutedState = false
                    invalidate()
                    onVolumeScrub?.invoke(pct)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                volumePercent = pct
                isMutedState = false
                invalidate()
                syncWaveAnimation()
                onVolumeCommit?.invoke(pct)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
