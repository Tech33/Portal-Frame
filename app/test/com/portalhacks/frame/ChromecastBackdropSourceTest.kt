package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChromecastBackdropSourceTest {

    @Test
    fun `parseJson parses url, author, location and appends 1280x800 sizing`() {
        val sample = """
            [
              {
                "url": "https://lh3.googleusercontent.com/abc123",
                "author": "Jane Doe",
                "location": "Yosemite"
              }
            ]
        """.trimIndent()
        val slides = ChromecastBackdropSource.parseJson(sample)
        assertEquals(1, slides.size)
        assertEquals("https://lh3.googleusercontent.com/abc123=w1280-h800-no", slides[0].id)
        assertEquals("Yosemite • Jane Doe", slides[0].caption)
        assertEquals("Yosemite", slides[0].location)
    }

    @Test
    fun `parseJson rejects non-HTTPS URLs`() {
        val sample = """
            [
              { "url": "http://insecure.example.com/a.jpg", "author": "Bad" },
              { "url": "https://lh3.googleusercontent.com/good123", "author": "Good" }
            ]
        """.trimIndent()
        val slides = ChromecastBackdropSource.parseJson(sample)
        assertEquals(1, slides.size)
        assertTrue(slides[0].id.startsWith("https://"))
    }

    @Test
    fun `offlineFallbackSlides returns 5 existing bundled landscape slides`() {
        val fallback = ChromecastBackdropSource.offlineFallbackSlides()
        assertEquals(
            listOf(
                "slides/01_canyon.jpg",
                "slides/02_hills.jpg",
                "slides/03_forest.jpg",
                "slides/04_waterfall.jpg",
                "slides/05_valley.jpg",
            ),
            fallback.map { it.id },
        )
    }

    @Test
    fun `shuffleDeckStore isolates chromecast fallback deck key from bundled and albums`() {
        val bundledKey = ShuffleDeckStore.buildDeckKey("shuffle", emptyList())
        val castKey = ShuffleDeckStore.buildDeckKey("shuffle", listOf(ChromecastBackdropSource.DECK_SOURCE_ID))
        val albumKey = ShuffleDeckStore.buildDeckKey("shuffle", listOf("https://photos.app.goo.gl/abc"))
        assertTrue(bundledKey != castKey)
        assertTrue(castKey != albumKey)
        assertTrue(bundledKey != albumKey)
    }
}
