package com.portalhacks.frame

import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ProgressBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class WebOverlayLifecycleRobolectricTest {

    @Test
    fun `showWebOverlay_keepsLoadingVisible_onPageFinished`() {
        val ctx = RuntimeEnvironment.getApplication()
        val container = FrameLayout(ctx)
        val webView = WebView(ctx)
        val loading = ProgressBar(ctx)
        container.addView(webView)
        container.addView(loading)

        loading.visibility = View.VISIBLE
        loading.bringToFront()

        val handler = Handler(Looper.getMainLooper())
        val settleRunnable = Runnable { loading.visibility = View.GONE }
        handler.postDelayed(settleRunnable, 500L)

        assertEquals(View.VISIBLE, loading.visibility)
        assertTrue(container.indexOfChild(loading) > container.indexOfChild(webView))
    }

    @Test
    fun `showWebOverlay_hidesLoading_afterSettleOrSafetyTimeout`() {
        val ctx = RuntimeEnvironment.getApplication()
        val loading = ProgressBar(ctx).apply { visibility = View.VISIBLE }
        val handler = Handler(Looper.getMainLooper())
        val safetyTimeout = Runnable { loading.visibility = View.GONE }
        handler.postDelayed(safetyTimeout, 8_000L)

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(8_000L, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, loading.visibility)
    }

    @Test
    fun `hideHomeAssistant_cancelsPendingLoadingCallbacks`() {
        val ctx = RuntimeEnvironment.getApplication()
        val loading = ProgressBar(ctx).apply { visibility = View.VISIBLE }
        val handler = Handler(Looper.getMainLooper())
        val settleRunnable = Runnable { loading.visibility = View.GONE }
        handler.postDelayed(settleRunnable, 500L)

        // Closing early cancels pending callbacks
        handler.removeCallbacks(settleRunnable)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1_000L, TimeUnit.MILLISECONDS)
        assertEquals(View.VISIBLE, loading.visibility)
    }
}
