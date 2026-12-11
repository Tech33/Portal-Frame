package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CoverFlowQueueCoordinatorTest {

    private lateinit var coordinator: CoverFlowQueueCoordinator

    @Before
    fun setUp() {
        MediaDiagnostics.resetForTest()
        coordinator = CoverFlowQueueCoordinator()
    }

    private fun fakeBrowseItem(trackNum: Int, title: String = "Track $trackNum"): SonosMonitor.BrowseItem {
        return SonosMonitor.BrowseItem(
            id = "Q:0/$trackNum",
            title = title,
            subtitle = "Artist $trackNum",
            uri = "x-sonos-spotify:spotify%3Atrack%3A$trackNum",
            metaXml = "",
            artUrl = "http://192.168.1.10:1400/getaa?u=$trackNum",
            trackNumber = trackNum
        )
    }

    private fun sonosQueueState(
        title: String = "Kesariya",
        artist: String = "Arijit Singh",
        trackUri: String = "x-sonos-spotify:spotify%3Atrack%3A123",
        subLabel: String = "Spotify · Sonos",
        source: String = "Sonos",
    ): MediaMonitor.State = MediaMonitor.State(
        isPlaying = true,
        title = title,
        artist = artist,
        source = source,
        subLabel = subLabel,
        trackUri = trackUri
    )

    @Test
    fun sonosQueueFlowResolvesUpcomingThreeRightCards() {
        val state = sonosQueueState(title = "Track 2")
        val directive = coordinator.evaluate(state, isSonosSource = true, hasSonosSpeakers = true)
        assertTrue(directive is CoverFlowQueueCoordinator.FetchDirective.FetchQueue)
        val epoch = (directive as CoverFlowQueueCoordinator.FetchDirective.FetchQueue).epoch
        assertTrue(coordinator.queueLoading)

        val items = (1..6).map { fakeBrowseItem(it) }
        val accepted = coordinator.onBrowseResult(epoch, "Track 2", activeQueueTrackNumber = 2, items = items)
        assertTrue(accepted)
        assertFalse(coordinator.queueLoading)
        assertEquals(listOf(3, 4, 5), coordinator.nextQueueItems.map { it.trackNumber })

        val wings = coordinator.computeWingVisibility(listOf(true, true, false))
        assertTrue(wings.hasLeft1)
        assertTrue(wings.hasLeft2)
        assertFalse(wings.hasLeft3)
        assertTrue(wings.hasRight1)
        assertTrue(wings.hasRight2)
        assertTrue(wings.hasRight3)
    }

    @Test
    fun switchingSonosToAirPlayClearsRightWingsAndDropsInflightSonosCallback() {
        // Start fetching Sonos queue
        val d1 = coordinator.evaluate(
            sonosQueueState(title = "Track 2"),
            isSonosSource = true,
            hasSonosSpeakers = true
        ) as CoverFlowQueueCoordinator.FetchDirective.FetchQueue

        // Before Sonos callback finishes, user switches to AirPlay -> Sonos (x-sonos-vli:)
        val airPlayState = sonosQueueState(
            title = "AirPlay Track",
            trackUri = "x-sonos-vli:RINCON_AAA:1,airplay:xyz",
            subLabel = "AirPlay → Sonos"
        )
        val d2 = coordinator.evaluate(airPlayState, isSonosSource = true, hasSonosSpeakers = true)
        assertTrue(d2 is CoverFlowQueueCoordinator.FetchDirective.ClearRightWings)
        assertFalse(coordinator.queueLoading)
        assertTrue(coordinator.nextQueueItems.isEmpty())

        // Stale Sonos queue callback from before switch arrives late — must be dropped!
        val accepted = coordinator.onBrowseResult(
            epoch = d1.epoch,
            currentTitle = "Track 2",
            activeQueueTrackNumber = 2,
            items = (1..6).map { fakeBrowseItem(it) }
        )
        assertFalse(accepted)
        assertTrue(coordinator.nextQueueItems.isEmpty())
    }

    @Test
    fun switchingSonosToAirPlayBackToSonosRestoresRightWingsEvenForSameTitle() {
        val song = "Kesariya"
        // 1. Sonos queue initially playing "Kesariya"
        val d1 = coordinator.evaluate(
            sonosQueueState(title = song, subLabel = "Sonos", trackUri = "x-file-cifs://nas/kesariya.flac"),
            isSonosSource = true,
            hasSonosSpeakers = true
        ) as CoverFlowQueueCoordinator.FetchDirective.FetchQueue
        coordinator.onBrowseResult(
            d1.epoch,
            song,
            activeQueueTrackNumber = 1,
            items = listOf(fakeBrowseItem(1, song), fakeBrowseItem(2, "Next A"), fakeBrowseItem(3, "Next B"))
        )
        assertEquals(listOf("Next A", "Next B"), coordinator.nextQueueItems.map { it.title })

        // 2. Switch to AirPlay playing the EXACT same song title
        val d2 = coordinator.evaluate(
            sonosQueueState(title = song, subLabel = "AirPlay → Sonos", trackUri = "x-sonos-vli:RINCON_1:1,airplay:1"),
            isSonosSource = true,
            hasSonosSpeakers = true
        )
        assertTrue(d2 is CoverFlowQueueCoordinator.FetchDirective.ClearRightWings)
        assertTrue(coordinator.nextQueueItems.isEmpty())
        val airPlayWings = coordinator.computeWingVisibility(listOf(true, false, false))
        assertFalse(airPlayWings.hasRight1)

        // 3. Switch back to Sonos queue on the SAME song title -> must re-fetch & restore right wings!
        val d3 = coordinator.evaluate(
            sonosQueueState(title = song, subLabel = "Sonos", trackUri = "x-file-cifs://nas/kesariya.flac"),
            isSonosSource = true,
            hasSonosSpeakers = true
        )
        assertTrue("Expected FetchQueue after returning from AirPlay on same song title", d3 is CoverFlowQueueCoordinator.FetchDirective.FetchQueue)
        val epoch3 = (d3 as CoverFlowQueueCoordinator.FetchDirective.FetchQueue).epoch
        coordinator.onBrowseResult(
            epoch3,
            song,
            activeQueueTrackNumber = 1,
            items = listOf(fakeBrowseItem(1, song), fakeBrowseItem(2, "Next A"), fakeBrowseItem(3, "Next B"))
        )
        val restoredWings = coordinator.computeWingVisibility(listOf(true, false, false))
        assertTrue(restoredWings.hasRight1)
        assertTrue(restoredWings.hasRight2)
        assertFalse(restoredWings.hasRight3)
    }

    @Test
    fun deepQueueOffsetTrack18ResolvesTracks19Through21() {
        val d = coordinator.evaluate(
            sonosQueueState(title = "Track 18"),
            isSonosSource = true,
            hasSonosSpeakers = true
        ) as CoverFlowQueueCoordinator.FetchDirective.FetchQueue

        val page = (18..23).map { fakeBrowseItem(it) }
        coordinator.onBrowseResult(d.epoch, "Track 18", activeQueueTrackNumber = 18, items = page)
        assertEquals(listOf(19, 20, 21), coordinator.nextQueueItems.map { it.trackNumber })
    }

    @Test
    fun fallbackTitleMatchWorksWhenQueueTrackNumberIsZero() {
        val d = coordinator.evaluate(
            sonosQueueState(title = "Dil Se Re"),
            isSonosSource = true,
            hasSonosSpeakers = true
        ) as CoverFlowQueueCoordinator.FetchDirective.FetchQueue

        val page = listOf(
            fakeBrowseItem(1, "Intro"),
            fakeBrowseItem(2, "dil se re"), // case-insensitive match
            fakeBrowseItem(3, "Chaiyya"),
            fakeBrowseItem(4, "Satrangi")
        )
        coordinator.onBrowseResult(d.epoch, "Dil Se Re", activeQueueTrackNumber = 0, items = page)
        assertEquals(listOf("Chaiyya", "Satrangi"), coordinator.nextQueueItems.map { it.title })
    }

    @Test
    fun emptyBrowseResultRetriesUpToTwiceThenStopsLooping() {
        val s = sonosQueueState(title = "Track 5")

        // Initial fetch returns empty -> retry 1 armed
        val d1 = coordinator.evaluate(s, isSonosSource = true, hasSonosSpeakers = true) as CoverFlowQueueCoordinator.FetchDirective.FetchQueue
        coordinator.onBrowseResult(d1.epoch, "Track 5", activeQueueTrackNumber = 5, items = emptyList())
        assertEquals(1, coordinator.queueRetries)
        assertEquals("", coordinator.queueTrackKey)

        // Retry 1 returns empty -> retry 2 armed
        val d2 = coordinator.evaluate(s, isSonosSource = true, hasSonosSpeakers = true) as CoverFlowQueueCoordinator.FetchDirective.FetchQueue
        coordinator.onBrowseResult(d2.epoch, "Track 5", activeQueueTrackNumber = 5, items = emptyList())
        assertEquals(2, coordinator.queueRetries)
        assertEquals("", coordinator.queueTrackKey)

        // Retry 2 returns empty -> exhausted, keeps cacheKey locked so it doesn't spin endlessly
        val d3 = coordinator.evaluate(s, isSonosSource = true, hasSonosSpeakers = true) as CoverFlowQueueCoordinator.FetchDirective.FetchQueue
        coordinator.onBrowseResult(d3.epoch, "Track 5", activeQueueTrackNumber = 5, items = emptyList())
        assertEquals(2, coordinator.queueRetries)
        assertTrue(coordinator.queueTrackKey.isNotEmpty())

        // Subsequent poll for identical state reuses empty state instead of hammering Sonos
        val d4 = coordinator.evaluate(s, isSonosSource = true, hasSonosSpeakers = true)
        assertTrue(d4 is CoverFlowQueueCoordinator.FetchDirective.ReuseCurrent)
    }

    @Test
    fun lineInAndNonSonosSourcesClearRightWings() {
        val lineIn = sonosQueueState(title = "Turntable", subLabel = "Line-In · Sonos", trackUri = "x-sonos-http:linein.mp3")
        assertTrue(
            coordinator.evaluate(lineIn, isSonosSource = true, hasSonosSpeakers = true)
                is CoverFlowQueueCoordinator.FetchDirective.ClearRightWings
        )

        val spotify = sonosQueueState(title = "Song", source = "Spotify", subLabel = "")
        assertTrue(
            coordinator.evaluate(spotify, isSonosSource = false, hasSonosSpeakers = true)
                is CoverFlowQueueCoordinator.FetchDirective.ClearRightWings
        )
    }

    @Test
    fun diagnosticsJsonReflectsVisibleWingsAndQueueTitles() {
        val d = coordinator.evaluate(sonosQueueState(title = "T1"), isSonosSource = true, hasSonosSpeakers = true) as CoverFlowQueueCoordinator.FetchDirective.FetchQueue
        coordinator.onBrowseResult(d.epoch, "T1", 1, listOf(fakeBrowseItem(1, "T1"), fakeBrowseItem(2, "T2")))
        coordinator.computeWingVisibility(listOf(true, false, false))
        val json = coordinator.toDiagnosticsJson()
        assertTrue(json.getBoolean("allowRightQueue"))
        assertEquals(1, json.getInt("nextQueueCount"))
        assertTrue(json.getJSONObject("visibleWings").getBoolean("left1"))
        assertTrue(json.getJSONObject("visibleWings").getBoolean("right1"))
        assertFalse(json.getJSONObject("visibleWings").getBoolean("right2"))
    }
}
