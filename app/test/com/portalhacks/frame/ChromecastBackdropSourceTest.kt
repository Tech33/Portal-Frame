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
    fun `offlineFallbackSlides returns 5 bundled landscape slides`() {
        val fallback = ChromecastBackdropSource.offlineFallbackSlides()
        assertEquals(5, fallback.size)
        assertTrue(fallback.all { it.id.startsWith("slides/") })
    }
}
