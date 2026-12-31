package com.portalhacks.frame

import android.content.Context
import android.os.Looper
import android.widget.FrameLayout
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class ChromecastResilienceRobolectricTest {

    private lateinit var app: android.app.Application
    private lateinit var diagFile: File

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        File(app.cacheDir, "chromecast_backdrop_cache.json").delete()
        File(app.cacheDir, "bing_backdrop_cache.json").delete()
        ChromecastBackdropSource.clearDeadUrls(app)
        ChromecastBackdropSource.fetcherOverride = null
        ChromecastBackdropSource.httpGetOverride = null
        ChromecastBackdropSource.bingHttpGetOverride = null
        diagFile = File.createTempFile("diag_cast_resilience", ".jsonl")
        DiagLogger.configureForTest(logFile = diagFile, enabled = true, uploadUrl = "")
    }

    @After
    fun tearDown() {
        ChromecastBackdropSource.fetcherOverride = null
        ChromecastBackdropSource.httpGetOverride = null
        ChromecastBackdropSource.bingHttpGetOverride = null
        ChromecastBackdropSource.clearDeadUrls(app)
        DiagLogger.resetForTest()
        diagFile.delete()
    }

    private fun buildController(): SlideshowController {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val loader = ImageLoader(app)
        val container = FrameLayout(activity)
        return SlideshowController(activity, container, loader)
    }

    private fun setField(obj: Any, name: String, value: Any?) {
        obj.javaClass.getDeclaredField(name).apply {
            isAccessible = true
            set(obj, value)
        }
    }

    private fun getField(obj: Any, name: String): Any? =
        obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj)

    @Test
    fun `fetchWithStatus falls back to Bing when Chromecast fails and to bundled when both fail`() {
        ChromecastBackdropSource.httpGetOverride = { 500 to "" }
        ChromecastBackdropSource.bingHttpGetOverride = {
            200 to """{"images":[{"url":"/th?id=OHR.Test_1920x1080.jpg","title":"Test","copyright":"Bing"}]}"""
        }

        val bingResult = ChromecastBackdropSource.fetchWithStatus(app)
        assertTrue(bingResult.isChromecast)
        assertEquals("bing_fallback", bingResult.source)
        assertEquals(1, bingResult.slides.size)
        assertEquals("https://www.bing.com/th?id=OHR.Test_1920x1080.jpg", bingResult.slides[0].id)

        // Now clear Bing cache and make both fail -> bundled fallback
        File(app.cacheDir, "bing_backdrop_cache.json").delete()
        ChromecastBackdropSource.bingHttpGetOverride = { 503 to "" }
        val bundledResult = ChromecastBackdropSource.fetchWithStatus(app)
        assertFalse(bundledResult.isChromecast)
        assertEquals("bundled", bundledResult.source)
        assertEquals(5, bundledResult.slides.size)
    }

    @Test
    fun `markDeadUrl persists and prunes dead URL from subsequent fetchWithStatus`() {
        val deadUrl = "https://lh6.googleusercontent.com/dead_photo.jpg"
        val liveUrl = "https://lh4.googleusercontent.com/live_photo.jpg"
        ChromecastBackdropSource.httpGetOverride = {
            200 to """
                [
                  {"url":"$deadUrl","author":"Gone"},
                  {"url":"$liveUrl","author":"Here"}
                ]
            """.trimIndent()
        }

        val first = ChromecastBackdropSource.fetchWithStatus(app)
        assertEquals(2, first.slides.size)

        ChromecastBackdropSource.markDeadUrl(app, deadUrl)
        val second = ChromecastBackdropSource.fetchWithStatus(app)
        assertEquals(1, second.slides.size)
        assertEquals(liveUrl, second.slides[0].id)
    }

    @Test
    fun `handleSlideLoadFailure prunes 404 only in chromecast mode and schedules fast skip`() {
        val controller = buildController()
        val deadCastUrl = "https://lh6.googleusercontent.com/cast_404.jpg"
        val albumUrl = "https://lh3.googleusercontent.com/album_404.jpg"

        setField(controller, "items", mutableListOf(Slide(deadCastUrl, null), Slide("https://lh4.googleusercontent.com/ok.jpg", null)))
        setField(controller, "remote", true)
        setField(controller, "chromecastFallback", true)
        setField(controller, "running", true)
        setField(controller, "animGen", 1L)
        ImageLoader.recordPermanentHttpError(deadCastUrl, 404)

        controller.handleSlideLoadFailure(failedIndex = 0, isPair = false, gen = 1L, isInitialShow = false)
        assertTrue(ChromecastBackdropSource.loadDeadUrls(app).contains(deadCastUrl))
        assertNotNull(getField(controller, "pendingSkipRetry"))

        // Negative regression: user album 404 must NOT be added to Chromecast dead URL list
        setField(controller, "items", mutableListOf(Slide(albumUrl, null), Slide("https://lh3.googleusercontent.com/album_ok.jpg", null)))
        setField(controller, "chromecastFallback", false)
        ImageLoader.recordPermanentHttpError(albumUrl, 404)
        controller.handleSlideLoadFailure(failedIndex = 0, isPair = false, gen = 1L, isInitialShow = false)
        assertFalse(ChromecastBackdropSource.loadDeadUrls(app).contains(albumUrl))
    }

    @Test
    fun `handleSlideLoadFailure falls back to bundled slides after max consecutive failures`() {
        val controller = buildController()
        val badSlides = (1..10).map { Slide("https://lh6.googleusercontent.com/bad_$it.jpg", null) }.toMutableList()
        setField(controller, "items", badSlides)
        setField(controller, "remote", true)
        setField(controller, "chromecastFallback", true)
        setField(controller, "running", true)
        setField(controller, "animGen", 5L)
        setField(controller, "consecutiveLoadFailures", 7)

        controller.handleSlideLoadFailure(failedIndex = 0, isPair = false, gen = 5L, isInitialShow = false)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(getField(controller, "remote") as Boolean)
        assertFalse(getField(controller, "chromecastFallback") as Boolean)
        @Suppress("UNCHECKED_CAST")
        val items = getField(controller, "items") as List<Slide>
        assertEquals(ChromecastBackdropSource.offlineFallbackSlides().map { it.id }, items.map { it.id })
    }

    @Test
    fun `stale gen failure is ignored and stop cancels pendingSkipRetry`() {
        val controller = buildController()
        setField(controller, "items", mutableListOf(Slide("https://lh6.googleusercontent.com/a.jpg", null), Slide("https://lh6.googleusercontent.com/b.jpg", null)))
        setField(controller, "remote", true)
        setField(controller, "chromecastFallback", true)
        setField(controller, "running", true)
        setField(controller, "animGen", 10L)

        // Stale gen ignored
        controller.handleSlideLoadFailure(failedIndex = 0, isPair = false, gen = 9L, isInitialShow = false)
        assertNull(getField(controller, "pendingSkipRetry"))

        // Current gen schedules retry, then stop() cancels it
        controller.handleSlideLoadFailure(failedIndex = 0, isPair = false, gen = 10L, isInitialShow = false)
        assertNotNull(getField(controller, "pendingSkipRetry"))
        controller.stop()
        assertNull(getField(controller, "pendingSkipRetry"))
    }
}
