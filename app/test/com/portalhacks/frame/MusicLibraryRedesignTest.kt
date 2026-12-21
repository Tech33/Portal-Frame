package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicLibraryRedesignTest {

    @Test
    fun visibleSections_sonosOnly_hidesNasAlbumsAndArtists() {
        val caps = SonosMonitor.LibraryCapabilities(hasNasFolders = false, hasLocalIndex = false)
        val sections = MusicLibraryLogic.visibleSections(caps)
        assertEquals(
            listOf(
                SonosLibrarySection.FAVORITES,
                SonosLibrarySection.PLAYLISTS,
                SonosLibrarySection.QUEUE,
            ),
            sections,
        )
    }

    @Test
    fun visibleSections_sonosWithNasOnly_showsNasAndHidesAlbumsArtists() {
        val caps = SonosMonitor.LibraryCapabilities(hasNasFolders = true, hasLocalIndex = false)
        val sections = MusicLibraryLogic.visibleSections(caps)
        assertTrue(SonosLibrarySection.NAS_FOLDERS in sections)
        assertFalse(SonosLibrarySection.ALBUMS in sections)
        assertFalse(SonosLibrarySection.ARTISTS in sections)
    }

    @Test
    fun visibleSections_sonosWithNasAndIndex_showsAllSections() {
        val caps = SonosMonitor.LibraryCapabilities(hasNasFolders = true, hasLocalIndex = true)
        val sections = MusicLibraryLogic.visibleSections(caps)
        assertEquals(SonosLibrarySection.entries, sections)
    }

    @Test
    fun fallbackSectionIfHidden_fallsBackToFavoritesWhenNasHidden() {
        val visible = listOf(
            SonosLibrarySection.FAVORITES,
            SonosLibrarySection.PLAYLISTS,
            SonosLibrarySection.QUEUE,
        )
        assertEquals(
            SonosLibrarySection.FAVORITES,
            MusicLibraryLogic.fallbackSectionIfHidden(SonosLibrarySection.NAS_FOLDERS, visible),
        )
        assertEquals(
            SonosLibrarySection.PLAYLISTS,
            MusicLibraryLogic.fallbackSectionIfHidden(SonosLibrarySection.PLAYLISTS, visible),
        )
    }

    @Test
    fun resolveInitialSource_fallsBackToSonosWhenSavedMaIsUnconfigured() {
        assertEquals(
            MusicLibrarySource.SONOS,
            MusicLibraryLogic.resolveInitialSource(
                savedSourceName = MusicLibrarySource.MUSIC_ASSISTANT.name,
                isMusicAssistantConfigured = false,
            ),
        )
        assertEquals(
            MusicLibrarySource.MUSIC_ASSISTANT,
            MusicLibraryLogic.resolveInitialSource(
                savedSourceName = MusicLibrarySource.MUSIC_ASSISTANT.name,
                isMusicAssistantConfigured = true,
            ),
        )
        assertEquals(
            MusicLibrarySource.SONOS,
            MusicLibraryLogic.resolveInitialSource(
                savedSourceName = null,
                isMusicAssistantConfigured = true,
            ),
        )
    }

    @Test
    fun searchPlaceholder_matchesCapabilities() {
        val noNas = SonosMonitor.LibraryCapabilities(hasNasFolders = false, hasLocalIndex = false)
        val withNas = SonosMonitor.LibraryCapabilities(hasNasFolders = true, hasLocalIndex = false)

        assertEquals(
            "Search Favorites & Playlists...",
            MusicLibraryLogic.searchPlaceholder(MusicLibrarySource.SONOS, noNas, isMusicAssistantConfigured = false),
        )
        assertEquals(
            "Search NAS & Favorites...",
            MusicLibraryLogic.searchPlaceholder(MusicLibrarySource.SONOS, withNas, isMusicAssistantConfigured = false),
        )
        assertEquals(
            "Search NAS, Favorites, Streaming...",
            MusicLibraryLogic.searchPlaceholder(
                MusicLibrarySource.MUSIC_ASSISTANT,
                withNas,
                isMusicAssistantConfigured = true,
            ),
        )
    }

    @Test
    fun breadcrumbs_pushDedupAndPopMultipleLevels() {
        var stack = emptyList<BrowseNavEntry>()
        val level1 = BrowseNavEntry("S://NAS/Hindi FLAC", "Hindi FLAC")
        val level2 = BrowseNavEntry("S://NAS/Hindi FLAC/Jagjit Singh", "Jagjit Singh")
        val level3 = BrowseNavEntry("S://NAS/Hindi FLAC/Jagjit Singh/Marasim", "Marasim")

        stack = MusicLibraryLogic.pushBreadcrumb(stack, level1)
        // Rapid double-tap dedup
        stack = MusicLibraryLogic.pushBreadcrumb(stack, level1)
        assertEquals(1, stack.size)

        stack = MusicLibraryLogic.pushBreadcrumb(stack, level2)
        stack = MusicLibraryLogic.pushBreadcrumb(stack, level3)
        assertEquals(3, stack.size)

        val popped = MusicLibraryLogic.popToBreadcrumb(stack, 0)
        assertEquals(listOf(level1), popped)
        assertEquals(emptyList<BrowseNavEntry>(), MusicLibraryLogic.popToBreadcrumb(stack, -1))
    }

    @Test
    fun shouldPauseIdleTimer_pausesForAllInteractiveStates() {
        assertFalse(
            MusicLibraryLogic.shouldPauseIdleTimer(
                isSearchFocused = false,
                isImeVisible = false,
                isLoading = false,
                isSourceDropdownOpen = false,
                isSpeakerPickerOpen = false,
            ),
        )
        assertTrue(MusicLibraryLogic.shouldPauseIdleTimer(true, false, false, false, false))
        assertTrue(MusicLibraryLogic.shouldPauseIdleTimer(false, true, false, false, false))
        assertTrue(MusicLibraryLogic.shouldPauseIdleTimer(false, false, true, false, false))
        assertTrue(MusicLibraryLogic.shouldPauseIdleTimer(false, false, false, true, false))
        assertTrue(MusicLibraryLogic.shouldPauseIdleTimer(false, false, false, false, true))
        assertTrue(
            MusicLibraryLogic.shouldPauseIdleTimer(
                isSearchFocused = false,
                isImeVisible = false,
                isLoading = false,
                isSourceDropdownOpen = false,
                isSpeakerPickerOpen = false,
                isVolumeDialOpen = true,
                isTwistRingActive = false,
            ),
        )
        assertTrue(
            MusicLibraryLogic.shouldPauseIdleTimer(
                isSearchFocused = false,
                isImeVisible = false,
                isLoading = false,
                isSourceDropdownOpen = false,
                isSpeakerPickerOpen = false,
                isVolumeDialOpen = false,
                isTwistRingActive = true,
            ),
        )
    }

    @Test
    fun parseDidlBrowseItems_unescapesSpecialCharsAndDetectsCodec() {
        val xml = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
              <container id="S://NAS/R&amp;B/Bob&apos;s Mix" parentID="S:" restricted="true">
                <dc:title>R&amp;B &amp; Soul</dc:title>
                <upnp:class>object.container.storageFolder</upnp:class>
              </container>
              <item id="S://NAS/Hindi FLAC/track1.flac" parentID="S://NAS/Hindi FLAC" restricted="true">
                <dc:title>Tum Itna Jo</dc:title>
                <dc:creator>Jagjit Singh</dc:creator>
                <upnp:class>object.item.audioItem.musicTrack</upnp:class>
                <res protocolInfo="x-file-cifs:*:audio/flac:*" duration="0:05:12">x-file-cifs://nas/music/Tum%20Itna%20Jo.flac</res>
              </item>
            </DIDL-Lite>
        """.trimIndent()

        val items = SonosMonitor.parseDidlBrowseItems(xml, "192.168.50.10", 0)
        assertEquals(2, items.size)

        val folder = items[0]
        assertTrue(folder.isContainer)
        assertEquals("S://NAS/R&B/Bob's Mix", folder.id)
        assertEquals("R&B & Soul", folder.title)
        assertTrue(MusicLibraryLogic.isItemFolder(folder))

        val track = items[1]
        assertFalse(track.isContainer)
        assertEquals("FLAC", track.codecLabel)
        assertEquals(312, track.durationSec)
        assertFalse(MusicLibraryLogic.isItemFolder(track))
    }

    @Test
    fun parseDidlBrowseItems_emptyDidlReturnsEmptyList() {
        val items = SonosMonitor.parseDidlBrowseItems("<DIDL-Lite></DIDL-Lite>", "192.168.50.10", 0)
        assertTrue(items.isEmpty())
    }

    @Test
    fun formatDuration_handlesZeroAndPositive() {
        assertEquals("", MusicLibraryLogic.formatDurationSec(0))
        assertEquals("5:12", MusicLibraryLogic.formatDurationSec(312))
        assertEquals("0:00", MusicLibraryLogic.formatDurationMs(0L))
        assertEquals("3:05", MusicLibraryLogic.formatDurationMs(185_000L))
    }

    @Test
    fun filterItems_matchesTitleSubtitleAndCodec() {
        val items = listOf(
            SonosMonitor.BrowseItem("1", "Tum Itna Jo", "Jagjit Singh", "uri1", "", "", 1, codecLabel = "FLAC"),
            SonosMonitor.BrowseItem("2", "Shape of You", "Ed Sheeran", "uri2", "", "", 2, codecLabel = "MP3"),
        )
        assertEquals(1, MusicLibraryLogic.filterItems(items, "flac").size)
        assertEquals(1, MusicLibraryLogic.filterItems(items, "jagjit").size)
        assertEquals(1, MusicLibraryLogic.filterItems(items, "shape").size)
        assertEquals(2, MusicLibraryLogic.filterItems(items, "").size)
    }

    @Test
    fun parseDidlBrowseItems_nasContainerWithResUriIsStillFolder() {
        val xml = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
              <container id="S://192.168.50.222/Music" parentID="S:" restricted="true">
                <dc:title>//192.168.50.222/Music</dc:title>
                <upnp:class>object.container</upnp:class>
                <res protocolInfo="x-rincon-playlist:*:*:*">x-file-cifs://192.168.50.222/Music</res>
              </container>
              <item id="S://192.168.50.222/Music/song.flac" parentID="S://192.168.50.222/Music" restricted="true">
                <dc:title>Test Song</dc:title>
                <dc:creator>Test Artist</dc:creator>
                <upnp:class>object.item.audioItem.musicTrack</upnp:class>
                <res protocolInfo="x-file-cifs:*:audio/flac:*" duration="0:03:30">x-file-cifs://192.168.50.222/Music/song.flac</res>
              </item>
            </DIDL-Lite>
        """.trimIndent()

        val items = SonosMonitor.parseDidlBrowseItems(xml, "192.168.50.10", 0)
        assertEquals(2, items.size)
        assertTrue(items[0].isContainer)
        assertTrue(MusicLibraryLogic.isItemFolder(items[0]))
        assertFalse(items[1].isContainer)
        assertFalse(MusicLibraryLogic.isItemFolder(items[1]))
    }

    @Test
    fun singleShareAutoDrill_drillsWhenSingleContainerOnNasRoot() {
        val singleShare = SonosMonitor.BrowseItem(
            id = "S://192.168.50.222/Music",
            title = "//192.168.50.222/Music",
            subtitle = "Sonos",
            uri = "x-file-cifs://192.168.50.222/Music",
            metaXml = "",
            artUrl = "",
            trackNumber = 1,
            isContainer = true,
            upnpClass = "object.container",
        )
        val target = MusicLibraryLogic.singleShareAutoDrillTarget("S:", listOf(singleShare), totalMatches = 1)
        assertEquals(singleShare, target)
    }

    @Test
    fun singleShareAutoDrill_doesNotDrillForMultipleSharesOrNonNasRoot() {
        val share1 = SonosMonitor.BrowseItem(
            id = "S://nas/Music",
            title = "//nas/Music",
            subtitle = "Sonos",
            uri = "",
            metaXml = "",
            artUrl = "",
            trackNumber = 1,
            isContainer = true,
            upnpClass = "object.container",
        )
        val share2 = share1.copy(id = "S://nas/HiRes", title = "//nas/HiRes", trackNumber = 2)
        assertEquals(null, MusicLibraryLogic.singleShareAutoDrillTarget("S:", listOf(share1, share2), totalMatches = 2))
        assertEquals(null, MusicLibraryLogic.singleShareAutoDrillTarget("S://nas/Music", listOf(share1), totalMatches = 1))
        assertEquals(null, MusicLibraryLogic.singleShareAutoDrillTarget("FV:2", listOf(share1), totalMatches = 1))
    }
}
