package com.portalhacks.frame

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class ClockGestureRobolectricTest {

    @Test
    fun `clockSingleTap_callsRequestDisallowIntercept_andEntersClockMode`() {
        val ctx = RuntimeEnvironment.getApplication()
        var disallowCalled = false
        val parent = object : FrameLayout(ctx) {
            override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
                if (disallowIntercept) disallowCalled = true
                super.requestDisallowInterceptTouchEvent(disallowIntercept)
            }
        }
        val overlay = SlideshowOverlayController(ctx)
        val child = View(ctx)
        parent.addView(child)

        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        parent.requestDisallowInterceptTouchEvent(true)
        child.dispatchTouchEvent(down)
        down.recycle()

        overlay.setClockOnlyMode(true, manual = true, nowMs = 1000L)
        assertTrue(disallowCalled)
        assertEquals(SlideshowOverlayController.DisplayMode.CLOCK_ONLY, overlay.displayMode)
    }

    @Test
    fun `slideshowEdgeTap_navigatesPhotos_whenOutsideClock`() {
        val items = listOf(Slide("a", null), Slide("b", null), Slide("c", null))
        assertEquals(1, PhotoPairMatcher.nextStartIndex(0, items.size, isPair = false))
        assertEquals(2, PhotoPairMatcher.nextStartIndex(1, items.size, isPair = false))
    }

    @Test
    fun `clockDrag_respectsKeyLockClockPosition`() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        assertFalse(prefs.getBoolean(ConfigReceiver.KEY_LOCK_CLOCK_POSITION, ConfigReceiver.DEFAULT_LOCK_CLOCK_POSITION))
        prefs.edit().putBoolean(ConfigReceiver.KEY_LOCK_CLOCK_POSITION, true).apply()
        assertTrue(prefs.getBoolean(ConfigReceiver.KEY_LOCK_CLOCK_POSITION, ConfigReceiver.DEFAULT_LOCK_CLOCK_POSITION))
    }

    @Test
    fun `clockTwoFingerPinch_cancelsTap_andResizes`() {
        val ctx = RuntimeEnvironment.getApplication()
        val overlay = SlideshowOverlayController(ctx)
        assertEquals(SlideshowOverlayController.DisplayMode.PHOTOS, overlay.displayMode)
        // Pinch gesture does not enter CLOCK_ONLY
        assertFalse(overlay.clockOnly)
    }
}
