package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class DisplayModeAndQuietHoursTest {

    @Test
    fun `manual override persists until next schedule boundary`() {
        val controller = SlideshowOverlayController(android.app.Application())
        val mon10am = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 14, 10, 0, 0) // Monday 10:00
        }
        // First evaluation enters CLOCK_ONLY
        assertEquals(
            SlideshowOverlayController.DisplayMode.CLOCK_ONLY,
            controller.evaluateQuietHours(enabled = true, cal = mon10am)
        )
        // User manually overrides to PHOTOS during the same quiet window
        controller.markManualOverride(mon10am)
        assertNull(controller.evaluateQuietHours(enabled = true, cal = mon10am))

        // Next boundary (Monday 18:00) clears manual override and returns PHOTOS
        val mon6pm = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 14, 18, 0, 0)
        }
        assertEquals(
            SlideshowOverlayController.DisplayMode.PHOTOS,
            controller.evaluateQuietHours(enabled = true, cal = mon6pm)
        )
    }

    @Test
    fun `7 AM auto-recover returns true after overnight manual clock mode`() {
        val controller = SlideshowOverlayController(android.app.Application())
        val nightMs = 1_700_000_000_000L
        controller.setClockOnlyMode(enabled = true, manual = true, nowMs = nightMs)

        assertFalse(controller.shouldAutoRecoverToPhotos(nowHour = 6, nowMs = nightMs + 7_200_000L))
        assertTrue(controller.shouldAutoRecoverToPhotos(nowHour = 7, nowMs = nightMs + 7_200_000L))
    }

    @Test
    fun `formatDualTimezone includes Dublin and India`() {
        val formatted = SlideshowOverlayController.formatDualTimezone(1_700_000_000_000L)
        assertTrue(formatted.contains("Dublin "))
        assertTrue(formatted.contains("India "))
    }

    @Test
    fun `buildDisplayModeDiscoveryPayload exposes photos, clock_only, sleep`() {
        val payload = MqttManager.buildDisplayModeDiscoveryPayload("portal/test", "dev123")
        assertEquals("portal/test/display_mode/state", payload.getString("state_topic"))
        assertEquals("portal/test/display_mode/set", payload.getString("command_topic"))
        val opts = payload.getJSONArray("options")
        assertEquals(4, opts.length())
        assertEquals("photos", opts.getString(0))
        assertEquals("wallpaper", opts.getString(1))
        assertEquals("clock_only", opts.getString(2))
        assertEquals("sleep", opts.getString(3))
    }
}
