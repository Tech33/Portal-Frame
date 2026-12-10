package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SonosPlaybackFilterTest {

    @Before
    fun setup() {
        MediaMonitor.clear()
    }

    @Test
    fun testTvAndAuxStandbyUrisFiltered() {
        // TV eARC / Optical streams report PLAYING 24/7 on Sonos soundbars even when TV is off/silent
        assertTrue(SonosMonitor.isTvOrAuxUri("x-sonos-htastream:RINCON_000E58D12345:spdif"))
        assertTrue(SonosMonitor.isTvOrAuxUri("x-sonos-htastream:RINCON_000E58D12345"))
        assertFalse(SonosMonitor.isTvOrAuxUri("x-sonos-vli:RINCON_000E58D12345"))
        assertTrue(SonosMonitor.isVirtualLineInUri("x-sonos-vli:RINCON_000E58D12345:airplay,abc123"))
        assertTrue(SonosMonitor.isTvOrAuxUri("x-rincon-stream:RINCON_000E58D12345"))
        assertTrue(SonosMonitor.isTvOrAuxUri("x-rincon-audiodoc:RINCON_000E58D12345"))
        assertTrue(SonosMonitor.isTvOrAuxUri("x-sonos-http:linein:RINCON_000E58D12345"))
        assertTrue(SonosMonitor.isTvOrAuxUri("netbios:192.168.1.1"))

        // Legitimate music tracks must NOT be flagged as TV/Aux
        assertFalse(SonosMonitor.isTvOrAuxUri("x-sonos-spotify:spotify%3atrack%3a2b8OXOxoebV4U15iA9y5L4"))
        assertFalse(SonosMonitor.isTvOrAuxUri("x-sonosapi-stream:s12345?sid=254"))
        assertFalse(SonosMonitor.isTvOrAuxUri("http://192.168.1.100:1400/music/track1.flac"))
        assertFalse(SonosMonitor.isTvOrAuxUri("aac://icecast.media.stream/live"))
    }

    @Test
    fun testDummyTitlesFiltered() {
        // Dummy / placeholder / TV titles that should never produce a Now Playing card
        assertTrue(SonosMonitor.isDummyTitle(""))
        assertTrue(SonosMonitor.isDummyTitle("   "))
        assertTrue(SonosMonitor.isDummyTitle("TV"))
        assertTrue(SonosMonitor.isDummyTitle("tv"))
        assertTrue(SonosMonitor.isDummyTitle("Audio In"))
        assertTrue(SonosMonitor.isDummyTitle("Line-in"))
        assertTrue(SonosMonitor.isDummyTitle("Line In"))
        assertTrue(SonosMonitor.isDummyTitle("NOT_IMPLEMENTED"))
        assertTrue(SonosMonitor.isDummyTitle("Playing on Sonos"))
        assertTrue(SonosMonitor.isDummyTitle("Sonos"))
        assertTrue(SonosMonitor.isDummyTitle("Silence"))

        // Genuine music titles must be accepted
        assertFalse(SonosMonitor.isDummyTitle("Hotel California"))
        assertFalse(SonosMonitor.isDummyTitle("Bohemian Rhapsody"))
        assertFalse(SonosMonitor.isDummyTitle("Chill Beats Radio"))
    }

    @Test
    fun testMediaMonitorPreventsGhostSonosState() {
        // Attempt to publish dummy or blank Sonos title with isPlaying = true
        MediaMonitor.update(
            isPlaying = true,
            title = "Playing on Sonos",
            artist = "",
            source = "Sonos"
        )
        // MediaMonitor must suppress isPlaying and clear title for dummy Sonos
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals("", MediaMonitor.currentState.title)

        // Attempt to publish blank title with isPlaying = true
        MediaMonitor.update(
            isPlaying = true,
            title = "",
            artist = "",
            source = "Sonos"
        )
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals("", MediaMonitor.currentState.title)

        // Attempt to publish TV title
        MediaMonitor.update(
            isPlaying = true,
            title = "TV",
            artist = "",
            source = "Sonos"
        )
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals("", MediaMonitor.currentState.title)

        // Publish genuine music track
        MediaMonitor.update(
            isPlaying = true,
            title = "Hotel California",
            artist = "Eagles",
            source = "Sonos",
            deviceName = "Living Room Sonos"
        )
        assertTrue(MediaMonitor.currentState.isPlaying)
        assertEquals("Hotel California", MediaMonitor.currentState.title)
        assertEquals("Eagles", MediaMonitor.currentState.artist)

        // Clear when playback stops
        MediaMonitor.clear()
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals("", MediaMonitor.currentState.title)
    }

    @Test
    fun testPlaybackOriginClassificationPreventsSonosToSpotifyFallback() {
        assertEquals(MediaMonitor.PlaybackOrigin.SONOS, MediaMonitor.classifySource("Sonos Living Room"))
        assertEquals(MediaMonitor.PlaybackOrigin.SONOS, MediaMonitor.classifySource("Sonos"))
        assertEquals(MediaMonitor.PlaybackOrigin.AIRPLAY, MediaMonitor.classifySource("AirPlay"))
        assertEquals(MediaMonitor.PlaybackOrigin.SENDSPIN, MediaMonitor.classifySource("Sendspin", "com.portalhacks.frame"))
        assertEquals(MediaMonitor.PlaybackOrigin.SENDSPIN, MediaMonitor.classifySource("Music Assistant", ""))
        assertEquals(MediaMonitor.PlaybackOrigin.SPOTIFY, MediaMonitor.classifySource("Spotify", "com.spotify.music"))
    }

    @Test
    fun testResolveSendspinWsUrlParsesHostPortAndSchemes() {
        assertEquals("ws://192.168.1.50:8927/sendspin", SendspinManager.resolveSendspinWsUrl("192.168.1.50"))
        assertEquals("ws://192.168.1.50:8927/sendspin", SendspinManager.resolveSendspinWsUrl("http://192.168.1.50:8927/"))
        assertEquals("wss://music.local:9443/custom", SendspinManager.resolveSendspinWsUrl("wss://music.local:9443/custom"))
        assertEquals("ws://[::1]:8928/sendspin", SendspinManager.resolveSendspinWsUrl("[::1]:8928"))
        assertEquals(null, SendspinManager.resolveSendspinWsUrl("   "))
    }

    @Test
    fun testSendspinVoiceCallDetectionAndRecoveryLogic() {
        assertTrue(SendspinManager.isVoiceCallAudioMode(android.media.AudioManager.MODE_IN_COMMUNICATION))
        assertTrue(SendspinManager.isVoiceCallAudioMode(android.media.AudioManager.MODE_IN_CALL))
        assertTrue(SendspinManager.isVoiceCallAudioMode(android.media.AudioManager.MODE_RINGTONE))
        assertFalse(SendspinManager.isVoiceCallAudioMode(android.media.AudioManager.MODE_NORMAL))

        assertFalse(SendspinManager.shouldRecoverClientState(com.sendspin.protocol.ClientState.STREAMING, 30_000L, 30_000L))
        assertFalse(SendspinManager.shouldRecoverClientState(com.sendspin.protocol.ClientState.CLOCK_SYNCING, 30_000L, 30_000L))
        assertFalse(SendspinManager.shouldRecoverClientState(com.sendspin.protocol.ClientState.DISCONNECTED, 2_000L, 0L))
        assertTrue(SendspinManager.shouldRecoverClientState(com.sendspin.protocol.ClientState.DISCONNECTED, 5_000L, 0L))
        assertTrue(SendspinManager.shouldRecoverClientState(com.sendspin.protocol.ClientState.ERROR, 5_000L, 0L))
        assertFalse(SendspinManager.shouldRecoverClientState(com.sendspin.protocol.ClientState.CONNECTING, 0L, 10_000L))
        assertTrue(SendspinManager.shouldRecoverClientState(com.sendspin.protocol.ClientState.CONNECTING, 0L, 18_000L))
        assertTrue(SendspinManager.shouldRecoverClientState(com.sendspin.protocol.ClientState.IDLE, 0L, 18_000L))

        assertTrue(SendspinManager.shouldAutoResumeAfterCall(resumeRequested = true, isGroupPlaying = false, inCall = false, isConnected = true))
        assertFalse(SendspinManager.shouldAutoResumeAfterCall(resumeRequested = false, isGroupPlaying = false, inCall = false, isConnected = true))
        assertFalse(SendspinManager.shouldAutoResumeAfterCall(resumeRequested = true, isGroupPlaying = true, inCall = false, isConnected = true))
        assertFalse(SendspinManager.shouldAutoResumeAfterCall(resumeRequested = true, isGroupPlaying = false, inCall = true, isConnected = true))
        assertFalse(SendspinManager.shouldAutoResumeAfterCall(resumeRequested = true, isGroupPlaying = false, inCall = false, isConnected = false))
    }

    @Test
    fun testResolveMusicAssistantWebUrlPrioritizesCustomFlowUrlAndFallsBack() {
        assertEquals(
            "http://homeassistant.local:8123/lovelace/music-flow?kiosk",
            SendspinManager.resolveMusicAssistantWebUrl(
                explicitMaUrl = "homeassistant.local:8123/lovelace/music-flow?kiosk",
                sendspinHostOrUrl = "192.168.1.50:8927",
                haUrl = "http://192.168.1.10:8123",
            )
        )
        assertEquals(
            "https://ma.example.com",
            SendspinManager.resolveMusicAssistantWebUrl(
                explicitMaUrl = "https://ma.example.com",
                sendspinHostOrUrl = "192.168.1.50:8927",
                haUrl = null,
            )
        )
        assertEquals(
            "http://192.168.1.50:8095",
            SendspinManager.resolveMusicAssistantWebUrl(
                explicitMaUrl = "",
                sendspinHostOrUrl = "ws://192.168.1.50:8927/sendspin",
                haUrl = "http://192.168.1.10:8123",
            )
        )
        assertEquals(
            "http://192.168.1.10:8095",
            SendspinManager.resolveMusicAssistantWebUrl(
                explicitMaUrl = null,
                sendspinHostOrUrl = "",
                haUrl = "http://192.168.1.10:8123/lovelace/0",
            )
        )
        assertEquals(null, SendspinManager.resolveMusicAssistantWebUrl("", "", ""))
    }

    @Test
    fun testAirPlayVirtualLineInAllowedOnlyWhenActivelyPlayingWithTitle() {
        val airPlayUri = "x-sonos-vli:RINCON_000E58D12345:airplay,a1b2c3"
        val tvUri = "x-sonos-htastream:RINCON_000E58D12345:spdif"

        // Active AirPlay session with real track title must be accepted
        assertFalse(SonosMonitor.shouldIgnoreTrack(airPlayUri, "Midnight City", isTransportPlaying = true))

        // Paused / leftover AirPlay VLI state must be ignored so stale AirPlay doesn't linger
        assertTrue(SonosMonitor.shouldIgnoreTrack(airPlayUri, "Midnight City", isTransportPlaying = false))

        // Active AirPlay without real metadata must still be filtered
        assertTrue(SonosMonitor.shouldIgnoreTrack(airPlayUri, "", isTransportPlaying = true))
        assertTrue(SonosMonitor.shouldIgnoreTrack(airPlayUri, "Sonos", isTransportPlaying = true))
        assertTrue(SonosMonitor.shouldIgnoreTrack(airPlayUri, "Playing on Sonos", isTransportPlaying = true))

        // TV/optical streams stay ignored even when PLAYING with a non-dummy title
        assertTrue(SonosMonitor.shouldIgnoreTrack(tvUri, "Evening News", isTransportPlaying = true))

        // Standard Sonos music streams stay allowed when paused (for clean pause transition)
        assertFalse(
            SonosMonitor.shouldIgnoreTrack(
                "x-sonos-spotify:spotify%3atrack%3a2b8OXOxoebV4U15iA9y5L4",
                "Hotel California",
                isTransportPlaying = false
            )
        )
        // Grouped slave x-rincon URIs must be ignored so coordinator holds active metadata
        assertTrue(SonosMonitor.isTvOrAuxUri("x-rincon:RINCON_000E58D12345"))
    }

    @Test
    fun testSonosHmsParsingAndSourceLabelsAndQueueableFavorites() {
        assertEquals(205, SonosMonitor.parseHmsSeconds("0:03:25"))
        assertEquals(3661, SonosMonitor.parseHmsSeconds("01:01:01"))
        assertEquals(0, SonosMonitor.parseHmsSeconds("NOT_IMPLEMENTED"))
        assertEquals(0, SonosMonitor.parseHmsSeconds(""))
        assertEquals("00:03:25", SonosMonitor.formatHmsSeconds(205))

        assertEquals("AirPlay → Sonos", SonosMonitor.detectSourceSubLabel("x-sonos-vli:RINCON_123:airplay,1"))
        assertEquals("Spotify · Sonos", SonosMonitor.detectSourceSubLabel("x-sonos-spotify:spotify%3atrack%3a123"))
        assertEquals("Apple Music · Sonos", SonosMonitor.detectSourceSubLabel("x-sonos-http:song%3a123.mp4?sid=204&flags=8224"))
        assertEquals("Radio · Sonos", SonosMonitor.detectSourceSubLabel("x-sonosapi-stream:s123?sid=254"))

        assertTrue(SonosMonitor.isQueueableFavoriteUri("x-rincon-cpcontainer:1006206cplaylist"))
        assertTrue(SonosMonitor.isQueueableFavoriteUri("x-sonos-spotify:spotify%3atrack%3a123"))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("x-sonosapi-stream:s123?sid=254"))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("aac://stream.example.com/live"))
    }

    @Test
    fun testSonosZoneGroupTopologyAndDidlBrowseParsing() {
        val topologyXml = """
            <ZoneGroupState>
              <ZoneGroups>
                <ZoneGroup Coordinator="RINCON_LIVING" ID="G1">
                  <ZoneGroupMember UUID="RINCON_LIVING" Location="http://192.168.1.50:1400/xml/device_description.xml" ZoneName="Living Room" />
                  <ZoneGroupMember UUID="RINCON_SUB" Location="http://192.168.1.51:1400/xml/device_description.xml" ZoneName="Living Room" Invisible="1" />
                  <ZoneGroupMember UUID="RINCON_KITCHEN" Location="http://192.168.1.52:1400/xml/device_description.xml" ZoneName="Kitchen" />
                </ZoneGroup>
              </ZoneGroups>
            </ZoneGroupState>
        """.trimIndent()
        val groups = SonosMonitor.parseZoneGroupStateXml(topologyXml)
        assertEquals(1, groups.size)
        assertEquals("RINCON_LIVING", groups[0].coordinatorUuid)
        val visible = groups[0].members.filter { !it.invisible }
        assertEquals(2, visible.size)
        assertEquals("192.168.1.50", visible[0].ip)
        assertEquals("Kitchen", visible[1].zoneName)
        assertEquals("192.168.1.52", visible[1].ip)

        val didl = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
              <item id="FV:2/1">
                <dc:title>Chill Acoustic</dc:title>
                <dc:creator>Apple Music</dc:creator>
                <upnp:albumArtURI>/getaa?s=1&amp;u=abc</upnp:albumArtURI>
                <res>x-rincon-cpcontainer:1006206cplaylist</res>
              </item>
            </DIDL-Lite>
        """.trimIndent()
        val items = SonosMonitor.parseDidlBrowseItems(didl, "192.168.1.50")
        assertEquals(1, items.size)
        assertEquals("Chill Acoustic", items[0].title)
        assertEquals("Apple Music", items[0].subtitle)
        assertEquals("x-rincon-cpcontainer:1006206cplaylist", items[0].uri)
        assertEquals("http://192.168.1.50:1400/getaa?s=1&u=abc", items[0].artUrl)
    }

    @Test
    fun testMediaMonitorHistoryRingBufferIsBoundedAndDeduplicated() {
        MediaMonitor.clearHistoryAndThumbs()
        for (i in 1..32) {
            MediaMonitor.update(
                isPlaying = true,
                title = "Track $i",
                artist = "Artist $i",
                source = "Sonos"
            )
        }
        // Duplicate update for latest track must deduplicate cleanly without growing list
        MediaMonitor.update(isPlaying = true, title = "Track 32", artist = "Artist 32", source = "Sonos")
        val hist = MediaMonitor.getRecentTracks()
        assertEquals(25, hist.size)
        assertEquals("Track 32", hist[0].title)
        assertEquals("Track 8", hist.last().title)
        MediaMonitor.clearHistoryAndThumbs()
    }
}
