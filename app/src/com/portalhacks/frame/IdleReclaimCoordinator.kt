package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/**
 * Coordinates call-safe idle auto-reclaim back to [SlideshowComposeActivity]
 * after a 2-finger Flush & Yield or launcher idle period.
 */
object IdleReclaimCoordinator {
    private const val TAG = "IdleReclaimCoordinator"
    const val DEFAULT_YIELD_WINDOW_MS = 90_000L
    const val DEFAULT_IDLE_THRESHOLD_MS = ConfigReceiver.DEFAULT_POST_CALL_IDLE_RESET_MS
    const val DEFAULT_FOREGROUND_APP_IDLE_TIMEOUT_MS = ConfigReceiver.DEFAULT_FOREGROUND_APP_IDLE_TIMEOUT_MS
    const val POST_CALL_IDLE_NEVER_MS = ConfigReceiver.POST_CALL_IDLE_NEVER_MS
    const val MIN_RECLAIM_INTERVAL_MS = 5_000L
    const val LAUNCHER_PACKAGE = "com.facebook.alohaapps.launcher"
    private val LAUNCHER_PACKAGES = setOf(
        LAUNCHER_PACKAGE,
        "com.facebook.aloha.launcher",
    )
    private const val WAKE_LOCK_TIMEOUT_MS = 3_000L

    /** Ordered discrete stops for the Settings post-call idle delay slider. */
    val POST_CALL_IDLE_PRESETS_MS: List<Long> = listOf(
        45_000L,
        60_000L,
        120_000L,
        180_000L,
        240_000L,
        300_000L,
        POST_CALL_IDLE_NEVER_MS,
    )

    @JvmStatic
    fun normalizePostCallIdleDelayMs(rawMs: Long): Long =
        if (rawMs in POST_CALL_IDLE_PRESETS_MS) rawMs else DEFAULT_IDLE_THRESHOLD_MS

    @JvmStatic
    fun formatPostCallIdleDelay(delayMs: Long): String = when (normalizePostCallIdleDelayMs(delayMs)) {
        45_000L -> "45s"
        60_000L -> "1 min"
        120_000L -> "2 min"
        180_000L -> "3 min"
        240_000L -> "4 min"
        300_000L -> "5 min"
        POST_CALL_IDLE_NEVER_MS -> "Never"
        else -> "2 min"
    }

    @JvmStatic
    fun postCallIdleDelayToStepIndex(delayMs: Long): Int {
        val normalized = normalizePostCallIdleDelayMs(delayMs)
        return POST_CALL_IDLE_PRESETS_MS.indexOf(normalized).coerceAtLeast(0)
    }

    @JvmStatic
    fun stepIndexToPostCallIdleDelay(index: Int): Long =
        POST_CALL_IDLE_PRESETS_MS[index.coerceIn(0, POST_CALL_IDLE_PRESETS_MS.lastIndex)]

    @JvmStatic
    fun readPostCallIdleDelayMs(context: Context): Long {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val raw = try {
            prefs.getLong(ConfigReceiver.KEY_POST_CALL_IDLE_RESET_MS, DEFAULT_IDLE_THRESHOLD_MS)
        } catch (_: ClassCastException) {
            DEFAULT_IDLE_THRESHOLD_MS
        }
        return normalizePostCallIdleDelayMs(raw)
    }

    @JvmStatic
    fun writePostCallIdleDelayMs(context: Context, delayMs: Long): Long {
        val normalized = normalizePostCallIdleDelayMs(delayMs)
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putLong(ConfigReceiver.KEY_POST_CALL_IDLE_RESET_MS, normalized).apply()
        if (normalized == POST_CALL_IDLE_NEVER_MS) {
            cancelPendingIdleReset()
        }
        return normalized
    }

    /** Ordered discrete stops for the Settings foreground-app idle timeout slider. */
    val FOREGROUND_APP_IDLE_PRESETS_MS: List<Long> = listOf(
        120_000L,
        300_000L,
        600_000L,
        900_000L,
        POST_CALL_IDLE_NEVER_MS,
    )

    @JvmStatic
    fun normalizeForegroundAppIdleTimeoutMs(rawMs: Long): Long = when {
        rawMs < 0L -> POST_CALL_IDLE_NEVER_MS
        rawMs in FOREGROUND_APP_IDLE_PRESETS_MS -> rawMs
        else -> DEFAULT_FOREGROUND_APP_IDLE_TIMEOUT_MS
    }

    @JvmStatic
    fun formatForegroundAppIdleTimeout(timeoutMs: Long): String = when (normalizeForegroundAppIdleTimeoutMs(timeoutMs)) {
        120_000L -> "2 min"
        300_000L -> "5 min"
        600_000L -> "10 min"
        900_000L -> "15 min"
        POST_CALL_IDLE_NEVER_MS -> "Never"
        else -> "5 min"
    }

    @JvmStatic
    fun foregroundAppIdleTimeoutToStepIndex(timeoutMs: Long): Int {
        val normalized = normalizeForegroundAppIdleTimeoutMs(timeoutMs)
        return FOREGROUND_APP_IDLE_PRESETS_MS.indexOf(normalized).coerceAtLeast(0)
    }

    @JvmStatic
    fun stepIndexToForegroundAppIdleTimeout(index: Int): Long =
        FOREGROUND_APP_IDLE_PRESETS_MS[index.coerceIn(0, FOREGROUND_APP_IDLE_PRESETS_MS.lastIndex)]

    @JvmStatic
    fun readForegroundAppIdleTimeoutMs(context: Context): Long {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val raw = try {
            prefs.getLong(
                ConfigReceiver.KEY_FOREGROUND_APP_IDLE_TIMEOUT_MS,
                DEFAULT_FOREGROUND_APP_IDLE_TIMEOUT_MS,
            )
        } catch (_: ClassCastException) {
            DEFAULT_FOREGROUND_APP_IDLE_TIMEOUT_MS
        }
        return if (raw < 0L) POST_CALL_IDLE_NEVER_MS else raw
    }

    @JvmStatic
    fun writeForegroundAppIdleTimeoutMs(context: Context, timeoutMs: Long): Long {
        val normalized = if (timeoutMs < 0L) POST_CALL_IDLE_NEVER_MS else timeoutMs
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putLong(ConfigReceiver.KEY_FOREGROUND_APP_IDLE_TIMEOUT_MS, normalized).apply()
        return normalized
    }

    @JvmStatic
    fun cancelPendingIdleReset() {
        lastSlideshowPausedMs = 0L
    }

    private val IGNORED_TRANSITION_PACKAGES = setOf(
        "com.android.systemui",
        "android",
    )

    private val CALL_PACKAGES = setOf(
        "com.whatsapp",
        "com.facebook.orca",
        "com.facebook.aloha.calling",
        "com.facebook.aloha.app.messenger",
        "com.facebook.aloha.app.whatsapp",
        "com.facebook.alohaapps.contacts",
    )

    @Volatile
    var onCallYieldRequested: (() -> Unit)? = null

    @Volatile
    var yieldUntilMs: Long = 0L
        private set

    @Volatile
    var lastReclaimAttemptMs: Long = 0L
        private set

    @Volatile
    var isSlideshowResumed: Boolean = false

    @Volatile
    var isSettingsResumed: Boolean = false

    @Volatile
    var isCallingRestartActive: Boolean = false

    @Volatile
    var lastSlideshowPausedMs: Long = 0L
        private set

    @Volatile
    var wasCallActive: Boolean = false
        private set

    @Volatile
    var lastForegroundPackage: String? = null
        private set

    @Volatile
    var lastUserInteractionMs: Long = 0L
        private set

    @JvmStatic
    fun onSlideshowResumed() {
        isSlideshowResumed = true
        lastSlideshowPausedMs = 0L
        lastUserInteractionMs = 0L
        wasCallActive = false
        lastForegroundPackage = null
    }

    @JvmStatic
    fun onSlideshowPaused(nowMs: Long = System.currentTimeMillis()) {
        isSlideshowResumed = false
        if (lastSlideshowPausedMs <= 0L) {
            lastSlideshowPausedMs = nowMs
        }
    }

    @JvmStatic
    fun onSettingsResumed() {
        isSettingsResumed = true
    }

    @JvmStatic
    fun onSettingsPaused() {
        isSettingsResumed = false
    }

    @JvmStatic
    fun launcherIdleMs(nowMs: Long = System.currentTimeMillis()): Long {
        if (isSlideshowResumed || lastSlideshowPausedMs <= 0L) return 0L
        return (nowMs - lastSlideshowPausedMs).coerceAtLeast(0L)
    }

    @JvmStatic
    fun setYieldWindow(nowMs: Long = System.currentTimeMillis(), durationMs: Long = DEFAULT_YIELD_WINDOW_MS) {
        yieldUntilMs = nowMs + durationMs
    }

    @JvmStatic
    fun clearYieldWindow() {
        yieldUntilMs = 0L
    }

    @JvmStatic
    fun requestCallYield() {
        onCallYieldRequested?.invoke()
    }

    @JvmStatic
    fun resetIdleTimer(nowMs: Long = System.currentTimeMillis()) {
        if (!isSlideshowResumed) {
            lastSlideshowPausedMs = nowMs
        }
    }

    /**
     * Tracks active-call transitions observed by the watchdog.
     * When a call transitions from active (`true`) to inactive (`false`), resets the
     * idle timer baseline to [nowMs] so the slideshow waits a full 45s after hangup.
     */
    @JvmStatic
    fun onCallStateObserved(
        audioMode: Int,
        foregroundPackage: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val callNow = isCallActive(audioMode, foregroundPackage)
        if (callNow) {
            wasCallActive = true
        } else if (wasCallActive) {
            wasCallActive = false
            resetIdleTimer(nowMs)
            Log.i(TAG, "Call/calling app exited; reset post-call idle timer (nowMs=$nowMs)")
            DiagLogger.log("CallState", "call_ended", "fg=${foregroundPackage ?: "unknown"} audioMode=$audioMode")
        }
        return callNow
    }

    @JvmStatic
    fun onUserInteraction(
        packageName: String?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val pkg = packageName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        if (PortalAccessibilityService.isFramePackage(pkg) || pkg in IGNORED_TRANSITION_PACKAGES) {
            return
        }
        lastUserInteractionMs = nowMs
    }

    @JvmStatic
    fun isForegroundAppActive(foregroundPackage: String?): Boolean {
        val pkg = foregroundPackage?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        if (pkg in LAUNCHER_PACKAGES) return false
        if (PortalAccessibilityService.isFramePackage(pkg)) return false
        if (pkg in IGNORED_TRANSITION_PACKAGES) return false
        return true
    }

    @JvmStatic
    fun isExternalMediaPlaying(
        isMusicActive: Boolean,
        isAirPlayActive: Boolean,
        isSendspinActive: Boolean,
    ): Boolean = isMusicActive && !isAirPlayActive && !isSendspinActive

    @JvmStatic
    fun isOtherAppPlayingAudio(context: Context): Boolean {
        val isMusicActive = try {
            (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.isMusicActive == true
        } catch (_: Exception) {
            false
        }
        val isAirPlayActive = AirPlayManager.isPlaying || AirPlayManager.isConnected
        val isSendspinActive = SendspinManager.isActivelyPlaying
        return isExternalMediaPlaying(
            isMusicActive = isMusicActive,
            isAirPlayActive = isAirPlayActive,
            isSendspinActive = isSendspinActive,
        )
    }

    /**
     * Tracks `TYPE_WINDOW_STATE_CHANGED` transitions from [PortalAccessibilityService].
     * Resets the idle timer baseline only when transitioning out of a call or non-Frame
     * foreground app back to the launcher — never on repeated launcher events or
     * transient system overlays.
     */
    @JvmStatic
    fun onForegroundWindowChanged(
        packageName: String?,
        audioMode: Int,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val pkg = packageName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        if (PortalAccessibilityService.isFramePackage(pkg) || pkg in IGNORED_TRANSITION_PACKAGES) {
            return
        }
        val callNow = isCallActive(audioMode, pkg)
        if (callNow) {
            wasCallActive = true
            lastForegroundPackage = pkg
            lastUserInteractionMs = nowMs
            return
        }
        if (pkg == LAUNCHER_PACKAGE) {
            val prev = lastForegroundPackage
            val exitedCallOrApp = wasCallActive || (prev != null && prev != LAUNCHER_PACKAGE)
            wasCallActive = false
            lastForegroundPackage = LAUNCHER_PACKAGE
            if (exitedCallOrApp) {
                resetIdleTimer(nowMs)
                Log.i(TAG, "Returned to launcher from ${prev ?: "active call"}; reset post-call idle timer (nowMs=$nowMs)")
            }
            return
        }
        if (wasCallActive) {
            wasCallActive = false
            resetIdleTimer(nowMs)
            Log.i(TAG, "Exited active call to $pkg; reset post-call idle timer (nowMs=$nowMs)")
        }
        if (lastForegroundPackage != pkg) {
            lastUserInteractionMs = nowMs
        }
        lastForegroundPackage = pkg
    }

    @JvmStatic
    fun resetReclaimState() {
        yieldUntilMs = 0L
        lastReclaimAttemptMs = 0L
        isSlideshowResumed = false
        isSettingsResumed = false
        isCallingRestartActive = false
        lastSlideshowPausedMs = 0L
        lastUserInteractionMs = 0L
        wasCallActive = false
        lastForegroundPackage = null
        onCallYieldRequested = null
    }

    @JvmStatic
    fun isCallActive(audioMode: Int, foregroundPackage: String?): Boolean {
        if (audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE
        ) {
            return true
        }
        val pkg = foregroundPackage?.trim()?.lowercase() ?: return false
        return pkg in CALL_PACKAGES ||
            pkg.contains("whatsapp") ||
            pkg.contains("calling") ||
            pkg.contains("messenger")
    }

    @JvmStatic
    fun shouldAutoReclaim(
        nowMs: Long,
        launcherIdleMs: Long,
        audioMode: Int,
        foregroundPackage: String?,
        idleThresholdMs: Long = DEFAULT_IDLE_THRESHOLD_MS,
        isInteractive: Boolean = true,
        isScreenAsleep: Boolean = false,
        isNightClockActive: Boolean = false,
        foregroundAppIdleTimeoutMs: Long = DEFAULT_FOREGROUND_APP_IDLE_TIMEOUT_MS,
        isExternalAudioPlaying: Boolean = false,
        lastUserInteractionMs: Long = this.lastUserInteractionMs,
    ): Boolean {
        if (idleThresholdMs < 0L) return false
        if (!isInteractive) return false
        if (isScreenAsleep) return false
        if (isNightClockActive) return false
        if (nowMs < yieldUntilMs) return false
        if (isSlideshowResumed) return false
        if (isSettingsResumed) return false
        if (isCallingRestartActive) return false
        if (lastReclaimAttemptMs > 0L && (nowMs - lastReclaimAttemptMs) < MIN_RECLAIM_INTERVAL_MS) return false
        if (isCallActive(audioMode, foregroundPackage)) return false
        if (isExternalAudioPlaying) return false
        if (isForegroundAppActive(foregroundPackage)) {
            if (foregroundAppIdleTimeoutMs < 0L) return false
            val lastActivityMs = maxOf(lastUserInteractionMs, lastSlideshowPausedMs)
            val appIdleMs = if (lastActivityMs > 0L) (nowMs - lastActivityMs).coerceAtLeast(0L) else launcherIdleMs
            if (appIdleMs < foregroundAppIdleTimeoutMs) return false
            return launcherIdleMs >= foregroundAppIdleTimeoutMs
        }
        return launcherIdleMs >= idleThresholdMs
    }

    @JvmStatic
    fun buildReclaimIntent(context: Context): Intent =
        Intent(context, SlideshowComposeActivity::class.java).apply {
            action = ConfigReceiver.ACTION_WAKE
            putExtra("action", "wake")
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }

    /**
     * Launches [SlideshowComposeActivity] directly into the full-page now-playing /
     * cover-art view (e.g. when an AirPlay stream transitions idle -> playing).
     * Strictly yields to active voice calls or call packages.
     */
    @JvmStatic
    @JvmOverloads
    fun launchFullNowPlaying(
        context: Context,
        source: String = "AirPlay",
        audioModeOverride: Int? = null,
        foregroundPackageOverride: String? = null,
    ): Boolean {
        val audioMode = audioModeOverride ?: try {
            (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
                ?: AudioManager.MODE_NORMAL
        } catch (_: Exception) {
            AudioManager.MODE_NORMAL
        }
        val foregroundPackage = foregroundPackageOverride ?: try {
            PortalAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
        } catch (_: Exception) {
            null
        }
        if (isCallActive(audioMode, foregroundPackage)) {
            Log.i(TAG, "launchFullNowPlaying($source) blocked: call active (audioMode=$audioMode, fg=${foregroundPackage ?: "unknown"})")
            DiagLogger.log("CallState", "now_playing_blocked_call", "src=$source audioMode=$audioMode fg=${foregroundPackage ?: "unknown"}")
            return false
        }
        acquireBriefWakeLock(context)
        val intent = buildReclaimIntent(context).apply {
            putExtra(ConfigReceiver.EXTRA_OPEN_FULL_NOW_PLAYING, true)
        }
        return try {
            context.startActivity(intent)
            Log.i(TAG, "launchFullNowPlaying($source) launched full-page cover art")
            DiagLogger.log("IdleReclaim", "launch_full_now_playing", "src=$source fg=${foregroundPackage ?: "unknown"}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "launchFullNowPlaying($source) failed", e)
            DiagLogger.log("IdleReclaim", "launch_full_now_playing_error", "src=$source err=${e.message}", urgent = true)
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireBriefWakeLock(context: Context) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "PortalFrame:IdleReclaimWake"
            )
            wl.setReferenceCounted(false)
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "acquireBriefWakeLock failed", e)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun reclaimSlideshow(context: Context, nowMs: Long = System.currentTimeMillis(), force: Boolean = false): Boolean {
        if (!force && readPostCallIdleDelayMs(context) == POST_CALL_IDLE_NEVER_MS) {
            cancelPendingIdleReset()
            Log.d(TAG, "reclaimSlideshow skipped: post-call idle reset disabled (Never)")
            return false
        }
        if (!force && !ScreenControl.isInteractive(context)) {
            Log.d(TAG, "reclaimSlideshow skipped: display is non-interactive (screen off)")
            return false
        }
        if (!force && ScreenControl.isAsleep) {
            Log.d(TAG, "reclaimSlideshow skipped: ScreenControl is asleep")
            return false
        }
        if (!force && ScreenControl.isNightClockActive(context)) {
            Log.d(TAG, "reclaimSlideshow skipped: night clock schedule is active")
            return false
        }
        if (!force && isSlideshowResumed) {
            Log.d(TAG, "reclaimSlideshow skipped: SlideshowComposeActivity already resumed")
            return false
        }
        if (!force && isSettingsResumed) {
            Log.d(TAG, "reclaimSlideshow skipped: SettingsActivity is holding screen open")
            return false
        }
        if (!force && isCallingRestartActive) {
            Log.d(TAG, "reclaimSlideshow skipped: CallingServiceRestarter is active")
            return false
        }
        val audioMode = try {
            (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
                ?: AudioManager.MODE_NORMAL
        } catch (_: Exception) {
            AudioManager.MODE_NORMAL
        }
        val foregroundPackage = try {
            PortalAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
        } catch (_: Exception) {
            null
        }
        if (isCallActive(audioMode, foregroundPackage)) {
            Log.i(TAG, "reclaimSlideshow skipped: call active (audioMode=$audioMode, fg=${foregroundPackage ?: "unknown"})")
            DiagLogger.log("CallState", "reclaim_blocked_call", "force=$force audioMode=$audioMode fg=${foregroundPackage ?: "unknown"}")
            return false
        }
        if (!force && isOtherAppPlayingAudio(context)) {
            Log.i(TAG, "reclaimSlideshow skipped: external audio playing (fg=${foregroundPackage ?: "unknown"})")
            DiagLogger.log("IdleReclaim", "reclaim_blocked_media", "fg=${foregroundPackage ?: "unknown"}")
            return false
        }
        if (!force && isForegroundAppActive(foregroundPackage)) {
            val fgTimeoutMs = readForegroundAppIdleTimeoutMs(context)
            val lastActivityMs = maxOf(lastUserInteractionMs, lastSlideshowPausedMs)
            val appIdleMs = if (lastActivityMs > 0L) (nowMs - lastActivityMs).coerceAtLeast(0L) else 0L
            if (fgTimeoutMs < 0L || appIdleMs < fgTimeoutMs) {
                Log.i(
                    TAG,
                    "reclaimSlideshow skipped: foreground app active (fg=$foregroundPackage, idle=${appIdleMs}ms < ${fgTimeoutMs}ms)"
                )
                DiagLogger.log("IdleReclaim", "reclaim_blocked_fg_app", "fg=$foregroundPackage idleMs=$appIdleMs timeoutMs=$fgTimeoutMs")
                return false
            }
        }
        if (lastReclaimAttemptMs > 0L && (nowMs - lastReclaimAttemptMs) < MIN_RECLAIM_INTERVAL_MS) {
            Log.d(TAG, "reclaimSlideshow debounced (${nowMs - lastReclaimAttemptMs}ms since last attempt)")
            return false
        }
        lastReclaimAttemptMs = nowMs
        clearYieldWindow()
        acquireBriefWakeLock(context)
        val canOverlay = try {
            Settings.canDrawOverlays(context)
        } catch (_: Exception) {
            false
        }
        if (!canOverlay) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted; background activity start may be blocked by Android 10 BAL")
        }
        val intent = buildReclaimIntent(context)
        return try {
            context.startActivity(intent)
            Log.i(TAG, "reclaimSlideshow launched SlideshowComposeActivity (canDrawOverlays=$canOverlay)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "reclaimSlideshow failed to launch SlideshowComposeActivity", e)
            false
        }
    }
}
