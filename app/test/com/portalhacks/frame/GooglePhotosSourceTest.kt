package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GooglePhotosSourceTest {

    @Test
    fun testUtcZeroTimezoneTimestampIsParsedAndNotDroppedInRecentFilters() {
        val recentTs = System.currentTimeMillis() - 2L * 86400000L // 2 days ago
        val olderTs = recentTs - 40L * 86400000L // 42 days ago (older trip)

        val html = """
            ["AF1QipNewestZeroTz",["https://lh3.googleusercontent.com/pw/newest=w1200-h900",1200,900,null,null,null,null,null,null,[0]],$recentTs,"mediaKey123",0,$recentTs,[1]]
            ["AF1QipOlderNegTz",["https://lh3.googleusercontent.com/pw/older=w1200-h900",1200,900,null,null,null,null,null,null,[0]],$olderTs,"olderKey456",-18000000,$olderTs,[1]]
        """.trimIndent()

        val slides = GooglePhotosSource.parse(html, "Family Album")
        assertEquals(2, slides.size)

        val newest = slides[0]
        assertEquals(recentTs, newest.timeMs)
        assertNull(newest.caption)

        val recentTrip = SlideshowController.filterForShowcase(slides, mode = "recent_trip")
        assertTrue(recentTrip.any { it.id.contains("/newest") })

        val last7Days = SlideshowController.filterForShowcase(slides, mode = "last_7_days")
        assertEquals(1, last7Days.size)
        assertTrue(last7Days[0].id.contains("/newest"))

        val last30Days = SlideshowController.filterForShowcase(slides, mode = "last_30_days")
        assertEquals(1, last30Days.size)
        assertTrue(last30Days[0].id.contains("/newest"))
    }

    @Test
    fun testPositiveAndNegativeTimezoneOffsetsAdjustWallClock() {
        val captureMs = 1794174977781L
        val plusOneHour = 3600000L
        val minusFiveHours = -18000000L

        val ukSummer = "[\"AF1QipUK\",[\"https://lh3.googleusercontent.com/pw/a\",1000,800],$captureMs,\"idA\",$plusOneHour]"
        val usEast = "[\"AF1QipUS\",[\"https://lh3.googleusercontent.com/pw/b\",1000,800],$captureMs,\"idB\",$minusFiveHours]"

        assertEquals(captureMs + plusOneHour, GooglePhotosSource.captureMillis(ukSummer))
        assertEquals(captureMs + minusFiveHours, GooglePhotosSource.captureMillis(usEast))
    }

    @Test
    fun testRelaxedAndFallbackTimestampExtraction() {
        val uploadTs = 1794174977781L
        val nullTzItem = "[\"AF1QipNullTz\",[\"https://lh3.googleusercontent.com/pw/c\",1000,800],$uploadTs,null,null,[0]]"
        val uploadOnlyItem = "[\"AF1QipUploadOnly\",[\"https://lh3.googleusercontent.com/pw/d\",1000,800],0,$uploadTs,[0]]"

        assertEquals(uploadTs, GooglePhotosSource.captureMillis(nullTzItem))
        assertEquals(uploadTs, GooglePhotosSource.captureMillis(uploadOnlyItem))
    }

    @Test
    fun testExtractItemCaptionNeverMatchesJsArraySyntaxBetweenQuotes() {
        val item = """["AF1QipTestKey",["https://lh3.googleusercontent.com/pw/xyz=w1000-h800",1000,800,null,null,null,null,null,null,[0]],1794174977781,"shortKey",0,1794174977781,["internalToken"]]"""
        assertNull(GooglePhotosSource.extractItemCaption(item))
    }

    @Test
    fun testSanitizeCaptionRejectsCorruptFragmentsAndAllowsReadableCaptions() {
        assertNull(Slide.sanitizeCaption(",0,1794174977781,["))
        assertNull(Slide.sanitizeCaption("[1794174977781]"))
        assertNull(Slide.sanitizeCaption("1794174977781"))
        assertNull(Slide.sanitizeCaption("IMG_20261108_215617.jpg"))
        assertNull(Slide.sanitizeCaption("AF1QipSomeKey"))
        assertEquals("Belem Tower", Slide.sanitizeCaption("  Belem Tower  "))
        assertEquals("On this day · 2 years ago", Slide.sanitizeCaption("On this day · 2 years ago"))
    }

    @Test
    fun testOlderCaptureNewlyUploadedSurfacesInRecentlyAddedMode() {
        val oldCaptureTs = 1700000000000L // Nov 2023 photo
        val newUploadTs = 1796158000000L // Uploaded Dec 2026
        val recentCaptureTs = 1795000000000L // Nov 2026 photo

        val html = """
            ["AF1QipOldPhotoNewUpload",["https://lh3.googleusercontent.com/pw/old_reupload=w1200-h900",1200,900],$oldCaptureTs,"k1",0,$newUploadTs,[1]]
            ["AF1QipRecentCapture",["https://lh3.googleusercontent.com/pw/recent_cap=w1200-h900",1200,900],$recentCaptureTs,"k2",0,$recentCaptureTs,[1]]
        """.trimIndent()

        val slides = GooglePhotosSource.parse(html, "Family")
        assertEquals(2, slides.size)

        // Capture-descending places Nov 2026 ahead of Nov 2023
        val sortedByCapture = SlideshowController.sortByCaptureDescending(slides)
        assertTrue(sortedByCapture[0].id.contains("recent_cap"))

        // Recently Added places the Dec 2026 upload of the Nov 2023 photo FIRST
        val recentlyAdded = SlideshowController.filterForShowcase(slides, mode = "recently_added")
        assertEquals(2, recentlyAdded.size)
        assertTrue(recentlyAdded[0].id.contains("old_reupload"))
        assertEquals(oldCaptureTs, recentlyAdded[0].timeMs)
        assertEquals(newUploadTs, recentlyAdded[0].addedMs)
    }
}
