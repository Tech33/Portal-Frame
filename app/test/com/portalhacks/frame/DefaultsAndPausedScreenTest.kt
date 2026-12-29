package com.portalhacks.frame

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class DefaultsAndPausedScreenTest {

    private fun getField(obj: Any, name: String): Any {
        val f = obj.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(obj)!!
    }

    private fun findTextView(root: View, matcher: (TextView) -> Boolean): TextView? {
        if (root is TextView && matcher(root)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findTextView(root.getChildAt(i), matcher)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findEditText(root: View): EditText? {
        if (root is EditText) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findEditText(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    @Test
    fun freshInstallDefaults_matchUpdatedSpec() {
        assertEquals(1.50f, ConfigReceiver.DEFAULT_MEDIA_WIDGET_SCALE, 0.001f)
        assertEquals(1.30f, ConfigReceiver.DEFAULT_FONT_SCALE, 0.001f)
        assertEquals(120_000L, ConfigReceiver.DEFAULT_POST_CALL_IDLE_RESET_MS)
        assertEquals(false, ConfigReceiver.DEFAULT_PRESENCE_ENABLED)
        assertEquals(1.15f, ConfigReceiver.DEFAULT_CLOCK_SCALE, 0.001f)
    }

    @Test
    fun pausedScreen_keepsClockWidgetVisible_andSizesPrivacyButtonToMatchDock() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        val clockBox = getField(controller, "clockBox") as LinearLayout
        clockBox.alpha = 1f

        controller.pauseSlideshow()

        // Positive check: Clock Widget remains visible on the Paused on this photo screen
        assertEquals(1f, clockBox.alpha, 0.001f)

        val dock = getField(controller, "bottomControlDock") as LinearLayout
        val exitBtn = findTextView(dock) { it.text.toString() == "✕ Exit this Frame App" }
        val remoteBtn = findTextView(dock) { it.text.toString().contains("Web Remote") }
        val settingsBtn = findTextView(dock) { it.text.toString().contains("Settings") }
        val privacyBtn = findTextView(dock) { it.text.toString() == "Privacy Clock" }

        assertNotNull(exitBtn)
        assertNotNull(remoteBtn)
        assertNotNull(settingsBtn)
        assertNotNull(privacyBtn)
        assertEquals(1, exitBtn!!.maxLines)
        assertEquals(1, privacyBtn!!.maxLines)

        assertEquals(remoteBtn!!.textSize, privacyBtn.textSize, 0.1f)
        assertEquals(settingsBtn!!.textSize, privacyBtn.textSize, 0.1f)
        assertEquals(remoteBtn.paddingTop, privacyBtn.paddingTop)
        assertEquals(remoteBtn.paddingBottom, privacyBtn.paddingBottom)
        assertEquals(settingsBtn.paddingTop, privacyBtn.paddingTop)
        assertEquals(settingsBtn.paddingBottom, privacyBtn.paddingBottom)
    }

    @Test
    fun webRemoteQr_reusesFullscreenQrScreenWithoutManualAlbumEntry_andCleansUp() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))
        controller.pauseSlideshow()

        val dock = getField(controller, "bottomControlDock") as LinearLayout
        val remoteBtn = findTextView(dock) { it.text.toString().contains("Web Remote") }!!
        remoteBtn.performClick()

        val qrOverlay = getField(controller, "pauseRemoteQrOverlay") as FrameLayout
        val qrScreen = getField(controller, "pauseRemoteQrScreen") as FullscreenQrScreen.Handle

        assertEquals(View.VISIBLE, qrOverlay.visibility)
        assertTrue(qrOverlay.getChildAt(0) is ScrollView)
        assertEquals("Web Remote", qrScreen.titleView.text.toString())
        assertEquals("Scan with your phone", qrScreen.headingView.text.toString())
        assertTrue(qrScreen.subtitleView.text.toString().contains("control slideshow"))
        assertNotNull(qrScreen.qrImage.drawable)

        // Negative regression: Web Remote QR screen must NOT include album manual-entry EditText
        assertNull(findEditText(qrOverlay))

        // Exit button dismisses overlay
        qrScreen.exitButton.performClick()
        qrOverlay.animate().cancel()
        // Trigger immediate end-action cleanup by verifying hidePlayButtonOverlay also hides it
        controller.resumeSlideshow()
        assertEquals(View.GONE, qrOverlay.visibility)
    }

    @Test
    fun addAlbumScan_reusesFullscreenQrScreenWithManualAlbumEntry() {
        val intent = Intent(RuntimeEnvironment.getApplication(), PhotosActivity::class.java)
            .putExtra("goto", "scan")
        val activity = Robolectric.buildActivity(PhotosActivity::class.java, intent).create().get()
        val root = getField(activity, "root") as FrameLayout

        val title = findTextView(root) { it.text.toString() == "Add an Album" }
        val heading = findTextView(root) { it.text.toString() == "Scan with your phone" }
        val exitBtn = findTextView(root) { it.text.toString() == "✕ Exit" }
        val manualInput = findEditText(root)

        assertNotNull(title)
        assertNotNull(heading)
        assertNotNull(exitBtn)
        assertNotNull(manualInput)
        assertTrue(root.getChildAt(0) is ScrollView)
    }
}
