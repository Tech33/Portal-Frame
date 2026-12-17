package com.portalhacks.frame

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class DebugLogsEndpointTest {

    @Test
    fun `redactSensitiveText masks tokens and passwords`() {
        val raw = "token=abc123secret password=myPass99 Authorization: Bearer xyz789"
        val redacted = AlbumServer.redactSensitiveText(raw)
        assertFalse(redacted.contains("abc123secret"))
        assertFalse(redacted.contains("myPass99"))
        assertFalse(redacted.contains("xyz789"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun `readLastCrash and clearLastCrash manage last_crash_txt`() {
        val ctx = RuntimeEnvironment.getApplication()
        val f = File(ctx.filesDir, "last_crash.txt")
        f.writeText("Time: 123\njava.lang.RuntimeException: boom token=secret123")

        val read = AlbumServer.readLastCrash(ctx)!!
        assertTrue(read.contains("RuntimeException: boom"))
        assertFalse(read.contains("secret123"))

        assertTrue(AlbumServer.clearLastCrash(ctx))
        assertNull(AlbumServer.readLastCrash(ctx))
    }

    @Test
    fun `buildDebugLogsJson formats expected fields`() {
        val obj = AlbumServer.buildDebugLogsJson(42, "1.7.0", 101, 5000L, null, "line1\nline2")
        assertEquals(42, obj.getInt("pid"))
        assertEquals("1.7.0", obj.getString("versionName"))
        assertEquals(101, obj.getInt("versionCode"))
        assertEquals(5000L, obj.getLong("uptimeMs"))
        assertEquals(JSONObject.NULL, obj.get("lastCrash"))
        assertEquals("line1\nline2", obj.getString("logcat"))
    }
}
