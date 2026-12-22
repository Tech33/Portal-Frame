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
    const val DEFAULT_IDLE_THRESHOLD_MS = 45_000L
    const val MIN_RECLAIM_INTERVAL_MS = 5_000L
    private const val WAKE_LOCK_TIMEOUT_MS = 3_000L

    private val CALL_PACKAGES = setOf(
        "com.whatsapp",
        "com.facebook.orca",
        "com.facebook.aloha.calling",
    )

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
    var lastSlideshowPausedMs: Long = 0L
        private set

    @JvmStatic
    fun onSlideshowResumed() {
        isSlideshowResumed = true
        lastSlideshowPausedMs = 0L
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
    fun resetReclaimState() {
        yieldUntilMs = 0L
        lastReclaimAttemptMs = 0L
        isSlideshowResumed = false
        isSettingsResumed = false
        lastSlideshowPausedMs = 0L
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
        return pkg in CALL_PACKAGES || pkg.contains("whatsapp") || pkg.contains("calling")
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
    ): Boolean {
        if (!isInteractive) return false
        if (isScreenAsleep) return false
        if (isNightClockActive) return false
        if (nowMs < yieldUntilMs) return false
        if (isSlideshowResumed) return false
        if (isSettingsResumed) return false
        if (lastReclaimAttemptMs > 0L && (nowMs - lastReclaimAttemptMs) < MIN_RECLAIM_INTERVAL_MS) return false
        if (isCallActive(audioMode, foregroundPackage)) return false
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
            return false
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
