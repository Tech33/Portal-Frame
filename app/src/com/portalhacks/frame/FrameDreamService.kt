package com.portalhacks.frame

import android.content.Intent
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
        val pm = getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
        val isInteractive = pm?.isInteractive != false
        val elapsedSinceSleep = if (ScreenControl.lastSleepAtMs > 0L) {
            android.os.SystemClock.elapsedRealtime() - ScreenControl.lastSleepAtMs
        } else {
            Long.MAX_VALUE
        }
        if (!shouldLaunchFromDream(isInteractive, ScreenControl.isAsleep, elapsedSinceSleep)) {
            Log.i(TAG, "Screen is non-interactive or sleeping; refusing to launch slideshow from dream")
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

        internal fun buildLaunchIntent(context: android.content.Context): Intent =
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
        ): Boolean {
            if (!isInteractive) return false
            if (isAsleep && elapsedSinceSleepMs in 0L..DREAM_SLEEP_GRACE_MS) return false
            return true
        }
    }
}
