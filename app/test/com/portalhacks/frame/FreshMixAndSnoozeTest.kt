package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class FreshMixAndSnoozeTest {

    @Test
    fun `buildFreshMixPool preserves all slides without duplicates and mixes buckets`() {
        val now = 1_765_800_000_000L // ~Dec 2025
        val slides = mutableListOf<Slide>()
        // 20 deep archive (old)
        for (i in 1..20) {
            slides.add(Slide("https://example.com/d$i.jpg", null, timeMs = now - 400L * 86_400_000L))
        }
        // 10 recent (last 10 days)
        for (i in 1..10) {
            slides.add(Slide("https://example.com/r$i.jpg", null, timeMs = now - i * 86_400_000L))
        }
        // 5 seasonal (exact same month/day, 2 years ago)
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = now
            add(Calendar.YEAR, -2)
        }
        val seasonalMs = cal.timeInMillis
        for (i in 1..5) {
            slides.add(Slide("https://example.com/s$i.jpg", null, timeMs = seasonalMs))
        }

        val pool = SlideshowController.buildFreshMixPool(slides, nowMs = now)
        assertEquals(slides.size, pool.size)
        assertEquals(slides.size, pool.map { it.id }.toSet().size)

        val head20 = pool.take(20).map { it.id }
        assertTrue(head20.any { it.contains("/d") })
        assertTrue(head20.any { it.contains("/r") })
        assertTrue(head20.any { it.contains("/s") })
    }

    @Test
    fun `extractContinuationToken and unescapeBatchexecutePayload work on batchexecute tail`() {
        val raw = """[["wrb.fr","snDdAe","[[\"AF1QipAbc123\",[\"https:\/\/lh3.googleusercontent.com\/pw\/xyz\",1000,800]],\"CAE_Token_Abcdefghijklmnop123456\"]",null]]"""
        val unescaped = GooglePhotosSource.unescapeBatchexecutePayload(raw)
        val token = GooglePhotosSource.extractContinuationToken(unescaped)
        assertNotNull(token)
        assertEquals("CAE_Token_Abcdefghijklmnop123456", token)
    }

    @Test
    fun `extractSnAcKcPayloadAndNextToken parses real wrb_fr response and next token`() {
        val inner = """[null,[["AF1QipAbc123",["https://lh3.googleusercontent.com/pw/xyz",1000,800]]],"CAE_Next_Page_Token_12345"]"""
        val outer = org.json.JSONArray().put(
            org.json.JSONArray().apply {
                put("wrb.fr")
                put("snAcKc")
                put(inner)
            }
        ).toString()
        val body = ")]}'\n\n$outer"
        val (payload, nextToken) = GooglePhotosSource.extractSnAcKcPayloadAndNextToken(body)
        assertEquals("CAE_Next_Page_Token_12345", nextToken)
        assertTrue(payload.contains("AF1QipAbc123"))

        val status = AlbumCache.formatCachedStatus(512, 1_765_800_000_000L)
        assertTrue(status.startsWith("512 photos cached · Updated "))
    }

    @Test
    fun `extractContinuationToken returns null for real ds1 tail without continuation token`() {
        val realDs1Tail = """
            key: 'ds:1', hash: '2', data:[null,[["AF1QipN2jgj7",["https://lh3.googleusercontent.com/pw/xyz",1000,800],"101428965":[0,"0ialv0lj06vv00000000004a"]}]],0], sideChannel: {}});</script>
        """.trimIndent()
        assertEquals(null, GooglePhotosSource.extractContinuationToken(realDs1Tail))
    }

    @Test
    fun `SnoozedPhotosStore prunes expired entries and filters unsnoozed slides`() {
        val now = 1_700_000_000_000L
        val map = mutableMapOf(
            "active_hide" to now + 10_000L,
            "expired_hide" to now - 10_000L,
        )
        val json = SnoozedPhotosStore.serializeMap(map)
        val parsed = SnoozedPhotosStore.parseMap(json, now)
        assertTrue(parsed.containsKey("active_hide"))
        assertFalse(parsed.containsKey("expired_hide"))

        val slides = listOf(
            Slide("active_hide", null),
            Slide("expired_hide", null),
            Slide("normal", null),
        )
        val filtered = SnoozedPhotosStore.filterUnsnoozed(slides, parsed, now)
        assertEquals(listOf("expired_hide", "normal"), filtered.map { it.id })
    }

    @Test
    fun `fresh_mix is not treated as a descending showcase mode`() {
        assertFalse(ShowcaseCommandParser.isDescendingShowcaseMode("fresh_mix"))
    }

    @Test
    fun `standard shuffle Fisher-Yates deck reaches oldest quartile of 512 photos with zero repeats and persists across restarts`() {
        val now = 1_765_800_000_000L
        val slides = (0 until 512).map { i ->
            Slide("https://example.com/p$i.jpg", null, timeMs = now - i.toLong() * 86_400_000L)
        }
        val oldestQuartileIds = (384 until 512).map { "https://example.com/p$it.jpg" }.toSet()

        val deck1 = ShuffleDeckStore.reconcileDeck(
            persistedIds = emptyList(),
            persistedCursor = 0,
            currentSlides = slides,
            random = java.util.Random(42L),
        )
        assertEquals(512, deck1.ids.size)
        assertEquals(512, deck1.ids.toSet().size)
        assertTrue(
            "Standard shuffle deck must include oldest quartile (384..511)",
            deck1.ids.any { it in oldestQuartileIds },
        )

        // Simulate showing 260 photos, then restarting/refreshing
        val shownBeforeRestart = deck1.ids.take(260)
        val deckAfterRestart = ShuffleDeckStore.reconcileDeck(
            persistedIds = deck1.ids,
            persistedCursor = 260,
            currentSlides = slides,
            random = java.util.Random(99L),
        )
        val remainingAfterRestart = deckAfterRestart.remainingIds()
        assertEquals(512 - 260, remainingAfterRestart.size)
        assertTrue(
            "Remaining deck after restart must not repeat any of the 260 already-shown photos",
            remainingAfterRestart.none { it in shownBeforeRestart.toSet() },
        )
        val fullRun = shownBeforeRestart + remainingAfterRestart
        assertEquals(512, fullRun.toSet().size)
        assertTrue(
            "Full 512-photo run across restart must reach oldest quartile (384..511)",
            fullRun.any { it in oldestQuartileIds },
        )
    }

    @Test
    fun `fresh mix 512-photo run reaches oldest quartile with zero premature repeats`() {
        val now = 1_765_800_000_000L
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        val slides = (0 until 512).map { i ->
            val timeMs = when {
                i < 40 -> now - i.toLong() * 86_400_000L // recent (<60 days)
                i in 40 until 70 -> {
                    cal.timeInMillis = now
                    cal.add(Calendar.YEAR, -2)
                    cal.timeInMillis // seasonal
                }
                else -> now - (100L + i) * 86_400_000L // deep archive including 384..511
            }
            Slide("https://example.com/fm$i.jpg", null, timeMs = timeMs)
        }
        val oldestQuartileIds = (384 until 512).map { "https://example.com/fm$it.jpg" }.toSet()

        val pool = SlideshowController.buildFreshMixPool(slides, nowMs = now, random = java.util.Random(123L))
        assertEquals(512, pool.size)
        assertEquals(512, pool.map { it.id }.toSet().size)
        assertTrue(
            "Fresh Mix must reach oldest quartile (384..511)",
            pool.any { it.id in oldestQuartileIds },
        )
        // Verify older archive photos actually appear in the first 100 slots too (not pushed to the very end)
        assertTrue(
            "Fresh Mix should surface oldest quartile photos early via archive slots",
            pool.take(100).any { it.id in oldestQuartileIds },
        )
    }
}
