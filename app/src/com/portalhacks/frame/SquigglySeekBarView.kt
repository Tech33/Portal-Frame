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
 * Pixel-style animated wavy ("squiggly") media progress bar with pre-allocated Paint/Path objects.
 * Gently animates a sine wave along the played portion while playing, flattens smoothly when paused,
 * and stops animation callbacks when hidden or detached for 300-day runtime hygiene.
 */
class SquigglySeekBarView(context: Context) : View(context) {

    companion object {
        /** Maps a normalized 0..1 track fraction to integer seconds within 0..durationSec. */
        internal fun fractionToSeconds(fraction: Float, durationSec: Int): Int {
            if (durationSec <= 0) return 0
            return (fraction.coerceIn(0f, 1f) * durationSec).roundToInt().coerceIn(0, durationSec)
        }

        /** Formats non-negative seconds as M:SS or H:MM:SS for scrubber timestamps. */
        internal fun formatMmSs(totalSec: Int): String {
            val safe = totalSec.coerceAtLeast(0)
            val hrs = safe / 3600
            val mins = (safe % 3600) / 60
            val secs = safe % 60
            return if (hrs > 0) {
                String.format(java.util.Locale.US, "%d:%02d:%02d", hrs, mins, secs)
            } else {
                String.format(java.util.Locale.US, "%d:%02d", mins, secs)
            }
        }
    }

    var onDraggingChanged: ((Boolean) -> Unit)? = null
    var onScrubPreview: ((Int) -> Unit)? = null
    var onSeekCommit: ((Int) -> Unit)? = null

    private var elapsedSec: Int = 0
    private var durationSec: Int = 0
    private var playing: Boolean = false
    private var canSeek: Boolean = true
    private var dragging: Boolean = false

    private var wavePhase: Float = 0f
    private var ampFactor: Float = 0f
    private var animScheduled: Boolean = false

    private val density = context.resources.displayMetrics.density
    private val padH = 8f * density
    private val waveAmpMaxPx = 4.2f * density
    private val waveFreqRadPerPx = (2.0 * PI / (24f * density)).toFloat()

    private val wavePath = Path()
    private val thumbRect = RectF()

    private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3.6f * density
        color = 0xF5FFFFFF.toInt()
    }

    private val unplayedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3.2f * density
        color = 0x47FFFFFF
    }

    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val frameRunnable = object : Runnable {
        override fun run() {
            animScheduled = false
            val atTrackEnd = durationSec > 0 && elapsedSec >= durationSec
            val shouldWave = playing && durationSec > 0 && !atTrackEnd && isShown
            val target = if (shouldWave) 1f else 0f
            ampFactor += (target - ampFactor) * 0.22f
            if (kotlin.math.abs(target - ampFactor) < 0.02f) {
                ampFactor = target
            }
            if (shouldWave) {
                wavePhase = ((wavePhase + 0.14f) % (2f * PI.toFloat()))
            }
            invalidate()
            if ((shouldWave || ampFactor > 0.01f) && durationSec > 0 && isAttachedToWindow && isShown) {
                animScheduled = true
                postOnAnimation(this)
            }
        }
    }

    fun setProgressState(elapsed: Int, duration: Int, isPlayingNow: Boolean, seekEnabled: Boolean) {
        val safeDur = duration.coerceAtLeast(0)
        val safeEl = if (safeDur > 0) elapsed.coerceIn(0, safeDur) else 0
        val changed = elapsedSec != safeEl || durationSec != safeDur || playing != isPlayingNow || canSeek != seekEnabled
        elapsedSec = safeEl
        durationSec = safeDur
        playing = isPlayingNow
        canSeek = seekEnabled
        if (changed) {
            invalidate()
        }
        syncAnimation()
    }

    internal fun isAnimationScheduledForTest(): Boolean = animScheduled

    fun syncAnimation() {
        val atTrackEnd = durationSec > 0 && elapsedSec >= durationSec
        val shouldWave = playing && durationSec > 0 && !atTrackEnd && isShown
        val shouldRun = (shouldWave || ampFactor > 0.01f) && durationSec > 0 && isAttachedToWindow && isShown
        if (shouldRun && !animScheduled) {
            animScheduled = true
            postOnAnimation(frameRunnable)
        } else if (!shouldRun && animScheduled) {
            animScheduled = false
            removeCallbacks(frameRunnable)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimation()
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
            syncAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val trackW = (width - 2f * padH).coerceAtLeast(1f)
        val cy = height * 0.5f
        val startX = padH
        val endX = width - padH

        val fraction = if (durationSec > 0) (elapsedSec.toFloat() / durationSec).coerceIn(0f, 1f) else 0f
        val thumbX = startX + fraction * trackW

        // Unplayed straight track to the right of the pill thumb
        val gap = 5f * density
        if (thumbX + gap < endX) {
            canvas.drawLine(thumbX + gap, cy, endX, cy, unplayedPaint)
        }

        // Played squiggly sine wave to the left of the pill thumb
        val waveEnd = (thumbX - gap).coerceAtLeast(startX)
        if (waveEnd > startX + 1f) {
            val activeAmp = waveAmpMaxPx * ampFactor
            wavePath.reset()
            wavePath.moveTo(startX, cy)
            val stepPx = 3f * density
            var x = startX + stepPx
            while (x < waveEnd) {
                val distFromSplit = waveEnd - x
                val taper = min(1f, distFromSplit / (12f * density))
                val y = cy + sin((x * waveFreqRadPerPx - wavePhase).toDouble()).toFloat() * activeAmp * taper
                wavePath.lineTo(x, y)
                x += stepPx
            }
            wavePath.lineTo(waveEnd, cy)
            canvas.drawPath(wavePath, playedPaint)
        } else if (thumbX > startX) {
            canvas.drawLine(startX, cy, thumbX, cy, playedPaint)
        }

        // Minimal vertical capsule thumb (Pixel/iOS style)
        val halfW = if (dragging) 3.2f * density else 2.5f * density
        val halfH = if (dragging) 11f * density else 8.5f * density
        thumbRect.set(thumbX - halfW, cy - halfH, thumbX + halfW, cy + halfH)
        canvas.drawRoundRect(thumbRect, halfW, halfW, thumbPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!canSeek || durationSec <= 0) return false
        val trackW = (width - 2f * padH).coerceAtLeast(1f)
        val fraction = ((event.x - padH) / trackW).coerceIn(0f, 1f)
        val sec = fractionToSeconds(fraction, durationSec)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                elapsedSec = sec
                invalidate()
                onDraggingChanged?.invoke(true)
                onScrubPreview?.invoke(sec)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                elapsedSec = sec
                invalidate()
                onScrubPreview?.invoke(sec)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                elapsedSec = sec
                invalidate()
                onDraggingChanged?.invoke(false)
                onSeekCommit?.invoke(sec)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
