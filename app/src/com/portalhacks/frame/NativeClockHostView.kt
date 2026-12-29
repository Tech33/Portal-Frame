package com.portalhacks.frame

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ImageSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Full-screen opaque black peer container for the native clock-only mode
 * ([FlipClockView] + [EspSplitClockView] + top-right exit/disable-night controls).
 *
 * Mounted as a peer of `slideshowContainer`, `flipWebView`, and `haContainer` inside
 * [SlideshowComposeActivity]'s root [FrameLayout] so photo views are completely `View.GONE`
 * when clock-only mode is active.
 */
class NativeClockHostView(context: Context) : FrameLayout(context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())

    private val bigClock: SlideshowController.FlipClockView =
        SlideshowController.FlipClockView(context, Ui.clockFace(context), Ui.medium(context))
    private val bigDate: TextView
    private val clockOnlyNowPlayingPill: TextView
    private val clockOnlyBox: LinearLayout
    private val espSplitView = EspSplitClockView(context)
    private val clockExitRow: LinearLayout
    private val clockDisableNight: TextView
    private val clockExit: TextView

    private val bigDateFmt = SimpleDateFormat("EEE, d MMM", Locale.getDefault())
    private var bigTimeFmt: DateFormat = android.text.format.DateFormat.getTimeFormat(context)
    private var use24Hour: Boolean = android.text.format.DateFormat.is24HourFormat(context)

    private var active = false
    private var fromNightSchedule = false
    private var espSplitActive = false
    private var currentWeather: Weather.Now? = null
    private var lastMediaState: MediaMonitor.State? = null
    private var batteryLevel: Int = -1
    private var batteryIsCharging: Boolean = false
    private var burnInShiftX: Float = 0f
    private var burnInShiftY: Float = 0f

    var onExitClicked: ((fromNightSchedule: Boolean) -> Unit)? = null
    var onDisableNightClicked: (() -> Unit)? = null

    private val espAutoReturnRunnable = Runnable {
        if (active && espSplitActive) {
            hideEspSplitView(immediate = false)
        }
    }

    private val espTickRunnable = object : Runnable {
        override fun run() {
            if (active && espSplitActive) {
                espSplitView.updateClockAndWeather(Calendar.getInstance(), use24Hour, currentWeather)
                handler.postDelayed(this, 1000L)
            }
        }
    }

    private val clockTickRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            updateClockNow()
            val nowMs = System.currentTimeMillis()
            val delayMs = 60_000L - (nowMs % 60_000L) + 50L
            handler.postDelayed(this, delayMs)
        }
    }

    private val burnInShiftRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            val maxShift = Ui.dp(context, 4f).toFloat()
            val nowMin = System.currentTimeMillis() / 900_000L
            val phase = (nowMin % 4).toInt()
            burnInShiftX = when (phase) {
                0 -> -maxShift
                1 -> maxShift
                2 -> maxShift
                else -> -maxShift
            }
            burnInShiftY = when (phase) {
                0 -> -maxShift
                1 -> -maxShift
                2 -> maxShift
                else -> maxShift
            }
            applyClockOnlyTransformNow()
            handler.postDelayed(this, 900_000L)
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        visibility = View.GONE
        // Consume taps on empty space so nothing ever leaks through.
        isClickable = true
        isFocusable = true

        bigDate = TextView(context).apply {
            setTextColor(0xFFC7CCD6.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            gravity = Gravity.CENTER_HORIZONTAL
            setShadowLayer(8f, 0f, 1f, Color.BLACK)
            setSingleLine(true)
        }

        clockOnlyNowPlayingPill = TextView(context).apply {
            setTextColor(0xFFC7CCD6.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = Ui.dp(context, 560f)
            background = Ui.roundRect(0x33FFFFFF, Ui.dp(context, 20f)).apply {
                setStroke(Ui.dp(context, 1f), 0x44FFFFFF)
            }
            setPadding(Ui.dp(context, 20f), Ui.dp(context, 10f), Ui.dp(context, 20f), Ui.dp(context, 10f))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { showEspSplitView() }
        }

        clockOnlyBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            addView(
                bigClock,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                bigDate,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = Ui.dp(context, 14f)
                },
            )
            addView(
                clockOnlyNowPlayingPill,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = Ui.dp(context, 18f)
                },
            )
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
        }

        clockDisableNight = TextView(context).apply {
            text = "☾ Disable Night Clock"
            setTextColor(0xFFC7CCD6.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            background = Ui.roundRect(0x55000000, Ui.dp(context, 22f)).apply {
                setStroke(Ui.dp(context, 1f), 0x44FFFFFF)
            }
            setPadding(Ui.dp(context, 20f), Ui.dp(context, 12f), Ui.dp(context, 20f), Ui.dp(context, 12f))
            visibility = View.GONE
            clipToOutline = true
            isClickable = true
            isFocusable = true
            contentDescription = "Disable night clock. Tap to cycle duration from 1 to 24 hours."
            setOnClickListener {
                onDisableNightClicked?.invoke()
            }
        }

        clockExit = TextView(context).apply {
            text = "✕ Back to Slideshow"
            setTextColor(0xFFFF453A.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            background = Ui.roundRect(0x33FF453A, Ui.dp(context, 22f)).apply {
                setStroke(Ui.dp(context, 1f), 0x88FF453A.toInt())
            }
            setPadding(Ui.dp(context, 24f), Ui.dp(context, 12f), Ui.dp(context, 24f), Ui.dp(context, 12f))
            clipToOutline = true
            isClickable = true
            isFocusable = true
            setOnClickListener {
                onExitClicked?.invoke(fromNightSchedule)
            }
        }

        clockExitRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = Ui.dp(context, 50f).toFloat()
            addView(
                clockDisableNight,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = Ui.dp(context, 16f)
                },
            )
            addView(
                clockExit,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = Ui.dp(context, 24f)
                marginEnd = Ui.dp(context, 24f)
            }
        }

        addView(clockOnlyBox)
        addView(espSplitView)
        addView(clockExitRow)
    }

    internal fun show(
        fromNightSchedule: Boolean,
        weather: Weather.Now? = currentWeather,
        mediaState: MediaMonitor.State? = lastMediaState,
    ) {
        this.fromNightSchedule = fromNightSchedule
        this.currentWeather = weather
        if (mediaState != null) {
            this.lastMediaState = mediaState
        }
        updateDisableNightState()
        clockExitRow.visibility = View.VISIBLE
        clockExitRow.bringToFront()

        if (!active) {
            active = true
            visibility = View.VISIBLE
            clockOnlyBox.visibility = View.VISIBLE
            clockOnlyBox.alpha = 1f
            applyClockOnlyTransform()
            updateClockNow()
            updateClockOnlyNowPlayingPill(this.lastMediaState ?: MediaMonitor.currentState)
            handler.removeCallbacks(clockTickRunnable)
            handler.post(clockTickRunnable)
            handler.removeCallbacks(burnInShiftRunnable)
            handler.postDelayed(burnInShiftRunnable, 900_000L)
        } else {
            updateClockNow()
            updateClockOnlyNowPlayingPill(this.lastMediaState ?: MediaMonitor.currentState)
        }
    }

    fun hide() {
        active = false
        fromNightSchedule = false
        handler.removeCallbacks(clockTickRunnable)
        handler.removeCallbacks(burnInShiftRunnable)
        hideEspSplitView(immediate = true)
        clockOnlyNowPlayingPill.visibility = View.GONE
        clockDisableNight.visibility = View.GONE
        visibility = View.GONE
    }

    fun isActive(): Boolean = active

    internal fun updateWeather(weather: Weather.Now?) {
        currentWeather = weather
        if (active) {
            updateClockNow()
            if (espSplitActive) {
                espSplitView.updateClockAndWeather(Calendar.getInstance(), use24Hour, currentWeather)
            }
        }
    }

    fun updateBattery(level: Int, isCharging: Boolean) {
        batteryLevel = level
        batteryIsCharging = isCharging
        if (active) {
            updateClockNow()
        }
    }

    fun updateMedia(state: MediaMonitor.State?) {
        lastMediaState = state
        if (!active) return
        updateClockOnlyNowPlayingPill(state)
        if (espSplitActive) {
            espSplitView.updateMedia(state)
            scheduleEspAutoReturnIfStopped(state)
        }
    }

    fun refreshTimeFormat() {
        use24Hour = android.text.format.DateFormat.is24HourFormat(context)
        bigTimeFmt = android.text.format.DateFormat.getTimeFormat(context)
        if (active) {
            updateClockNow()
        }
    }

    fun applyClockOnlyTransform() {
        clockOnlyBox.post { applyClockOnlyTransformNow() }
    }

    private fun applyClockOnlyTransformNow() {
        val dx = prefs.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_DX, ConfigReceiver.DEFAULT_CLOCK_ONLY_DX)
        val dy = prefs.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_DY, ConfigReceiver.DEFAULT_CLOCK_ONLY_DY)
        val scale = prefs.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_SCALE, ConfigReceiver.DEFAULT_CLOCK_ONLY_SCALE)
        val w = if (width > 0) width.toFloat() else 1280f
        val h = if (height > 0) height.toFloat() else 800f
        clockOnlyBox.translationX = dx * w + burnInShiftX
        clockOnlyBox.translationY = dy * h + burnInShiftY
        clockOnlyBox.scaleX = scale
        clockOnlyBox.scaleY = scale
    }

    internal fun updateDisableNightState(nowMs: Long = System.currentTimeMillis()) {
        val suppressed = ConfigReceiver.isNightClockSuppressed(prefs, nowMs)
        if (suppressed) {
            val untilMs = prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L)
            val remaining = ConfigReceiver.formatNightClockSuppressionRemaining(untilMs, nowMs) ?: "24h left"
            clockDisableNight.text = "☾ Night Clock off · $remaining"
            clockDisableNight.setTextColor(0xFFFFD60A.toInt())
            clockDisableNight.background = Ui.roundRect(0x44FF9F0A, Ui.dp(context, 22f)).apply {
                setStroke(Ui.dp(context, 1f), 0xAAFF9F0A.toInt())
            }
            clockDisableNight.contentDescription = "Night clock off, $remaining. Tap to cycle duration or re-enable."
            clockDisableNight.visibility = View.VISIBLE
        } else {
            clockDisableNight.text = "☾ Disable Night Clock"
            clockDisableNight.setTextColor(0xFFC7CCD6.toInt())
            clockDisableNight.background = Ui.roundRect(0x55000000, Ui.dp(context, 22f)).apply {
                setStroke(Ui.dp(context, 1f), 0x44FFFFFF)
            }
            clockDisableNight.contentDescription = "Disable night clock. Tap to cycle duration from 1 to 24 hours."
            val nightClockEnabled = prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, ConfigReceiver.DEFAULT_NIGHT_CLOCK)
            clockDisableNight.visibility = if (fromNightSchedule || nightClockEnabled) View.VISIBLE else View.GONE
        }
    }

    private fun updateClockNow() {
        val c = Calendar.getInstance()
        bigClock.setTime(
            c.get(Calendar.HOUR_OF_DAY),
            c.get(Calendar.MINUTE),
            use24Hour,
        )
        bigDate.text = buildBigDateLine(c, currentWeather)
        updateDisableNightState(c.timeInMillis)
    }

    private fun buildBigDateLine(c: Calendar, w: Weather.Now?): SpannableStringBuilder {
        val date = bigDateFmt.format(c.time)
        val sb = SpannableStringBuilder()
        val showBattery = prefs.getBoolean(ConfigReceiver.KEY_BATTERY, ConfigReceiver.DEFAULT_BATTERY)
        if (showBattery && batteryLevel >= 0) {
            val batDrawable = BatteryPillDrawable(batteryLevel, batteryIsCharging)
            val dpW = Ui.dp(context, 22f)
            val dpH = Ui.dp(context, 11f)
            batDrawable.setBounds(0, 0, dpW, dpH)
            sb.append(" ")
            sb.setSpan(ImageSpan(batDrawable, ImageSpan.ALIGN_CENTER), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (batteryIsCharging) {
                sb.append(" ⚡$batteryLevel% | ")
            } else {
                sb.append(" $batteryLevel% | ")
            }
        }
        sb.append(date)
        if (w != null) {
            sb.append("  ${w.temp}°  ${w.summary()}")
        }
        return sb
    }

    internal fun showEspSplitView() {
        if (!active || espSplitActive) return
        espSplitActive = true
        val state = lastMediaState ?: MediaMonitor.currentState
        espSplitView.updateClockAndWeather(Calendar.getInstance(), use24Hour, currentWeather)
        espSplitView.updateMedia(state)
        espSplitView.visibility = View.VISIBLE
        espSplitView.alpha = 0f
        espSplitView.animate().alpha(1f).setDuration(350L).start()
        clockOnlyBox.animate().alpha(0f).setDuration(350L).withEndAction {
            if (espSplitActive) clockOnlyBox.visibility = View.GONE
        }.start()
        clockExitRow.bringToFront()
        handler.removeCallbacks(espTickRunnable)
        handler.post(espTickRunnable)
        scheduleEspAutoReturnIfStopped(state)
    }

    internal fun hideEspSplitView(immediate: Boolean) {
        handler.removeCallbacks(espAutoReturnRunnable)
        handler.removeCallbacks(espTickRunnable)
        if (!espSplitActive && espSplitView.visibility != View.VISIBLE) return
        espSplitActive = false
        if (immediate) {
            espSplitView.animate().cancel()
            clockOnlyBox.animate().cancel()
            espSplitView.alpha = 0f
            espSplitView.visibility = View.GONE
            if (active) {
                clockOnlyBox.visibility = View.VISIBLE
                clockOnlyBox.alpha = 1f
            }
        } else {
            espSplitView.animate().alpha(0f).setDuration(350L).withEndAction {
                if (!espSplitActive) espSplitView.visibility = View.GONE
            }.start()
            if (active) {
                clockOnlyBox.visibility = View.VISIBLE
                clockOnlyBox.alpha = 0f
                clockOnlyBox.animate().alpha(1f).setDuration(350L).start()
            }
        }
    }

    internal fun updateClockOnlyNowPlayingPill(state: MediaMonitor.State?) {
        if (!active || state == null || !state.isPlaying || state.title.isBlank()) {
            clockOnlyNowPlayingPill.visibility = View.GONE
            return
        }
        val label = if (state.artist.isNotBlank()) {
            "♫  ${state.title} — ${state.artist}"
        } else {
            "♫  ${state.title}"
        }
        clockOnlyNowPlayingPill.text = label
        clockOnlyNowPlayingPill.visibility = View.VISIBLE
    }

    internal fun scheduleEspAutoReturnIfStopped(state: MediaMonitor.State?) {
        handler.removeCallbacks(espAutoReturnRunnable)
        if (active && espSplitActive && (state == null || !state.isPlaying)) {
            handler.postDelayed(espAutoReturnRunnable, 60_000L)
        }
    }
}
