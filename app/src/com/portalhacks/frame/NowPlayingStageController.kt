package com.portalhacks.frame

import android.content.Context

/**
 * Coordinates the Now Playing stage visibility, 3D Cover Flow queue state,
 * and rotary/wave volume + squiggly seek bar lifecycle, keeping [SlideshowController]
 * decoupled via [onMediaVisibilityChanged].
 */
class NowPlayingStageController(
    private val context: Context,
    private val onMediaVisibilityChanged: (isFullScreen: Boolean) -> Unit,
) {
    var isStageOpen: Boolean = false
        private set

    fun notifyStageOpened(isFullScreen: Boolean) {
        isStageOpen = true
        onMediaVisibilityChanged(isFullScreen)
    }

    fun notifyStageClosed() {
        isStageOpen = false
        keepOpenTimer.resetToAuto()
        onMediaVisibilityChanged(false)
    }

    val keepOpenTimer = KeepOpenTimerState()

    enum class KeepOpenMode { AUTO, FIVE_MIN, FIFTEEN_MIN, PIN }

    class KeepOpenTimerState(
        private val defaultGraceMs: Long = 45_000L,
    ) {
        var mode: KeepOpenMode = KeepOpenMode.AUTO
            private set
        private var stoppedAtMs: Long = 0L
        private var lastInteractionAtMs: Long = 0L

        fun cycleMode(nowMs: Long = System.currentTimeMillis()): KeepOpenMode {
            mode = when (mode) {
                KeepOpenMode.AUTO -> KeepOpenMode.FIVE_MIN
                KeepOpenMode.FIVE_MIN -> KeepOpenMode.FIFTEEN_MIN
                KeepOpenMode.FIFTEEN_MIN -> KeepOpenMode.PIN
                KeepOpenMode.PIN -> KeepOpenMode.AUTO
            }
            if ((mode == KeepOpenMode.FIVE_MIN || mode == KeepOpenMode.FIFTEEN_MIN) && stoppedAtMs == 0L) {
                stoppedAtMs = nowMs
                lastInteractionAtMs = 0L
            }
            return mode
        }

        fun resetToAuto() {
            mode = KeepOpenMode.AUTO
            stoppedAtMs = 0L
            lastInteractionAtMs = 0L
        }

        fun pin() {
            mode = KeepOpenMode.PIN
            stoppedAtMs = 0L
            lastInteractionAtMs = 0L
        }

        fun label(): String = when (mode) {
            KeepOpenMode.AUTO -> "⏱"
            KeepOpenMode.FIVE_MIN -> "⏱ 5m"
            KeepOpenMode.FIFTEEN_MIN -> "⏱ 15m"
            KeepOpenMode.PIN -> "⏱ ∞"
        }

        fun remainingMs(nowMs: Long = System.currentTimeMillis()): Long {
            if (mode == KeepOpenMode.PIN || stoppedAtMs <= 0L) return 0L
            val timeoutMs = when (mode) {
                KeepOpenMode.AUTO -> defaultGraceMs
                KeepOpenMode.FIVE_MIN -> 5 * 60_000L
                KeepOpenMode.FIFTEEN_MIN -> 15 * 60_000L
                KeepOpenMode.PIN -> return 0L
            }
            val ref = maxOf(stoppedAtMs, lastInteractionAtMs)
            return (timeoutMs - (nowMs - ref)).coerceAtLeast(0L)
        }

        fun countdownLabel(nowMs: Long = System.currentTimeMillis()): String {
            if (mode == KeepOpenMode.PIN) return "⏱ ∞"
            if ((mode == KeepOpenMode.FIVE_MIN || mode == KeepOpenMode.FIFTEEN_MIN) && stoppedAtMs > 0L) {
                val remSec = (remainingMs(nowMs) / 1000L).coerceAtLeast(0L)
                val mins = remSec / 60L
                val secs = remSec % 60L
                return "⏱ %d:%02d".format(mins, secs)
            }
            return label()
        }

        fun onTouch(nowMs: Long = System.currentTimeMillis()) {
            lastInteractionAtMs = nowMs
        }

        fun onPlaybackStopped(nowMs: Long = System.currentTimeMillis()) {
            stoppedAtMs = nowMs
        }

        fun onPlaybackStarted() {
            stoppedAtMs = 0L
        }

        fun shouldAutoClose(nowMs: Long = System.currentTimeMillis()): Boolean {
            if (mode == KeepOpenMode.PIN || stoppedAtMs <= 0L) return false
            val timeoutMs = when (mode) {
                KeepOpenMode.AUTO -> defaultGraceMs
                KeepOpenMode.FIVE_MIN -> 5 * 60_000L
                KeepOpenMode.FIFTEEN_MIN -> 15 * 60_000L
                KeepOpenMode.PIN -> return false
            }
            val ref = maxOf(stoppedAtMs, lastInteractionAtMs)
            return (nowMs - ref) >= timeoutMs
        }
    }
}
