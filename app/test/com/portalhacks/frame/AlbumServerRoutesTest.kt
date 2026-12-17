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
}
