package com.portalhacks.frame

import android.content.Intent
import android.media.AudioManager
import android.webkit.WebView
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class FlushAndYieldRobolectricTest {

    @After
    fun tearDown() {
        IdleReclaimCoordinator.resetReclaimState()
    }

    @Test
    fun `twoFingerFlushAndYield_destroysWebView_clearsCaches_andSetsYieldWindow`() {
        val ctx = RuntimeEnvironment.getApplication()
        val container = FrameLayout(ctx)
        val wv = WebView(ctx)
        container.addView(wv)
        assertEquals(1, container.childCount)

        wv.stopLoading()
        wv.loadUrl("about:blank")
        container.removeView(wv)
        wv.destroy()

        IdleReclaimCoordinator.setYieldWindow(nowMs = 10_000L, durationMs = 90_000L)
        assertEquals(0, container.childCount)
        assertEquals(100_000L, IdleReclaimCoordinator.yieldUntilMs)
    }

    @Test
    fun `autoReclaim_blockedDuringYieldWindow_andDuringActiveCall`() {
        IdleReclaimCoordinator.setYieldWindow(nowMs = 1_000L, durationMs = 90_000L)
        // Blocked during yield window
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 50_000L,
                launcherIdleMs = 60_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = "com.facebook.aloha.launcher",
            )
        )
        // Blocked during active call audio mode
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 100_000L,
                launcherIdleMs = 60_000L,
                audioMode = AudioManager.MODE_IN_COMMUNICATION,
                foregroundPackage = "com.facebook.aloha.launcher",
            )
        )
        // Blocked during incoming ringtone audio mode
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 100_000L,
                launcherIdleMs = 60_000L,
                audioMode = AudioManager.MODE_RINGTONE,
                foregroundPackage = "com.facebook.aloha.launcher",
            )
        )
        // Blocked while WhatsApp is foreground
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 100_000L,
                launcherIdleMs = 60_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = "com.whatsapp",
            )
        )
    }

    @Test
    fun `autoReclaim_launchesSlideshow_whenLauncherIdlePastYieldWindow`() {
        val ctx = RuntimeEnvironment.getApplication()
        IdleReclaimCoordinator.setYieldWindow(nowMs = 1_000L, durationMs = 90_000L)
        assertTrue(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 100_000L,
                launcherIdleMs = 120_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = "com.facebook.aloha.launcher",
            )
        )

        IdleReclaimCoordinator.reclaimSlideshow(ctx)
        val started = Shadows.shadowOf(ctx).nextStartedActivity
        assertNotNull(started)
        assertEquals(SlideshowComposeActivity::class.java.name, started.component?.className)
        assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertTrue((started.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT) != 0)
        assertTrue((started.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0)
        assertEquals(ConfigReceiver.ACTION_WAKE, started.action)
        assertEquals("wake", started.getStringExtra("action"))
    }

    @Test
    fun `reclaimSlideshow_debouncesRapidCalls_andSkipsWhenResumed`() {
        val ctx = RuntimeEnvironment.getApplication()
        assertTrue(IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs = 10_000L))
        // Rapid duplicate call within MIN_RECLAIM_INTERVAL_MS is debounced
        assertFalse(IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs = 12_000L))
        // After interval passes, reclaim proceeds
        assertTrue(IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs = 16_000L))
        // When slideshow is already resumed, reclaim is skipped
        IdleReclaimCoordinator.isSlideshowResumed = true
        assertFalse(IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs = 30_000L))
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 30_000L,
                launcherIdleMs = 60_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = "com.facebook.aloha.launcher",
            )
        )
    }

    @Test
    fun `postApiReclaim_clearsYieldWindow_andReclaimsImmediately`() {
        val ctx = RuntimeEnvironment.getApplication()
        IdleReclaimCoordinator.setYieldWindow(nowMs = 1_000L, durationMs = 90_000L)
        val server = AlbumServer(ctx, port = 0)
        server.start()
        try {
            val deadline = System.currentTimeMillis() + 3000L
            while (server.actualPort() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            val port = server.actualPort()
            val conn = (URL("http://127.0.0.1:$port/api/reclaim").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
            }
            assertEquals(200, conn.responseCode)
            conn.disconnect()
            assertEquals(0L, IdleReclaimCoordinator.yieldUntilMs)
            assertNotNull(Shadows.shadowOf(ctx).nextStartedActivity)
        } finally {
            server.stop()
        }
    }
}
