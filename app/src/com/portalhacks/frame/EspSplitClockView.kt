package com.portalhacks.frame

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen ESP Sonos-style split view:
 * - Left (~48%): minimalist dark analog clock with terracotta (#B87B64) seconds arc + dot.
 * - Right (~52%): uppercase weekday + large date + small digital time + weather on top;
 *   source/room, track title, artist, album art, elapsed/total, and transport controls on bottom.
 */
internal class EspSplitClockView(context: Context) : LinearLayout(context) {

    private val analogClock = EspAnalogClockView(context)
    private val weekdayView = TextView(context)
    private val digitalTimeView = TextView(context)
    private val dateView = TextView(context)
    private val weatherView = TextView(context)
    private val sourceView = TextView(context)
    private val titleView = TextView(context)
    private val artistView = TextView(context)
    private val timeProgressView = TextView(context)
    private val coverArtView = ImageView(context)
    private val prevBtn = TextView(context)
    private val playPauseBtn = TextView(context)
    private val nextBtn = TextView(context)

    private val weekdayFmt = SimpleDateFormat("EEEE", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("d MMMM", Locale.getDefault())
    private val time24Fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val time12Fmt = SimpleDateFormat("h:mm", Locale.getDefault())

    init {
        orientation = HORIZONTAL
        setBackgroundColor(Color.BLACK)
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        visibility = View.GONE
        alpha = 0f

        // Left (~48%): Analog clock
        val leftPane = FrameLayout(context).apply {
            addView(
                analogClock,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ).apply {
                    val pad = Ui.dp(context, 48f)
                    setMargins(pad, pad, Ui.dp(context, 24f), pad)
                },
            )
        }
        addView(leftPane, LayoutParams(0, LayoutParams.MATCH_PARENT, 0.48f))

        // Right (~52%): Date/Weather top + Now Playing bottom
        val rightPane = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(
                Ui.dp(context, 20f),
                Ui.dp(context, 76f),
                Ui.dp(context, 44f),
                Ui.dp(context, 44f),
            )
        }

        // Top header row: weekday (left) + small digital time (right)
        val topHeader = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        weekdayView.apply {
            setTextColor(0xFF8E939E.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            letterSpacing = 0.12f
            setSingleLine(true)
        }
        digitalTimeView.apply {
            setTextColor(0xFFC7CCD6.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.END
            setSingleLine(true)
        }
        topHeader.addView(weekdayView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        topHeader.addView(digitalTimeView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        rightPane.addView(topHeader, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        dateView.apply {
            setTextColor(0xFFF5F5F7.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        rightPane.addView(
            dateView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(context, 4f)
            },
        )

        weatherView.apply {
            setTextColor(0xFF9AA0AE.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        rightPane.addView(
            weatherView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(context, 8f)
            },
        )

        // Flexible spacer
        rightPane.addView(View(context), LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom Now Playing card
        val mediaRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val mediaTextCol = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        sourceView.apply {
            setTextColor(0xFFB87B64.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            letterSpacing = 0.10f
            setSingleLine(true)
        }
        titleView.apply {
            setTextColor(0xFFF5F5F7.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        artistView.apply {
            setTextColor(0xFF9AA0AE.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        timeProgressView.apply {
            setTextColor(0xFF8E939E.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setSingleLine(true)
            visibility = View.GONE
        }
        mediaTextCol.addView(sourceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        mediaTextCol.addView(
            titleView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(context, 4f)
            },
        )
        mediaTextCol.addView(
            artistView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(context, 4f)
            },
        )
        mediaTextCol.addView(
            timeProgressView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(context, 6f)
            },
        )

        val artSize = Ui.dp(context, 108f)
        val artRadius = Ui.dp(context, 12f).toFloat()
        coverArtView.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF1C1C1E.toInt())
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, artRadius)
                }
            }
            clipToOutline = true
        }

        mediaRow.addView(mediaTextCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        mediaRow.addView(
            coverArtView,
            LayoutParams(artSize, artSize).apply {
                marginStart = Ui.dp(context, 16f)
            },
        )
        rightPane.addView(mediaRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Transport controls
        val controlsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        prevBtn.apply {
            text = "⏮"
            setTextColor(0xFFC7CCD6.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            setPadding(Ui.dp(context, 12f), Ui.dp(context, 10f), Ui.dp(context, 12f), Ui.dp(context, 10f))
            isClickable = true
            isFocusable = true
            setOnClickListener { MediaMonitor.prev(context) }
        }
        val playSize = Ui.dp(context, 52f)
        playPauseBtn.apply {
            text = "⏸"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            background = Ui.roundRect(0xFFB87B64.toInt(), playSize / 2)
            isClickable = true
            isFocusable = true
            setOnClickListener { MediaMonitor.playPause(context) }
        }
        nextBtn.apply {
            text = "⏭"
            setTextColor(0xFFC7CCD6.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            setPadding(Ui.dp(context, 12f), Ui.dp(context, 10f), Ui.dp(context, 12f), Ui.dp(context, 10f))
            isClickable = true
            isFocusable = true
            setOnClickListener { MediaMonitor.next(context) }
        }
        controlsRow.addView(prevBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        controlsRow.addView(
            playPauseBtn,
            LayoutParams(playSize, playSize).apply {
                marginStart = Ui.dp(context, 20f)
                marginEnd = Ui.dp(context, 20f)
            },
        )
        controlsRow.addView(nextBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        rightPane.addView(
            controlsRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(context, 18f)
            },
        )

        addView(rightPane, LayoutParams(0, LayoutParams.MATCH_PARENT, 0.52f))
    }

    fun updateClockAndWeather(cal: Calendar, use24Hour: Boolean, weather: Weather.Now?) {
        analogClock.setTime(
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            cal.get(Calendar.SECOND),
        )
        weekdayView.text = weekdayFmt.format(cal.time).uppercase(Locale.getDefault())
        dateView.text = dateFmt.format(cal.time)
        digitalTimeView.text = if (use24Hour) time24Fmt.format(cal.time) else time12Fmt.format(cal.time)
        if (weather != null) {
            weatherView.visibility = View.VISIBLE
            weatherView.text = "${weather.temp}°  ${weather.summary()}"
        } else {
            weatherView.visibility = View.GONE
        }
    }

    fun updateMedia(state: MediaMonitor.State?) {
        if (state == null || state.title.isBlank()) {
            sourceView.text = "NOW PLAYING"
            titleView.text = "No track"
            artistView.text = ""
            playPauseBtn.text = "▶"
            timeProgressView.visibility = View.GONE
            coverArtView.setImageDrawable(null)
            return
        }
        val src = state.source.ifBlank { state.packageName.substringAfterLast('.') }
        sourceView.text = src.uppercase(Locale.getDefault())
        titleView.text = state.title
        artistView.text = state.artist
        playPauseBtn.text = if (state.isPlaying) "⏸" else "▶"
        if (state.durationMs > 0) {
            timeProgressView.visibility = View.VISIBLE
            timeProgressView.text = "${formatMs(state.positionMs)} / ${formatMs(state.durationMs)}"
        } else {
            timeProgressView.visibility = View.GONE
        }
        val bmp = state.art
        if (bmp != null) {
            coverArtView.setImageBitmap(bmp)
        } else {
            coverArtView.setImageDrawable(null)
        }
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", min, sec)
    }

    private class EspAnalogClockView(context: Context) : View(context) {
        private var hour = 0
        private var minute = 0
        private var second = 0

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = Ui.dp(context, 1.5f).toFloat()
            color = 0x33FFFFFF
        }
        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = Ui.dp(context, 2f).toFloat()
            strokeCap = Paint.Cap.ROUND
            color = 0x66FFFFFF
        }
        private val hourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = Ui.dp(context, 5f).toFloat()
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }
        private val minutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = Ui.dp(context, 3.5f).toFloat()
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }
        private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = Ui.dp(context, 2.5f).toFloat()
            strokeCap = Paint.Cap.ROUND
            color = 0xFFB87B64.toInt()
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFB87B64.toInt()
        }
        private val arcRect = RectF()

        fun setTime(h: Int, m: Int, s: Int) {
            if (hour == h && minute == m && second == s) return
            hour = h
            minute = m
            second = s
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = (min(width, height) / 2f) - Ui.dp(context, 12f)
            if (radius <= 0f) return

            // Outer ring
            canvas.drawCircle(cx, cy, radius, ringPaint)

            // 12 hour ticks
            for (i in 0 until 12) {
                val angle = Math.toRadians((i * 30.0) - 90.0)
                val inner = radius - Ui.dp(context, 12f)
                val outer = radius - Ui.dp(context, 4f)
                canvas.drawLine(
                    cx + (inner * cos(angle)).toFloat(),
                    cy + (inner * sin(angle)).toFloat(),
                    cx + (outer * cos(angle)).toFloat(),
                    cy + (outer * sin(angle)).toFloat(),
                    tickPaint,
                )
            }

            // Terracotta seconds arc + dot
            val sweep = (second / 60f) * 360f
            arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawArc(arcRect, -90f, sweep, false, accentPaint)
            val secAngle = Math.toRadians((second * 6.0) - 90.0)
            canvas.drawCircle(
                cx + (radius * cos(secAngle)).toFloat(),
                cy + (radius * sin(secAngle)).toFloat(),
                Ui.dp(context, 4.5f).toFloat(),
                dotPaint,
            )

            // Hour hand
            val hourAngle = Math.toRadians((((hour % 12) + minute / 60.0) * 30.0) - 90.0)
            val hourLen = radius * 0.52f
            canvas.drawLine(
                cx,
                cy,
                cx + (hourLen * cos(hourAngle)).toFloat(),
                cy + (hourLen * sin(hourAngle)).toFloat(),
                hourPaint,
            )

            // Minute hand
            val minAngle = Math.toRadians(((minute + second / 60.0) * 6.0) - 90.0)
            val minLen = radius * 0.76f
            canvas.drawLine(
                cx,
                cy,
                cx + (minLen * cos(minAngle)).toFloat(),
                cy + (minLen * sin(minAngle)).toFloat(),
                minutePaint,
            )

            // Center pivot dot
            canvas.drawCircle(cx, cy, Ui.dp(context, 4f).toFloat(), dotPaint)
        }
    }
}
