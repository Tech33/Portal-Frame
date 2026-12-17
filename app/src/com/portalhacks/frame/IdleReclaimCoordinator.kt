package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.media.AudioManager

/**
 * Coordinates call-safe idle auto-reclaim back to [SlideshowComposeActivity]
 * after a 2-finger Flush & Yield or launcher idle period.
 */
object IdleReclaimCoordinator {
    const val DEFAULT_YIELD_WINDOW_MS = 90_000L
    const val DEFAULT_IDLE_THRESHOLD_MS = 45_000L

    private val CALL_PACKAGES = setOf(
        "com.whatsapp",
        "com.facebook.orca",
        "com.facebook.aloha.calling",
    )

    @Volatile
    var yieldUntilMs: Long = 0L
        private set

    @JvmStatic
    fun setYieldWindow(nowMs: Long = System.currentTimeMillis(), durationMs: Long = DEFAULT_YIELD_WINDOW_MS) {
        yieldUntilMs = nowMs + durationMs
    }

    @JvmStatic
    fun clearYieldWindow() {
        yieldUntilMs = 0L
    }

    @JvmStatic
    fun isCallActive(audioMode: Int, foregroundPackage: String?): Boolean {
        if (audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_IN_COMMUNICATION) {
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
    ): Boolean {
        if (nowMs < yieldUntilMs) return false
        if (isCallActive(audioMode, foregroundPackage)) return false
        return launcherIdleMs >= idleThresholdMs
    }

    @JvmStatic
    fun reclaimSlideshow(context: Context) {
        clearYieldWindow()
        val intent = Intent(context, SlideshowComposeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        context.startActivity(intent)
    }
}
