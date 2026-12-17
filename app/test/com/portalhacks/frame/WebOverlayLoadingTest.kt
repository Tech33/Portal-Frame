package com.portalhacks.frame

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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class WebOverlayLoadingTest {

    @Test
    fun `bringToFront places haLoadingView above haWebView in FrameLayout`() {
        val ctx = RuntimeEnvironment.getApplication()
        val container = FrameLayout(ctx)
        val webView = WebView(ctx)
        val loadingView = ProgressBar(ctx)

        container.addView(loadingView)
        container.addView(webView)
        assertTrue(container.indexOfChild(loadingView) < container.indexOfChild(webView))

        loadingView.visibility = View.VISIBLE
        loadingView.bringToFront()

        assertEquals(View.VISIBLE, loadingView.visibility)
        assertTrue(container.indexOfChild(loadingView) > container.indexOfChild(webView))
    }
}
