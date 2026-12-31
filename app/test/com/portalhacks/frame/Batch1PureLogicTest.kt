package com.portalhacks.frame

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Batch 1: Fast pure-JVM unit tests for parsing, URL/token handling, caching,
 * and partition/redirect state transitions across core providers and clients.
 */
class Batch1PureLogicTest {

    @Before
    fun setUp() {
        ApplePhotosSource.postOverride = null
        LyricsClient.clearCache()
    }

    @After
    fun tearDown() {
        ApplePhotosSource.postOverride = null
        LyricsClient.clearCache()
    }

    // -----------------------------------------------------------------------
    // ApplePhotosSource
    // -----------------------------------------------------------------------

    @Test
    fun applePhotosMatchesValidAndRejectsInvalidUrls() {
        assertTrue(ApplePhotosSource.matches("https://www.icloud.com/sharedalbum/#B0z5qAGN1J123"))
        assertTrue(ApplePhotosSource.matches("https://share.icloud.com/photos/0aBc123XyZ"))
        assertFalse(ApplePhotosSource.matches("http://www.icloud.com/sharedalbum/#B0z5qAGN1J123"))
        assertFalse(ApplePhotosSource.matches("https://photos.app.goo.gl/abc"))
        assertEquals("iCloud", ApplePhotosSource.displayName)
    }

    @Test
    fun applePhotosExtractTokenHandlesBothFormatsAndMissingToken() {
        assertEquals("B0z5qAGN1J123", ApplePhotosSource.extractToken("https://www.icloud.com/sharedalbum/#B0z5qAGN1J123"))
        assertEquals("B0z5qAGN1J123", ApplePhotosSource.extractToken("https://www.icloud.com/sharedalbum/#B0z5qAGN1J123?foo=bar"))
        assertEquals("0aBc123XyZ", ApplePhotosSource.extractToken("https://share.icloud.com/photos/0aBc123XyZ/extra"))
        assertNull(ApplePhotosSource.extractToken("https://www.icloud.com/sharedalbum/#"))
        assertNull(ApplePhotosSource.extractToken("https://www.icloud.com/sharedalbum/"))
        assertNull(ApplePhotosSource.extractToken("https://share.icloud.com/photos/"))
        assertNull(ApplePhotosSource.extractToken("https://example.com/album"))
    }

    @Test
    fun applePhotosParseDateHandlesIsoMalformedAndEmpty() {
        assertEquals(Slide.NO_DATE, ApplePhotosSource.parseDate(null))
        assertEquals(Slide.NO_DATE, ApplePhotosSource.parseDate(""))
        assertEquals(Slide.NO_DATE, ApplePhotosSource.parseDate("2024-04"))
        assertEquals(Slide.NO_DATE, ApplePhotosSource.parseDate("not-a-valid-iso-date-string"))
        val ts = ApplePhotosSource.parseDate("2024-04-11T10:30:00Z")
        assertTrue("Expected positive epoch millis, got $ts", ts > 1_700_000_000_000L)
    }

    @Test
    fun applePhotosFetchHandles330HeaderRedirectAndParsesLargestDerivative() {
        val calls = mutableListOf<String>()
        ApplePhotosSource.postOverride = { url, _ ->
            calls.add(url)
            when {
                url.startsWith("https://p01-sharedstreams.icloud.com/") && url.endsWith("webstream") ->
                    Triple(330, "{}", "p99-sharedstreams.icloud.com")
                url.startsWith("https://p99-sharedstreams.icloud.com/") && url.endsWith("webstream") ->
                    Triple(
                        200,
                        """
                        {
                          "streamName": "Summer Trip",
                          "photos": [
                            {
                              "photoGuid": "vid-1",
                              "mediaAssetType": "video",
                              "derivatives": {"d1": {"width": "1920", "height": "1080", "checksum": "cvid"}}
                            },
                            {
                              "photoGuid": "no-cs",
                              "derivatives": {"d1": {"width": "100", "height": "100", "checksum": ""}}
                            },
                            {
                              "photoGuid": "img-1",
                              "caption": "Sunset",
                              "dateCreated": "2025-07-04T20:15:00Z",
                              "derivatives": {
                                "small": {"width": "400", "height": "300", "checksum": "cs-small"},
                                "large": {"width": "1200", "height": "1600", "checksum": "cs-large"}
                              }
                            },
                            {
                              "photoGuid": "img-2",
                              "batchDescription": "Beach batch",
                              "dateCreated": "2025-07-05T10:00:00Z",
                              "derivatives": {
                                "only": {"width": "2000", "height": "1000", "checksum": "cs-two"}
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                        ""
                    )
                url.endsWith("webasseturls") ->
                    Triple(
                        200,
                        """
                        {
                          "locations": {
                            "loc1": {"scheme": "https", "hosts": ["cvws.icloud-content.com"]}
                          },
                          "items": {
                            "cs-large": {"url_location": "loc1", "url_path": "/B/large.jpg"},
                            "cs-two": {"url_location": "loc1", "url_path": "/B/two.jpg"},
                            "cs-orphan": {"url_location": "missing", "url_path": "/B/nope.jpg"}
                          }
                        }
                        """.trimIndent(),
                        ""
                    )
                else -> Triple(404, "", "")
            }
        }

        val album = ApplePhotosSource.fetch("https://www.icloud.com/sharedalbum/#B0zTest123")
        assertEquals("Summer Trip", album.title)
        assertEquals(2, album.slides.size)
        // Sorted descending by capture date: img-2 (July 5) before img-1 (July 4)
        assertEquals("https://cvws.icloud-content.com/B/two.jpg", album.slides[0].id)
        assertEquals("Beach batch", album.slides[0].caption)
        assertFalse(album.slides[0].portrait)
        assertEquals("https://cvws.icloud-content.com/B/large.jpg", album.slides[1].id)
        assertEquals("Sunset", album.slides[1].caption)
        assertTrue(album.slides[1].portrait)
        assertEquals("Summer Trip", album.slides[1].location)
        assertEquals(3, calls.size)
    }

    @Test
    fun applePhotosFetchHandles330BodyFallbackAndFailureModes() {
        // 330 redirect using JSON body X-Apple-MMe-Host
        ApplePhotosSource.postOverride = { url, _ ->
            if (url.startsWith("https://p01-")) {
                Triple(330, """{"X-Apple-MMe-Host":"p42-sharedstreams.icloud.com"}""", "")
            } else if (url.endsWith("webstream")) {
                Triple(200, """{"streamName":"Empty","photos":[]}""", "")
            } else {
                Triple(200, """{}""", "")
            }
        }
        val empty = ApplePhotosSource.fetch("https://share.icloud.com/photos/Tok42")
        assertEquals("Empty", empty.title)
        assertTrue(empty.slides.isEmpty())

        // 330 missing host -> throws IOException
        ApplePhotosSource.postOverride = { _, _ -> Triple(330, "{bad-json", "") }
        expectIOException("missing host") {
            ApplePhotosSource.fetch("https://share.icloud.com/photos/Tok42")
        }

        // 330 redirect loop -> throws IOException
        ApplePhotosSource.postOverride = { _, _ -> Triple(330, "{}", "p99-sharedstreams.icloud.com") }
        expectIOException("redirect loop") {
            ApplePhotosSource.fetch("https://share.icloud.com/photos/Tok42")
        }

        // Non-200 webstream -> throws IOException
        ApplePhotosSource.postOverride = { _, _ -> Triple(404, "", "") }
        expectIOException("http 404") {
            ApplePhotosSource.fetch("https://share.icloud.com/photos/Tok42")
        }

        // Missing token -> throws IOException
        expectIOException("no iCloud album token") {
            ApplePhotosSource.fetch("https://www.icloud.com/sharedalbum/")
        }

        // Non-200 webasseturls -> throws IOException
        ApplePhotosSource.postOverride = { url, _ ->
            if (url.endsWith("webstream")) {
                Triple(
                    200,
                    """{"streamName":"Fail","photos":[{"photoGuid":"g1","derivatives":{"d":{"width":"10","height":"10","checksum":"c1"}}}]}""",
                    ""
                )
            } else {
                Triple(503, "", "")
            }
        }
        expectIOException("webasseturls http 503") {
            ApplePhotosSource.fetch("https://share.icloud.com/photos/Tok42")
        }
    }

    // -----------------------------------------------------------------------
    // LyricsClient
    // -----------------------------------------------------------------------

    @Test
    fun lyricsClientParseLrcHandlesFractionalLengthsMultiTimestampsAndUnicode() {
        assertTrue(LyricsClient.parseLrc(null).isEmpty())
        assertTrue(LyricsClient.parseLrc("   \n  ").isEmpty())

        val raw = """
            not a lyric line
            [01:02]   
            [00:10.5]First line tenths
            [00:05.25][00:20.125]Repeated नमस्ते
            [00:01]Start no frac
        """.trimIndent()
        val parsed = LyricsClient.parseLrc(raw)
        assertEquals(4, parsed.size)
        assertEquals(LyricsClient.LyricLine(1_000L, "Start no frac"), parsed[0])
        assertEquals(LyricsClient.LyricLine(5_250L, "Repeated नमस्ते"), parsed[1])
        assertEquals(LyricsClient.LyricLine(10_500L, "First line tenths"), parsed[2])
        assertEquals(LyricsClient.LyricLine(20_125L, "Repeated नमस्ते"), parsed[3])
    }

    @Test
    fun lyricsClientFindActiveLineIndexHandlesBoundaries() {
        assertEquals(-1, LyricsClient.findActiveLineIndex(emptyList(), 500L))
        val lines = listOf(
            LyricsClient.LyricLine(1_000L, "a"),
            LyricsClient.LyricLine(5_000L, "b"),
            LyricsClient.LyricLine(9_000L, "c"),
        )
        assertEquals(-1, LyricsClient.findActiveLineIndex(lines, 999L))
        assertEquals(0, LyricsClient.findActiveLineIndex(lines, 1_000L))
        assertEquals(0, LyricsClient.findActiveLineIndex(lines, 4_999L))
        assertEquals(1, LyricsClient.findActiveLineIndex(lines, 5_000L))
        assertEquals(2, LyricsClient.findActiveLineIndex(lines, 12_000L))
    }

    @Test
    fun lyricsClientParseResponseJsonUrlAndCache() {
        val synced = LyricsClient.parseResponseJson(
            """{"instrumental":false,"syncedLyrics":"[00:02.00]Hello","plainLyrics":"Fallback"}"""
        )
        assertTrue(synced.isSynced)
        assertFalse(synced.isEmpty)
        assertTrue(synced.plainLines.isEmpty())

        val plain = LyricsClient.parseResponseJson(
            """{"instrumental":false,"syncedLyrics":null,"plainLyrics":"Line 1\n\n  Line 2  "}"""
        )
        assertFalse(plain.isSynced)
        assertEquals(listOf("Line 1", "Line 2"), plain.plainLines)
        assertFalse(plain.notFound)

        val inst = LyricsClient.parseResponseJson("""{"instrumental":true}""")
        assertTrue(inst.instrumental)
        assertFalse(inst.isEmpty)
        assertFalse(inst.notFound)

        val empty = LyricsClient.parseResponseJson("""{"instrumental":false,"syncedLyrics":"","plainLyrics":""}""")
        assertTrue(empty.isEmpty)
        assertTrue(empty.notFound)

        val url = LyricsClient.buildRequestUrl("Artist One", "Song Two", "Album Three", 215)
        assertTrue(url.startsWith("https://lrclib.net/api/get?"))
        assertTrue(url.contains("artist_name=Artist+One"))
        assertTrue(url.contains("track_name=Song+Two"))
        assertTrue(url.contains("album_name=Album+Three"))
        assertTrue(url.contains("duration=215"))

        val minimalUrl = LyricsClient.buildRequestUrl("A", "B", "   ", 0)
        assertFalse(minimalUrl.contains("album_name="))
        assertFalse(minimalUrl.contains("duration="))

        // Cache key normalization + get/put/LRU eviction (>40 entries)
        assertEquals("a|b|c", LyricsClient.buildCacheKey(" A ", "B", " c"))
        for (i in 0 until 45) {
            LyricsClient.putCacheForTest("art$i", "title$i", "", inst)
        }
        assertNull("Oldest entry should be evicted by LRU", LyricsClient.getCached("art0", "title0", ""))
        assertNotNull("Newest entry should remain cached", LyricsClient.getCached("art44", "title44", ""))
    }

    // -----------------------------------------------------------------------
    // GooglePhotosSource
    // -----------------------------------------------------------------------

    @Test
    fun googlePhotosSourceMatchesAndPayloadHelpers() {
        assertTrue(GooglePhotosSource.matches("https://photos.app.goo.gl/xyz"))
        assertTrue(GooglePhotosSource.matches("https://photos.google.com/share/abc"))
        assertFalse(GooglePhotosSource.matches("https://www.icloud.com/sharedalbum/#abc"))
        assertEquals("Google Photos", GooglePhotosSource.displayName)

        // unescapeBatchexecutePayload
        assertEquals(
            "\"a/b/c=1&d=2\"",
            GooglePhotosSource.unescapeBatchexecutePayload("""\"a\\/b\/c\u003d1\u0026d\u003d2\""""),
        )

        // extractSnAcKcPayloadAndNextToken edge cases
        expectIOException("Unexpected album paging response") {
            GooglePhotosSource.extractSnAcKcPayloadAndNextToken("no bracket here")
        }
        expectIOException("Album paging returned no photos") {
            GooglePhotosSource.extractSnAcKcPayloadAndNextToken("""[["other.rpc","snAcKc","[]"]]""")
        }
        val (payload, nextTok) = GooglePhotosSource.extractSnAcKcPayloadAndNextToken(
            ")]}'\n" + """[["wrb.fr","snAcKc","[null,[],\"NEXT_TOKEN_1234567890\"]"]]"""
        )
        assertTrue(payload.contains("NEXT_TOKEN_1234567890"))
        assertEquals("NEXT_TOKEN_1234567890", nextTok)

        // extractContinuationToken scoped to ds:1 vs raw payload
        val htmlWithFooterNoise = """
            <script>AF_initDataCallback({key: 'ds:1', data:[[["lh3.googleusercontent.com/p1"]],"VALID_CONT_TOKEN_1234"]});</script>
            <script>var other = [["a"],"FOOTER_NOISE_TOKEN_9999999999"];</script>
        """.trimIndent()
        assertEquals("VALID_CONT_TOKEN_1234", GooglePhotosSource.extractContinuationToken(htmlWithFooterNoise))
        assertNull(GooglePhotosSource.extractContinuationToken("plain text with no token"))
    }

    private fun expectIOException(expectedSubstring: String, block: () -> Unit) {
        try {
            block()
            fail("Expected IOException containing '$expectedSubstring'")
        } catch (e: IOException) {
            assertTrue(
                "Expected IOException containing '$expectedSubstring', got: ${e.message}",
                e.message?.contains(expectedSubstring, ignoreCase = true) == true,
            )
        }
    }
}
