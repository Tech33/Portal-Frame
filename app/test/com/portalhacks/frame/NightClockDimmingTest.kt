package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class NightClockDimmingTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun resolveNightClockBrightness_defaultsSafelyAboveBlackoutFloor() {
        assertEquals(0.03f, ScreenControl.resolveNightClockBrightness(null), 0.0001f)
        assertEquals(0.03f, ScreenControl.resolveNightClockBrightness(0), 0.0001f)
        // 1% must clamp up to MIN_NIGHT_CLOCK_BRIGHTNESS (0.02f) to avoid 0f..0.01f blackout floor
        assertEquals(0.02f, ScreenControl.resolveNightClockBrightness(1), 0.0001f)
        assertEquals(0.02f, ScreenControl.resolveNightClockBrightness(2), 0.0001f)
        assertEquals(0.05f, ScreenControl.resolveNightClockBrightness(5), 0.0001f)
        assertEquals(1.0f, ScreenControl.resolveNightClockBrightness(100), 0.0001f)
    }

    @Test
    fun resolveScopedBrightness_appliesNightAndRestoresNormalOrNone() {
        assertEquals(
            0.03f,
            ScreenControl.resolveScopedBrightness(isNightClockMode = true, normalConfiguredPct = null, nightConfiguredPct = 3),
            0.0001f,
        )
        assertEquals(
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
            ScreenControl.resolveScopedBrightness(isNightClockMode = false, normalConfiguredPct = null, nightConfiguredPct = 3),
            0.0001f,
        )
        assertEquals(
            0.65f,
            ScreenControl.resolveScopedBrightness(isNightClockMode = false, normalConfiguredPct = 65, nightConfiguredPct = 3),
            0.0001f,
        )
    }

    @Test
    fun nativeClockHost_paletteAndDimAlphaTransitions() {
        val host = NativeClockHostView(ctx)

        assertEquals(NativeClockHostView.NightPalette.DEFAULT, host.currentNightPalette)
        host.applyNightPalette("AMBER")
        assertEquals(NativeClockHostView.NightPalette.AMBER, host.currentNightPalette)
        host.applyNightPalette("red")
        assertEquals(NativeClockHostView.NightPalette.RED, host.currentNightPalette)
        host.applyNightPalette("unknown")
        assertEquals(NativeClockHostView.NightPalette.DEFAULT, host.currentNightPalette)

        host.applyDimAlpha(0.05f)
        assertEquals(0.2f, host.currentDimAlpha, 0.0001f)
        host.applyDimAlpha(1.5f)
        assertEquals(1.0f, host.currentDimAlpha, 0.0001f)
        host.applyDimAlpha(0.6f)
        assertEquals(0.6f, host.currentDimAlpha, 0.0001f)
    }

    @Test
    fun nativeClockHost_autoFadesControlsAndRevealsOnTap() {
        val host = NativeClockHostView(ctx)
        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())

        host.show(fromNightSchedule = true)
        assertFalse(host.controlsFaded)

        // Advance past auto-fade timeout -> controls fade out
        mainLooper.idleFor(NativeClockHostView.CONTROLS_AUTO_FADE_MS + 100L, TimeUnit.MILLISECONDS)
        assertTrue(host.controlsFaded)

        // Any ACTION_DOWN reveals controls immediately and resets timer
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 400f, 300f, 0)
        host.dispatchTouchEvent(down)
        down.recycle()
        assertFalse(host.controlsFaded)

        // Wait again -> fades out again
        mainLooper.idleFor(NativeClockHostView.CONTROLS_AUTO_FADE_MS + 100L, TimeUnit.MILLISECONDS)
        assertTrue(host.controlsFaded)

        // Repeated show() while already active must NOT un-fade controls
        host.show(fromNightSchedule = true)
        assertTrue(host.controlsFaded)

        // Hide cancels pending fade and resets state
        host.hide()
        assertFalse(host.controlsFaded)
    }

    @Test
    fun slideshow_applyScreenMode_setsNightBrightnessAndRestoresOnExit() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putInt(ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS, 4).commit()

        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()

        activity.applyScreenMode(PortalScreenMode.NativeClock(fromNightSchedule = true))
        assertEquals(0.04f, activity.window.attributes.screenBrightness, 0.0001f)

        activity.applyScreenMode(PortalScreenMode.Slideshow)
        assertEquals(
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
            activity.window.attributes.screenBrightness,
            0.0001f,
        )

        activity.applyScreenMode(PortalScreenMode.WebViewFlipClock)
        assertEquals(0.04f, activity.window.attributes.screenBrightness, 0.0001f)

        activity.applyScreenMode(PortalScreenMode.HaDashboard)
        assertEquals(
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
            activity.window.attributes.screenBrightness,
            0.0001f,
        )

        activity.applyScreenMode(PortalScreenMode.NativeClock(fromNightSchedule = false))
        assertEquals(0.04f, activity.window.attributes.screenBrightness, 0.0001f)

        activity.yieldForActiveCall()
        assertEquals(
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
            activity.window.attributes.screenBrightness,
            0.0001f,
        )
    }

    @Test
    fun settingsHelpers_commitClampedValuesAndBroadcastReload() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(app)

        // Verify defaults before any change
        assertEquals(3, prefs.getInt(ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS, ConfigReceiver.DEFAULT_NIGHT_CLOCK_BRIGHTNESS_PCT))
        assertEquals("default", prefs.getString(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, ConfigReceiver.DEFAULT_NIGHT_CLOCK_PALETTE))
        assertTrue(prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE_AUTO, ConfigReceiver.DEFAULT_NIGHT_CLOCK_PALETTE_AUTO))
        assertEquals(1.0f, prefs.getFloat(ConfigReceiver.KEY_NIGHT_CLOCK_DIM_ALPHA, ConfigReceiver.DEFAULT_NIGHT_CLOCK_DIM_ALPHA), 0.0001f)

        // Brightness clamps to 2..100 and broadcasts reload
        assertEquals(2, SettingsActivity.saveNightClockBrightness(ctx, 0))
        assertEquals(2, prefs.getInt(ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS, -1))
        assertEquals(100, SettingsActivity.saveNightClockBrightness(ctx, 150))
        assertEquals(100, prefs.getInt(ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS, -1))
        assertEquals(18, SettingsActivity.saveNightClockBrightness(ctx, 18))
        assertEquals(18, prefs.getInt(ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS, -1))

        // Dim alpha clamps to 0.2f..1.0f and broadcasts reload
        assertEquals(0.2f, SettingsActivity.saveNightClockDimAlpha(ctx, 0.01f), 0.0001f)
        assertEquals(0.2f, prefs.getFloat(ConfigReceiver.KEY_NIGHT_CLOCK_DIM_ALPHA, -1f), 0.0001f)
        assertEquals(1.0f, SettingsActivity.saveNightClockDimAlpha(ctx, 2.0f), 0.0001f)
        assertEquals(0.75f, SettingsActivity.saveNightClockDimAlpha(ctx, 0.75f), 0.0001f)

        // Palette sets manual mode (auto=false), unknown falls back to "default"
        assertEquals("red", SettingsActivity.saveNightClockPalette(ctx, "RED"))
        assertEquals("red", prefs.getString(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, null))
        assertFalse(prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE_AUTO, true))

        assertEquals("default", SettingsActivity.saveNightClockPalette(ctx, "bogus"))
        assertEquals("default", prefs.getString(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, null))
        assertFalse(prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE_AUTO, true))

        // Reset restores auto cycle
        SettingsActivity.resetNightClockPaletteToAuto(ctx)
        assertTrue(prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE_AUTO, false))
        assertEquals("default", prefs.getString(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, null))

        // Verify ACTION_RELOAD_SETTINGS broadcasts were emitted for every change
        val reloadBroadcasts = shadowApp.broadcastIntents.filter {
            it.action == ConfigReceiver.ACTION_RELOAD_SETTINGS && it.`package` == ctx.packageName
        }
        assertEquals(9, reloadBroadcasts.size)
    }

    @Test
    fun nightPalette_autoCycleFollowsLocalTimeAndRespectsManualOverrideAndReset() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        // Auto cycle enabled by default
        assertEquals(NativeClockHostView.NightPalette.DEFAULT, NativeClockHostView.NightPalette.forLocalHour(7))
        assertEquals(NativeClockHostView.NightPalette.DEFAULT, NativeClockHostView.NightPalette.forLocalHour(14))
        assertEquals(NativeClockHostView.NightPalette.DEFAULT, NativeClockHostView.NightPalette.forLocalHour(17))
        assertEquals(NativeClockHostView.NightPalette.AMBER, NativeClockHostView.NightPalette.forLocalHour(18))
        assertEquals(NativeClockHostView.NightPalette.AMBER, NativeClockHostView.NightPalette.forLocalHour(21))
        assertEquals(NativeClockHostView.NightPalette.RED, NativeClockHostView.NightPalette.forLocalHour(22))
        assertEquals(NativeClockHostView.NightPalette.RED, NativeClockHostView.NightPalette.forLocalHour(2))
        assertEquals(NativeClockHostView.NightPalette.RED, NativeClockHostView.NightPalette.forLocalHour(6))

        assertEquals(NativeClockHostView.NightPalette.AMBER, NativeClockHostView.NightPalette.resolveEffective(prefs, hour24 = 19))

        // Manual override pins palette regardless of local hour
        SettingsActivity.saveNightClockPalette(ctx, "red")
        assertEquals(NativeClockHostView.NightPalette.RED, NativeClockHostView.NightPalette.resolveEffective(prefs, hour24 = 12))

        // Reset restores automatic cycle
        SettingsActivity.resetNightClockPaletteToAuto(ctx)
        assertEquals(NativeClockHostView.NightPalette.DEFAULT, NativeClockHostView.NightPalette.resolveEffective(prefs, hour24 = 12))
        assertEquals(NativeClockHostView.NightPalette.AMBER, NativeClockHostView.NightPalette.resolveEffective(prefs, hour24 = 19))
        assertEquals(NativeClockHostView.NightPalette.RED, NativeClockHostView.NightPalette.resolveEffective(prefs, hour24 = 23))
    }

    @Test
    fun nativeClockHost_displaysBatteryPercentageAndChargingStateWhenEnabled() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(ConfigReceiver.KEY_BATTERY, true).commit()

        val batteryIntent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, 64)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, 0)
        }
        ctx.sendStickyBroadcast(batteryIntent)

        val host = NativeClockHostView(ctx)
        host.show(fromNightSchedule = true)

        val bigDateField = NativeClockHostView::class.java.getDeclaredField("bigDate").apply { isAccessible = true }
        val bigDate = bigDateField.get(host) as TextView
        assertTrue("Expected battery percentage in bigDate, got: ${bigDate.text}", bigDate.text.toString().contains("64%"))

        host.updateBattery(88, isCharging = true)
        assertTrue("Expected charging battery percentage in bigDate, got: ${bigDate.text}", bigDate.text.toString().contains("⚡88%"))

        host.hide()
    }
}
