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
}
