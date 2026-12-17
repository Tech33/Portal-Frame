package com.portalhacks.frame

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class MusicAssistantDetectionTest {

    @Test
    fun `detects phone-initiated Music Assistant via SENDSPIN or stream signature`() {
        val sendspin = MediaMonitor.State(isPlaying = true, source = "Sendspin", packageName = "com.portalhacks.frame")
        assertTrue(SlideshowController.isMusicAssistantPlayback(sendspin, lastLaunchedMusicId = null))

        val maStream = MediaMonitor.State(isPlaying = true, source = "http://192.168.1.50:8095/flow/123", packageName = "")
        assertTrue(SlideshowController.isMusicAssistantPlayback(maStream, lastLaunchedMusicId = null))
    }

    @Test
    fun `portal-launched MA fallback works when ambiguous, but clears on native Spotify`() {
        val ambiguous = MediaMonitor.State(isPlaying = true, source = "Sonos", packageName = "")
        assertTrue(SlideshowController.isMusicAssistantPlayback(ambiguous, lastLaunchedMusicId = "music_assistant"))

        val spotify = MediaMonitor.State(isPlaying = true, source = "Spotify", packageName = "com.spotify.music")
        assertFalse(SlideshowController.isMusicAssistantPlayback(spotify, lastLaunchedMusicId = "music_assistant"))
    }

    @Test
    fun `isMusicAssistantPlayback_matchesNormalizedMaLauncherId`() {
        val ambiguous = MediaMonitor.State(isPlaying = true, source = "Sonos", packageName = "")
        assertTrue(SlideshowController.isMusicAssistantPlayback(ambiguous, lastLaunchedMusicId = "ma"))
        assertTrue(SlideshowController.isMusicAssistantPlayback(ambiguous, lastLaunchedMusicId = "music_assistant"))
    }

    @Test
    fun `updateNowPlaying_maOnSonosWithBlankTitle_keepsScreensaverPillVisible`() {
        val maOnSonosBlank = MediaMonitor.State(isPlaying = true, title = "", source = "Sonos", packageName = "")
        assertTrue(SlideshowController.shouldShowMediaPill(maOnSonosBlank, lastLaunchedMusicId = "ma"))
    }

    @Test
    fun `fullStageSourceText_maStreamUriOnSonos_showsMusicAssistantLabel`() {
        val sonosMaStream = MediaMonitor.State(isPlaying = true, title = "Track", source = "Sonos http://192.168.1.50:8095/flow/1", packageName = "")
        assertTrue(SlideshowController.isMusicAssistantPlayback(sonosMaStream, lastLaunchedMusicId = null))
    }
}
