package com.portalhacks.frame

import android.content.Context
import android.media.AudioManager
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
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
class GuardReclaimAndWatchdogTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        IdleReclaimCoordinator.resetReclaimState()
        ScreenControl.markAwake()
    }

    @Test
    fun `reclaimNow clears yield window`() {
        val now = System.currentTimeMillis()
        IdleReclaimCoordinator.setYieldWindow(nowMs = now, durationMs = 60_000L)
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = now + 1000L,
                launcherIdleMs = 120_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = "com.facebook.alohaapps.launcher"
            )
        )

        ScreensaverGuardService.reclaimNow(context)

        assertTrue(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = now + 120_000L,
                launcherIdleMs = 120_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = "com.facebook.alohaapps.launcher"
            )
        )
    }

    @Test
    fun `isCallActive blocks reclaim during WhatsApp or in-communication audio`() {
        assertTrue(IdleReclaimCoordinator.isCallActive(AudioManager.MODE_IN_COMMUNICATION, null))
        assertTrue(IdleReclaimCoordinator.isCallActive(AudioManager.MODE_NORMAL, "com.whatsapp"))
        assertFalse(IdleReclaimCoordinator.isCallActive(AudioManager.MODE_NORMAL, "com.facebook.alohaapps.launcher"))
    }

    @Test
    fun `scheduleWatchdog enqueues unique periodic WorkManager job`() {
        ScreensaverGuardService.scheduleWatchdog(context)
        val infos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork("screensaver_guard_watchdog")
            .get()
        assertEquals(1, infos.size)
        assertEquals(WorkInfo.State.ENQUEUED, infos[0].state)
    }
}
