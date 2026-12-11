package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MediaDiagnosticsTest {

    @Before
    fun setUp() {
        MediaDiagnostics.resetForTest()
        MediaMonitor.resetForTest()
        SonosMonitor.resetForTest()
    }

    @Test
    fun ringBufferCapsAtMaxEventsAndPreservesNewestFirstOrder() {
        for (i in 1..150) {
            MediaDiagnostics.record("TestComp", "act_$i", "detail=$i")
        }
        val events = MediaDiagnostics.getEvents()
        assertEquals(MediaDiagnostics.MAX_EVENTS, events.size)
        assertEquals(150L, events.first().seq)
        assertEquals("act_150", events.first().action)
        assertEquals(51L, events.last().seq)
        assertEquals("act_51", events.last().action)
    }

    @Test
    fun mediaMonitorElapsedTicksDoNotFloodTraceBuffer() {
        for (sec in 1..10) {
            MediaMonitor.update(
                isPlaying = true,
                title = "Tum Ho",
                artist = "Mohit Chauhan",
                source = "Sonos",
                subLabel = "Spotify · Sonos",
                elapsedSec = sec,
                durationSec = 300,
                trackUri = "x-sonos-spotify:123"
            )
        }
        val json = MediaDiagnostics.buildDiagnosticsJson()
        val counters = json.getJSONObject("counters")
        assertEquals(10L, counters.getLong("mediaUpdates"))
        val events = MediaDiagnostics.getEvents()
        assertEquals(1, events.size)
        assertEquals("MediaMonitor", events.first().component)
        assertEquals("playing", events.first().action)
    }

    @Test
    fun sonosDeferDeduplicatesRepeatedReasonsUntilStreamChanges() {
        MediaDiagnostics.recordSonosDefer("playing_ctrl:com.spotify.music")
        MediaDiagnostics.recordSonosDefer("playing_ctrl:com.spotify.music")
        MediaDiagnostics.recordSonosDefer("playing_ctrl:com.spotify.music")
        MediaDiagnostics.recordSonosDefer("active_sendspin:Sendspin")

        val deferEvents = MediaDiagnostics.getEvents().filter { it.action == "defer" }
        assertEquals(2, deferEvents.size)
        assertEquals("active_sendspin:Sendspin", deferEvents.first().detail)

        val json = MediaDiagnostics.buildDiagnosticsJson()
        assertEquals(4L, json.getJSONObject("counters").getLong("sonosDefers"))
    }

    @Test
    fun buildDiagnosticsJsonIncludesMediaSonosCoverFlowCountersAndEvents() {
        val cf = CoverFlowQueueCoordinator()
        MediaDiagnostics.coverFlowDiagnosticsProvider = { cf.toDiagnosticsJson() }
        MediaMonitor.update(
            isPlaying = true,
            title = "Dil Se Re",
            artist = "A.R. Rahman",
            source = "Sonos",
            subLabel = "AirPlay → Sonos",
            volume = 35
        )
        MediaDiagnostics.recordSonosPoll()
        MediaDiagnostics.recordCoverFlowTransition("clear_right_wings", "airplay")

        val json = MediaDiagnostics.buildDiagnosticsJson()
        assertEquals("ok", json.getString("status"))
        val media = json.getJSONObject("mediaState")
        assertEquals("Dil Se Re", media.getString("title"))
        assertEquals("AirPlay → Sonos", media.getString("subLabel"))
        assertEquals(35, media.getInt("volume"))
        assertTrue(json.has("sonos"))
        assertTrue(json.has("sendspin"))
        assertTrue(json.has("coverFlow"))
        assertTrue(json.getJSONObject("counters").getLong("sonosPolls") >= 1L)
        assertTrue(json.getJSONArray("events").length() >= 2)
        MediaDiagnostics.coverFlowDiagnosticsProvider = null
    }
}
