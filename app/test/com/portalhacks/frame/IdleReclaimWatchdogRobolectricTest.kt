package com.portalhacks.frame

import android.media.AudioManager
import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class IdleReclaimWatchdogRobolectricTest {

    @Before
    fun setUp() {
        IdleReclaimCoordinator.resetReclaimState()
        ScreenControl.markAwake()
    }

    @After
    fun tearDown() {
        IdleReclaimCoordinator.resetReclaimState()
        ScreenControl.markAwake()
    }

    @Test
    fun `resolveWakeBrightness_neverReturnsZeroOrOverrideNone`() {
        assertEquals(
            ScreenControl.SAFE_DEFAULT_BRIGHTNESS,
            ScreenControl.resolveWakeBrightness(configuredPct = null, systemBrightness = 0),
            0.0001f
        )
        assertEquals(
            ScreenControl.SAFE_DEFAULT_BRIGHTNESS,
            ScreenControl.resolveWakeBrightness(configuredPct = null, systemBrightness = 5),
            0.0001f
        )
        assertEquals(
            ScreenControl.SAFE_DEFAULT_BRIGHTNESS,
            ScreenControl.resolveWakeBrightness(configuredPct = null, systemBrightness = -1),
            0.0001f
        )
        assertEquals(
            94f / 255f,
            ScreenControl.resolveWakeBrightness(configuredPct = null, systemBrightness = 94),
            0.0001f
        )
        assertEquals(
            0.75f,
            ScreenControl.resolveWakeBrightness(configuredPct = 75, systemBrightness = 0),
            0.0001f
        )
        assertEquals(
            ScreenControl.MIN_VISIBLE_BRIGHTNESS,
            ScreenControl.resolveWakeBrightness(configuredPct = 1, systemBrightness = 0),
            0.0001f
        )
    }

    @Test
    fun `readSafeWakeBrightness_readsSystemSettingAndFallsBackWhenZero`() {
        val ctx = RuntimeEnvironment.getApplication()
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 0)
        assertEquals(
            ScreenControl.SAFE_DEFAULT_BRIGHTNESS,
            ScreenControl.readSafeWakeBrightness(ctx),
            0.0001f
        )

        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        assertEquals(
            128f / 255f,
            ScreenControl.readSafeWakeBrightness(ctx),
            0.0001f
        )
    }

    @Test
    fun `resolveResumeBrightness_preservesOverrideNoneAndClampsExplicitLowValues`() {
        val ctx = RuntimeEnvironment.getApplication()
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)

        // BRIGHTNESS_OVERRIDE_NONE (-1f) must NOT be replaced with readSafeWakeBrightness()
        assertEquals(
            android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
            ScreenControl.resolveResumeBrightness(
                currentBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
                context = ctx,
                configuredPct = null,
            ),
            0.0001f
        )

        // Explicit low values in 0f..0.01f are replaced with readSafeWakeBrightness()
        assertEquals(
            128f / 255f,
            ScreenControl.resolveResumeBrightness(currentBrightness = 0f, context = ctx),
            0.0001f
        )
        assertEquals(
            128f / 255f,
            ScreenControl.resolveResumeBrightness(currentBrightness = 0.005f, context = ctx),
            0.0001f
        )
        assertEquals(
            128f / 255f,
            ScreenControl.resolveResumeBrightness(currentBrightness = 0.01f, context = ctx),
            0.0001f
        )

        // Configured percentage applies when replacing an explicit low value
        assertEquals(
            0.75f,
            ScreenControl.resolveResumeBrightness(
                currentBrightness = 0f,
                context = ctx,
                configuredPct = 75,
            ),
            0.0001f
        )

        // Explicit values above 0.01f are preserved as-is
        assertEquals(
            0.42f,
            ScreenControl.resolveResumeBrightness(currentBrightness = 0.42f, context = ctx),
            0.0001f
        )
        assertEquals(
            1.0f,
            ScreenControl.resolveResumeBrightness(currentBrightness = 1.0f, context = ctx),
            0.0001f
        )
    }

    @Test
    fun `watchdog_reclaimsAfterIdleThreshold_whenNoYieldWindowSet`() {
        val ctx = RuntimeEnvironment.getApplication()
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = 10_000L)

        // Not yet idle enough (44s)
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 54_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.alohaapps.launcher",
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)

        // At 45s idle threshold, watchdog automatically reclaims slideshow
        assertTrue(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 55_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.alohaapps.launcher",
            )
        )
        val started = Shadows.shadowOf(ctx).nextStartedActivity
        assertNotNull(started)
        assertEquals(SlideshowComposeActivity::class.java.name, started.component?.className)
        assertEquals(ConfigReceiver.ACTION_WAKE, started.action)
    }

    @Test
    fun `watchdog_respectsExplicitSleep_butRecoversFromAccidentalDozeTimeout`() {
        val ctx = RuntimeEnvironment.getApplication()
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = 1_000L)

        // Explicit sleep (e.g. HA/MQTT sleep command): must NOT wake back up
        ScreenControl.markAsleep(elapsedNowMs = 2_000L, explicit = true)
        assertTrue(ScreenControl.isAsleep)
        assertTrue(ScreenControl.isExplicitSleep)
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 60_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.alohaapps.launcher",
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)

        // markAwake clears explicit sleep flag
        ScreenControl.markAwake()
        assertFalse(ScreenControl.isAsleep)
        assertFalse(ScreenControl.isExplicitSleep)

        // Implicit sleep (e.g. Meta Launcher "Turn Off Display" / power button / screen-off):
        // watchdog must NOT wake a turned-off display.
        ScreenControl.markAsleep(elapsedNowMs = 3_000L, explicit = false)
        assertTrue(ScreenControl.isAsleep)
        assertFalse(ScreenControl.isExplicitSleep)
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 60_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.alohaapps.launcher",
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)
    }

    @Test
    fun `watchdog_skipsDuringActiveCall_yieldWindow_orWhenSlideshowResumed`() {
        val ctx = RuntimeEnvironment.getApplication()
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = 1_000L)

        // Active call blocks reclaim
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 60_000L,
                audioModeOverride = AudioManager.MODE_IN_COMMUNICATION,
                foregroundPackageOverride = "com.facebook.alohaapps.launcher",
            )
        )
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 60_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.whatsapp",
            )
        )

        // Yield window blocks reclaim until expired
        IdleReclaimCoordinator.setYieldWindow(nowMs = 1_000L, durationMs = 90_000L)
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 60_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.alohaapps.launcher",
            )
        )

        // Resuming slideshow clears pause timestamp and idle duration
        IdleReclaimCoordinator.onSlideshowResumed()
        assertEquals(0L, IdleReclaimCoordinator.lastSlideshowPausedMs)
        assertEquals(0L, IdleReclaimCoordinator.launcherIdleMs(nowMs = 200_000L))
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 200_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.alohaapps.launcher",
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)
    }
}
