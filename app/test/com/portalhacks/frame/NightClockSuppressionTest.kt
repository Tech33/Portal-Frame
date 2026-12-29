package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class NightClockSuppressionTest {

    private val hourMs = 60L * 60L * 1000L

    private fun getField(obj: Any, name: String): Any {
        val f = obj.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(obj)!!
    }

    private fun nightTimeMs(): Long = Calendar.getInstance().apply {
        set(2026, Calendar.DECEMBER, 29, 23, 30, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    @Test
    fun cycleNightClockSuppression_stepsThroughFullCycleFromOffToOff() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true).commit()

        val nowMs = nightTimeMs()
        assertFalse(ConfigReceiver.isNightClockSuppressed(ctx, nowMs))
        assertTrue(ScreenControl.isNightClockActive(ctx, nowMinute = 23 * 60 + 30, nowMs = nowMs))

        val expectedHours = listOf(1L, 4L, 8L, 16L, 24L)
        for (h in expectedHours) {
            val untilMs = ConfigReceiver.cycleNightClockSuppression(prefs, nowMs)
            assertEquals(nowMs + h * hourMs, untilMs)
            assertEquals(untilMs, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L))
            assertTrue(ConfigReceiver.isNightClockSuppressed(ctx, nowMs))
            assertFalse(ScreenControl.isNightClockActive(ctx, nowMinute = 23 * 60 + 30, nowMs = nowMs))
        }

        // Next tap after 24h clears back to 0L (Off)
        val cleared = ConfigReceiver.cycleNightClockSuppression(prefs, nowMs)
        assertEquals(0L, cleared)
        assertEquals(0L, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, -1L))
        assertFalse(ConfigReceiver.isNightClockSuppressed(ctx, nowMs))
        assertTrue(ScreenControl.isNightClockActive(ctx, nowMinute = 23 * 60 + 30, nowMs = nowMs))
    }

    @Test
    fun cycleNightClockSuppression_usesRemainingDurationThresholds() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val nowMs = nightTimeMs()

        // Expired -> 1h
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, nowMs - 5_000L).commit()
        assertEquals(nowMs + 1L * hourMs, ConfigReceiver.cycleNightClockSuppression(prefs, nowMs))

        // 45m remaining (<= 1h) -> 4h
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, nowMs + 45 * 60_000L).commit()
        assertEquals(nowMs + 4L * hourMs, ConfigReceiver.cycleNightClockSuppression(prefs, nowMs))

        // 3h remaining (<= 4h) -> 8h
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, nowMs + 3L * hourMs).commit()
        assertEquals(nowMs + 8L * hourMs, ConfigReceiver.cycleNightClockSuppression(prefs, nowMs))

        // 6h remaining (<= 8h) -> 16h
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, nowMs + 6L * hourMs).commit()
        assertEquals(nowMs + 16L * hourMs, ConfigReceiver.cycleNightClockSuppression(prefs, nowMs))

        // 12h remaining (<= 16h) -> 24h
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, nowMs + 12L * hourMs).commit()
        assertEquals(nowMs + 24L * hourMs, ConfigReceiver.cycleNightClockSuppression(prefs, nowMs))

        // 16h + 1ms remaining (> 16h) -> 0L (Off)
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, nowMs + 16L * hourMs + 1L).commit()
        assertEquals(0L, ConfigReceiver.cycleNightClockSuppression(prefs, nowMs))
    }

    @Test
    fun suppression_persistsAcrossScheduleChecksAndActivityRecreation() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .clear()
            .putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, 22 * 60)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, 7 * 60)
            .commit()

        val nowMs = System.currentTimeMillis()
        ConfigReceiver.cycleNightClockSuppression(ctx, nowMs) // 1h hold

        // Fresh Activity instance simulating recreation / onResume check
        val recreated = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val scheduledField = SlideshowComposeActivity::class.java
            .getDeclaredField("scheduledClockOnly").apply { isAccessible = true }
        scheduledField.setBoolean(recreated, true)

        recreated.updateScheduledClockOnly(nowMs + 5 * 60 * 1000L)
        assertFalse(scheduledField.getBoolean(recreated))
        assertFalse(ScreenControl.isNightClockActive(recreated, nowMinute = 23 * 60, nowMs = nowMs + 5 * 60 * 1000L))
    }

    @Test
    fun suppression_expiresCleanlyAfterSelectedDurationAndClearsPref() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .clear()
            .putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, 22 * 60)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, 7 * 60)
            .commit()

        val startMs = nightTimeMs()
        // Advance to 4h hold
        ConfigReceiver.cycleNightClockSuppression(prefs, startMs) // 1h
        val untilMs = ConfigReceiver.cycleNightClockSuppression(prefs, startMs) // 4h
        assertEquals(startMs + 4L * hourMs, untilMs)

        // 1ms before expiry: still suppressed
        assertTrue(ConfigReceiver.isNightClockSuppressed(ctx, untilMs - 1L))
        assertFalse(ScreenControl.isNightClockActive(ctx, nowMinute = 23 * 60 + 30, nowMs = untilMs - 1L))

        // At exact expiry: cleared to 0L and night clock active again
        assertFalse(ConfigReceiver.isNightClockSuppressed(ctx, untilMs))
        assertEquals(0L, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, -1L))
        assertTrue(ScreenControl.isNightClockActive(ctx, nowMinute = 23 * 60 + 30, nowMs = untilMs))

        // Activity scheduled check now turns scheduledClockOnly back on
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val scheduledField = SlideshowComposeActivity::class.java
            .getDeclaredField("scheduledClockOnly").apply { isAccessible = true }
        activity.updateScheduledClockOnly(untilMs)
        assertTrue(scheduledField.getBoolean(activity))
    }

    @Test
    fun overlayTapCycle_autoReturnsToSlideshowAfterIdleDebounce_andCancelsWhenCycledOff() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val prefs = activity.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .clear()
            .putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, 22 * 60)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, 7 * 60)
            .commit()

        val slideshowContainer = FrameLayout(activity)
        val nativeClockHost = NativeClockHostView(activity)
        val cls = SlideshowComposeActivity::class.java
        cls.getDeclaredField("slideshowContainer").apply { isAccessible = true }.set(activity, slideshowContainer)
        cls.getDeclaredField("nativeClockHost").apply { isAccessible = true }.set(activity, nativeClockHost)

        val nowMs = System.currentTimeMillis()
        activity.applyScreenMode(PortalScreenMode.NativeClock(fromNightSchedule = true))

        // First tap -> 1h hold, stays on clock immediately
        activity.disableNightClockFromOverlay(nowMs)
        assertTrue(activity.currentScreenMode is PortalScreenMode.NativeClock)

        // Tap again after 2s -> resets debounce, cycles to 4h hold, still on clock
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
        assertTrue(activity.currentScreenMode is PortalScreenMode.NativeClock)
        activity.disableNightClockFromOverlay(nowMs)
        assertEquals(nowMs + 4L * hourMs, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L))
        assertTrue(activity.currentScreenMode is PortalScreenMode.NativeClock)

        // Wait 3s with no more taps -> auto-returns to Slideshow
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertEquals(PortalScreenMode.Slideshow, activity.currentScreenMode)
        assertEquals(View.VISIBLE, slideshowContainer.visibility)
        assertEquals(View.GONE, nativeClockHost.visibility)

        // Re-enter and cycle to Off -> auto-return timer is cancelled
        activity.applyScreenMode(PortalScreenMode.NativeClock(fromNightSchedule = true))
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, nowMs + 24L * hourMs).commit()
        activity.disableNightClockFromOverlay(nowMs)
        assertEquals(0L, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, -1L))
        shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
        // Stays in NightClock (not bounced to Slideshow by stale timer)
        assertFalse(ConfigReceiver.isNightClockSuppressed(prefs, nowMs))
    }

    @Test
    fun overlayTapCycle_updatesPillLabelAndToastsThroughFullCycle() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val prefs = activity.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .clear()
            .putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, 22 * 60)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, 7 * 60)
            .commit()

        val slideshowContainer = FrameLayout(activity)
        val nativeClockHost = NativeClockHostView(activity)
        val disableNight = getField(nativeClockHost, "clockDisableNight") as TextView
        val cls = SlideshowComposeActivity::class.java
        cls.getDeclaredField("slideshowContainer").apply { isAccessible = true }.set(activity, slideshowContainer)
        cls.getDeclaredField("nativeClockHost").apply { isAccessible = true }.set(activity, nativeClockHost)

        activity.applyScreenMode(PortalScreenMode.NativeClock(fromNightSchedule = true))
        assertEquals("☾ Disable Night Clock", disableNight.text.toString())

        val nowMs = nightTimeMs()
        for (h in listOf(1L, 4L, 8L, 16L, 24L)) {
            ShadowToast.reset()
            activity.disableNightClockFromOverlay(nowMs)
            assertEquals(nowMs + h * hourMs, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L))
            assertEquals("☾ Night Clock off · ${h}h left", disableNight.text.toString())
            assertEquals("Night Clock off · ${h}h left", ShadowToast.getTextOfLatestToast())
            assertTrue(activity.currentScreenMode is PortalScreenMode.NativeClock)
        }

        // Next tap after 24h clears hold and re-enables night clock
        ShadowToast.reset()
        val scheduledField = cls.getDeclaredField("scheduledClockOnly").apply { isAccessible = true }
        activity.disableNightClockFromOverlay(nowMs)
        assertEquals(0L, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, -1L))
        assertFalse(ConfigReceiver.isNightClockSuppressed(prefs, nowMs))
        assertTrue(scheduledField.getBoolean(activity))
        assertEquals("☾ Disable Night Clock", disableNight.text.toString())
        assertEquals("Night Clock re-enabled", ShadowToast.getTextOfLatestToast())
        assertTrue(activity.currentScreenMode is PortalScreenMode.NativeClock)
    }

    @Test
    fun privacyButton_clearsActiveSuppressionAndRefreshesPill() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val prefs = activity.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true).commit()

        val slideshowContainer = FrameLayout(activity)
        val nativeClockHost = NativeClockHostView(activity)
        val disableNight = getField(nativeClockHost, "clockDisableNight") as TextView
        val cls = SlideshowComposeActivity::class.java
        cls.getDeclaredField("slideshowContainer").apply { isAccessible = true }.set(activity, slideshowContainer)
        cls.getDeclaredField("nativeClockHost").apply { isAccessible = true }.set(activity, nativeClockHost)

        // Start with an active 8h hold
        val untilMs = System.currentTimeMillis() + 8L * hourMs
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, untilMs).commit()
        nativeClockHost.show(fromNightSchedule = false)
        assertEquals(View.VISIBLE, disableNight.visibility)
        assertTrue(disableNight.text.toString().startsWith("☾ Night Clock off · "))

        // Pressing Privacy clears the hold back to 0L and refreshes the pill (still visible since Night Clock is enabled)
        activity.enterManualClockOnlyFromPrivacy()

        assertEquals(0L, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, -1L))
        assertEquals(PortalScreenMode.NativeClock(fromNightSchedule = false), activity.currentScreenMode)
        assertEquals("☾ Disable Night Clock", disableNight.text.toString())
        assertEquals(View.VISIBLE, disableNight.visibility)
    }

    @Test
    fun nativeClockHostView_updatesDisableNightLabelExitLabelAndVisibilityForSuppression() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val clockHost = NativeClockHostView(ctx)
        val disableNight = getField(clockHost, "clockDisableNight") as TextView
        val exitBtn = getField(clockHost, "clockExit") as TextView

        assertEquals("✕ Back to Slideshow", exitBtn.text.toString())

        // Not suppressed, night clock disabled, not from night schedule -> hidden
        clockHost.show(fromNightSchedule = false)
        assertEquals(View.GONE, disableNight.visibility)

        // Not suppressed, night clock enabled, manual/Privacy mode -> visible with inactive label
        prefs.edit().putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true).commit()
        clockHost.show(fromNightSchedule = false)
        assertEquals(View.VISIBLE, disableNight.visibility)
        assertEquals("☾ Disable Night Clock", disableNight.text.toString())

        // Not suppressed, from night schedule -> visible with inactive label
        clockHost.show(fromNightSchedule = true)
        assertEquals(View.VISIBLE, disableNight.visibility)
        assertEquals("☾ Disable Night Clock", disableNight.text.toString())

        // Suppressed -> visible even in manual clock mode with hours remaining
        val nowMs = System.currentTimeMillis()
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, nowMs + 4L * hourMs).commit()
        clockHost.show(fromNightSchedule = false)
        clockHost.updateDisableNightState(nowMs)
        assertEquals(View.VISIBLE, disableNight.visibility)
        assertEquals("☾ Night Clock off · 4h left", disableNight.text.toString())

        // Suppressed with minutes remaining
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, nowMs + 45 * 60_000L).commit()
        clockHost.updateDisableNightState(nowMs)
        assertEquals("☾ Night Clock off · 45m left", disableNight.text.toString())
    }

    @Test
    fun formatRemaining_formatsHoursMinutesAndExpired() {
        val nowMs = 1_000_000L
        assertNull(ConfigReceiver.formatNightClockSuppressionRemaining(nowMs, nowMs))
        assertNull(ConfigReceiver.formatNightClockSuppressionRemaining(nowMs - 10L, nowMs))
        assertEquals("<1m left", ConfigReceiver.formatNightClockSuppressionRemaining(nowMs + 10_000L, nowMs))
        assertEquals("45m left", ConfigReceiver.formatNightClockSuppressionRemaining(nowMs + 45 * 60_000L, nowMs))
        assertEquals("23h left", ConfigReceiver.formatNightClockSuppressionRemaining(nowMs + 23 * hourMs, nowMs))
        assertEquals("24h left", ConfigReceiver.formatNightClockSuppressionRemaining(nowMs + 24 * hourMs, nowMs))
    }

    @Test
    fun configReceiver_setsAndClearsNightClockSuppressionViaBroadcast() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val receiver = ConfigReceiver()
        val targetMs = System.currentTimeMillis() + 12L * hourMs
        receiver.onReceive(
            ctx,
            Intent(ctx, ConfigReceiver::class.java).putExtra(
                ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS,
                targetMs,
            ),
        )
        assertEquals(targetMs, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L))

        val broadcasts = shadowOf(ctx).broadcastIntents
        assertTrue(broadcasts.any { it.action == ConfigReceiver.ACTION_RELOAD_SETTINGS })

        // Clear via broadcast
        receiver.onReceive(
            ctx,
            Intent(ctx, ConfigReceiver::class.java).putExtra(
                ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS,
                0L,
            ),
        )
        assertEquals(0L, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, -1L))
    }
}
