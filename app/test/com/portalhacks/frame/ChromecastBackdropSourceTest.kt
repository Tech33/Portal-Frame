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

    @Test
    fun `sizeBackdropUrl avoids double-sizing already sized path URLs`() {
        val alreadySized = "https://lh3.googleusercontent.com/-abc/s1920-w1920-h1080-c/photo.jpg"
        assertEquals(alreadySized, ChromecastBackdropSource.sizeBackdropUrl(alreadySized))

        val bare = "https://lh3.googleusercontent.com/bare123"
        assertEquals(
            "https://lh3.googleusercontent.com/bare123=w1280-h800-no",
            ChromecastBackdropSource.sizeBackdropUrl(bare),
        )
    }

    @Test
    fun `parseJson filters out dead URLs`() {
        val sample = """
            [
              { "url": "https://lh6.googleusercontent.com/dead1.jpg", "author": "Dead" },
              { "url": "https://lh3.googleusercontent.com/dead2", "author": "Dead2" },
              { "url": "https://lh4.googleusercontent.com/alive.jpg", "author": "Alive" }
            ]
        """.trimIndent()
        val dead = setOf(
            "https://lh6.googleusercontent.com/dead1.jpg",
            "https://lh3.googleusercontent.com/dead2=w1280-h800-no",
        )
        val slides = ChromecastBackdropSource.parseJson(sample, dead)
        assertEquals(1, slides.size)
        assertEquals("https://lh4.googleusercontent.com/alive.jpg", slides[0].id)
    }

    @Test
    fun `parseBingJson parses relative and absolute HTTPS URLs and rejects HTTP`() {
        val sample = """
            {
              "images": [
                {
                  "url": "/th?id=OHR.Castle_1920x1080.jpg",
                  "title": "A fortress in the sky",
                  "copyright": "Italy"
                },
                {
                  "url": "https://www.bing.com/th?id=OHR.Dead_1920x1080.jpg",
                  "title": "Dead",
                  "copyright": "None"
                },
                {
                  "url": "http://insecure.example.com/bad.jpg",
                  "title": "Bad"
                }
              ]
            }
        """.trimIndent()
        val dead = setOf("https://www.bing.com/th?id=OHR.Dead_1920x1080.jpg")
        val slides = ChromecastBackdropSource.parseBingJson(sample, dead)
        assertEquals(1, slides.size)
        assertEquals("https://www.bing.com/th?id=OHR.Castle_1920x1080.jpg", slides[0].id)
        assertEquals("A fortress in the sky • Italy", slides[0].caption)
        assertEquals("A fortress in the sky", slides[0].location)
    }

    @Test
    fun `ImageLoader tracks permanent HTTP errors and ignores transient codes`() {
        val url404 = "https://lh6.googleusercontent.com/test_404.jpg"
        val url503 = "https://lh6.googleusercontent.com/test_503.jpg"
        ImageLoader.recordPermanentHttpError(url404, 404)
        ImageLoader.recordPermanentHttpError(url503, 503)

        assertEquals(404, ImageLoader.consumePermanentHttpError(url404))
        assertEquals(null, ImageLoader.consumePermanentHttpError(url404)) // cleared after consume
        assertEquals(null, ImageLoader.consumePermanentHttpError(url503)) // transient ignored
    }
}
