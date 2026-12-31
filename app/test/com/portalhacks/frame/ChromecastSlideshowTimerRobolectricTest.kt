package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class ChromecastSlideshowTimerRobolectricTest {

    private lateinit var app: android.app.Application
    private lateinit var prefs: SharedPreferences
    private lateinit var diagFile: File

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        diagFile = File.createTempFile("diag_cast_timer_test", ".jsonl")
        DiagLogger.configureForTest(logFile = diagFile, enabled = true, uploadUrl = "")
        ChromecastBackdropSource.fetcherOverride = null
    }

    @After
    fun tearDown() {
        ChromecastBackdropSource.fetcherOverride = null
        DiagLogger.resetForTest()
        diagFile.delete()
    }

    private fun buildActivityAndController(): Pair<SlideshowComposeActivity, SlideshowController> {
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

    private fun getHandler(controller: SlideshowController): Handler =
        SlideshowController::class.java.getDeclaredField("handler").apply {
            isAccessible = true
        }.get(controller) as Handler

    private fun getAutoTick(controller: SlideshowController): Runnable =
        SlideshowController::class.java.getDeclaredField("autoTick").apply {
            isAccessible = true
        }.get(controller) as Runnable

    private fun invokeScheduleAuto(controller: SlideshowController) {
        SlideshowController::class.java.getDeclaredMethod("scheduleAuto").apply {
            isAccessible = true
            invoke(controller)
        }
    }

    private fun setBooleanField(obj: Any, name: String, value: Boolean) {
        obj.javaClass.getDeclaredField(name).apply {
            isAccessible = true
            setBoolean(obj, value)
        }
    }

    private fun getIntField(obj: Any, name: String): Int =
        obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.getInt(obj)

    private fun awaitDiagContains(vararg needles: String, timeoutMs: Long = 2_000L): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val text = if (diagFile.exists()) diagFile.readText() else ""
            if (needles.all { text.contains(it) }) return text
            Thread.sleep(10L)
        }
        return if (diagFile.exists()) diagFile.readText() else ""
    }

    private fun sampleCastSlides(): List<Slide> = (1..4).map {
        Slide("https://lh3.googleusercontent.com/timer_cast_$it=w1280-h800-no", caption = "Cast $it")
    }

    @Test
    fun `clampDelayMs and resolveDelayMs clamp out-of-range values and keep valid presets`() {
        assertEquals(ConfigReceiver.MIN_DELAY_MS, ConfigReceiver.clampDelayMs(-1000L))
        assertEquals(ConfigReceiver.MIN_DELAY_MS, ConfigReceiver.clampDelayMs(0L))
        assertEquals(ConfigReceiver.MIN_DELAY_MS, ConfigReceiver.clampDelayMs(500L))
        assertEquals(ConfigReceiver.MAX_DELAY_MS, ConfigReceiver.clampDelayMs(999_999_999L))
        assertEquals(15_000L, ConfigReceiver.clampDelayMs(15_000L))
        assertEquals(ConfigReceiver.MAX_DELAY_MS, ConfigReceiver.clampDelayMs(ConfigReceiver.MAX_DELAY_MS))

        prefs.edit().putLong(ConfigReceiver.KEY_DELAY_MS, 250L).commit()
        assertEquals(ConfigReceiver.MIN_DELAY_MS, ConfigReceiver.resolveDelayMs(prefs))

        prefs.edit().putLong(ConfigReceiver.KEY_DELAY_MS, 30_000L).commit()
        assertEquals(30_000L, ConfigReceiver.resolveDelayMs(prefs))
    }

    @Test
    fun `ConfigReceiver persists clamped delay_ms before broadcasting ACTION_RELOAD_SETTINGS`() {
        val receiver = ConfigReceiver()

        shadowOf(app).clearBroadcastIntents()
        receiver.onReceive(
            app,
            Intent(app, ConfigReceiver::class.java).putExtra(ConfigReceiver.KEY_DELAY_MS, 100L),
        )
        assertEquals(ConfigReceiver.MIN_DELAY_MS, prefs.getLong(ConfigReceiver.KEY_DELAY_MS, -1L))
        assertTrue(shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_RELOAD_SETTINGS })

        shadowOf(app).clearBroadcastIntents()
        receiver.onReceive(
            app,
            Intent(app, ConfigReceiver::class.java).putExtra("delay", "45000"),
        )
        assertEquals(45_000L, prefs.getLong(ConfigReceiver.KEY_DELAY_MS, -1L))
        assertTrue(shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_RELOAD_SETTINGS })
    }

    @Test
    fun `initial Chromecast timer matches configured interval and clamps out-of-range values`() {
        prefs.edit().putLong(ConfigReceiver.KEY_DELAY_MS, 30_000L).commit()
        val (activity, controller) = buildActivityAndController()
        val castSlides = sampleCastSlides()
        ChromecastBackdropSource.fetcherOverride = {
            ChromecastBackdropSource.Result(castSlides, isChromecast = true, source = "network")
        }

        activity.syncActivePhotoSource(forceReapply = true)
        val loader = SlideshowComposeActivity::class.java.getDeclaredField("loader").apply {
            isAccessible = true
        }.get(activity) as ImageLoader
        loader.executor().submit {}.get()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(30_000L, controller.currentIntervalMs())
        val diagText = awaitDiagContains("chromecast_fallback_loaded", "intervalMs=30000")
        assertTrue(diagText.contains("chromecast_fallback_loaded"))
        assertTrue(diagText.contains("intervalMs=30000"))

        // Out-of-range low value clamps cleanly on reload
        prefs.edit().putLong(ConfigReceiver.KEY_DELAY_MS, 100L).commit()
        controller.reloadSettings()
        assertEquals(ConfigReceiver.MIN_DELAY_MS, controller.currentIntervalMs())
    }

    @Test
    fun `reloadSettings reschedules autoTick without spawning duplicate timers and logs DiagLogger event`() {
        prefs.edit().putLong(ConfigReceiver.KEY_DELAY_MS, 60_000L).commit()
        val (_, controller) = buildActivityAndController()
        controller.setItems(sampleCastSlides(), isChromecastFallback = true, isRemote = true)
        controller.running = true

        val handler = getHandler(controller)
        val autoTick = getAutoTick(controller)
        invokeScheduleAuto(controller)
        assertTrue(handler.hasCallbacks(autoTick))

        // Change interval from 60s -> 10s and reload
        prefs.edit().putLong(ConfigReceiver.KEY_DELAY_MS, 10_000L).commit()
        controller.reloadSettings()

        assertEquals(10_000L, controller.currentIntervalMs())
        assertTrue(handler.hasCallbacks(autoTick))

        val diagText = awaitDiagContains("slide_interval_updated", "oldMs=60000", "newMs=10000", "chromecast=true")
        assertTrue(diagText.contains("slide_interval_updated"))
        assertTrue(diagText.contains("oldMs=60000"))
        assertTrue(diagText.contains("newMs=10000"))
        assertTrue(diagText.contains("chromecast=true"))

        // Advance clock by 5s -> autoTick should NOT have fired yet
        val beforeIndex = getIntField(controller, "index")
        shadowOf(Looper.getMainLooper()).idleFor(5_000L, TimeUnit.MILLISECONDS)
        assertEquals(beforeIndex, getIntField(controller, "index"))
        assertTrue(handler.hasCallbacks(autoTick))

        // Advance past 10s -> callback fires once and removes pending duplicate
        shadowOf(Looper.getMainLooper()).idleFor(5_100L, TimeUnit.MILLISECONDS)
        assertFalse(handler.hasCallbacks(autoTick))
    }

    @Test
    fun `pause stop and yieldForActiveCall cancel pending autoTick cleanly`() {
        prefs.edit().putLong(ConfigReceiver.KEY_DELAY_MS, 10_000L).commit()
        val (activity, controller) = buildActivityAndController()
        controller.setItems(sampleCastSlides(), isChromecastFallback = true, isRemote = true)
        controller.running = true

        val handler = getHandler(controller)
        val autoTick = getAutoTick(controller)

        invokeScheduleAuto(controller)
        assertTrue(handler.hasCallbacks(autoTick))
        controller.pauseSlideshow()
        assertFalse(handler.hasCallbacks(autoTick))

        // Direct autoTick invocation while paused must be a no-op
        val indexBefore = getIntField(controller, "index")
        autoTick.run()
        assertEquals(indexBefore, getIntField(controller, "index"))

        controller.resumeSlideshow()
        assertTrue(handler.hasCallbacks(autoTick))

        // Active call yield must cancel pending autoTick and stop controller
        activity.yieldForActiveCall()
        assertFalse(handler.hasCallbacks(autoTick))
        assertFalse(controller.running)

        // clockOnly guard on autoTick
        controller.running = true
        setBooleanField(controller, "clockOnly", true)
        val idxClockOnly = getIntField(controller, "index")
        autoTick.run()
        assertEquals(idxClockOnly, getIntField(controller, "index"))
    }
}
