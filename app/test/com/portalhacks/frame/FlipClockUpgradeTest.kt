package com.portalhacks.frame

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Calendar
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class FlipClockUpgradeTest {

    private fun newClockHost(): NativeClockHostView {
        val ctx = RuntimeEnvironment.getApplication()
        return NativeClockHostView(ctx)
    }

    private fun getField(obj: Any, name: String): Any {
        val f = obj.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(obj)!!
    }

    @Test
    fun exitFromNightSchedule_returnsToSlideshowAndDismissesForTonight() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val clockHost = newClockHost()
        var dismissedNight = false
        clockHost.onExitClicked = { fromNight ->
            if (fromNight) {
                NightClockDismissal.dismissForCurrentWindow(prefs, Calendar.getInstance(), 22 * 60, 7 * 60)
                dismissedNight = true
            }
            clockHost.hide()
        }

        clockHost.show(fromNightSchedule = true)
        assertTrue(clockHost.isActive())

        val disableNight = getField(clockHost, "clockDisableNight") as TextView
        val exitBtn = getField(clockHost, "clockExit") as TextView
        assertEquals(View.VISIBLE, disableNight.visibility)

        exitBtn.performClick()

        assertFalse(clockHost.isActive())
        assertTrue(dismissedNight)
        assertTrue(NightClockDismissal.isDismissedForCurrentWindow(prefs, Calendar.getInstance(), 22 * 60, 7 * 60))
    }

    @Test
    fun exitFromManualClockOnly_hidesDisableNightAndDoesNotDismissNightSchedule() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val clockHost = newClockHost()
        var dismissedNight = false
        clockHost.onExitClicked = { fromNight ->
            if (fromNight) {
                dismissedNight = true
            }
            clockHost.hide()
        }

        clockHost.show(fromNightSchedule = false)
        assertTrue(clockHost.isActive())

        val disableNight = getField(clockHost, "clockDisableNight") as TextView
        val exitBtn = getField(clockHost, "clockExit") as TextView
        assertEquals(View.GONE, disableNight.visibility)

        exitBtn.performClick()

        assertFalse(clockHost.isActive())
        assertFalse(dismissedNight)
    }

    @Test
    fun disableNightButton_disablesNightClockPrefAndReturnsToSlideshow() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true).commit()

        val clockHost = newClockHost()
        clockHost.onDisableNightClicked = {
            prefs.edit().putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, false).apply()
            clockHost.hide()
        }

        clockHost.show(fromNightSchedule = true)
        val disableNight = getField(clockHost, "clockDisableNight") as TextView
        disableNight.performClick()

        assertFalse(clockHost.isActive())
        assertFalse(prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true))
    }

    @Test
    fun nightClockDismissal_resetsOnNextNightWindow() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val tonight = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 22, 23, 0, 0)
        }
        NightClockDismissal.dismissForCurrentWindow(prefs, tonight, 22 * 60, 7 * 60)
        assertTrue(NightClockDismissal.isDismissedForCurrentWindow(prefs, tonight, 22 * 60, 7 * 60))

        val earlyMorning = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 23, 2, 0, 0)
        }
        assertTrue(NightClockDismissal.isDismissedForCurrentWindow(prefs, earlyMorning, 22 * 60, 7 * 60))

        val nextNight = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 23, 22, 30, 0)
        }
        assertFalse(NightClockDismissal.isDismissedForCurrentWindow(prefs, nextNight, 22 * 60, 7 * 60))
    }

    @Test
    fun espSplitView_autoReturnsAfter60SecondsWhenStopped_andCancelsOnResume() {
        val clockHost = newClockHost()
        clockHost.show(fromNightSchedule = false)
        clockHost.showEspSplitView()

        val espView = getField(clockHost, "espSplitView") as EspSplitClockView
        val clockOnlyBox = getField(clockHost, "clockOnlyBox") as LinearLayout
        assertEquals(View.VISIBLE, espView.visibility)

        // Simulate playback stopped -> 60s timer starts
        val stopped = MediaMonitor.State(title = "Track", artist = "Artist", isPlaying = false)
        clockHost.scheduleEspAutoReturnIfStopped(stopped)

        // Advance 30s, then resume playback -> timer must cancel
        shadowOf(Looper.getMainLooper()).idleFor(30, TimeUnit.SECONDS)
        val playing = MediaMonitor.State(title = "Track", artist = "Artist", isPlaying = true)
        clockHost.scheduleEspAutoReturnIfStopped(playing)

        // Advance another 35s (total 65s) -> still in ESP split view because timer was cancelled
        shadowOf(Looper.getMainLooper()).idleFor(35, TimeUnit.SECONDS)
        assertEquals(View.VISIBLE, espView.visibility)

        // Now stop playback and let full 60s elapse -> returns to flip clock
        clockHost.scheduleEspAutoReturnIfStopped(stopped)
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(View.VISIBLE, clockOnlyBox.visibility)
    }

    @Test
    fun screenModeRouter_nativeClock_hidesSlideshowAndShowsNativeClockHost() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val slideshowContainer = FrameLayout(activity)
        val nativeClockHost = NativeClockHostView(activity)
        val scField = SlideshowComposeActivity::class.java.getDeclaredField("slideshowContainer").apply { isAccessible = true }
        val ncField = SlideshowComposeActivity::class.java.getDeclaredField("nativeClockHost").apply { isAccessible = true }
        scField.set(activity, slideshowContainer)
        ncField.set(activity, nativeClockHost)

        activity.applyScreenMode(PortalScreenMode.NativeClock(fromNightSchedule = false))

        assertEquals(View.GONE, slideshowContainer.visibility)
        assertEquals(View.VISIBLE, nativeClockHost.visibility)
        assertTrue(activity.currentScreenMode is PortalScreenMode.NativeClock)

        activity.applyScreenMode(PortalScreenMode.Slideshow)

        assertEquals(View.GONE, nativeClockHost.visibility)
        assertEquals(View.VISIBLE, slideshowContainer.visibility)
        assertEquals(PortalScreenMode.Slideshow, activity.currentScreenMode)
    }

    @Test
    fun screenModeRouter_manualClockOnlyCallback_routesToNativeClock() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val slideshowContainer = FrameLayout(activity)
        val nativeClockHost = NativeClockHostView(activity)
        val scField = SlideshowComposeActivity::class.java.getDeclaredField("slideshowContainer").apply { isAccessible = true }
        val ncField = SlideshowComposeActivity::class.java.getDeclaredField("nativeClockHost").apply { isAccessible = true }
        scField.set(activity, slideshowContainer)
        ncField.set(activity, nativeClockHost)

        val controller = SlideshowController(activity, slideshowContainer, ImageLoader(activity))
        controller.onRequestManualClockOnly = {
            activity.applyScreenMode(PortalScreenMode.NativeClock(fromNightSchedule = false))
        }

        controller.onRequestManualClockOnly?.invoke()

        assertEquals(View.GONE, slideshowContainer.visibility)
        assertEquals(View.VISIBLE, nativeClockHost.visibility)
        assertEquals(PortalScreenMode.NativeClock(fromNightSchedule = false), activity.currentScreenMode)
    }

    @Test
    fun disableNightClockFromOverlay_cyclesSuppressionUpdatesPillAndExitsBackToSlideshow() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val prefs = activity.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true).commit()

        val slideshowContainer = FrameLayout(activity)
        val nativeClockHost = NativeClockHostView(activity)
        val disableNight = getField(nativeClockHost, "clockDisableNight") as TextView
        val exitBtn = getField(nativeClockHost, "clockExit") as TextView
        val cls = SlideshowComposeActivity::class.java
        cls.getDeclaredField("slideshowContainer").apply { isAccessible = true }.set(activity, slideshowContainer)
        cls.getDeclaredField("nativeClockHost").apply { isAccessible = true }.set(activity, nativeClockHost)

        val manualField = cls.getDeclaredField("manualClockOnly").apply { isAccessible = true }
        val lowLightField = cls.getDeclaredField("lowLightClockOnly").apply { isAccessible = true }
        val noPresenceField = cls.getDeclaredField("noPresenceClockOnly").apply { isAccessible = true }
        val scheduledField = cls.getDeclaredField("scheduledClockOnly").apply { isAccessible = true }

        manualField.setBoolean(activity, true)
        lowLightField.setBoolean(activity, true)
        noPresenceField.setBoolean(activity, true)
        scheduledField.setBoolean(activity, true)
        activity.applyScreenMode(PortalScreenMode.NativeClock(fromNightSchedule = true))

        assertEquals("☾ Disable Night Clock", disableNight.text.toString())
        assertEquals("✕ Back to Slideshow", exitBtn.text.toString())

        val nowMs = System.currentTimeMillis()
        activity.disableNightClockFromOverlay(nowMs)

        // KEY_NIGHT_CLOCK remains enabled so night clock resumes automatically after the hold expires
        assertTrue(prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, false))
        assertEquals(
            nowMs + 60L * 60L * 1000L,
            prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L),
        )
        assertTrue(ConfigReceiver.isNightClockSuppressed(prefs, nowMs))
        assertTrue(manualField.getBoolean(activity))
        assertFalse(lowLightField.getBoolean(activity))
        assertFalse(noPresenceField.getBoolean(activity))
        assertFalse(scheduledField.getBoolean(activity))
        assertEquals("☾ Night Clock off · 1h left", disableNight.text.toString())
        assertTrue(activity.currentScreenMode is PortalScreenMode.NativeClock)

        // User exits via Back to Slideshow -> stays on Slideshow even if applyClockOnlyMode() runs
        manualField.setBoolean(activity, false)
        activity.applyScreenMode(PortalScreenMode.Slideshow)
        assertEquals(PortalScreenMode.Slideshow, activity.currentScreenMode)
        assertEquals(View.GONE, nativeClockHost.visibility)
        assertEquals(View.VISIBLE, slideshowContainer.visibility)

        val applyMethod = cls.getDeclaredMethod("applyClockOnlyMode").apply { isAccessible = true }
        applyMethod.invoke(activity)
        assertEquals(PortalScreenMode.Slideshow, activity.currentScreenMode)
        assertEquals(View.GONE, nativeClockHost.visibility)
        assertEquals(View.VISIBLE, slideshowContainer.visibility)
    }
}
