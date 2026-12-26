package com.portalhacks.frame

import android.content.Context
import android.media.AudioManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class PostCallIdleDelayTest {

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
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        IdleReclaimCoordinator.resetReclaimState()
        ScreenControl.markAwake()
    }

    @Test
    fun `default_is2Minutes_andAll7PresetsRoundTripWithExpectedLabels`() {
        assertEquals(120_000L, IdleReclaimCoordinator.readPostCallIdleDelayMs(ctx))
        assertEquals("2 min", IdleReclaimCoordinator.formatPostCallIdleDelay(120_000L))

        val expected = listOf(
            45_000L to "45s",
            60_000L to "1 min",
            120_000L to "2 min",
            180_000L to "3 min",
            240_000L to "4 min",
            300_000L to "5 min",
            IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS to "Never",
        )
        assertEquals(expected.map { it.first }, IdleReclaimCoordinator.POST_CALL_IDLE_PRESETS_MS)

        expected.forEachIndexed { index, (ms, label) ->
            assertEquals(label, IdleReclaimCoordinator.formatPostCallIdleDelay(ms))
            assertEquals(index, IdleReclaimCoordinator.postCallIdleDelayToStepIndex(ms))
            assertEquals(ms, IdleReclaimCoordinator.stepIndexToPostCallIdleDelay(index))
        }
    }

    @Test
    fun `everyTimedPreset_persistsAndWatchdogSchedulesMatchingDelayAfterCallEnds`() {
        val timedPresets = listOf(45_000L, 60_000L, 120_000L, 180_000L, 240_000L, 300_000L)
        for (presetMs in timedPresets) {
            IdleReclaimCoordinator.resetReclaimState()
            val saved = IdleReclaimCoordinator.writePostCallIdleDelayMs(ctx, presetMs)
            assertEquals(presetMs, saved)
            assertEquals(presetMs, IdleReclaimCoordinator.readPostCallIdleDelayMs(ctx))

            // Simulate slideshow paused and call starting, then ending at callEndMs
            IdleReclaimCoordinator.onSlideshowPaused(nowMs = 1_000L)
            IdleReclaimCoordinator.onCallStateObserved(AudioManager.MODE_IN_COMMUNICATION, "com.whatsapp", nowMs = 2_000L)
            val callEndMs = 10_000L
            IdleReclaimCoordinator.onCallStateObserved(AudioManager.MODE_NORMAL, IdleReclaimCoordinator.LAUNCHER_PACKAGE, nowMs = callEndMs)
            assertEquals(callEndMs, IdleReclaimCoordinator.lastSlideshowPausedMs)

            // 1ms before configured delay: watchdog must NOT fire
            val firedEarly = ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = callEndMs + presetMs - 1L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                isInteractiveOverride = true,
            )
            assertFalse("Expected no reclaim at ${presetMs - 1L}ms for preset $presetMs", firedEarly)

            // Exactly at configured delay: watchdog MUST fire
            val firedOnTime = ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = callEndMs + presetMs,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                isInteractiveOverride = true,
            )
            assertTrue("Expected reclaim at ${presetMs}ms for preset $presetMs", firedOnTime)
        }
    }

    @Test
    fun `neverPreset_disablesAutoReclaim_andCancelsPendingPostCallTimer`() {
        // Start with a pending post-call timer under default 45s
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = 1_000L)
        IdleReclaimCoordinator.onCallStateObserved(AudioManager.MODE_IN_CALL, "com.facebook.aloha.calling", nowMs = 2_000L)
        IdleReclaimCoordinator.onCallStateObserved(AudioManager.MODE_NORMAL, IdleReclaimCoordinator.LAUNCHER_PACKAGE, nowMs = 10_000L)
        assertEquals(10_000L, IdleReclaimCoordinator.lastSlideshowPausedMs)

        // Switching to Never cancels the pending timer immediately
        val saved = IdleReclaimCoordinator.writePostCallIdleDelayMs(ctx, IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS)
        assertEquals(IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS, saved)
        assertEquals(0L, IdleReclaimCoordinator.lastSlideshowPausedMs)

        // Direct shouldAutoReclaim returns false when Never sentinel is passed
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 999_999L,
                launcherIdleMs = 600_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                idleThresholdMs = IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS,
            )
        )

        // A new call ending while Never is set does not trigger reclaim even 10 minutes later
        IdleReclaimCoordinator.onCallStateObserved(AudioManager.MODE_IN_COMMUNICATION, "com.whatsapp", nowMs = 20_000L)
        IdleReclaimCoordinator.onCallStateObserved(AudioManager.MODE_NORMAL, IdleReclaimCoordinator.LAUNCHER_PACKAGE, nowMs = 30_000L)
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 630_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                isInteractiveOverride = true,
            )
        )
        assertEquals(0L, IdleReclaimCoordinator.lastSlideshowPausedMs)

        // Auto reclaimSlideshow(force = false) is blocked; explicit reclaimSlideshow(force = true) still works
        assertFalse(IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs = 640_000L, force = false))
        assertTrue(IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs = 640_000L, force = true))

        // Switching back from Never to 45s does not immediately fire on a stale timestamp
        IdleReclaimCoordinator.writePostCallIdleDelayMs(ctx, 45_000L)
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 700_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                isInteractiveOverride = true,
            )
        )
    }

    @Test
    fun `unknownOrCorruptedPersistedValues_safelyFallBackTo2Minutes`() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        for (invalid in listOf(0L, -2L, -999L, 30_000L, 90_000L, 999_999L)) {
            prefs.edit().putLong(ConfigReceiver.KEY_POST_CALL_IDLE_RESET_MS, invalid).commit()
            assertEquals(
                "Expected fallback to 2 min for invalid value $invalid",
                120_000L,
                IdleReclaimCoordinator.readPostCallIdleDelayMs(ctx),
            )
            assertEquals(2, IdleReclaimCoordinator.postCallIdleDelayToStepIndex(invalid))
        }

        // Corrupted wrong-type entry (String instead of Long)
        prefs.edit().putString(ConfigReceiver.KEY_POST_CALL_IDLE_RESET_MS, "not_a_number").commit()
        assertEquals(120_000L, IdleReclaimCoordinator.readPostCallIdleDelayMs(ctx))

        // writePostCallIdleDelayMs normalizes invalid input to 2 min before saving
        val normalized = IdleReclaimCoordinator.writePostCallIdleDelayMs(ctx, 12_345L)
        assertEquals(120_000L, normalized)
        assertEquals(120_000L, prefs.getLong(ConfigReceiver.KEY_POST_CALL_IDLE_RESET_MS, -99L))
    }

    @Test
    fun `activeCallYield_remainsUntouchedWithConfiguredDelay`() {
        IdleReclaimCoordinator.writePostCallIdleDelayMs(ctx, 300_000L)
        IdleReclaimCoordinator.onSlideshowResumed()
        var yielded = false
        IdleReclaimCoordinator.onCallYieldRequested = { yielded = true }

        val fired = ScreensaverGuardService.tickIdleReclaimWatchdog(
            ctx = ctx,
            nowMs = 5_000L,
            audioModeOverride = AudioManager.MODE_IN_COMMUNICATION,
            foregroundPackageOverride = "com.whatsapp",
            isInteractiveOverride = true,
        )
        assertFalse(fired)
        assertTrue(yielded)
    }
}
