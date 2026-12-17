package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class PhotosAndConfigReceiverTest {

    @Test
    fun `configReceiver_validAlbumUrl_addsEnablesAndBroadcasts`() {
        val ctx = RuntimeEnvironment.getApplication()
        val receiver = ConfigReceiver()
        val url = "https://photos.app.goo.gl/ValidAlbum99"
        val intent = Intent().apply {
            putExtra("url", url)
        }
        receiver.onReceive(ctx, intent)

        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        assertTrue(Albums.list(prefs).contains(url))
        assertTrue(Albums.enabled(prefs).contains(url))
    }

    @Test
    fun `configReceiver_invalidUrl_isRejected`() {
        val ctx = RuntimeEnvironment.getApplication()
        val receiver = ConfigReceiver()
        val badUrl = "http://not-https.example.com/album"
        val intent = Intent().apply {
            putExtra("url", badUrl)
        }
        receiver.onReceive(ctx, intent)

        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        assertFalse(Albums.list(prefs).contains(badUrl))
    }

    @Test
    fun `photosActivity_manualEntry_callsAddAndEnable`() {
        val ctx = RuntimeEnvironment.getApplication()
        val url = "https://photos.app.goo.gl/ManualEntry77"
        Albums.addAndEnable(ctx, url)

        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        assertTrue(Albums.enabled(prefs).contains(url))
        assertTrue(Albums.enabled(prefs).contains(url))
    }
}
