package com.portalhacks.frame

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Full-stack local HTTP SOAP integration tests driving [SonosMonitor] + [MediaMonitor] +
 * [CoverFlowQueueCoordinator] + [MediaDiagnostics] against embedded localhost mock Sonos speakers.
 */
class SonosMonitorIntegrationTest {

    private class MockSonosSpeaker(
        val uuid: String,
        val roomName: String,
        initialVolume: Int = 30,
    ) : AutoCloseable {
        val server = ServerSocket(0)
        val ipPort: String get() = "127.0.0.1:${server.localPort}"

        @Volatile var transportState: String = "STOPPED"
        @Volatile var trackNumber: Int = 1
        @Volatile var title: String = ""
        @Volatile var artist: String = ""
        @Volatile var album: String = ""
        @Volatile var trackUri: String = ""
        @Volatile var resAttrs: String = ""
        @Volatile var relTime: String = "00:00:15"
        @Volatile var duration: String = "00:03:30"
        @Volatile var volume: Int = initialVolume
        @Volatile var muted: Boolean = false
        @Volatile var zoneGroupStateXml: String = ""
        @Volatile var queueItems: List<String> = emptyList()
        @Volatile var favoriteItems: List<String> = emptyList()

        val recordedSoapActions = CopyOnWriteArrayList<Pair<String, String>>()
        @Volatile private var closed = false

        init {
            thread(name = "MockSonos-$roomName", isDaemon = true) {
                while (!closed) {
                    val sock = try { server.accept() } catch (_: Exception) { break }
                    thread(isDaemon = true) { handleSocket(sock) }
                }
            }
        }

        private fun handleSocket(sock: Socket) {
            sock.use { s ->
                s.soTimeout = 3000
                val inp = BufferedInputStream(s.getInputStream())
                val raw = StringBuilder()
                val buf = ByteArray(4096)
                var headerEnd = -1
                var contentLen = 0
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    raw.append(String(buf, 0, n, Charsets.UTF_8))
                    if (headerEnd == -1) {
                        headerEnd = raw.indexOf("\r\n\r\n")
                        if (headerEnd != -1) {
                            val hdr = raw.substring(0, headerEnd)
                            val m = Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE).find(hdr)
                            contentLen = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        }
                    }
                    if (headerEnd != -1 && raw.length >= headerEnd + 4 + contentLen) break
                }
                if (headerEnd == -1) return
                val hdr = raw.substring(0, headerEnd)
                val body = raw.substring(headerEnd + 4)
                val soapAction = Regex("SOAPACTION:\\s*\"[^\"]*#([^\"]+)\"", RegexOption.IGNORE_CASE)
                    .find(hdr)?.groupValues?.get(1) ?: ""
                recordedSoapActions.add(soapAction to body)

                val respXml = buildSoapResponse(soapAction, body)
                val respBytes = respXml.toByteArray(Charsets.UTF_8)
                val httpResp = "HTTP/1.1 200 OK\r\nContent-Type: text/xml; charset=\"utf-8\"\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n"
                val out = s.getOutputStream()
                out.write(httpResp.toByteArray(Charsets.UTF_8))
                out.write(respBytes)
                out.flush()
            }
        }

        private fun escapeXml(s: String): String =
            s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        private fun buildSoapResponse(action: String, body: String): String {
            val inner = when (action) {
                "GetZoneGroupState" -> "<ZoneGroupState>${escapeXml(zoneGroupStateXml)}</ZoneGroupState>"
                "GetTransportInfo" -> "<CurrentTransportState>$transportState</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus>"
                "GetPositionInfo" -> {
                    val resTag = if (resAttrs.isNotEmpty()) "<res $resAttrs>${escapeXml(trackUri)}</res>" else ""
                    val didl = """<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item><dc:title>${escapeXml(title)}</dc:title><dc:creator>${escapeXml(artist)}</dc:creator><upnp:album>${escapeXml(album)}</upnp:album><upnp:albumArtURI>/getaa?u=1</upnp:albumArtURI>$resTag</item></DIDL-Lite>"""
                    "<Track>$trackNumber</Track><TrackDuration>$duration</TrackDuration><TrackMetaData>${escapeXml(didl)}</TrackMetaData><TrackURI>${escapeXml(trackUri)}</TrackURI><RelTime>$relTime</RelTime>"
                }
                "GetTransportSettings" -> "<PlayMode>NORMAL</PlayMode>"
                "GetRemainingSleepTimerDuration" -> "<RemainingSleepTimerDuration></RemainingSleepTimerDuration>"
                "GetVolume" -> "<CurrentVolume>$volume</CurrentVolume>"
                "SetVolume" -> {
                    Regex("<DesiredVolume>(\\d+)</DesiredVolume>").find(body)?.groupValues?.get(1)?.toIntOrNull()?.let { volume = it }
                    ""
                }
                "SetMute" -> {
                    Regex("<DesiredMute>(\\d+)</DesiredMute>").find(body)?.groupValues?.get(1)?.let { muted = (it == "1") }
                    ""
                }
                "Browse" -> {
                    val objectId = Regex("<ObjectID>([^<]*)</ObjectID>").find(body)?.groupValues?.get(1) ?: "Q:0"
                    val start = Regex("<StartingIndex>(\\d+)</StartingIndex>").find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val count = Regex("<RequestedCount>(\\d+)</RequestedCount>").find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 6
                    val sourceList = if (objectId.startsWith("FV:") || objectId.startsWith("SQ:")) favoriteItems else queueItems
                    val slice = sourceList.drop(start).take(count)
                    val itemsXml = slice.mapIndexed { idx, t ->
                        val absNum = start + idx + 1
                        "<item id=\"$objectId/$absNum\"><dc:title>${escapeXml(t)}</dc:title><dc:creator>Artist</dc:creator><upnp:albumArtURI>/getaa?q=$absNum</upnp:albumArtURI><res>x-sonosapi-stream:fav$absNum?sid=254</res></item>"
                    }.joinToString("")
                    val didl = "<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\">$itemsXml</DIDL-Lite>"
                    "<Result>${escapeXml(didl)}</Result><NumberReturned>${slice.size}</NumberReturned>"
                }
                else -> ""
            }
            return "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:${action}Response xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">$inner</u:${action}Response></s:Body></s:Envelope>"
        }

        override fun close() {
            closed = true
            try { server.close() } catch (_: Exception) {}
        }
    }

    private lateinit var master: MockSonosSpeaker
    private lateinit var roam: MockSonosSpeaker
    private lateinit var coverFlow: CoverFlowQueueCoordinator

    @Before
    fun setUp() {
        MediaDiagnostics.resetForTest()
        MediaMonitor.resetForTest()
        SonosMonitor.resetForTest()
        coverFlow = CoverFlowQueueCoordinator()

        master = MockSonosSpeaker("RINCON_MASTER", "Master Bedroom", initialVolume = 20)
        roam = MockSonosSpeaker("RINCON_ROAM2", "Roam 2", initialVolume = 40)

        val zgs = """
            <ZoneGroupState><ZoneGroups><ZoneGroup Coordinator="RINCON_MASTER" ID="G1">
              <ZoneGroupMember UUID="RINCON_MASTER" ZoneName="Master Bedroom" Location="http://${master.ipPort}/xml/device_description.xml"/>
              <ZoneGroupMember UUID="RINCON_ROAM2" ZoneName="Roam 2" Location="http://${roam.ipPort}/xml/device_description.xml"/>
            </ZoneGroup></ZoneGroups></ZoneGroupState>
        """.trimIndent()
        master.zoneGroupStateXml = zgs
        roam.zoneGroupStateXml = zgs
        master.queueItems = (1..25).map { "Queue Track $it" }

        SonosMonitor.registerTestSpeaker(master.ipPort, "Master Bedroom", "RINCON_MASTER", "RINCON_MASTER", isCoordinator = true, volume = 20)
        SonosMonitor.registerTestSpeaker(roam.ipPort, "Roam 2", "RINCON_ROAM2", "RINCON_MASTER", isCoordinator = false, volume = 40)
    }

    @After
    fun tearDown() {
        SonosMonitor.drainExecutorsForTest()
        master.close()
        roam.close()
        SonosMonitor.resetForTest()
        MediaMonitor.resetForTest()
    }

    @Test
    fun sonosToAirPlayBackToSonosUpdatesMetadataQueueAndCoverFlowCleanly() {
        // Phase 1: Playing Sonos Queue Track #2
        master.transportState = "PLAYING"
        master.trackNumber = 2
        master.title = "Queue Track 2"
        master.artist = "Arjit"
        master.album = "Album A"
        master.trackUri = "x-sonos-spotify:spotify%3Atrack%3A2"
        roam.trackUri = "x-rincon:RINCON_MASTER"

        SonosMonitor.pollSpeakersForTest()
        assertTrue(MediaMonitor.currentState.isPlaying)
        assertEquals("Sonos", MediaMonitor.currentState.source)
        assertEquals("Spotify · Sonos", MediaMonitor.currentState.subLabel)
        assertEquals(2, SonosMonitor.getActiveQueueTrackNumber())

        // Also verify audioQuality from DIDL <res> attributes propagates into MediaMonitor
        master.resAttrs = """protocolInfo="http-get:*:audio/flac:*" sampleFrequency="44100" bitsPerSample="16" bitrate="176400""""
        SonosMonitor.pollSpeakersForTest()
        assertEquals("FLAC · 16-bit/44.1kHz · 1411 kbps", MediaMonitor.currentState.audioQuality)

        val d1 = coverFlow.evaluate(MediaMonitor.currentState, isSonosSource = true, hasSonosSpeakers = true)
            as CoverFlowQueueCoordinator.FetchDirective.FetchQueue
        val q1 = SonosMonitor.browseUpcomingQueueSync(6)
        assertTrue(coverFlow.onBrowseResult(d1.epoch, MediaMonitor.currentState.title, SonosMonitor.getActiveQueueTrackNumber(), q1))
        assertEquals(listOf("Queue Track 3", "Queue Track 4", "Queue Track 5"), coverFlow.nextQueueItems.map { it.title })

        // Phase 2: Switch stream to AirPlay -> Sonos (x-sonos-vli:...,airplay)
        master.trackNumber = 0
        master.title = "Dil Se Re"
        master.artist = "A.R. Rahman"
        master.album = ""
        master.trackUri = "x-sonos-vli:RINCON_MASTER:1,airplay:session99"

        SonosMonitor.pollSpeakersForTest()
        assertEquals("AirPlay → Sonos", MediaMonitor.currentState.subLabel)
        assertEquals("Dil Se Re", MediaMonitor.currentState.title)
        assertFalse(MediaMonitor.currentState.canSeek)

        val d2 = coverFlow.evaluate(MediaMonitor.currentState, isSonosSource = true, hasSonosSpeakers = true)
        assertTrue(d2 is CoverFlowQueueCoordinator.FetchDirective.ClearRightWings)
        assertTrue(coverFlow.nextQueueItems.isEmpty())

        // Phase 3: Switch BACK to Sonos Queue at deep index #18 ("Queue Track 18")
        master.trackNumber = 18
        master.title = "Queue Track 18"
        master.artist = "Arjit"
        master.album = "Deep Album"
        master.trackUri = "x-sonos-spotify:spotify%3Atrack%3A18"

        SonosMonitor.pollSpeakersForTest()
        assertEquals("Spotify · Sonos", MediaMonitor.currentState.subLabel)
        assertEquals(18, SonosMonitor.getActiveQueueTrackNumber())
        assertEquals("x-sonos-spotify:spotify%3Atrack%3A18", MediaMonitor.currentState.trackUri)

        val d3 = coverFlow.evaluate(MediaMonitor.currentState, isSonosSource = true, hasSonosSpeakers = true)
            as CoverFlowQueueCoordinator.FetchDirective.FetchQueue
        val q3 = SonosMonitor.browseUpcomingQueueSync(6)
        assertTrue(coverFlow.onBrowseResult(d3.epoch, MediaMonitor.currentState.title, SonosMonitor.getActiveQueueTrackNumber(), q3))
        assertEquals(listOf("Queue Track 19", "Queue Track 20", "Queue Track 21"), coverFlow.nextQueueItems.map { it.title })
    }

    @Test
    fun pausedAirPlayVirtualLineInIsIgnoredAndTwoStoppedPollsClearMediaMonitor() {
        master.transportState = "PLAYING"
        master.title = "AirPlay Live"
        master.artist = "Apple"
        master.trackUri = "x-sonos-vli:RINCON_MASTER:1,airplay:1"
        SonosMonitor.pollSpeakersForTest()
        assertTrue(MediaMonitor.currentState.isPlaying)
        assertEquals("AirPlay Live", MediaMonitor.currentState.title)

        // AirPlay disconnects on Sonos leaving PAUSED_PLAYBACK with x-sonos-vli
        master.transportState = "PAUSED_PLAYBACK"
        SonosMonitor.pollSpeakersForTest()
        // Poll 1 after stop marks not playing
        assertFalse(MediaMonitor.currentState.isPlaying)

        // Poll 2 while still stopped clears MediaMonitor completely (no stuck song!)
        SonosMonitor.pollSpeakersForTest()
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals("", MediaMonitor.currentState.title)
    }

    @Test
    fun activeSendspinDefersSonosAndLogsDiagnosticUntilSendspinClears() {
        MediaMonitor.update(
            isPlaying = true,
            title = "MA Stream",
            artist = "Music Assistant",
            source = "Sendspin",
            packageName = "com.portalhacks.frame"
        )
        master.transportState = "PLAYING"
        master.title = "Background Sonos Track"
        master.artist = "Other"
        master.trackUri = "x-sonos-spotify:track:9"

        SonosMonitor.pollSpeakersForTest()
        // Sendspin wins!
        assertEquals("Sendspin", MediaMonitor.currentState.source)
        assertEquals("MA Stream", MediaMonitor.currentState.title)
        assertTrue(MediaDiagnostics.getEvents().any { it.component == "SonosMonitor" && it.action == "defer" })

        // Sendspin stops -> next Sonos poll promotes Sonos cleanly
        MediaMonitor.clear()
        SonosMonitor.pollSpeakersForTest()
        assertEquals("Sonos", MediaMonitor.currentState.source)
        assertEquals("Background Sonos Track", MediaMonitor.currentState.title)
    }

    @Test
    fun groupedSpeakersScaleVolumePropagateMuteAndNormalizeAcrossBothMockSpeakers() {
        master.transportState = "PLAYING"
        master.title = "Group Anthem"
        master.trackUri = "x-sonos-spotify:1"
        roam.trackUri = "x-rincon:RINCON_MASTER"
        SonosMonitor.pollSpeakersForTest()

        assertEquals(30, SonosMonitor.getActiveGroupAverageVolume())
        assertEquals("Master Bedroom + Roam 2 (2)", SonosMonitor.getActiveGroupLabel())

        // Proportional upward scaling from avg 30 (20 & 40) to avg 60
        SonosMonitor.applyAndSendGroupVolumeForTest(60)
        assertTrue("Master Bedroom should scale upward from 20 toward 60", master.volume > 40)
        assertTrue("Roam 2 should scale upward from 40 toward 75", roam.volume > 55)

        // Parallel Group Mute sends SetMute=1 to BOTH speakers
        SonosMonitor.setActiveGroupMuteForTest(true)
        assertTrue("Master Bedroom must be muted", master.muted)
        assertTrue("Roam 2 must be muted", roam.muted)
        assertTrue(SonosMonitor.isGroupMutedNow())

        // Normalize equalizes & unmutes BOTH speakers to exact target level
        val latch = CountDownLatch(1)
        SonosMonitor.normalizeGroupVolumeAsync(45)
        // Wait briefly for worker pool to finish HTTP SOAP SetMute + SetVolume on both loopback speakers
        val deadline = System.currentTimeMillis() + 2500
        while ((master.volume != 45 || roam.volume != 45 || master.muted || roam.muted) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        latch.countDown()
        assertEquals(45, master.volume)
        assertEquals(45, roam.volume)
        assertFalse(master.muted)
        assertFalse(roam.muted)
    }

    @Test
    fun browseUpcomingQueueBeyondTrack15RequestsStartingIndexOffsetOverSoap() {
        master.transportState = "PLAYING"
        master.trackNumber = 22
        master.title = "Queue Track 22"
        master.trackUri = "x-sonos-spotify:spotify%3Atrack%3A22"
        SonosMonitor.pollSpeakersForTest()

        master.recordedSoapActions.clear()
        val items = SonosMonitor.browseUpcomingQueueSync(6)
        val browseReq = master.recordedSoapActions.firstOrNull { it.first == "Browse" }
        assertTrue("Expected Browse SOAP call", browseReq != null)
        assertTrue("Expected StartingIndex=21 in Browse SOAP request", browseReq!!.second.contains("<StartingIndex>21</StartingIndex>"))
        assertEquals(listOf(22, 23, 24, 25), items.map { it.trackNumber })
    }

    @Test
    fun warmLibraryCachesPreloadsQueueAndFavoritesAndResumesOrPlaysFavoriteFast() {
        master.favoriteItems = listOf("Bollywood Chill", "Morning Jazz")
        SonosMonitor.warmLibraryCachesSync(force = true)

        assertEquals(25, SonosMonitor.getCachedQueue().size)
        assertEquals(listOf("Bollywood Chill", "Morning Jazz"), SonosMonitor.getCachedFavorites().map { it.title })

        // Case 1: Queue has tracks -> resume sends Play directly without SetAVTransportURI
        master.recordedSoapActions.clear()
        SonosMonitor.resumeOrPlayDefaultAsync()
        val playDeadline = System.currentTimeMillis() + 2000
        while (master.recordedSoapActions.none { it.first == "Play" } && System.currentTimeMillis() < playDeadline) {
            Thread.sleep(20)
        }
        assertTrue(master.recordedSoapActions.any { it.first == "Play" })
        assertFalse(master.recordedSoapActions.any { it.first == "SetAVTransportURI" })

        // Case 2: Empty queue + Favorites populated -> sets top Favorite URI and plays immediately
        master.queueItems = emptyList()
        SonosMonitor.resetForTest()
        SonosMonitor.registerTestSpeaker(master.ipPort, "Master Bedroom", "RINCON_MASTER", "RINCON_MASTER", isCoordinator = true, volume = 20)
        SonosMonitor.warmLibraryCachesSync(force = true)
        assertEquals(0, SonosMonitor.getCachedQueue().size)
        assertEquals(listOf("Bollywood Chill", "Morning Jazz"), SonosMonitor.getCachedFavorites().map { it.title })

        master.recordedSoapActions.clear()
        SonosMonitor.resumeOrPlayDefaultAsync()
        val favDeadline = System.currentTimeMillis() + 2000
        while (master.recordedSoapActions.none { it.first == "Play" } && System.currentTimeMillis() < favDeadline) {
            Thread.sleep(20)
        }
        assertTrue(master.recordedSoapActions.any { it.first == "SetAVTransportURI" && it.second.contains("fav1") })
        assertTrue(master.recordedSoapActions.any { it.first == "Play" })
    }
}
