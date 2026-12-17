package com.portalhacks.frame

import android.content.Context
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class AlbumAndClockRobolectricTest {

    @Test
    fun `Albums addAndEnable enables album in prefs and broadcasts ACTION_RELOAD_SETTINGS`() {
        val ctx = RuntimeEnvironment.getApplication()
        val url = "https://photos.app.goo.gl/TestAlbum123"
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        Albums.setEnabled(prefs, url, false)

        Albums.addAndEnable(ctx, url)

        assertTrue(Albums.enabled(prefs).contains(url))
        val broadcasts = Shadows.shadowOf(ctx).broadcastIntents
        assertTrue(broadcasts.any { it.action == ConfigReceiver.ACTION_RELOAD_SETTINGS })
    }
}
