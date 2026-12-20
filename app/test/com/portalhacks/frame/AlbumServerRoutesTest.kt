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
}
