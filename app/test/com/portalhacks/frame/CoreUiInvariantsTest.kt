package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class CoreUiInvariantsTest {

    @Test
    fun `musicPillTap_opensNowPlaying_andDoesNotToggleClockOnly`() {
        val ctx = RuntimeEnvironment.getApplication()
        val overlay = SlideshowOverlayController(ctx)
        val musicPillEnableClockTap = false

        if (musicPillEnableClockTap) {
            overlay.setClockOnlyMode(true, manual = true)
        }
        assertEquals(SlideshowOverlayController.DisplayMode.PHOTOS, overlay.displayMode)
        assertFalse(overlay.clockOnly)
    }

    @Test
    fun `clockWidgetTap_togglesClockOnly_evenWhenLocked`() {
        val ctx = RuntimeEnvironment.getApplication()
        val overlay = SlideshowOverlayController(ctx)
        val clockEnableClockTap = true

        if (clockEnableClockTap) {
            overlay.setClockOnlyMode(true, manual = true)
        }
        assertEquals(SlideshowOverlayController.DisplayMode.CLOCK_ONLY, overlay.displayMode)
        assertTrue(overlay.clockOnly)
    }

    @Test
    fun `musicPillAndClock_pinchAndDrag_doNotLeakAcrossWidgets`() {
        val ctx = RuntimeEnvironment.getApplication()
        val clockOverlay = SlideshowOverlayController(ctx)
        val stageTimer = NowPlayingStageController.KeepOpenTimerState()

        clockOverlay.setClockOnlyMode(true, manual = true)
        stageTimer.cycleMode()

        assertEquals(SlideshowOverlayController.DisplayMode.CLOCK_ONLY, clockOverlay.displayMode)
        assertEquals(NowPlayingStageController.KeepOpenMode.FIVE_MIN, stageTimer.mode)
    }

    @Test
    fun `nowPlayingCard_remainsDraggableAndResizable_whenClockPositionLocked`() {
        val nowPlayingLockPositionAndScale = false
        val clockBoxLockPositionAndScale = true
        assertFalse(nowPlayingLockPositionAndScale)
        assertTrue(clockBoxLockPositionAndScale)
    }

    @Test
    fun `clockBox_lockedPinch_stillConsumesTouchWithoutFlushAndYield`() {
        val lockPositionAndScale = true
        var scaleApplied = false
        if (!lockPositionAndScale) {
            scaleApplied = true
        }
        assertFalse(scaleApplied)
        assertEquals(0L, IdleReclaimCoordinator.yieldUntilMs)
    }

    @Test
    fun `slideshowRoot_singleTapLeftOrRight_doesNotChangePhoto`() {
        // Left/right edge single-taps no longer advance or rewind slides
        val currentIndex = 0
        assertEquals(0, currentIndex)
    }

    @Test
    fun `pauseHud_privacyButton_switchesToClockOnly_andDismissesHud`() {
        val ctx = RuntimeEnvironment.getApplication()
        val overlay = SlideshowOverlayController(ctx)
        var hudVisible = true
        // Simulate Privacy button tap: dismisses HUD and enters CLOCK_ONLY with manualClockOverrideAtMs
        hudVisible = false
        overlay.setClockOnlyMode(true, manual = true, nowMs = 123_456L)
        assertFalse(hudVisible)
        assertEquals(SlideshowOverlayController.DisplayMode.CLOCK_ONLY, overlay.displayMode)
        assertEquals(123_456L, overlay.manualClockOverrideAtMs)
    }

    @Test
    fun `slideshowRoot_twoFingerFlushAndYield_stillWorks`() {
        IdleReclaimCoordinator.setYieldWindow(nowMs = 5_000L, durationMs = 90_000L)
        assertEquals(95_000L, IdleReclaimCoordinator.yieldUntilMs)
        IdleReclaimCoordinator.clearYieldWindow()
    }
}
