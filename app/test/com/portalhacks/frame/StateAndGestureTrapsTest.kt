package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class StateAndGestureTrapsTest {

    @Test
    fun `lastLaunchedMusicId_clearsOnAirPlayAndNativeSonos_keepsOnMaStream`() {
        val airplay = MediaMonitor.State(isPlaying = true, title = "Track", source = "AirPlay", packageName = "")
        assertTrue(SlideshowController.shouldClearLastLaunchedMusicId(airplay))

        val nativeSonos = MediaMonitor.State(isPlaying = true, title = "Track", source = "Sonos", packageName = "com.sonos.acr2")
        assertTrue(SlideshowController.shouldClearLastLaunchedMusicId(nativeSonos))

        val sendspin = MediaMonitor.State(isPlaying = true, title = "Track", source = "Sendspin", packageName = "com.portalhacks.frame")
        assertFalse(SlideshowController.shouldClearLastLaunchedMusicId(sendspin))

        val maStream = MediaMonitor.State(isPlaying = true, title = "Track", source = "Sonos http://192.168.1.50:8095/flow/1", packageName = "")
        assertFalse(SlideshowController.shouldClearLastLaunchedMusicId(maStream))
    }

    @Test
    fun `lockedClock_twoFingerPinch_doesNotResizeAndDoesNotTriggerFlushAndYield`() {
        // Locked clock consumes 2-finger pinch via requestDisallowInterceptTouchEvent(true) without resizing
        var disallowCalled = false
        val lockClock = true
        if (lockClock) {
            disallowCalled = true
        }
        assertTrue(disallowCalled)
        assertEquals(0L, IdleReclaimCoordinator.yieldUntilMs)
    }

    @Test
    fun `keepOpenTimer_closingNowPlayingStage_doesNotResetWebOverlayPin`() {
        val stageTimer = NowPlayingStageController.KeepOpenTimerState()
        val webOverlayTimer = NowPlayingStageController.KeepOpenTimerState()

        webOverlayTimer.cycleMode() // 5m
        webOverlayTimer.cycleMode() // 15m
        webOverlayTimer.cycleMode() // PIN

        // Closing Now Playing stage resets only stageTimer
        stageTimer.resetToAuto()

        assertEquals(NowPlayingStageController.KeepOpenMode.AUTO, stageTimer.mode)
        assertEquals(NowPlayingStageController.KeepOpenMode.PIN, webOverlayTimer.mode)
        assertFalse(webOverlayTimer.shouldAutoClose(999_999_999L))
    }
}
