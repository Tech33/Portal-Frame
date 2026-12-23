package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameDreamLaunchTest {

    @Test
    fun testShouldLaunchFromDreamHandlesInteractiveAndSleepGraceWindow() {
        // Screen physically off -> never launch slideshow from dream
        assertFalse(FrameDreamService.shouldLaunchFromDream(isInteractive = false, isAsleep = true, elapsedSinceSleepMs = 100L))
        assertFalse(FrameDreamService.shouldLaunchFromDream(isInteractive = false, isAsleep = false, elapsedSinceSleepMs = Long.MAX_VALUE))

        // Hardware sleep just requested (< 4s grace before screen turns off) -> block dream bounce
        assertFalse(FrameDreamService.shouldLaunchFromDream(isInteractive = true, isAsleep = true, elapsedSinceSleepMs = 500L))

        // Screen is interactive and sleep flag is stale (> grace window) -> allow launcher Slideshow button!
        assertTrue(
            FrameDreamService.shouldLaunchFromDream(
                isInteractive = true,
                isAsleep = true,
                elapsedSinceSleepMs = FrameDreamService.DREAM_SLEEP_GRACE_MS + 1L
            )
        )

        // Normal awake launch
        assertTrue(FrameDreamService.shouldLaunchFromDream(isInteractive = true, isAsleep = false, elapsedSinceSleepMs = Long.MAX_VALUE))
    }

    @Test
    fun testShouldLaunchFromDreamHonorsPostCallIdleDelayAndCallState() {
        val now = 1_000_000L

        // Never (< 0) always suppresses launch, even with no paused timestamp or long idle
        assertFalse(
            FrameDreamService.shouldLaunchFromDream(
                isInteractive = true,
                isAsleep = false,
                elapsedSinceSleepMs = Long.MAX_VALUE,
                postCallIdleDelayMs = IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS,
                isCallActive = false,
                lastSlideshowPausedMs = 0L,
                nowMs = now,
            )
        )
        assertFalse(
            FrameDreamService.shouldLaunchFromDream(
                isInteractive = true,
                isAsleep = false,
                elapsedSinceSleepMs = Long.MAX_VALUE,
                postCallIdleDelayMs = IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS,
                isCallActive = false,
                lastSlideshowPausedMs = now - 600_000L,
                nowMs = now,
            )
        )

        // Active call suppresses launch even when delay has elapsed
        assertFalse(
            FrameDreamService.shouldLaunchFromDream(
                isInteractive = true,
                isAsleep = false,
                elapsedSinceSleepMs = Long.MAX_VALUE,
                postCallIdleDelayMs = 45_000L,
                isCallActive = true,
                lastSlideshowPausedMs = now - 600_000L,
                nowMs = now,
            )
        )

        // Delay not yet elapsed since lastSlideshowPausedMs -> suppress
        assertFalse(
            FrameDreamService.shouldLaunchFromDream(
                isInteractive = true,
                isAsleep = false,
                elapsedSinceSleepMs = Long.MAX_VALUE,
                postCallIdleDelayMs = 120_000L,
                isCallActive = false,
                lastSlideshowPausedMs = now - 60_000L,
                nowMs = now,
            )
        )

        // Backward clock jump (nowMs < lastSlideshowPausedMs) -> safely suppress
        assertFalse(
            FrameDreamService.shouldLaunchFromDream(
                isInteractive = true,
                isAsleep = false,
                elapsedSinceSleepMs = Long.MAX_VALUE,
                postCallIdleDelayMs = 45_000L,
                isCallActive = false,
                lastSlideshowPausedMs = now + 10_000L,
                nowMs = now,
            )
        )

        // Delay exactly elapsed -> allow
        assertTrue(
            FrameDreamService.shouldLaunchFromDream(
                isInteractive = true,
                isAsleep = false,
                elapsedSinceSleepMs = Long.MAX_VALUE,
                postCallIdleDelayMs = 120_000L,
                isCallActive = false,
                lastSlideshowPausedMs = now - 120_000L,
                nowMs = now,
            )
        )

        // Cold boot / never paused (lastSlideshowPausedMs == 0) with valid delay -> allow
        assertTrue(
            FrameDreamService.shouldLaunchFromDream(
                isInteractive = true,
                isAsleep = false,
                elapsedSinceSleepMs = Long.MAX_VALUE,
                postCallIdleDelayMs = 45_000L,
                isCallActive = false,
                lastSlideshowPausedMs = 0L,
                nowMs = now,
            )
        )
    }

    @Test
    fun testScreenControlMarkAsleepAndMarkAwake() {
        ScreenControl.markAsleep(elapsedNowMs = 12345L)
        assertTrue(ScreenControl.isAsleep)
        assertEquals(12345L, ScreenControl.lastSleepAtMs)

        ScreenControl.markAwake()
        assertFalse(ScreenControl.isAsleep)
        assertEquals(0L, ScreenControl.lastSleepAtMs)
    }
}
