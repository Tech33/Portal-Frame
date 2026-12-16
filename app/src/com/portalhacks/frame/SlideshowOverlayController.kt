package com.portalhacks.frame

import android.content.Context
import android.view.View
import android.widget.TextView

/**
 * Isolates the clock, battery, weather, night-clock dimming, and custom message
 * banner state from the ImageView crossfade / Ken Burns engine in [SlideshowController].
 */
class SlideshowOverlayController(
    private val context: Context,
) {
    enum class DisplayMode { PHOTOS, WALLPAPER, CLOCK_ONLY, SLEEP }

    var displayMode: DisplayMode = DisplayMode.PHOTOS
        private set

    var manualClockOverrideAtMs: Long = 0L
        private set

    var clockOnly: Boolean = false
        private set

    fun setClockOnlyMode(enabled: Boolean, manual: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        clockOnly = enabled
        displayMode = if (enabled) DisplayMode.CLOCK_ONLY else DisplayMode.PHOTOS
        manualClockOverrideAtMs = if (enabled && manual) nowMs else 0L
    }

    fun setWallpaperMode(enabled: Boolean, manual: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        clockOnly = false
        displayMode = if (enabled) DisplayMode.WALLPAPER else DisplayMode.PHOTOS
        manualClockOverrideAtMs = if (enabled && manual) nowMs else 0L
    }

    fun shouldAutoRecoverToPhotos(nowHour: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        if ((displayMode != DisplayMode.CLOCK_ONLY && displayMode != DisplayMode.WALLPAPER) || manualClockOverrideAtMs <= 0L) return false
        return nowHour == 7 && (nowMs - manualClockOverrideAtMs) > 3_600_000L
    }

    private var lastScheduleBoundaryKey: String? = null
    private var manualOverrideBoundaryKey: String? = null

    fun markManualOverride(cal: java.util.Calendar = java.util.Calendar.getInstance(), startMin: Int = 540, endMin: Int = 1050) {
        manualOverrideBoundaryKey = quietHoursBoundaryKey(cal, startMin, endMin)
    }

    fun clearManualOverride() {
        manualOverrideBoundaryKey = null
    }

    /**
     * Evaluates Workday Quiet Hours (Mon-Fri by default). Returns the target [DisplayMode]
     * if a schedule boundary was just crossed and no manual override is active for this window.
     */
    fun evaluateQuietHours(
        enabled: Boolean,
        cal: java.util.Calendar = java.util.Calendar.getInstance(),
        startMin: Int = ConfigReceiver.DEFAULT_QUIET_HOURS_START_MIN,
        endMin: Int = ConfigReceiver.DEFAULT_QUIET_HOURS_END_MIN,
        targetModeStr: String = ConfigReceiver.DEFAULT_QUIET_HOURS_MODE,
    ): DisplayMode? {
        if (!enabled) return null
        val key = quietHoursBoundaryKey(cal, startMin, endMin)
        if (key == manualOverrideBoundaryKey) return null
        if (key == lastScheduleBoundaryKey) return null
        lastScheduleBoundaryKey = key
        manualOverrideBoundaryKey = null
        return if (isInQuietHours(cal, startMin, endMin)) {
            if (targetModeStr == "sleep") DisplayMode.SLEEP else DisplayMode.CLOCK_ONLY
        } else {
            DisplayMode.PHOTOS
        }
    }

    companion object {
        @JvmStatic
        fun isInQuietHours(
            cal: java.util.Calendar,
            startMin: Int = 9 * 60,
            endMin: Int = 17 * 60 + 30,
        ): Boolean {
            val dow = cal.get(java.util.Calendar.DAY_OF_WEEK)
            val isWeekday = dow in java.util.Calendar.MONDAY..java.util.Calendar.FRIDAY
            if (!isWeekday) return false
            val mins = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
            return mins in startMin until endMin
        }

        @JvmStatic
        fun quietHoursBoundaryKey(cal: java.util.Calendar, startMin: Int, endMin: Int): String {
            val y = cal.get(java.util.Calendar.YEAR)
            val doy = cal.get(java.util.Calendar.DAY_OF_YEAR)
            val active = isInQuietHours(cal, startMin, endMin)
            return "$y-$doy-${if (active) "quiet" else "active"}"
        }

        @JvmStatic
        fun formatDualTimezone(nowMs: Long = System.currentTimeMillis()): String {
            val dublinFmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("Europe/Dublin")
            }
            val indiaFmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("Asia/Kolkata")
            }
            val d = java.util.Date(nowMs)
            return "Dublin ${dublinFmt.format(d)}  •  India ${indiaFmt.format(d)}"
        }
    }

    fun applyNightDimming(targetView: View?, isNight: Boolean, dimAlpha: Float = 0.35f) {
        targetView?.alpha = if (isNight) dimAlpha else 1f
    }

    fun updateMessageBanner(bannerView: TextView?, message: String?) {
        if (bannerView == null) return
        val trimmed = message?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            bannerView.visibility = View.GONE
            bannerView.text = ""
        } else {
            bannerView.text = trimmed
            bannerView.visibility = View.VISIBLE
        }
    }
}
