package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.media.AudioManager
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
class ForegroundAppIdleGateTest {

    private lateinit var ctx: android.app.Application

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
    fun `activeBrowser_blocksReclaimBeforeIdleTimeout_andAllowsAfter5MinIdle`() {
        val chrome = "org.chromium.chrome"
        assertTrue(IdleReclaimCoordinator.isForegroundAppActive(chrome))
        assertFalse(IdleReclaimCoordinator.isForegroundAppActive(IdleReclaimCoordinator.LAUNCHER_PACKAGE))
        assertFalse(IdleReclaimCoordinator.isForegroundAppActive("com.portalhacks.frame"))
        assertFalse(IdleReclaimCoordinator.isForegroundAppActive("com.android.systemui"))

        val pauseMs = 1_000L
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = pauseMs)
        IdleReclaimCoordinator.onForegroundWindowChanged(chrome, AudioManager.MODE_NORMAL, nowMs = pauseMs)

        // At 2 min (the launcher/post-call default), Chrome must NOT be reclaimed
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = pauseMs + 120_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = chrome,
                isMusicActiveOverride = false,
                isAirPlayActiveOverride = false,
                isSendspinActiveOverride = false,
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)

        // 1ms before 5 min default foreground-app timeout: still blocked
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = pauseMs + 299_999L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = chrome,
                isMusicActiveOverride = false,
                isAirPlayActiveOverride = false,
                isSendspinActiveOverride = false,
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)

        // At 5 min with no further user interaction: reclaim is allowed
        assertTrue(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = pauseMs + 300_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = chrome,
                isMusicActiveOverride = false,
                isAirPlayActiveOverride = false,
                isSendspinActiveOverride = false,
            )
        )
        val started = Shadows.shadowOf(ctx).nextStartedActivity
        assertNotNull(started)
        assertEquals(SlideshowComposeActivity::class.java.name, started.component?.className)
    }

    @Test
    fun `userInteractionInBrowser_resetsIdleClock_viaAccessibilityEvents`() {
        val service = Robolectric.setupService(PortalAccessibilityService::class.java)
        val chrome = "org.chromium.chrome"

        fun sendEvent(type: Int, pkg: String) {
            val event = AccessibilityEvent.obtain(type).apply { packageName = pkg }
            service.onAccessibilityEvent(event)
            event.recycle()
        }

        // Interaction inside Chrome records lastUserInteractionMs
        sendEvent(AccessibilityEvent.TYPE_VIEW_CLICKED, chrome)
        val afterClick = IdleReclaimCoordinator.lastUserInteractionMs
        assertTrue("Expected click event to update lastUserInteractionMs", afterClick > 0L)

        // Frame's own events and SystemUI overlays must NOT overwrite lastUserInteractionMs
        sendEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED, "com.portalhacks.frame")
        sendEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "com.android.systemui")
        assertEquals(afterClick, IdleReclaimCoordinator.lastUserInteractionMs)

        // Scroll/content-change simulation with deterministic timestamps blocks reclaim
        val pauseMs = 10_000L
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = pauseMs)
        IdleReclaimCoordinator.onForegroundWindowChanged(chrome, AudioManager.MODE_NORMAL, nowMs = pauseMs)
        IdleReclaimCoordinator.onUserInteraction(chrome, nowMs = pauseMs + 250_000L)

        // 5 min since pause, but only 50s since last browser interaction -> MUST stay blocked
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = pauseMs + 300_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = chrome,
                isMusicActiveOverride = false,
                isAirPlayActiveOverride = false,
                isSendspinActiveOverride = false,
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)

        // 5 min after the last interaction -> allowed
        assertTrue(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = pauseMs + 250_000L + 300_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = chrome,
                isMusicActiveOverride = false,
                isAirPlayActiveOverride = false,
                isSendspinActiveOverride = false,
            )
        )
    }

    @Test
    fun `activeExternalMediaPlayback_blocksReclaim_unlessAirPlayOrSendspinOwnsAudio`() {
        val pauseMs = 1_000L
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = pauseMs)
        val idleNowMs = pauseMs + 600_000L

        // External app playing audio (neither AirPlay nor Sendspin active) -> BLOCKED
        assertTrue(
            IdleReclaimCoordinator.isExternalMediaPlaying(
                isMusicActive = true,
                isAirPlayActive = false,
                isSendspinActive = false,
            )
        )
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = idleNowMs,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                isMusicActiveOverride = true,
                isAirPlayActiveOverride = false,
                isSendspinActiveOverride = false,
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)

        // AirPlay owns audio -> NOT blocked by external media gate
        assertFalse(
            IdleReclaimCoordinator.isExternalMediaPlaying(
                isMusicActive = true,
                isAirPlayActive = true,
                isSendspinActive = false,
            )
        )
        assertTrue(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = idleNowMs,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                isMusicActiveOverride = true,
                isAirPlayActiveOverride = true,
                isSendspinActiveOverride = false,
            )
        )

        // Reset debounce and verify Sendspin owns audio -> NOT blocked
        IdleReclaimCoordinator.resetReclaimState()
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = pauseMs)
        assertFalse(
            IdleReclaimCoordinator.isExternalMediaPlaying(
                isMusicActive = true,
                isAirPlayActive = false,
                isSendspinActive = true,
            )
        )
        assertTrue(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = idleNowMs,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                isMusicActiveOverride = true,
                isAirPlayActiveOverride = false,
                isSendspinActiveOverride = true,
            )
        )
    }

    @Test
    fun `voiceCallModes_and_neverForegroundTimeout_blockReclaim`() {
        val pauseMs = 1_000L
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = pauseMs)
        val idleNowMs = pauseMs + 600_000L

        for (mode in listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_RINGTONE)) {
            assertFalse(
                "Expected reclaim blocked for audio mode $mode",
                ScreensaverGuardService.tickIdleReclaimWatchdog(
                    ctx = ctx,
                    nowMs = idleNowMs,
                    audioModeOverride = mode,
                    foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                    isMusicActiveOverride = false,
                )
            )
        }

        // Configurable timeout via ConfigReceiver broadcast + Never sentinel
        val receiver = ConfigReceiver()
        receiver.onReceive(
            ctx,
            Intent().putExtra(ConfigReceiver.KEY_FOREGROUND_APP_IDLE_TIMEOUT_MS, IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS)
        )
        assertEquals(IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS, IdleReclaimCoordinator.readForegroundAppIdleTimeoutMs(ctx))
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = idleNowMs,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "org.chromium.chrome",
                isMusicActiveOverride = false,
            )
        )
    }

    @Test
    fun `idleTimeoutExpiredOnHomeScreen_allowsReclaim_andExplicitForceReclaimWorks`() {
        val pauseMs = 1_000L
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = pauseMs)

        // Home screen idle >= 2 min post-call default with no media -> allows reclaim
        assertTrue(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = pauseMs + 120_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                isMusicActiveOverride = false,
                isAirPlayActiveOverride = false,
                isSendspinActiveOverride = false,
            )
        )
        assertNotNull(Shadows.shadowOf(ctx).nextStartedActivity)

        // Explicit force reclaim still succeeds when no call is active
        IdleReclaimCoordinator.resetReclaimState()
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = pauseMs)
        IdleReclaimCoordinator.onForegroundWindowChanged("org.chromium.chrome", AudioManager.MODE_NORMAL, nowMs = pauseMs)
        assertTrue(IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs = pauseMs + 1_000L, force = true))
    }
}
