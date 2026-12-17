package com.portalhacks.frame

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class ScreensaverMusicPillTest {

    @Test
    fun `screensaverPill_visible_whenMusicAssistantPlaying_portalLaunched`() {
        val state = MediaMonitor.State(isPlaying = true, title = "", source = "Sonos", packageName = "")
        assertTrue(SlideshowController.shouldShowMediaPill(state, lastLaunchedMusicId = "music_assistant"))
    }

    @Test
    fun `screensaverPill_visible_whenMusicAssistantPlaying_phoneInitiated`() {
        val sendspinBlank = MediaMonitor.State(isPlaying = true, title = "", source = "Sendspin", packageName = "com.portalhacks.frame")
        assertTrue(SlideshowController.shouldShowMediaPill(sendspinBlank, lastLaunchedMusicId = null))

        val maUriBlank = MediaMonitor.State(isPlaying = true, title = "", source = "http://192.168.1.50:8095/flow/1", packageName = "")
        assertTrue(SlideshowController.shouldShowMediaPill(maUriBlank, lastLaunchedMusicId = null))
    }

    @Test
    fun `screensaverPill_hides_whenMusicAssistantStops`() {
        val stopped = MediaMonitor.State(isPlaying = false, title = "", source = "Sendspin", packageName = "com.portalhacks.frame")
        assertFalse(SlideshowController.shouldShowMediaPill(stopped, lastLaunchedMusicId = null))
    }

    @Test
    fun `hideHomeAssistant_replaysCachedMediaState_showsPillImmediately`() {
        val cached = MediaMonitor.State(isPlaying = true, title = "Morning Jazz", source = "Sendspin", packageName = "com.portalhacks.frame")
        assertTrue(SlideshowController.shouldShowMediaPill(cached, lastLaunchedMusicId = "ma"))
    }

    @Test
    fun `screensaverPill_visible_duringMusicAssistantBufferingOrTransitioning`() {
        val buffering = MediaMonitor.State(isPlaying = false, title = "", source = "Sendspin", packageName = "com.portalhacks.frame")
        assertTrue(SlideshowController.shouldShowMediaPill(buffering, lastLaunchedMusicId = "ma", transportState = "BUFFERING"))
        assertTrue(SlideshowController.shouldShowMediaPill(buffering, lastLaunchedMusicId = "ma", transportState = "TRANSITIONING"))
    }

    @Test
    fun `screensaverPill_hides_whenTransitioningDropsToStopped`() {
        val stopped = MediaMonitor.State(isPlaying = false, title = "", source = "Sendspin", packageName = "com.portalhacks.frame")
        assertFalse(SlideshowController.shouldShowMediaPill(stopped, lastLaunchedMusicId = "ma", transportState = "STOPPED"))
        assertFalse(SlideshowController.shouldShowMediaPill(stopped, lastLaunchedMusicId = "ma", transportState = "IDLE"))
    }
}
