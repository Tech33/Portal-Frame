package com.portalhacks.frame

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.view.WindowManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class CoverageGapTargetsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        ChromecastBackdropSource.fetcherOverride = null
        ChromecastBackdropSource.httpGetOverride = null
        AirPlayManager.resetForTest()
        ScreenControl.markAwake()
    }

    @After
    fun tearDown() {
        ChromecastBackdropSource.fetcherOverride = null
        ChromecastBackdropSource.httpGetOverride = null
        AirPlayManager.resetForTest()
        ScreenControl.markAwake()
    }

    // -----------------------------------------------------------------------
    // AlbumServer: loopback & null URL fallbacks
    // -----------------------------------------------------------------------

    @Test
    fun albumServerIsLoopbackHostAndLanUrlRejectBlankAndLoopback() {
        assertTrue(AlbumServer.isLoopbackHost(""))
        assertTrue(AlbumServer.isLoopbackHost("   "))
        assertTrue(AlbumServer.isLoopbackHost("127.0.0.1"))
        assertTrue(AlbumServer.isLoopbackHost("127.255.0.1"))
        assertTrue(AlbumServer.isLoopbackHost("LOCALHOST"))
        assertTrue(AlbumServer.isLoopbackHost("::1"))
        assertTrue(AlbumServer.isLoopbackHost("[::1]"))
        assertFalse(AlbumServer.isLoopbackHost("192.168.1.42"))

        assertNull(AlbumServer.buildLanRemoteUrl(null))
        assertNull(AlbumServer.buildLanRemoteUrl("127.0.0.1"))
        assertNull(AlbumServer.buildLanRemoteUrl("localhost"))
        assertEquals("http://192.168.1.42:9090/", AlbumServer.buildLanRemoteUrl(" 192.168.1.42 ", 9090))
    }

    @Test
    fun albumServerResolvePrimaryRemoteQrUrlFallsBackToCloudWhenLoopbackOrPreferred() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val (fromLoopback, isCloud1) = AlbumServer.resolvePrimaryRemoteQrUrl(
            context = ctx,
            prefs = prefs,
            localIp = "127.0.0.1",
            preferInternet = false,
        )
        assertTrue(isCloud1)
        assertTrue(fromLoopback.startsWith("https://"))
        assertFalse("host= param must omit loopback IP", fromLoopback.contains("&host="))

        val (fromLan, isCloud2) = AlbumServer.resolvePrimaryRemoteQrUrl(
            context = ctx,
            prefs = prefs,
            localIp = "10.0.0.12",
            preferInternet = false,
            port = 8080,
        )
        assertFalse(isCloud2)
        assertEquals("http://10.0.0.12:8080/", fromLan)

        val (forcedCloud, isCloud3) = AlbumServer.resolvePrimaryRemoteQrUrl(
            context = ctx,
            prefs = prefs,
            localIp = "10.0.0.12",
            preferInternet = true,
            port = 8080,
        )
        assertTrue(isCloud3)
        assertTrue(forcedCloud.contains("&host=10.0.0.12:8080"))
    }

    @Test
    fun albumServerParseCommandActionHandlesValidAndEmptyPaths() {
        assertNull(AlbumServer.parseCommandAction("/api/status"))
        assertNull(AlbumServer.parseCommandAction("/api/command/"))
        assertNull(AlbumServer.parseCommandAction("/api/command///"))
        assertEquals("wake", AlbumServer.parseCommandAction("/api/command/WAKE/"))
    }

    // -----------------------------------------------------------------------
    // ChromecastBackdropSource: cache, stale cache, malformed JSON, sizing
    // -----------------------------------------------------------------------

    @Test
    fun chromecastSizeBackdropUrlDoesNotDoubleAppendSizing() {
        val alreadySized = "https://lh3.googleusercontent.com/abc=w1920-h1080"
        assertEquals(alreadySized, ChromecastBackdropSource.sizeBackdropUrl("  $alreadySized  "))
        val nonGoogle = "https://example.com/photo.jpg"
        assertEquals(nonGoogle, ChromecastBackdropSource.sizeBackdropUrl(nonGoogle))
    }

    @Test
    fun chromecastParseJsonHandlesMalformedAndPartialEntries() {
        assertTrue(ChromecastBackdropSource.parseJson("{not-json").isEmpty())
        val parsed = ChromecastBackdropSource.parseJson(
            """
            [
              "not-an-object",
              {"url": ""},
              {"url": "http://insecure.test/a.jpg"},
              {"url": "https://lh3.googleusercontent.com/only-url"}
            ]
            """.trimIndent()
        )
        assertEquals(1, parsed.size)
        assertEquals("https://lh3.googleusercontent.com/only-url=w1280-h800-no", parsed[0].id)
        assertNull(parsed[0].caption)
        assertNull(parsed[0].location)
    }

    @Test
    fun chromecastFetchWithStatusUsesFreshCacheAndRespectsOverride() {
        val cacheFile = File(ctx.cacheDir, "chromecast_backdrop_cache.json")
        cacheFile.writeText(
            """[{"url":"https://lh3.googleusercontent.com/cached1","author":"Alice","location":"Paris"}]"""
        )
        val now = cacheFile.lastModified() + 1_000L

        val fresh = ChromecastBackdropSource.fetchWithStatus(ctx, nowMs = now)
        assertTrue(fresh.isChromecast)
        assertEquals("cache", fresh.source)
        assertNull(fresh.error)
        assertEquals(1, fresh.slides.size)

        val expectedOverride = ChromecastBackdropSource.Result(
            slides = listOf(Slide(id = "https://example.com/override.jpg", caption = "Override")),
            isChromecast = true,
            source = "override",
        )
        ChromecastBackdropSource.fetcherOverride = { expectedOverride }
        assertEquals(expectedOverride, ChromecastBackdropSource.fetchWithStatus(ctx, nowMs = now))

        cacheFile.delete()
    }

    @Test
    fun chromecastFetchWithStatusNetworkStaleCacheAndBundledFallbacks() {
        val cacheFile = File(ctx.cacheDir, "chromecast_backdrop_cache.json")
        cacheFile.delete()
        val futureMs = System.currentTimeMillis() + ChromecastBackdropSource.CACHE_TTL_MS + 10_000L

        // 1. HTTP 200 valid -> returns network and writes cache
        ChromecastBackdropSource.httpGetOverride = {
            200 to """[{"url":"https://lh3.googleusercontent.com/net1","author":"Bob","location":"Alps"}]"""
        }
        val net = ChromecastBackdropSource.fetchWithStatus(ctx, nowMs = futureMs)
        assertTrue(net.isChromecast)
        assertEquals("network", net.source)
        assertNull(net.error)
        assertEquals(1, net.slides.size)
        assertTrue(cacheFile.exists())

        // 2. HTTP 500 with expired cache -> falls back to stale cache with error
        ChromecastBackdropSource.httpGetOverride = { 500 to "" }
        val staleFromHttp = ChromecastBackdropSource.fetchWithStatus(ctx, nowMs = futureMs)
        assertTrue(staleFromHttp.isChromecast)
        assertEquals("stale_cache", staleFromHttp.source)
        assertEquals("http_500", staleFromHttp.error)

        // 3. Network exception with expired cache -> falls back to stale cache with error message
        ChromecastBackdropSource.httpGetOverride = { throw java.io.IOException("offline") }
        val staleFromEx = ChromecastBackdropSource.fetchWithStatus(ctx, nowMs = futureMs)
        assertTrue(staleFromEx.isChromecast)
        assertEquals("stale_cache", staleFromEx.source)
        assertEquals("offline", staleFromEx.error)

        // 4. HTTP 200 empty archive with no cache -> falls back to bundled slides when Bing is also unavailable
        cacheFile.delete()
        File(ctx.cacheDir, "bing_backdrop_cache.json").delete()
        ChromecastBackdropSource.httpGetOverride = { 200 to "[]" }
        ChromecastBackdropSource.bingHttpGetOverride = { 503 to "" }
        val bundledEmpty = ChromecastBackdropSource.fetchWithStatus(ctx, nowMs = futureMs)
        assertFalse(bundledEmpty.isChromecast)
        assertEquals("bundled", bundledEmpty.source)
        assertEquals("empty_archive", bundledEmpty.error)
        assertEquals(5, bundledEmpty.slides.size)

        // 5. HTTP 503 with no cache -> bundled fallback when Bing is also unavailable
        ChromecastBackdropSource.httpGetOverride = { 503 to "" }
        val bundled503 = ChromecastBackdropSource.fetchWithStatus(ctx, nowMs = futureMs)
        assertFalse(bundled503.isChromecast)
        assertEquals("bundled", bundled503.source)
        assertEquals("http_503", bundled503.error)

        ChromecastBackdropSource.bingHttpGetOverride = null
        File(ctx.cacheDir, "bing_backdrop_cache.json").delete()
        cacheFile.delete()
    }

    // -----------------------------------------------------------------------
    // ScreenControl: clamping, brightness restore, sleep/awake, night clock
    // -----------------------------------------------------------------------

    @Test
    fun screenControlBrightnessClampingAndScopedRestore() {
        // Wake brightness clamping
        assertEquals(ScreenControl.MIN_VISIBLE_BRIGHTNESS, ScreenControl.resolveWakeBrightness(configuredPct = 1), 0.0001f)
        assertEquals(0.65f, ScreenControl.resolveWakeBrightness(configuredPct = 65), 0.0001f)
        assertEquals(ScreenControl.SAFE_DEFAULT_BRIGHTNESS, ScreenControl.resolveWakeBrightness(configuredPct = 0, systemBrightness = 5), 0.0001f)
        assertEquals(ScreenControl.MIN_VISIBLE_BRIGHTNESS, ScreenControl.resolveWakeBrightness(configuredPct = null, systemBrightness = 10), 0.0001f)
        assertEquals(1.0f, ScreenControl.resolveWakeBrightness(configuredPct = null, systemBrightness = 255), 0.0001f)
        assertEquals(ScreenControl.SAFE_DEFAULT_BRIGHTNESS, ScreenControl.resolveWakeBrightness(configuredPct = 150, systemBrightness = 300), 0.0001f)

        // Window brightness restore (-1f when unset or invalid)
        assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, ScreenControl.resolveWindowBrightness(null), 0.0001f)
        assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, ScreenControl.resolveWindowBrightness(0), 0.0001f)
        assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, ScreenControl.resolveWindowBrightness(101), 0.0001f)
        assertEquals(0.01f, ScreenControl.resolveWindowBrightness(1), 0.0001f)
        assertEquals(0.45f, ScreenControl.resolveWindowBrightness(45), 0.0001f)

        // Night clock brightness clamping
        assertEquals(ScreenControl.DEFAULT_NIGHT_CLOCK_BRIGHTNESS, ScreenControl.resolveNightClockBrightness(null), 0.0001f)
        assertEquals(ScreenControl.DEFAULT_NIGHT_CLOCK_BRIGHTNESS, ScreenControl.resolveNightClockBrightness(0), 0.0001f)
        assertEquals(ScreenControl.MIN_NIGHT_CLOCK_BRIGHTNESS, ScreenControl.resolveNightClockBrightness(1), 0.0001f)
        assertEquals(0.25f, ScreenControl.resolveNightClockBrightness(25), 0.0001f)

        // Scoped brightness toggles cleanly between Night Clock and normal
        assertEquals(0.04f, ScreenControl.resolveScopedBrightness(isNightClockMode = true, normalConfiguredPct = 80, nightConfiguredPct = 4), 0.0001f)
        assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, ScreenControl.resolveScopedBrightness(isNightClockMode = false, normalConfiguredPct = null, nightConfiguredPct = 4), 0.0001f)
    }

    @Test
    fun screenControlResumeBrightnessProtectsAgainstBlackoutOnly() {
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, ScreenControl.resolveResumeBrightness(-1f, ctx), 0.0001f)
        assertEquals(0.55f, ScreenControl.resolveResumeBrightness(0.55f, ctx), 0.0001f)

        val rescued = ScreenControl.resolveResumeBrightness(0.005f, ctx)
        assertTrue("Expected rescued brightness >= 0.08, got $rescued", rescued >= ScreenControl.MIN_VISIBLE_BRIGHTNESS)
    }

    @Test
    fun screenControlSleepAwakeAndNightClockWindows() {
        ScreenControl.markAsleep(elapsedNowMs = 1234L, explicit = true)
        assertTrue(ScreenControl.isAsleep)
        assertTrue(ScreenControl.isExplicitSleep)
        assertEquals(1234L, ScreenControl.lastSleepAtMs)

        ScreenControl.markAwake()
        assertFalse(ScreenControl.isAsleep)
        assertFalse(ScreenControl.isExplicitSleep)
        assertEquals(0L, ScreenControl.lastSleepAtMs)

        // Without accessibility service instance, sleep() returns false and marks asleep
        PortalAccessibilityService.instance = null
        assertFalse(ScreenControl.sleep(ctx))
        assertTrue(ScreenControl.isAsleep)
        assertTrue(ScreenControl.isExplicitSleep)

        // Without WRITE_SECURE_SETTINGS, enable helpers fail closed
        assertFalse(ScreenControl.enableAccessibility(ctx))
        assertFalse(ScreenControl.enableNotificationListener(ctx))

        // Night clock schedule: disabled, same-day, overnight wrap, suppressed
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, false)
            .apply()
        assertFalse(ScreenControl.isNightClockActive(ctx, nowMinute = 60))

        prefs.edit()
            .putBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, true)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, 120)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, 300)
            .apply()
        assertTrue(ScreenControl.isNightClockActive(ctx, nowMinute = 180))
        assertFalse(ScreenControl.isNightClockActive(ctx, nowMinute = 300))

        // Overnight wrap 22:00 (1320) -> 06:00 (360)
        prefs.edit()
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, 1320)
            .putInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, 360)
            .apply()
        assertTrue(ScreenControl.isNightClockActive(ctx, nowMinute = 1350))
        assertTrue(ScreenControl.isNightClockActive(ctx, nowMinute = 100))
        assertFalse(ScreenControl.isNightClockActive(ctx, nowMinute = 600))

        // Suppression wins over active window
        prefs.edit()
            .putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 5_000L)
            .apply()
        assertFalse(ScreenControl.isNightClockActive(ctx, nowMinute = 1350, nowMs = 1_000L))
    }

    // -----------------------------------------------------------------------
    // ConfigReceiver: clamping, validation, palette, reload broadcast
    // -----------------------------------------------------------------------

    @Test
    fun configReceiverClampsBrightnessAlphaDelayAndRejectsInvalidValues() {
        val receiver = ConfigReceiver()
        var reloads = 0
        val reloadListener = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                reloads++
            }
        }
        ctx.registerReceiver(reloadListener, IntentFilter(ConfigReceiver.ACTION_RELOAD_SETTINGS))

        try {
            receiver.onReceive(
                ctx,
                Intent(ctx, ConfigReceiver::class.java).apply {
                    putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS, "1")
                    putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_DIM_ALPHA, "0.05")
                    putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, "-999")
                    putExtra(ConfigReceiver.KEY_DELAY_MS, "500")
                    putExtra(ConfigReceiver.KEY_DIAG_UPLOAD_URL, "http://insecure.example.com/upload")
                    putExtra(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, 1)
                    putExtra(ConfigReceiver.KEY_NOW_PLAYING_BLUR, 99)
                    putExtra(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, "bogus")
                    putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, "auto")
                }
            )
            shadowOf(android.os.Looper.getMainLooper()).idle()

            val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            assertEquals(2, prefs.getInt(ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS, -1))
            assertEquals(0.2f, prefs.getFloat(ConfigReceiver.KEY_NIGHT_CLOCK_DIM_ALPHA, -1f), 0.0001f)
            assertEquals(0L, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, -1L))
            assertEquals(ConfigReceiver.clampDelayMs(500L), prefs.getLong(ConfigReceiver.KEY_DELAY_MS, -1L))
            assertNull("Non-HTTPS diag_upload_url must be rejected", prefs.getString(ConfigReceiver.KEY_DIAG_UPLOAD_URL, null))
            assertEquals(-1, prefs.getInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, -1))
            assertEquals(-1, prefs.getInt(ConfigReceiver.KEY_NOW_PLAYING_BLUR, -1))
            assertNull(prefs.getString(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, null))
            assertTrue(prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE_AUTO, false))
            assertTrue("Reload broadcast should fire", reloads > 0)

            // Valid upper-bound and explicit palette / stage mode / opacity / blur
            receiver.onReceive(
                ctx,
                Intent(ctx, ConfigReceiver::class.java).apply {
                    putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS, 150)
                    putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_DIM_ALPHA, 2.5f)
                    putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 42_000L)
                    putExtra(ConfigReceiver.KEY_DIAG_UPLOAD_URL, "")
                    putExtra(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, 80)
                    putExtra(ConfigReceiver.KEY_NOW_PLAYING_BLUR, 12)
                    putExtra(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, "half_split")
                    putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, "amber")
                }
            )
            assertEquals(100, prefs.getInt(ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS, -1))
            assertEquals(1.0f, prefs.getFloat(ConfigReceiver.KEY_NIGHT_CLOCK_DIM_ALPHA, -1f), 0.0001f)
            assertEquals(42_000L, prefs.getLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, -1L))
            assertEquals("", prefs.getString(ConfigReceiver.KEY_DIAG_UPLOAD_URL, null))
            assertEquals(80, prefs.getInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, -1))
            assertEquals(12, prefs.getInt(ConfigReceiver.KEY_NOW_PLAYING_BLUR, -1))
            assertEquals("HALF_SPLIT", prefs.getString(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, null))
            assertFalse(prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE_AUTO, true))
            assertEquals("amber", prefs.getString(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, null))
        } finally {
            ctx.unregisterReceiver(reloadListener)
        }
    }

    @Test
    fun configReceiverGetNightClockSuppressionActionReportsSummary() {
        val receiver = ConfigReceiver()
        val futureMs = System.currentTimeMillis() + 60_000L
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, futureMs)
            .commit()

        var received: String? = null
        val filter = IntentFilter(ConfigReceiver.ACTION_GET_NIGHT_CLOCK_SUPPRESSION)
        ctx.registerReceiver(receiver, filter)
        try {
            ctx.sendOrderedBroadcast(
                Intent(ConfigReceiver.ACTION_GET_NIGHT_CLOCK_SUPPRESSION),
                null,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        received = resultData
                    }
                },
                null,
                0,
                null,
                null,
            )
            shadowOf(android.os.Looper.getMainLooper()).idle()
        } finally {
            ctx.unregisterReceiver(receiver)
        }
        assertNotNull(received)
        assertTrue(received!!.contains("suppressed=true"))
        assertTrue(received!!.contains("night_clock_suppressed_until_ms=$futureMs"))
    }

    // -----------------------------------------------------------------------
    // AirPlayManager: restart coalescing, cooldown, stop cancellation, status
    // -----------------------------------------------------------------------

    @Test
    fun airPlayManagerStatusSummaryAndRestartGuards() {
        assertEquals(AirPlayManager.RestartResult.SKIPPED_NO_CONTEXT, AirPlayManager.restartAirPlay(null, "no_ctx"))

        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, false).commit()
        assertEquals("Disabled", AirPlayManager.statusSummary(ctx))
        assertEquals(AirPlayManager.RestartResult.DISABLED, AirPlayManager.restartAirPlay(ctx, "test"))

        prefs.edit()
            .putBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, true)
            .putString(ConfigReceiver.KEY_AIRPLAY_NAME, "Living Room Portal")
            .commit()
        assertEquals("Advertising as Living Room Portal", AirPlayManager.statusSummary(ctx))

        // In-flight coalescing + generation cancellation on stop()
        var nowMs = 10_000L
        val queued = mutableListOf<Runnable>()
        var teardownCount = 0
        var startCount = 0
        AirPlayManager.clockMsProviderForTest = { nowMs }
        AirPlayManager.restartSchedulerForTest = { r, _ -> queued.add(r) }
        AirPlayManager.restartTeardownHookForTest = { teardownCount++ }
        AirPlayManager.restartStartHookForTest = { startCount++ }

        assertEquals(AirPlayManager.RestartResult.STARTED, AirPlayManager.restartAirPlay(ctx, "first"))
        assertEquals(AirPlayManager.RestartResult.COALESCED_IN_FLIGHT, AirPlayManager.restartAirPlay(ctx, "dup"))
        assertEquals(1, queued.size)

        // Run teardown -> schedules reinit
        queued.removeAt(0).run()
        assertEquals(1, teardownCount)
        assertEquals(1, queued.size)

        // Cancel via stop() before reinit runs -> stale reinit must NOT execute
        AirPlayManager.stop(ctx)
        queued.removeAt(0).run()
        assertEquals(0, startCount)

        // Fresh restart runs completely -> cooldown blocks immediate follow-up
        assertEquals(AirPlayManager.RestartResult.STARTED, AirPlayManager.restartAirPlay(ctx, "fresh"))
        queued.removeAt(0).run()
        queued.removeAt(0).run()
        assertEquals(2, teardownCount)
        assertEquals(1, startCount)

        nowMs += 500L
        assertEquals(AirPlayManager.RestartResult.COOLDOWN, AirPlayManager.restartAirPlay(ctx, "too_soon"))
    }

    // -----------------------------------------------------------------------
    // AutoUpdateWorker: early guards
    // -----------------------------------------------------------------------

    @Test
    fun autoUpdateWorkerReportSuccessIfUpgradedReturnsEarlyWithoutPendingUpgrade() {
        // No pending OTA version code stored -> should return early safely
        AutoUpdateWorker.reportSuccessIfUpgraded(ctx)

        // Pending OTA code >= current version code -> should not report success yet
        val currentCode = UpdateChecker.currentVersionCode(ctx)
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong("pending_ota_from_code", currentCode + 10L)
            .commit()
        AutoUpdateWorker.reportSuccessIfUpgraded(ctx)
    }
}
