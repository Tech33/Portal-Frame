package com.portalhacks.frame

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MediaMonitorArbitrationTest {

    @Before
    fun setUp() {
        MediaDiagnostics.resetForTest()
        MediaMonitor.resetForTest()
        MediaMonitor.sonosActionCallback = null
        MediaMonitor.airPlayActionCallback = null
        MediaMonitor.sendspinActionCallback = null
        MediaMonitor.externalActionCallback = null
    }

    @After
    fun tearDown() {
        MediaMonitor.sonosActionCallback = null
        MediaMonitor.resetForTest()
    }

    @Test
    fun dummySonosTitlesAreSuppressedAndDoNotShowAsPlaying() {
        val dummies = listOf("", "TV", "Audio In", "Line-in", "Playing on Sonos", "Sonos", "NOT_IMPLEMENTED")
        for (title in dummies) {
            MediaMonitor.update(
                isPlaying = true,
                title = title,
                artist = "Sonos",
                source = "Sonos",
                volume = 40
            )
            assertFalse("Dummy title '$title' should force isPlaying=false", MediaMonitor.currentState.isPlaying)
            assertEquals("Dummy title '$title' should blank title", "", MediaMonitor.currentState.title)
        }
        assertEquals(0, MediaMonitor.getRecentTracks().size)
    }

    @Test
    fun crossSourceSameTitleDoesNotBleedVirtualLineInTrackUri() {
        // 1. Playing "Starboy" via AirPlay on Sonos with x-sonos-vli URI
        MediaMonitor.update(
            isPlaying = true,
            title = "Starboy",
            artist = "The Weeknd",
            source = "Sonos",
            subLabel = "AirPlay → Sonos",
            trackUri = "x-sonos-vli:RINCON_AAA:1,airplay:1"
        )
        assertEquals("x-sonos-vli:RINCON_AAA:1,airplay:1", MediaMonitor.currentState.trackUri)

        // 2. Subsequent poll on SAME source & subLabel omits trackUri -> safely preserved
        MediaMonitor.update(
            isPlaying = true,
            title = "Starboy",
            artist = "The Weeknd",
            source = "Sonos",
            subLabel = "AirPlay → Sonos",
            trackUri = ""
        )
        assertEquals("x-sonos-vli:RINCON_AAA:1,airplay:1", MediaMonitor.currentState.trackUri)

        // 3. Switch to direct Sonos Queue / Spotify with SAME song title ("Starboy") -> old x-sonos-vli must NOT bleed!
        MediaMonitor.update(
            isPlaying = true,
            title = "Starboy",
            artist = "The Weeknd",
            source = "Sonos",
            subLabel = "Spotify · Sonos",
            trackUri = ""
        )
        assertEquals("", MediaMonitor.currentState.trackUri)
    }

    @Test
    fun htmlEntitiesAndLeakedGetAaUrlsAreCleanedInMetadata() {
        MediaMonitor.update(
            isPlaying = true,
            title = "Ucha Lamba &amp; Forever",
            artist = "Rubal &amp; Meggha &#39;Bali&#39;",
            album = "http://192.168.50.63:1400/getaa?v=0&amp;vli=1",
            source = "Sonos"
        )
        assertEquals("Ucha Lamba & Forever", MediaMonitor.currentState.title)
        assertEquals("Rubal & Meggha 'Bali'", MediaMonitor.currentState.artist)
        assertEquals("", MediaMonitor.currentState.album)

        MediaMonitor.update(
            isPlaying = true,
            title = "Valid Album Track",
            artist = "Artist",
            album = "After Hours &amp; Deluxe",
            source = "Sonos"
        )
        assertEquals("After Hours & Deluxe", MediaMonitor.currentState.album)
    }

    @Test
    fun recentTracksDeduplicatesAndCapsAt25For300DayStability() {
        for (i in 1..40) {
            MediaMonitor.update(
                isPlaying = true,
                title = "Song $i",
                artist = "Artist $i",
                source = "Sonos"
            )
        }
        // Replay Song 5 to verify deduplication promotes to top rather than duplicating
        MediaMonitor.update(
            isPlaying = true,
            title = "Song 5",
            artist = "Artist 5",
            source = "Sonos"
        )

        val recent = MediaMonitor.getRecentTracks()
        assertEquals(25, recent.size)
        assertEquals("Song 5", recent.first().title)
        assertEquals(1, recent.count { it.title == "Song 5" })
    }

    @Test
    fun externalJsonParsesFractionalAndPercentVolumesAndClearPayloads() {
        assertTrue(
            MediaMonitor.updateFromExternalJson(
                """{"state":"playing","title":"Nadaan Parinde","artist":"A.R. Rahman","volume":0.42,"source":"Music Assistant"}"""
            )
        )
        assertTrue(MediaMonitor.currentState.isPlaying)
        assertEquals("Nadaan Parinde", MediaMonitor.currentState.title)
        assertEquals(42, MediaMonitor.currentState.volume)

        assertTrue(
            MediaMonitor.updateFromExternalJson(
                """{"isPlaying":false,"title":"Nadaan Parinde","volume":1.0,"volume_is_percent":true}"""
            )
        )
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals(1, MediaMonitor.currentState.volume)

        assertTrue(MediaMonitor.updateFromExternalJson("idle"))
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals("", MediaMonitor.currentState.title)
    }

    @Test
    fun notificationRemovalPolicyClearsAirPlayAndSpotifyButPreservesSonos() {
        assertTrue(PortalMediaNotificationListener.shouldClearOnNotificationRemoved("AirPlay"))
        assertTrue(PortalMediaNotificationListener.shouldClearOnNotificationRemoved("Spotify"))
        assertTrue(PortalMediaNotificationListener.shouldClearOnNotificationRemoved(""))
        assertFalse(PortalMediaNotificationListener.shouldClearOnNotificationRemoved("Sonos"))
        assertFalse(PortalMediaNotificationListener.shouldClearOnNotificationRemoved("Master Bedroom Sonos"))
    }

    @Test
    fun packageClassificationAndIgnoreFiltersBehaveAccurately() {
        assertEquals("Spotify", PortalMediaNotificationListener.classifyPackageSource("com.spotify.music"))
        assertEquals("AirPlay", PortalMediaNotificationListener.classifyPackageSource("com.waxrain.airplayer"))
        assertEquals("YouTube", PortalMediaNotificationListener.classifyPackageSource("com.teamsmart.videomanager.tv"))
        assertFalse(PortalMediaNotificationListener.isIgnoredPackageName("com.spotify.music"))
        assertFalse(PortalMediaNotificationListener.isIgnoredPackageName("com.waxrain.airplay"))
        assertTrue(PortalMediaNotificationListener.isIgnoredPackageName("com.android.systemui"))
        assertTrue(PortalMediaNotificationListener.isIgnoredPackageName("com.facebook.orca"))
        assertTrue(PortalMediaNotificationListener.isIgnoredPackageName(null))
    }

    @Test
    fun sonosSetVolumeInvokesCallbackAndClampsPercent() {
        var receivedAction = ""
        var receivedVol = -1
        MediaMonitor.sonosActionCallback = { action, arg ->
            receivedAction = action
            receivedVol = (arg as? Int) ?: -1
        }
        MediaMonitor.update(isPlaying = true, title = "Track", artist = "Artist", source = "Sonos", volume = 20)
        MediaMonitor.setVolume(135)
        assertEquals("volume", receivedAction)
        assertEquals(100, receivedVol)
        assertEquals(100, MediaMonitor.currentState.volume)
    }

    @Test
    fun idleReturnToSlideshowTimeoutBoundsWorkForPausedStageAndEmptySonosHub() {
        // Empty Sonos Launcher Hub always returns to slideshow even if pill idle timeout is Never (-1L) or 15s
        assertEquals(30_000L, SlideshowController.computeFullStageIdleTimeoutMs(15_000L, isSonosHub = true))
        assertEquals(45_000L, SlideshowController.computeFullStageIdleTimeoutMs(45_000L, isSonosHub = true))
        assertEquals(60_000L, SlideshowController.computeFullStageIdleTimeoutMs(300_000L, isSonosHub = true))
        assertEquals(
            SlideshowController.SONOS_HUB_IDLE_DISMISS_MS,
            SlideshowController.computeFullStageIdleTimeoutMs(-1L, isSonosHub = true)
        )

        // Normal paused full-screen / pop-up stage enforces at least 30s and respects Never (-1L)
        assertEquals(30_000L, SlideshowController.computeFullStageIdleTimeoutMs(15_000L, isSonosHub = false))
        assertEquals(300_000L, SlideshowController.computeFullStageIdleTimeoutMs(300_000L, isSonosHub = false))
        assertEquals(-1L, SlideshowController.computeFullStageIdleTimeoutMs(-1L, isSonosHub = false))
    }
}
