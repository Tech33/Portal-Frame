package com.portalhacks.frame

import android.content.Context
import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class AlbumServerRoutesTest {

    private lateinit var server: AlbumServer
    private var port: Int = 0

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        server = AlbumServer(ctx, port = 0)
        server.start()
        val deadline = System.currentTimeMillis() + 3000L
        while (server.actualPort() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        port = server.actualPort()
        assertTrue("AlbumServer failed to bind ephemeral port", port > 0)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun request(method: String, path: String, jsonBody: String? = null): Pair<Int, HttpURLConnection> {
        val conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3000
            readTimeout = 3000
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            }
        }
        return conn.responseCode to conn
    }

    @Test
    fun `postPhotoHide_snoozesPhotoAndReturns200`() {
        val ctx = RuntimeEnvironment.getApplication()
        val (code, conn) = request("POST", "/api/photo/hide", """{"photoId":"photo_123","days":30}""")
        assertEquals(200, code)
        assertTrue(SnoozedPhotosStore.isSnoozed(ctx, "photo_123"))
        conn.disconnect()
    }

    @Test
    fun `postPhotoHide_missingOrBlankBody_returns400`() {
        val ctx = RuntimeEnvironment.getApplication()
        val (code, conn) = request("POST", "/api/photo/hide", """{"photoId":"  "}""")
        assertEquals(400, code)
        assertFalse(SnoozedPhotosStore.isSnoozed(ctx, "  "))
        conn.disconnect()
    }

    @Test
    fun `postDisplayMode_updatesPrefAndBroadcasts`() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        for (mode in listOf("wallpaper", "clock_only", "photos")) {
            val (code, conn) = request("POST", "/api/display_mode", """{"mode":"$mode"}""")
            assertEquals(200, code)
            assertEquals(mode, prefs.getString(ConfigReceiver.KEY_DISPLAY_MODE, ""))
            conn.disconnect()
        }
        val broadcasts = Shadows.shadowOf(ctx).broadcastIntents
        assertTrue(broadcasts.any { it.action == ConfigReceiver.ACTION_RELOAD_SETTINGS })
    }

    @Test
    fun `postDisplayMode_invalidMode_returns400WithoutMutatingState`() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(ConfigReceiver.KEY_DISPLAY_MODE, "photos").apply()

        val (code, conn) = request("POST", "/api/display_mode", """{"mode":"invalid_mode"}""")
        assertEquals(400, code)
        assertEquals("photos", prefs.getString(ConfigReceiver.KEY_DISPLAY_MODE, ""))
        conn.disconnect()
    }

    @Test
    fun `getMediaArt_returnsNoStoreHeader`() {
        val (code, conn) = request("GET", "/api/media/art")
        assertTrue(code == 200 || code == 404)
        val cacheControl = conn.getHeaderField("Cache-Control") ?: ""
        assertTrue("Expected no-store in Cache-Control, got: $cacheControl", cacheControl.contains("no-store"))
        conn.disconnect()
    }

    @Test
    fun `getRoot_returnsRemoteOverviewHtml`() {
        val (code, conn) = request("GET", "/")
        assertEquals(200, code)
        val body = conn.inputStream.bufferedReader().readText()
        assertTrue(body.contains("Portal-Frame") && body.contains("Remote Overview"))
        conn.disconnect()
    }

    @Test
    fun `getStatus_returnsDeviceSlideshowAndMediaJson`() {
        val (code, conn) = request("GET", "/api/status")
        assertEquals(200, code)
        val json = org.json.JSONObject(conn.inputStream.bufferedReader().readText())
        assertEquals("ok", json.getString("status"))
        assertTrue(json.has("device"))
        assertTrue(json.has("slideshow"))
        assertTrue(json.has("media"))
        val device = json.getJSONObject("device")
        assertTrue(device.has("batteryPct") && device.has("screenOn") && device.has("brightness") && device.has("volume"))
        val slideshow = json.getJSONObject("slideshow")
        assertTrue(slideshow.has("index") && slideshow.has("total") && slideshow.has("bucket") && slideshow.has("paused"))
        val media = json.getJSONObject("media")
        assertTrue(media.has("state") && media.has("source") && media.has("title"))
        conn.disconnect()
    }

    @Test
    fun `postCommand_routesSlideshowDeviceAndMediaActions_andRejectsUnknown`() {
        val app = RuntimeEnvironment.getApplication()
        val (codeNext, connNext) = request("POST", "/api/command/next")
        assertEquals(200, codeNext)
        connNext.disconnect()
        val broadcasts = Shadows.shadowOf(app).broadcastIntents
        assertTrue(broadcasts.any { it.action == ConfigReceiver.ACTION_NEXT_PHOTO })

        val (codePause, connPause) = request("POST", "/api/command/pause_toggle")
        assertEquals(200, codePause)
        connPause.disconnect()
        assertTrue(Shadows.shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_PAUSE_TOGGLE })

        val (codeBright, connBright) = request("POST", "/api/command/brightness", """{"value":75}""")
        assertEquals(200, codeBright)
        connBright.disconnect()
        assertTrue(
            Shadows.shadowOf(app).broadcastIntents.any {
                it.action == ConfigReceiver.ACTION_SET_BRIGHTNESS && it.getIntExtra("value", -1) == 75
            }
        )

        val (codeVol, connVol) = request("POST", "/api/command/volume", """{"value":40}""")
        assertEquals(200, codeVol)
        connVol.disconnect()

        val (codeBad, connBad) = request("POST", "/api/command/does_not_exist")
        assertEquals(400, codeBad)
        connBad.disconnect()
    }

    @Test
    fun `portalLogBuffer_capsAt150Lines_andGetLogsReturnsJson`() {
        PortalLogBuffer.clear()
        for (i in 1..200) {
            PortalLogBuffer.append("Line $i")
        }
        val lines = PortalLogBuffer.recentLines()
        assertEquals(150, lines.size)
        assertTrue(lines.first().endsWith("Line 51"))
        assertTrue(lines.last().endsWith("Line 200"))

        val (code, conn) = request("GET", "/api/logs")
        assertEquals(200, code)
        val json = org.json.JSONObject(conn.inputStream.bufferedReader().readText())
        assertEquals(150, json.getInt("count"))
        assertEquals(150, json.getJSONArray("logs").length())
        conn.disconnect()
    }

    @Test
    fun `getScreenshot_withoutActiveWindow_returns503`() {
        val (code, conn) = request("GET", "/api/screenshot")
        assertEquals(503, code)
        conn.disconnect()
    }

    @Test
    fun `postCommand_screenOffAndScreenOn_toggleAsleepAndBroadcastWakeSleep`() {
        val app = RuntimeEnvironment.getApplication()
        ScreenControl.markAwake()

        val (codeOff, connOff) = request("POST", "/api/command/screen_off")
        assertEquals(200, codeOff)
        connOff.disconnect()
        assertTrue(ScreenControl.isAsleep)
        assertTrue(Shadows.shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_SLEEP })

        val (codeOn, connOn) = request("POST", "/api/command/screen_on")
        assertEquals(200, codeOn)
        connOn.disconnect()
        assertFalse(ScreenControl.isAsleep)
        assertTrue(Shadows.shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_WAKE })
    }

    @Test
    fun `postCommand_mqttParityActions_updatePrefsAndBroadcast`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        val (codeMode, connMode) = request("POST", "/api/command/display_mode", """{"value":"clock_only"}""")
        assertEquals(200, codeMode)
        connMode.disconnect()
        assertEquals("clock_only", prefs.getString(ConfigReceiver.KEY_DISPLAY_MODE, ""))

        val (codeTrans, connTrans) = request("POST", "/api/command/transition", """{"value":"slide"}""")
        assertEquals(200, codeTrans)
        connTrans.disconnect()
        assertEquals("slide", prefs.getString(ConfigReceiver.KEY_TRANSITION, ""))

        val (codeShow, connShow) = request("POST", "/api/command/showcase", """{"value":"last_7_days"}""")
        assertEquals(200, codeShow)
        connShow.disconnect()
        assertEquals("last_7_days", prefs.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ""))

        val (codeOp, connOp) = request("POST", "/api/command/media_opacity", """{"value":42}""")
        assertEquals(200, codeOp)
        connOp.disconnect()
        assertEquals(42, prefs.getInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, -1))

        val (codeMsg, connMsg) = request("POST", "/api/command/message", """{"value":"Dinner at 7"}""")
        assertEquals(200, codeMsg)
        connMsg.disconnect()
        assertEquals("Dinner at 7", prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, ""))

        val (codeClr, connClr) = request("POST", "/api/command/clear_message")
        assertEquals(200, codeClr)
        connClr.disconnect()
        assertEquals("", prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, ""))

        val (codeDashOn, connDashOn) = request("POST", "/api/command/dashboard", """{"value":true}""")
        assertEquals(200, codeDashOn)
        connDashOn.disconnect()
        assertTrue(Shadows.shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_SHOW_DASHBOARD })

        val (codeDashOff, connDashOff) = request("POST", "/api/command/dashboard", """{"value":false}""")
        assertEquals(200, codeDashOff)
        connDashOff.disconnect()
        assertTrue(Shadows.shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_SHOW_SLIDESHOW })

        val (codeSp, connSp) = request("POST", "/api/command/sendspin_enabled", """{"value":false}""")
        assertEquals(200, codeSp)
        connSp.disconnect()
        assertFalse(prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, true))
    }

    @Test
    fun `postCommand_invalidMqttParityInputs_return400WithoutMutatingState`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(ConfigReceiver.KEY_TRANSITION, "crossfade")
            .putString(ConfigReceiver.KEY_SHOWCASE_MODE, "fresh_mix")
            .apply()

        val (codeBadTrans, connBadTrans) = request("POST", "/api/command/transition", """{"value":"spin"}""")
        assertEquals(400, codeBadTrans)
        connBadTrans.disconnect()
        assertEquals("crossfade", prefs.getString(ConfigReceiver.KEY_TRANSITION, ""))

        val (codeBadShow, connBadShow) = request("POST", "/api/command/showcase", """{"value":"invalid"}""")
        assertEquals(400, codeBadShow)
        connBadShow.disconnect()
        assertEquals("fresh_mix", prefs.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ""))

        val (codeBadDash, connBadDash) = request("POST", "/api/command/dashboard", """{"value":"maybe"}""")
        assertEquals(400, codeBadDash)
        connBadDash.disconnect()
    }

    @Test
    fun `getStatus_includesMqttParityFields`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(ConfigReceiver.KEY_DISPLAY_MODE, "wallpaper")
            .putString(ConfigReceiver.KEY_TRANSITION, "push")
            .putString(ConfigReceiver.KEY_SHOWCASE_MODE, "recent_trip")
            .putInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, 55)
            .putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "Hello")
            .apply()
        ScreenControl.markAsleep()

        val (code, conn) = request("GET", "/api/status")
        assertEquals(200, code)
        val json = org.json.JSONObject(conn.inputStream.bufferedReader().readText())
        assertEquals("wallpaper", json.getString("displayMode"))
        assertEquals("push", json.getString("transition"))
        assertEquals("recent_trip", json.getString("showcase"))
        assertEquals(55, json.getInt("mediaOpacity"))
        assertEquals("Hello", json.getString("customMessage"))
        assertTrue(json.has("sendspin"))
        assertTrue(json.getJSONObject("device").getBoolean("isAsleep"))
        assertFalse(json.getJSONObject("device").getBoolean("screenOn"))
        assertTrue(json.getJSONObject("media").has("hasArt"))
        val family = json.getJSONObject("family")
        assertTrue(family.has("channel") && family.has("inviteUrl") && family.has("deviceId"))
        assertTrue(family.getString("inviteUrl").contains("channel=") && family.getString("inviteUrl").contains("key="))
        ScreenControl.markAwake()
        conn.disconnect()
    }

    @Test
    fun `postCommand_channelAndRename_updatePrefsAndRejectInvalid`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        val (codeCh, connCh) = request("POST", "/api/command/channel", """{"value":"My Family_1"}""")
        assertEquals(200, codeCh)
        connCh.disconnect()
        assertEquals("my_family_1", prefs.getString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, ""))
        assertTrue(Shadows.shadowOf(app).broadcastIntents.any { it.action == ConfigReceiver.ACTION_RELOAD_SETTINGS })

        val (codeBadCh, connBadCh) = request("POST", "/api/command/channel", """{"value":"bad/channel!"}""")
        assertEquals(400, codeBadCh)
        connBadCh.disconnect()
        assertEquals("my_family_1", prefs.getString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, ""))

        val (codeRename, connRename) = request("POST", "/api/command/rename", """{"value":"Kitchen Portal"}""")
        assertEquals(200, codeRename)
        connRename.disconnect()
        assertEquals("Kitchen Portal", prefs.getString(ConfigReceiver.KEY_CUSTOM_NICKNAME, ""))
        assertTrue(
            Shadows.shadowOf(app).broadcastIntents.any {
                it.action == ConfigReceiver.ACTION_SET_NICKNAME && it.getStringExtra("nickname") == "Kitchen Portal"
            }
        )

        val (codeBadRename, connBadRename) = request("POST", "/api/command/rename", """{"value":"   "}""")
        assertEquals(400, codeBadRename)
        connBadRename.disconnect()
        assertEquals("Kitchen Portal", prefs.getString(ConfigReceiver.KEY_CUSTOM_NICKNAME, ""))
    }

    @Test
    fun `buildLanAndCloudRemoteUrls_handleLocalIpAndVersionCleanly`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, "family_test").apply()

        assertEquals("http://192.168.1.33:8080/", AlbumServer.buildLanRemoteUrl("192.168.1.33", 8080))
        assertEquals(null, AlbumServer.buildLanRemoteUrl(null, 8080))
        assertEquals(null, AlbumServer.buildLanRemoteUrl("127.0.0.1", 8080))

        val cloudWithHost = AlbumServer.buildCloudRemoteUrl(app, prefs, localIp = "192.168.1.33", port = 8080)
        assertTrue(cloudWithHost.startsWith("https://raw.githack.com/Tech33/Portal-Frame/main/remote.html?"))
        assertTrue(cloudWithHost.contains("channel=family_test"))
        assertTrue(cloudWithHost.contains("host=192.168.1.33:8080"))
        assertTrue(cloudWithHost.contains("v=${UpdateChecker.currentVersionName(app)}"))
        assertFalse(cloudWithHost.contains("v=1.6."))

        val cloudInvite = AlbumServer.buildCloudRemoteUrl(app, prefs, localIp = null, port = 8080)
        assertFalse(cloudInvite.contains("host="))
    }

    @Test
    fun `getRemote_returns302WithCurrentVersionCloudUrlLocation`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, "family_redirect").apply()

        val conn = (URL("http://127.0.0.1:$port/remote").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = 3000
            readTimeout = 3000
        }
        assertEquals(302, conn.responseCode)
        val location = conn.getHeaderField("Location") ?: ""
        val expected = AlbumServer.buildCloudRemoteUrl(app, prefs, localIp = null, port = AlbumServer.DEFAULT_PORT)
        assertEquals(expected, location)
        assertFalse("Redirect Location must not contain stale v=1.6.*: $location", location.contains("v=1.6."))
        conn.disconnect()
    }

    @Test
    fun `postCommandRestartAirPlay_triggersSharedBounceAndReturns200`() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, true).commit()
        AirPlayManager.resetForTest()
        var teardownCount = 0
        var startCount = 0
        val pending = mutableListOf<Runnable>()
        AirPlayManager.restartSchedulerForTest = { task, delayMs ->
            if (delayMs == 0L) task.run() else pending.add(task)
        }
        AirPlayManager.restartTeardownHookForTest = { teardownCount++ }
        AirPlayManager.restartStartHookForTest = { startCount++ }

        try {
            val (code1, conn1) = request("POST", "/api/command/restart_airplay")
            assertEquals(200, code1)
            assertEquals(1, teardownCount)
            assertEquals(0, startCount)
            conn1.disconnect()

            // Concurrent request while in-flight coalesces and returns 200 without double teardown.
            val (code2, conn2) = request("POST", "/api/command/restart_airplay")
            assertEquals(200, code2)
            assertEquals(1, teardownCount)
            conn2.disconnect()

            pending.removeAt(0).run()
            assertEquals(1, startCount)
        } finally {
            AirPlayManager.resetForTest()
        }
    }

    @Test
    fun `postCommandRestartAirPlay_disabledReturns400`() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, false).commit()
        AirPlayManager.resetForTest()
        try {
            val (code, conn) = request("POST", "/api/command/restart_airplay")
            assertEquals(400, code)
            conn.disconnect()
        } finally {
            AirPlayManager.resetForTest()
        }
    }
}
