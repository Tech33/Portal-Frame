package com.portalhacks.frame

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Color
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ImageSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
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

    internal enum class NightPalette(
        val prefValue: String,
        val dateColor: Int,
        val pillTextColor: Int,
        val pillBgColor: Int,
        val pillStrokeColor: Int,
        val flipPalette: SlideshowController.FlipClockPalette,
    ) {
        DEFAULT(
            prefValue = "default",
            dateColor = 0xFFC7CCD6.toInt(),
            pillTextColor = 0xFFC7CCD6.toInt(),
            pillBgColor = 0x33FFFFFF,
            pillStrokeColor = 0x44FFFFFF,
            flipPalette = SlideshowController.FlipClockPalette(
                digitColor = 0xFFFAFBFC.toInt(),
                ampmColor = 0xFF9AA0AE.toInt(),
                cardTopColor = 0xFF181D24.toInt(),
                cardBottomColor = 0xFF11141A.toInt(),
                cardStrokeColor = 0x2CFFFFFF,
                splitLineColor = 0x3CFFFFFF,
                groupStrokeColor = 0x14FFFFFF,
            ),
        ),
        AMBER(
            prefValue = "amber",
            dateColor = 0xFFB87028.toInt(),
            pillTextColor = 0xFFB87028.toInt(),
            pillBgColor = 0x26FF9F0A,
            pillStrokeColor = 0x44FF9F0A,
            flipPalette = SlideshowController.FlipClockPalette(
                digitColor = 0xFFE08E3A.toInt(),
                ampmColor = 0xFF9E5D20.toInt(),
                cardTopColor = 0xFF1C140B.toInt(),
                cardBottomColor = 0xFF120C06.toInt(),
                cardStrokeColor = 0x2EFF9F0A,
                splitLineColor = 0x3DFF9F0A,
                groupStrokeColor = 0x18FF9F0A,
            ),
        ),
        RED(
            prefValue = "red",
            dateColor = 0xFF99302A.toInt(),
            pillTextColor = 0xFF99302A.toInt(),
            pillBgColor = 0x22FF3B30,
            pillStrokeColor = 0x40FF3B30,
            flipPalette = SlideshowController.FlipClockPalette(
                digitColor = 0xFFC23B32.toInt(),
                ampmColor = 0xFF822722.toInt(),
                cardTopColor = 0xFF1A0B0A.toInt(),
                cardBottomColor = 0xFF110606.toInt(),
                cardStrokeColor = 0x2BFF3B30,
                splitLineColor = 0x38FF3B30,
                groupStrokeColor = 0x16FF3B30,
            ),
        );

        companion object {
            fun fromPref(raw: String?): NightPalette = when (raw?.trim()?.lowercase(Locale.US)) {
                "amber" -> AMBER
                "red" -> RED
                else -> DEFAULT
            }

            /**
             * Resolves the automatic palette for the Portal's local hour:
             * - Day (07:00–17:59) -> [DEFAULT]
             * - Evening (18:00–21:59) -> [AMBER]
             * - Night (22:00–06:59) -> [RED]
             */
            fun forLocalHour(hour24: Int): NightPalette {
                val h = ((hour24 % 24) + 24) % 24
                return when (h) {
                    in 7..17 -> DEFAULT
                    in 18..21 -> AMBER
                    else -> RED
                }
            }

            fun resolveEffective(prefs: SharedPreferences, hour24: Int): NightPalette {
                val auto = prefs.getBoolean(
                    ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE_AUTO,
                    ConfigReceiver.DEFAULT_NIGHT_CLOCK_PALETTE_AUTO,
                )
                return if (auto) {
                    forLocalHour(hour24)
                } else {
                    fromPref(
                        prefs.getString(
                            ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE,
                            ConfigReceiver.DEFAULT_NIGHT_CLOCK_PALETTE,
                        ),
                    )
                }
            }
        }
    }

    internal companion object {
        const val CONTROLS_AUTO_FADE_MS = 6_000L
        const val CONTROLS_FADE_DURATION_MS = 400L
    }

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
    private var batteryReceiverRegistered: Boolean = false
    private var burnInShiftX: Float = 0f

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            updateBatteryFromIntent(intent)
        }
    }
    private var burnInShiftY: Float = 0f
    internal var currentNightPalette: NightPalette = NightPalette.DEFAULT
        private set
    internal var currentDimAlpha: Float = ConfigReceiver.DEFAULT_NIGHT_CLOCK_DIM_ALPHA
        private set
    internal var controlsFaded: Boolean = false
        private set

    var onExitClicked: ((fromNightSchedule: Boolean) -> Unit)? = null
    var onDisableNightClicked: (() -> Unit)? = null

    private val controlsFadeRunnable = Runnable {
        fadeOutControls()
    }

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
        registerBatteryReceiver()
        refreshNightAppearance()
        clockExitRow.bringToFront()

        if (!active) {
            active = true
            visibility = View.VISIBLE
            clockOnlyBox.visibility = View.VISIBLE
            clockOnlyBox.alpha = currentDimAlpha
            revealControls(scheduleFade = true)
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
        unregisterBatteryReceiver()
        handler.removeCallbacks(clockTickRunnable)
        handler.removeCallbacks(burnInShiftRunnable)
        handler.removeCallbacks(controlsFadeRunnable)
        clockExitRow.animate().cancel()
        clockExitRow.alpha = 1f
        controlsFaded = false
        hideEspSplitView(immediate = true)
        clockOnlyNowPlayingPill.visibility = View.GONE
        clockDisableNight.visibility = View.GONE
        visibility = View.GONE
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (active && ev.actionMasked == MotionEvent.ACTION_DOWN) {
            revealControls(scheduleFade = true)
        }
        return super.dispatchTouchEvent(ev)
    }

    internal fun revealControls(scheduleFade: Boolean = true) {
        handler.removeCallbacks(controlsFadeRunnable)
        clockExitRow.animate().cancel()
        clockExitRow.visibility = View.VISIBLE
        clockExitRow.alpha = 1f
        controlsFaded = false
        if (scheduleFade) {
            handler.postDelayed(controlsFadeRunnable, CONTROLS_AUTO_FADE_MS)
        }
    }

    internal fun fadeOutControls(immediate: Boolean = false) {
        handler.removeCallbacks(controlsFadeRunnable)
        if (!active) return
        controlsFaded = true
        clockExitRow.animate().cancel()
        if (immediate) {
            clockExitRow.alpha = 0f
        } else {
            clockExitRow.animate().alpha(0f).setDuration(CONTROLS_FADE_DURATION_MS).start()
        }
    }

    internal fun refreshNightAppearance(hour24: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
        val effective = NightPalette.resolveEffective(prefs, hour24)
        applyNightPalette(effective.prefValue)
        applyDimAlpha(prefs.getFloat(ConfigReceiver.KEY_NIGHT_CLOCK_DIM_ALPHA, ConfigReceiver.DEFAULT_NIGHT_CLOCK_DIM_ALPHA))
    }

    private fun updateBatteryFromIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged > 0
        updateBattery(pct, charging)
    }

    private fun registerBatteryReceiver() {
        if (batteryReceiverRegistered) return
        try {
            val sticky = context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) {
                updateBatteryFromIntent(sticky)
            }
            batteryReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterBatteryReceiver() {
        if (!batteryReceiverRegistered) return
        try {
            context.unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
        }
        batteryReceiverRegistered = false
    }

    internal fun applyNightPalette(paletteName: String?) {
        val palette = NightPalette.fromPref(paletteName)
        currentNightPalette = palette
        bigClock.setPalette(palette.flipPalette)
        bigDate.setTextColor(palette.dateColor)
        clockOnlyNowPlayingPill.setTextColor(palette.pillTextColor)
        clockOnlyNowPlayingPill.background = Ui.roundRect(palette.pillBgColor, Ui.dp(context, 20f)).apply {
            setStroke(Ui.dp(context, 1f), palette.pillStrokeColor)
        }
    }

    internal fun applyDimAlpha(alpha: Float) {
        val clamped = alpha.coerceIn(0.2f, 1.0f)
        currentDimAlpha = clamped
        if (active && !espSplitActive) {
            clockOnlyBox.alpha = clamped
        }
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
        refreshNightAppearance(c.get(Calendar.HOUR_OF_DAY))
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
                clockOnlyBox.alpha = currentDimAlpha
            }
        } else {
            espSplitView.animate().alpha(0f).setDuration(350L).withEndAction {
                if (!espSplitActive) espSplitView.visibility = View.GONE
            }.start()
            if (active) {
                clockOnlyBox.visibility = View.VISIBLE
                clockOnlyBox.alpha = 0f
                clockOnlyBox.animate().alpha(currentDimAlpha).setDuration(350L).start()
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
