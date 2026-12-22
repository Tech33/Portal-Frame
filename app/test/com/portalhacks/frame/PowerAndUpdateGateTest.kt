package com.portalhacks.frame

import android.content.Context
import android.media.AudioManager
import org.robolectric.RuntimeEnvironment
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class PowerAndUpdateGateTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        IdleReclaimCoordinator.resetReclaimState()
        ScreenControl.markAwake()
    }

    @After
    fun tearDown() {
        IdleReclaimCoordinator.resetReclaimState()
        ScreenControl.markAwake()
    }

    @Test
    fun shouldAutoReclaim_blockedWhenNonInteractive() {
        val result = IdleReclaimCoordinator.shouldAutoReclaim(
            nowMs = 100_000L,
            launcherIdleMs = 60_000L,
            audioMode = AudioManager.MODE_NORMAL,
            foregroundPackage = "com.facebook.aloha.home",
            isInteractive = false,
        )
        assertFalse(result)
    }

    @Test
    fun shouldAutoReclaim_blockedWhenScreenAsleepEvenIfNotExplicit() {
        val result = IdleReclaimCoordinator.shouldAutoReclaim(
            nowMs = 100_000L,
            launcherIdleMs = 60_000L,
            audioMode = AudioManager.MODE_NORMAL,
            foregroundPackage = "com.facebook.aloha.home",
            isInteractive = true,
            isScreenAsleep = true,
        )
        assertFalse(result)
    }

    @Test
    fun shouldAutoReclaim_blockedDuringRingtoneAndInCommunication() {
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 100_000L,
                launcherIdleMs = 60_000L,
                audioMode = AudioManager.MODE_RINGTONE,
                foregroundPackage = "com.facebook.aloha.home",
                isInteractive = true,
                isScreenAsleep = false,
            )
        )
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 100_000L,
                launcherIdleMs = 60_000L,
                audioMode = AudioManager.MODE_IN_COMMUNICATION,
                foregroundPackage = "com.facebook.aloha.home",
                isInteractive = true,
                isScreenAsleep = false,
            )
        )
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 100_000L,
                launcherIdleMs = 60_000L,
                audioMode = AudioManager.MODE_IN_CALL,
                foregroundPackage = "com.facebook.aloha.home",
                isInteractive = true,
                isScreenAsleep = false,
            )
        )
    }

    @Test
    fun tickWatchdog_blockedDuringRingtoneAndInCommunication() {
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = 1_000L)

        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 100_000L,
                audioModeOverride = AudioManager.MODE_RINGTONE,
                foregroundPackageOverride = "com.facebook.aloha.home",
                isInteractiveOverride = true,
            )
        )
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 100_000L,
                audioModeOverride = AudioManager.MODE_IN_COMMUNICATION,
                foregroundPackageOverride = "com.facebook.aloha.home",
                isInteractiveOverride = true,
            )
        )
    }

    @Test
    fun shouldAutoReclaim_blockedWhenNightClockActive() {
        val result = IdleReclaimCoordinator.shouldAutoReclaim(
            nowMs = 100_000L,
            launcherIdleMs = 60_000L,
            audioMode = AudioManager.MODE_NORMAL,
            foregroundPackage = "com.facebook.aloha.home",
            isInteractive = true,
            isScreenAsleep = false,
            isNightClockActive = true,
        )
        assertFalse(result)
    }

    @Test
    fun tickWatchdog_blockedWhenScreenOffOrImplicitSleep() {
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = 1_000L)

        // 1. Non-interactive display
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 100_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.aloha.home",
                isInteractiveOverride = false,
            )
        )

        // 2. Implicit sleep (e.g. Meta Launcher "Turn Off Display" / power button)
        ScreenControl.markAsleep(explicit = false)
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 100_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.aloha.home",
                isInteractiveOverride = true,
            )
        )
    }

    @Test
    fun isNightClockActive_respectsOvernightWindow() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, 22 * 60)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, 7 * 60)
            .commit()

        assertTrue(ScreenControl.isNightClockActive(ctx, nowMinute = 23 * 60))
        assertTrue(ScreenControl.isNightClockActive(ctx, nowMinute = 3 * 60))
        assertFalse(ScreenControl.isNightClockActive(ctx, nowMinute = 12 * 60))
        assertFalse(ScreenControl.isNightClockActive(ctx, nowMinute = 7 * 60))
    }

    @Test
    fun shouldDeferUpdatePrompt_trueWhenScreenOffOrNightMode() {
        assertTrue(AutoUpdateWorker.shouldDeferUpdatePrompt(isInteractive = false, isNightClockActive = false))
        assertTrue(AutoUpdateWorker.shouldDeferUpdatePrompt(isInteractive = true, isNightClockActive = true))
        assertTrue(AutoUpdateWorker.shouldDeferUpdatePrompt(isInteractive = false, isNightClockActive = true))
        assertFalse(AutoUpdateWorker.shouldDeferUpdatePrompt(isInteractive = true, isNightClockActive = false))
    }

    @Test
    fun pendingUpdate_persistsLoadsAndClearsAllFields() {
        assertNull(AutoUpdateWorker.loadPendingUpdate(ctx))

        AutoUpdateWorker.persistPendingUpdate(
            context = ctx,
            version = "9.9.9",
            url = "https://example.com/frame-9.9.9.apk",
            notes = "Power gate fix",
            timestampMs = 123456789L,
        )

        val loaded = AutoUpdateWorker.loadPendingUpdate(ctx)
        assertNotNull(loaded)
        assertEquals("9.9.9", loaded!!.version)
        assertEquals("https://example.com/frame-9.9.9.apk", loaded.url)
        assertEquals("Power gate fix", loaded.notes)
        assertEquals(123456789L, loaded.timestampMs)

        AutoUpdateWorker.clearPendingUpdate(ctx)
        assertNull(AutoUpdateWorker.loadPendingUpdate(ctx))
    }
}
