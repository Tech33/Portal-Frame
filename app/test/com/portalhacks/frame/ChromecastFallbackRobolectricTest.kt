package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class ChromecastFallbackRobolectricTest {

    private lateinit var app: android.app.Application
    private lateinit var prefs: SharedPreferences
    private lateinit var diagFile: File
    private lateinit var testExecutor: ExecutorService

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        diagFile = File.createTempFile("diag_cast_test", ".jsonl")
        DiagLogger.configureForTest(logFile = diagFile, enabled = true, uploadUrl = "")
        testExecutor = Executors.newSingleThreadExecutor()
        ChromecastBackdropSource.fetcherOverride = null
    }

    @After
    fun tearDown() {
        ChromecastBackdropSource.fetcherOverride = null
        DiagLogger.resetForTest()
        diagFile.delete()
        testExecutor.shutdownNow()
    }

    private fun buildActivity(): Pair<SlideshowComposeActivity, SlideshowController> {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val loader = ImageLoader(app)
        val container = FrameLayout(activity)
        val controller = SlideshowController(activity, container, loader)
        SlideshowComposeActivity::class.java.getDeclaredField("loader").apply {
            isAccessible = true
            set(activity, loader)
        }
        SlideshowComposeActivity::class.java.getDeclaredField("controller").apply {
            isAccessible = true
            set(activity, controller)
        }
        SlideshowComposeActivity::class.java.getDeclaredField("slideshowContainer").apply {
            isAccessible = true
            set(activity, container)
        }
        return activity to controller
    }

    private fun waitForBackground(activity: SlideshowComposeActivity) {
        val loader = SlideshowComposeActivity::class.java.getDeclaredField("loader").apply {
            isAccessible = true
        }.get(activity) as ImageLoader
        loader.executor().submit {}.get()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun getBooleanField(obj: Any, name: String): Boolean =
        obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.getBoolean(obj)

    private fun getLongField(obj: Any, name: String): Long =
        obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.getLong(obj)

    @Suppress("UNCHECKED_CAST")
    private fun getSlideIds(controller: SlideshowController): List<String> {
        val items = SlideshowController::class.java.getDeclaredField("items").apply {
            isAccessible = true
        }.get(controller) as List<Slide>
        return items.map { it.id }
    }

    private fun getDeckKey(controller: SlideshowController): String? =
        SlideshowController::class.java.getDeclaredField("activeAlbumDeckKey").apply {
            isAccessible = true
        }.get(controller) as String?

    @Test
    fun `no album configured triggers Chromecast photo fetch and uses isolated ShuffleDeckStore key`() {
        val castSlides = (1..4).map {
            Slide("https://lh3.googleusercontent.com/cast_$it=w1280-h800-no", caption = "Loc $it")
        }
        var fetchCount = 0
        ChromecastBackdropSource.fetcherOverride = {
            fetchCount++
            ChromecastBackdropSource.Result(castSlides, isChromecast = true, source = "network")
        }

        val (activity, controller) = buildActivity()
        activity.syncActivePhotoSource(forceReapply = true)
        waitForBackground(activity)

        assertEquals(1, fetchCount)
        assertTrue(getBooleanField(activity, "chromecastFallbackActive"))
        assertFalse(getBooleanField(activity, "chromecastFallbackFailed"))
        assertTrue(getBooleanField(controller, "remote"))
        assertTrue(getBooleanField(controller, "chromecastFallback"))
        assertEquals(castSlides.map { it.id }.toSet(), getSlideIds(controller).toSet())

        val expectedCastKey = ShuffleDeckStore.buildDeckKey(
            mode = "sequential",
            albumUrls = listOf(ChromecastBackdropSource.DECK_SOURCE_ID),
            showcaseMode = ConfigReceiver.DEFAULT_SHOWCASE_MODE,
        )
        val bundledKey = ShuffleDeckStore.buildDeckKey(
            mode = "sequential",
            albumUrls = emptyList(),
            showcaseMode = ConfigReceiver.DEFAULT_SHOWCASE_MODE,
        )
        assertEquals(expectedCastKey, getDeckKey(controller))
        assertNotEquals(bundledKey, getDeckKey(controller))
    }

    @Test
    fun `all albums disabled in Settings triggers Chromecast photo fetch`() {
        val albumUrl = "https://photos.app.goo.gl/familyalbum"
        Albums.add(prefs, albumUrl)
        Albums.setEnabled(prefs, albumUrl, false)
        assertTrue(Albums.enabled(prefs).isEmpty())

        val castSlides = listOf(
            Slide("https://lh3.googleusercontent.com/disabled_cast_1=w1280-h800-no", caption = "Coast"),
            Slide("https://lh3.googleusercontent.com/disabled_cast_2=w1280-h800-no", caption = "Peak"),
        )
        var fetchCount = 0
        ChromecastBackdropSource.fetcherOverride = {
            fetchCount++
            ChromecastBackdropSource.Result(castSlides, isChromecast = true, source = "cache")
        }

        val (activity, controller) = buildActivity()
        activity.syncActivePhotoSource(forceReapply = false)
        waitForBackground(activity)

        assertEquals(1, fetchCount)
        assertTrue(getBooleanField(activity, "chromecastFallbackActive"))
        assertEquals(castSlides.map { it.id }.toSet(), getSlideIds(controller).toSet())
    }

    @Test
    fun `Chromecast fetch failure degrades gracefully to bundled slides without crashing`() {
        ChromecastBackdropSource.fetcherOverride = {
            throw RuntimeException("simulated offline")
        }

        val (activity, controller) = buildActivity()
        activity.syncActivePhotoSource(forceReapply = true)
        waitForBackground(activity)

        assertTrue(getBooleanField(activity, "chromecastFallbackActive"))
        assertTrue(getBooleanField(activity, "chromecastFallbackFailed"))
        assertFalse(getBooleanField(controller, "remote"))
        assertFalse(getBooleanField(controller, "chromecastFallback"))
        assertEquals(
            ChromecastBackdropSource.offlineFallbackSlides().map { it.id }.toSet(),
            getSlideIds(controller).toSet(),
        )
    }

    @Test
    fun `re-enabling album switches cleanly back from Chromecast and discards stale fetch result`() {
        val albumUrl = "https://photos.app.goo.gl/familyalbum"
        val albumSlides = listOf(
            Slide("https://lh3.googleusercontent.com/family_1=w1280-h800-no", caption = "Home 1"),
            Slide("https://lh3.googleusercontent.com/family_2=w1280-h800-no", caption = "Home 2"),
        )
        AlbumCache.write(prefs, albumUrl, albumSlides, "Family")
        Albums.add(prefs, albumUrl)
        Albums.setEnabled(prefs, albumUrl, false)

        val castSlides = listOf(
            Slide("https://lh3.googleusercontent.com/cast_old=w1280-h800-no", caption = "Backdrop"),
        )
        ChromecastBackdropSource.fetcherOverride = {
            ChromecastBackdropSource.Result(castSlides, isChromecast = true, source = "network")
        }

        val (activity, controller) = buildActivity()
        activity.syncActivePhotoSource(forceReapply = true)
        val staleGen = getLongField(activity, "sourceGeneration")
        waitForBackground(activity)
        assertEquals(castSlides.map { it.id }.toSet(), getSlideIds(controller).toSet())

        // Re-enable album -> switches immediately back to cached family album
        Albums.setEnabled(prefs, albumUrl, true)
        activity.syncActivePhotoSource(forceReapply = false)

        assertFalse(getBooleanField(activity, "chromecastFallbackActive"))
        assertFalse(getBooleanField(controller, "chromecastFallback"))
        assertTrue(getBooleanField(controller, "remote"))
        assertEquals(albumSlides.map { it.id }.toSet(), getSlideIds(controller).toSet())

        // Late/stale Chromecast result arriving after album re-enable must be ignored
        activity.applyChromecastResult(
            ChromecastBackdropSource.Result(castSlides, isChromecast = true, source = "network"),
            reason = "stale",
            gen = staleGen,
        )
        assertEquals(albumSlides.map { it.id }.toSet(), getSlideIds(controller).toSet())
    }

    @Test
    fun `ConfigReceiver broadcasts ACTION_RELOAD_SETTINGS when clearing or disabling albums`() {
        val receiver = ConfigReceiver()
        val albumUrl = "https://photos.app.goo.gl/abc123"
        Albums.add(prefs, albumUrl)

        shadowOf(app).clearBroadcastIntents()
        receiver.onReceive(app, Intent(app, ConfigReceiver::class.java).putExtra("disable_url", albumUrl))
        assertTrue(
            shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_RELOAD_SETTINGS },
        )
        assertTrue(Albums.enabled(prefs).isEmpty())

        shadowOf(app).clearBroadcastIntents()
        receiver.onReceive(app, Intent(app, ConfigReceiver::class.java).putExtra("url", ""))
        assertTrue(
            shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_RELOAD_SETTINGS },
        )
        assertTrue(Albums.list(prefs).isEmpty())
    }
}
