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
    fun testScreenControlMarkAsleepAndMarkAwake() {
        ScreenControl.markAsleep(elapsedNowMs = 12345L)
        assertTrue(ScreenControl.isAsleep)
        assertEquals(12345L, ScreenControl.lastSleepAtMs)

        ScreenControl.markAwake()
        assertFalse(ScreenControl.isAsleep)
        assertEquals(0L, ScreenControl.lastSleepAtMs)
    }
}
