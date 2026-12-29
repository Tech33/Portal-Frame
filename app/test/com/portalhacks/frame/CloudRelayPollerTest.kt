package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudRelayPollerTest {

    @Test
    fun testAlbumUrlRegexExtractsMultipleUrls() {
        val albumUrlRegex = Regex("""https?://(?:photos\.app\.goo\.gl/[^\s,"';|]+|photos\.google\.com/[^\s,"';|]+|share\.icloud\.com/photos/[^\s,"';|]+)""")
        val input = "#setalbum:https://photos.app.goo.gl/AlbumA | https://photos.app.goo.gl/AlbumB\nHere are the trip photos!"

        val urls = albumUrlRegex.findAll(input).map { it.value.trim() }.distinct().toList()
        assertEquals(2, urls.size)
        assertEquals("https://photos.app.goo.gl/AlbumA", urls[0])
        assertEquals("https://photos.app.goo.gl/AlbumB", urls[1])

        var remaining = input
        for (u in urls) remaining = remaining.replace(u, "")
        remaining = remaining.replace("#setalbum:", "").replace("#addalbum:", "").replace("|", "").trim()
        assertEquals("Here are the trip photos!", remaining)
    }

    @Test
    fun testICloudAndGoogleUrlsRecognized() {
        val albumUrlRegex = Regex("""https?://(?:photos\.app\.goo\.gl/[^\s,"';|]+|photos\.google\.com/[^\s,"';|]+|share\.icloud\.com/photos/[^\s,"';|]+)""")
        val input = "#addalbum:https://share.icloud.com/photos/0123XYZ, https://photos.google.com/share/ABC123"
        val urls = albumUrlRegex.findAll(input).map { it.value.trim() }.distinct().toList()

        assertEquals(2, urls.size)
        assertEquals("https://share.icloud.com/photos/0123XYZ", urls[0])
        assertEquals("https://photos.google.com/share/ABC123", urls[1])
    }

    @Test
    fun testChannelSwitchRegex() {
        val channelMatch = Regex("""#(?:channel|setchannel|family):([A-Za-z0-9_.-]+)""", RegexOption.IGNORE_CASE)
            .find("#family:smith_household")
        assertTrue(channelMatch != null)
        assertEquals("smith_household", channelMatch!!.groupValues[1])
    }

    @Test
    fun testRenameRegex() {
        val renameWithTarget = Regex("""#(?:rename|setname):([A-Za-z0-9_.-]+):([^\n\r]+)""", RegexOption.IGNORE_CASE)
            .find("#setname:1A2B:Kitchen Portal")
        assertTrue(renameWithTarget != null)
        assertEquals("1A2B", renameWithTarget!!.groupValues[1])
        assertEquals("Kitchen Portal", renameWithTarget.groupValues[2])

        val renameBroadcastAll = Regex("""#(?:rename|setname):([^\n\r:]+)""", RegexOption.IGNORE_CASE)
            .find("#rename:Living Room")
        assertTrue(renameBroadcastAll != null)
        assertEquals("Living Room", renameBroadcastAll!!.groupValues[1])
    }

    @Test
    fun testShowcaseTagExtraction() {
        val input = "Greetings from Rome! #showcase:italy"
        val hashMatch = Regex("""#(?:showcase:(?:date:)?|date:|showcase:|location:)?([A-Za-z0-9_.-]+)""").find(input)
        assertTrue(hashMatch != null)
        assertEquals("#showcase:italy", hashMatch!!.groupValues[0])
        assertEquals("italy", hashMatch.groupValues[1])

        val displayMsg = input.replace(hashMatch.groupValues[0], "").trim()
        assertEquals("Greetings from Rome!", displayMsg)
    }

    @Test
    fun testOverwriteVsAppendCommandDetection() {
        val setCmd = "#setalbum:https://photos.app.goo.gl/NewAlbum"
        val isSetMatch = Regex("""#(?:setalbum|replacealbum|setalbums):([^\r\n]+)""", RegexOption.IGNORE_CASE).find(setCmd)
        assertTrue(isSetMatch != null)

        val addCmd = "#addalbum:https://photos.app.goo.gl/NewAlbum"
        val isAddMatch = Regex("""#(?:addalbum|addalbums|album):([^\r\n]+)""", RegexOption.IGNORE_CASE).find(addCmd)
        assertTrue(isAddMatch != null)
    }

    @Test
    fun testExclusiveAlbumLogicDisablesRatherThanDeletes() {
        val existingAlbums = mutableListOf("https://photos.app.goo.gl/OldAlbum1", "https://photos.app.goo.gl/OldAlbum2")
        val disabledAlbums = mutableSetOf<String>()
        val incomingUrls = listOf("https://photos.app.goo.gl/NewAlbum")

        // Overwrite logic: disable existing, add incoming, enable incoming
        for (u in existingAlbums) {
            if (u !in incomingUrls) {
                disabledAlbums.add(u)
            }
        }
        for (u in incomingUrls) {
            if (!existingAlbums.contains(u)) {
                existingAlbums.add(u)
            }
            disabledAlbums.remove(u)
        }

        // All 3 albums are still in the list (none deleted!)
        assertEquals(3, existingAlbums.size)
        assertTrue(existingAlbums.contains("https://photos.app.goo.gl/OldAlbum1"))
        assertTrue(existingAlbums.contains("https://photos.app.goo.gl/OldAlbum2"))
        assertTrue(existingAlbums.contains("https://photos.app.goo.gl/NewAlbum"))

        // Old albums are disabled
        assertTrue(disabledAlbums.contains("https://photos.app.goo.gl/OldAlbum1"))
        assertTrue(disabledAlbums.contains("https://photos.app.goo.gl/OldAlbum2"))

        // Only the new album is active for slideshow playback
        val activePlaying = existingAlbums.filter { it !in disabledAlbums }
        assertEquals(1, activePlaying.size)
        assertEquals("https://photos.app.goo.gl/NewAlbum", activePlaying[0])
    }

    @Test
    fun testEnableAllAlbumsCommandDetection() {
        val cmds = listOf("#enableallalbums", "#enableall", "#enablealbums", "  #enableallalbums  ")
        val isEnableMatch = { input: String ->
            val trimmed = input.trim()
            trimmed.equals("#enableallalbums", ignoreCase = true) ||
            trimmed.equals("#enableall", ignoreCase = true) ||
            trimmed.equals("#enablealbums", ignoreCase = true) ||
            trimmed.contains("#enableallalbums") ||
            trimmed.contains("#enableall")
        }
        for (cmd in cmds) {
            assertTrue("Expected $cmd to match enable all albums", isEnableMatch(cmd))
        }
        assertFalse(isEnableMatch("Happy Diwali"))
        assertFalse(isEnableMatch("#showcase:last_7_days"))
    }

    @Test
    fun testNoteWithShowcaseTagBothFiltersCoexist() {
        val input = "Happy Diwali #showcase:last_7_days"
        val trimmed = input.trim()

        val hashMatch = Regex("""#(?:showcase:(?:date:)?|date:|showcase:|location:)([A-Za-z0-9_.-]+)""", RegexOption.IGNORE_CASE).find(trimmed)
            ?: Regex("""#(all|recent_trip|last_7_days|last_30_days|7days|30days)\b""", RegexOption.IGNORE_CASE).find(trimmed)

        assertTrue(hashMatch != null)
        val fullTag = hashMatch!!.groupValues[0]
        val tag = if (hashMatch.groupValues[1].isNotEmpty()) hashMatch.groupValues[1] else fullTag.removePrefix("#")
        val displayMsg = trimmed.replace(fullTag, "").trim()

        assertEquals("last_7_days", tag)
        assertEquals("Happy Diwali", displayMsg)
    }

    @Test
    fun testArbitraryHashtagDoesNotOverrideShowcaseFilter() {
        val input = "Happy Diwali #diwali #family"
        val trimmed = input.trim()

        val hashMatch = Regex("""#(?:showcase:(?:date:)?|date:|showcase:|location:)([A-Za-z0-9_.-]+)""", RegexOption.IGNORE_CASE).find(trimmed)
            ?: Regex("""#(all|recent_trip|last_7_days|last_30_days|7days|30days)\b""", RegexOption.IGNORE_CASE).find(trimmed)

        // #diwali and #family should NOT match the showcase regex
        assertTrue(hashMatch == null)
    }

    @Test
    fun testParseCompanionInstallCommandSupportsSpotifySonosAndCustomUrl() {
        val spotify = CloudRelayPoller.parseCompanionInstallCommand("#install:spotify:abc123")
        assertEquals(CloudRelayPoller.CompanionInstallRequest("spotify", "abc123", null), spotify)

        val sonosDefault = CloudRelayPoller.parseCompanionInstallCommand("#install:sonos")
        assertEquals(CloudRelayPoller.CompanionInstallRequest("sonos", "all", null), sonosDefault)

        val sonosCustom = CloudRelayPoller.parseCompanionInstallCommand("#install:sonos:livingroom|https://example.com/sonos-v16.apk")
        assertEquals(
            CloudRelayPoller.CompanionInstallRequest("sonos", "livingroom", "https://example.com/sonos-v16.apk"),
            sonosCustom
        )

        val customApk = CloudRelayPoller.parseCompanionInstallCommand("#install:apk:abc123|https://example.com/custom.apk")
        assertEquals(
            CloudRelayPoller.CompanionInstallRequest("apk", "abc123", "https://example.com/custom.apk"),
            customApk
        )

        assertTrue(CloudRelayPoller.parseCompanionInstallCommand("#install:apk:abc123") == null)
        assertTrue(CloudRelayPoller.parseCompanionInstallCommand("Happy Birthday!") == null)
    }

    @Test
    fun controlCommandsAreNeverDisplayedAsPersistentBanners() {
        assertTrue(CloudRelayPoller.isControlCommandMessage("#install:sonos:CA80"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#install:spotify:AB12"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#update:CA80"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#sendspin:CA80"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#rename:CA80:Kitchen"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#syncphotos:on"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#reclaim"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#reclaim:3A7F"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#RECLAIM:all"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#syncconfig"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#syncconfig|delay=10000"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#syncconfig:pairs=true"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#wake"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#sleep:3A7F"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#volume:50"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#vol:25"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("#brightness:80"))
        assertTrue(CloudRelayPoller.isControlCommandMessage("__CLEAR__"))

        assertFalse(CloudRelayPoller.isControlCommandMessage("Happy Birthday Mom!"))
        assertFalse(CloudRelayPoller.isControlCommandMessage("Dinner at 7pm #family"))
        assertFalse(CloudRelayPoller.isControlCommandMessage("Reclaiming the backyard garden"))
        assertFalse(CloudRelayPoller.isControlCommandMessage("#syncconfiguration note"))
        assertFalse(CloudRelayPoller.isControlCommandMessage(""))
    }

    @Test
    fun syncedSlideshowPermutationAndSlotsMatchAcrossPortalsWithDifferentInputOrders() {
        val portalASlides = (1..12).map { Slide(id = "photo_$it", caption = null) }
        val portalBSlides = portalASlides.reversed()

        // Same day + shuffled: exact same permutation on both Portals despite reversed fetch order
        val orderA = SlideshowController.computeSyncedPermutation(portalASlides, shuffle = true, epochDay = 20100L)
        val orderB = SlideshowController.computeSyncedPermutation(portalBSlides, shuffle = true, epochDay = 20100L)
        assertEquals(orderA.map { it.id }, orderB.map { it.id })

        // Different day produces a fresh permutation
        val nextDayOrder = SlideshowController.computeSyncedPermutation(portalASlides, shuffle = true, epochDay = 20101L)
        assertTrue(orderA.map { it.id } != nextDayOrder.map { it.id })

        // Unshuffled falls back to canonical ID order
        val sortedA = SlideshowController.computeSyncedPermutation(portalBSlides, shuffle = false, epochDay = 20100L)
        assertEquals(portalASlides.sortedBy { it.id }.map { it.id }, sortedA.map { it.id })

        // Wall-clock slot + alignment delay matches across Portals booting mid-interval
        val intervalMs = 15_000L
        val slotStartMs = 1_765_000_005_000L // exact multiple of 15,000 ms
        val slot1 = SlideshowController.computeSyncedSlideSlotIndex(nowMs = slotStartMs + 2_000L, intervalMs = intervalMs, itemCount = 12)
        val slot2 = SlideshowController.computeSyncedSlideSlotIndex(nowMs = slotStartMs + 14_500L, intervalMs = intervalMs, itemCount = 12)
        val nextSlot = SlideshowController.computeSyncedSlideSlotIndex(nowMs = slotStartMs + 15_000L, intervalMs = intervalMs, itemCount = 12)
        assertEquals(slot1, slot2)
        assertEquals((slot1 + 1) % 12, nextSlot)
        assertEquals(13_000L, SlideshowController.computeSyncedNextDelayMs(nowMs = slotStartMs + 2_000L, intervalMs = intervalMs))
        assertEquals(500L, SlideshowController.computeSyncedNextDelayMs(nowMs = slotStartMs + 14_500L, intervalMs = intervalMs))
    }
}
