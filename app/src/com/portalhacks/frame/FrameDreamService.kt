package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import android.service.dreams.DreamService
import android.util.Log

/**
 * Thin trampoline screensaver.
 *
 * Portal's ambient/dream manager kills an interactive in-dream UI within ~1s
 * (DREAM_FINISHED), which made a self-hosted slideshow flicker in and out. So
 * instead of rendering inside the dream, we use the dream purely as the
 * "device went idle" trigger: launch the full-screen interactive
 * [SlideshowComposeActivity] (which renders and handles swipe/tap reliably) and exit
 * the dream. The Activity keeps the screen on, so nothing loops; a tap finishes
 * the Activity -> device idles -> dream fires again -> relaunch.
 */
class FrameDreamService : DreamService() {

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isInteractive = pm?.isInteractive != false
        val elapsedSinceSleep = if (ScreenControl.lastSleepAtMs > 0L) {
            SystemClock.elapsedRealtime() - ScreenControl.lastSleepAtMs
        } else {
            Long.MAX_VALUE
        }
        val postCallIdleDelayMs = IdleReclaimCoordinator.readPostCallIdleDelayMs(this)
        val audioMode = try {
            (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
                ?: AudioManager.MODE_NORMAL
        } catch (_: Exception) {
            AudioManager.MODE_NORMAL
        }
        val foregroundPackage = try {
            PortalAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
        } catch (_: Exception) {
            null
        }
        val isCallActive = IdleReclaimCoordinator.isCallActive(audioMode, foregroundPackage)
        val lastPausedMs = IdleReclaimCoordinator.lastSlideshowPausedMs
        val nowMs = System.currentTimeMillis()
        if (!shouldLaunchFromDream(
                isInteractive = isInteractive,
                isAsleep = ScreenControl.isAsleep,
                elapsedSinceSleepMs = elapsedSinceSleep,
                postCallIdleDelayMs = postCallIdleDelayMs,
                isCallActive = isCallActive,
                lastSlideshowPausedMs = lastPausedMs,
                nowMs = nowMs,
            )
        ) {
            val reason = when {
                !isInteractive || (ScreenControl.isAsleep && elapsedSinceSleep in 0L..DREAM_SLEEP_GRACE_MS) ->
                    "Screen is non-interactive or sleeping; refusing to launch slideshow from dream"
                postCallIdleDelayMs < 0L ->
                    "Dream launch suppressed: post-call idle delay is Never"
                isCallActive ->
                    "Dream launch suppressed: call active (audioMode=$audioMode, fg=${foregroundPackage ?: "unknown"})"
                else -> {
                    val elapsed = (nowMs - lastPausedMs).coerceAtLeast(0L)
                    "Dream launch suppressed: post-call idle delay not elapsed (${elapsed}ms < ${postCallIdleDelayMs}ms)"
                }
            }
            Log.i(TAG, reason)
            finish()
            return
        }
        // Screen is interactive; clear any stale sleep flag so dream always hands off cleanly
        ScreenControl.markAwake()
        try {
            startActivity(buildLaunchIntent(this))
            Log.i(TAG, "Dream launched SlideshowComposeActivity")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch slideshow from dream", e)
        }
        finish() // hand off to the Activity
    }

    internal companion object {
        private const val TAG = "PortalFrame"
        internal const val DREAM_SLEEP_GRACE_MS = 4_000L

        internal fun buildLaunchIntent(context: Context): Intent =
            Intent(context, SlideshowComposeActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                        or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                        or Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }

        internal fun shouldLaunchFromDream(
            isInteractive: Boolean,
            isAsleep: Boolean,
            elapsedSinceSleepMs: Long,
            postCallIdleDelayMs: Long = IdleReclaimCoordinator.DEFAULT_IDLE_THRESHOLD_MS,
            isCallActive: Boolean = false,
            lastSlideshowPausedMs: Long = 0L,
            nowMs: Long = System.currentTimeMillis(),
        ): Boolean {
            if (!isInteractive) return false
            if (isAsleep && elapsedSinceSleepMs in 0L..DREAM_SLEEP_GRACE_MS) return false
            if (postCallIdleDelayMs < 0L) return false
            if (isCallActive) return false
            if (lastSlideshowPausedMs > 0L) {
                val elapsedSincePausedMs = (nowMs - lastSlideshowPausedMs).coerceAtLeast(0L)
                if (elapsedSincePausedMs < postCallIdleDelayMs) return false
            }
            return true
        }
    }
}
