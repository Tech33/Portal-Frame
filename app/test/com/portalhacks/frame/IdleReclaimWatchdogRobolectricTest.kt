package com.portalhacks.frame

import android.media.AudioManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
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

        // Not yet idle enough (119s)
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 129_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.alohaapps.launcher",
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)

        // At 120s (2 min) default idle threshold, watchdog automatically reclaims slideshow
        assertTrue(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 130_000L,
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

    @Test
    fun `isCallActive_and_shouldAutoReclaim_coverAlohaCallPackagesAndMessengerSubstring`() {
        val callPackages = listOf(
            "com.facebook.aloha.app.messenger",
            "com.facebook.aloha.app.whatsapp",
            "com.facebook.alohaapps.contacts",
            "com.example.messenger.call",
        )
        for (pkg in callPackages) {
            assertTrue(
                "Expected isCallActive=true for $pkg",
                IdleReclaimCoordinator.isCallActive(AudioManager.MODE_NORMAL, pkg)
            )
            assertFalse(
                "Expected shouldAutoReclaim=false for $pkg even when idle >= 45s",
                IdleReclaimCoordinator.shouldAutoReclaim(
                    nowMs = 100_000L,
                    launcherIdleMs = 45_000L,
                    audioMode = AudioManager.MODE_NORMAL,
                    foregroundPackage = pkg,
                )
            )
        }
        assertFalse(
            IdleReclaimCoordinator.isCallActive(AudioManager.MODE_NORMAL, "com.facebook.alohaapps.launcher")
        )
    }

    @Test
    fun `watchdog_requestsCallYield_whenSlideshowResumedAndCallActive`() {
        val ctx = RuntimeEnvironment.getApplication()
        var yieldCount = 0
        IdleReclaimCoordinator.onCallYieldRequested = { yieldCount++ }

        // Not resumed -> must NOT yield
        IdleReclaimCoordinator.isSlideshowResumed = false
        ScreensaverGuardService.tickIdleReclaimWatchdog(
            ctx = ctx,
            nowMs = 10_000L,
            audioModeOverride = AudioManager.MODE_IN_COMMUNICATION,
            foregroundPackageOverride = "com.facebook.alohaapps.launcher",
        )
        assertEquals(0, yieldCount)

        // Resumed + non-call -> must NOT yield
        IdleReclaimCoordinator.onSlideshowResumed()
        ScreensaverGuardService.tickIdleReclaimWatchdog(
            ctx = ctx,
            nowMs = 10_000L,
            audioModeOverride = AudioManager.MODE_NORMAL,
            foregroundPackageOverride = "com.facebook.alohaapps.launcher",
        )
        assertEquals(0, yieldCount)

        // Resumed + audio-mode-only call -> MUST yield
        ScreensaverGuardService.tickIdleReclaimWatchdog(
            ctx = ctx,
            nowMs = 10_000L,
            audioModeOverride = AudioManager.MODE_IN_COMMUNICATION,
            foregroundPackageOverride = null,
        )
        assertEquals(1, yieldCount)

        // Resumed + Aloha Messenger call package in MODE_NORMAL -> MUST yield
        ScreensaverGuardService.tickIdleReclaimWatchdog(
            ctx = ctx,
            nowMs = 10_000L,
            audioModeOverride = AudioManager.MODE_NORMAL,
            foregroundPackageOverride = "com.facebook.aloha.app.messenger",
        )
        assertEquals(2, yieldCount)
    }

    @Test
    fun `accessibilityService_requestsCallYield_onCallWindowStateChangedWhileResumed`() {
        val service = Robolectric.setupService(PortalAccessibilityService::class.java)
        var yieldCount = 0
        IdleReclaimCoordinator.onCallYieldRequested = { yieldCount++ }

        fun sendWindowStateChanged(pkg: String) {
            val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = pkg
            }
            service.onAccessibilityEvent(event)
            event.recycle()
        }

        // Not resumed -> must NOT yield
        IdleReclaimCoordinator.isSlideshowResumed = false
        sendWindowStateChanged("com.facebook.aloha.app.whatsapp")
        assertEquals(0, yieldCount)

        // Resumed + launcher -> must NOT yield
        IdleReclaimCoordinator.onSlideshowResumed()
        sendWindowStateChanged("com.facebook.alohaapps.launcher")
        assertEquals(0, yieldCount)

        // Resumed + WhatsApp / Messenger / Contacts -> MUST yield
        sendWindowStateChanged("com.facebook.aloha.app.whatsapp")
        assertEquals(1, yieldCount)
        sendWindowStateChanged("com.facebook.aloha.app.messenger")
        assertEquals(2, yieldCount)
        sendWindowStateChanged("com.facebook.alohaapps.contacts")
        assertEquals(3, yieldCount)
    }

    @Test
    fun `watchdog_resets45sIdleTimerAfterExiting120sCall_forAllAlohaCallPackages`() {
        val ctx = RuntimeEnvironment.getApplication()
        val callPackages = listOf(
            "com.facebook.aloha.app.whatsapp",
            "com.facebook.aloha.app.messenger",
            "com.facebook.alohaapps.contacts",
        )
        for (pkg in callPackages) {
            IdleReclaimCoordinator.resetReclaimState()
            ScreenControl.markAwake()
            val pauseMs = 1_000L
            val exitMs = pauseMs + 120_000L
            IdleReclaimCoordinator.onSlideshowPaused(nowMs = pauseMs)

            // During the 120s call, watchdog must not reclaim and must mark wasCallActive
            assertFalse(
                ScreensaverGuardService.tickIdleReclaimWatchdog(
                    ctx = ctx,
                    nowMs = pauseMs + 60_000L,
                    audioModeOverride = AudioManager.MODE_NORMAL,
                    foregroundPackageOverride = pkg,
                )
            )
            assertTrue("Expected wasCallActive=true for $pkg", IdleReclaimCoordinator.wasCallActive)

            // Exiting call back to launcher resets the 45s idle timer to exitMs
            assertFalse(
                "Must not reclaim immediately (+0ms) after exiting $pkg",
                ScreensaverGuardService.tickIdleReclaimWatchdog(
                    ctx = ctx,
                    nowMs = exitMs,
                    audioModeOverride = AudioManager.MODE_NORMAL,
                    foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                )
            )
            assertFalse(IdleReclaimCoordinator.wasCallActive)
            assertEquals(exitMs, IdleReclaimCoordinator.lastSlideshowPausedMs)

            assertFalse(
                "Must not reclaim at +5s after exiting $pkg",
                ScreensaverGuardService.tickIdleReclaimWatchdog(
                    ctx = ctx,
                    nowMs = exitMs + 5_000L,
                    audioModeOverride = AudioManager.MODE_NORMAL,
                    foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                )
            )
            assertFalse(
                "Must not reclaim at +115s after exiting $pkg",
                ScreensaverGuardService.tickIdleReclaimWatchdog(
                    ctx = ctx,
                    nowMs = exitMs + 115_000L,
                    audioModeOverride = AudioManager.MODE_NORMAL,
                    foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                )
            )
            assertTrue(
                "Must reclaim at +120s after exiting $pkg",
                ScreensaverGuardService.tickIdleReclaimWatchdog(
                    ctx = ctx,
                    nowMs = exitMs + 120_000L,
                    audioModeOverride = AudioManager.MODE_NORMAL,
                    foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                )
            )
        }
    }

    @Test
    fun `onForegroundWindowChanged_resetsOnlyOnRealExitToLauncher_andIgnoresRepeatsAndOverlays`() {
        val pauseMs = 1_000L
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = pauseMs)

        // Repeated launcher events while already on launcher do NOT reset timer
        IdleReclaimCoordinator.onForegroundWindowChanged(
            packageName = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
            audioMode = AudioManager.MODE_NORMAL,
            nowMs = 10_000L,
        )
        assertEquals(pauseMs, IdleReclaimCoordinator.lastSlideshowPausedMs)
        IdleReclaimCoordinator.onForegroundWindowChanged(
            packageName = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
            audioMode = AudioManager.MODE_NORMAL,
            nowMs = 20_000L,
        )
        assertEquals(pauseMs, IdleReclaimCoordinator.lastSlideshowPausedMs)

        // System overlays and Frame itself do NOT reset timer or clobber state
        IdleReclaimCoordinator.onForegroundWindowChanged("com.android.systemui", AudioManager.MODE_NORMAL, 25_000L)
        IdleReclaimCoordinator.onForegroundWindowChanged("com.portalhacks.frame", AudioManager.MODE_NORMAL, 26_000L)
        assertEquals(pauseMs, IdleReclaimCoordinator.lastSlideshowPausedMs)

        // Exiting a non-Frame foreground app back to launcher resets timer
        IdleReclaimCoordinator.onForegroundWindowChanged("com.facebook.aloha.app.messenger", AudioManager.MODE_NORMAL, 30_000L)
        assertTrue(IdleReclaimCoordinator.wasCallActive)
        IdleReclaimCoordinator.onForegroundWindowChanged(
            packageName = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
            audioMode = AudioManager.MODE_NORMAL,
            nowMs = 130_000L,
        )
        assertFalse(IdleReclaimCoordinator.wasCallActive)
        assertEquals(130_000L, IdleReclaimCoordinator.lastSlideshowPausedMs)

        // Repeated launcher event after returning does NOT keep pushing the timer forward
        IdleReclaimCoordinator.onForegroundWindowChanged(
            packageName = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
            audioMode = AudioManager.MODE_NORMAL,
            nowMs = 150_000L,
        )
        assertEquals(130_000L, IdleReclaimCoordinator.lastSlideshowPausedMs)

        // Non-call third-party app exit back to launcher also resets timer
        IdleReclaimCoordinator.onForegroundWindowChanged("com.spotify.music", AudioManager.MODE_NORMAL, 160_000L)
        IdleReclaimCoordinator.onForegroundWindowChanged(
            packageName = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
            audioMode = AudioManager.MODE_NORMAL,
            nowMs = 200_000L,
        )
        assertEquals(200_000L, IdleReclaimCoordinator.lastSlideshowPausedMs)

        // resetReclaimState clears wasCallActive and lastForegroundPackage
        IdleReclaimCoordinator.onForegroundWindowChanged("com.facebook.alohaapps.contacts", AudioManager.MODE_NORMAL, 210_000L)
        assertTrue(IdleReclaimCoordinator.wasCallActive)
        IdleReclaimCoordinator.resetReclaimState()
        assertFalse(IdleReclaimCoordinator.wasCallActive)
        assertNull(IdleReclaimCoordinator.lastForegroundPackage)
    }
}
