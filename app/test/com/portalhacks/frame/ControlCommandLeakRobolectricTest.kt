package com.portalhacks.frame

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class ControlCommandLeakRobolectricTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `dispatchCommand self-heals persisted reclaim and syncconfig commands`() {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "#reclaim:3A7F").commit()
        CloudRelayPoller.dispatchCommand(context, "#ping:NO_MATCH_9999")
        assertNull(prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))

        prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "#syncconfig|delay=15000").commit()
        CloudRelayPoller.dispatchCommand(context, "#reclaim:NO_MATCH_9999")
        assertNull(prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))
    }

    @Test
    fun `dispatchCommand never persists reclaim or syncconfig as custom message`() {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        CloudRelayPoller.dispatchCommand(context, "#reclaim:3A7F")
        assertNull(prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))

        CloudRelayPoller.dispatchCommand(context, "#reclaim")
        assertNull(prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))

        CloudRelayPoller.dispatchCommand(context, "#syncconfig|delay=12000")
        assertNull(prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))
        assertEquals(12_000L, prefs.getLong(ConfigReceiver.KEY_DELAY_MS, -1L))
    }

    @Test
    fun `slideshowController checkCustomMessage self-heals persisted reclaim command`() {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "#reclaim:3A7F")
            .putString("last_broadcast_msg", "#reclaim:3A7F")
            .commit()

        val controller = SlideshowController(context, FrameLayout(context), ImageLoader(context))
        val bannerField = SlideshowController::class.java.getDeclaredField("broadcastBanner").apply {
            isAccessible = true
        }
        val banner = bannerField.get(controller) as TextView

        controller.checkCustomMessage()

        assertNull(prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))
        assertNull(prefs.getString("last_broadcast_msg", null))
        assertEquals(View.GONE, banner.visibility)
    }

    @Test
    fun `photosActivity handleCloudAnnouncementPayload drops reclaim and syncconfig`() {
        val activity = Robolectric.buildActivity(PhotosActivity::class.java).get()
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        activity.handleCloudAnnouncementPayload("#reclaim:3A7F")
        activity.handleCloudAnnouncementPayload("#syncconfig|delay=14000")

        assertNull(prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))
        assertEquals(14_000L, prefs.getLong(ConfigReceiver.KEY_DELAY_MS, -1L))
        assertFalse(activity.isFinishing)

        val broadcasts = Shadows.shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents
        assertTrue(broadcasts.none { it.action == ConfigReceiver.ACTION_SET_MESSAGE })
    }

    @Test
    fun `photosActivity handleCloudAnnouncementPayload persists normal announcement`() {
        val activity = Robolectric.buildActivity(PhotosActivity::class.java).get()
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        activity.handleCloudAnnouncementPayload("Happy Birthday Mom!")

        assertEquals("Happy Birthday Mom!", prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))
        val broadcasts = Shadows.shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents
        assertTrue(broadcasts.any { it.action == ConfigReceiver.ACTION_SET_MESSAGE })
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `slideshowComposeActivity handleIncomingBroadcastMessage drops reclaim and syncconfig`() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val currentAlbumsField = SlideshowComposeActivity::class.java.getDeclaredField("currentAlbums").apply {
            isAccessible = true
        }
        currentAlbumsField.set(activity, emptyList<String>())

        activity.handleIncomingBroadcastMessage("#reclaim:3A7F", fromPoller = false)
        activity.handleIncomingBroadcastMessage("#syncconfig|delay=15000", fromPoller = false)

        assertNull(prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))
    }

    @Test
    fun `slideshowComposeActivity handleIncomingBroadcastMessage persists normal announcement`() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val container = FrameLayout(context)
        val controller = SlideshowController(activity, container, ImageLoader(activity))
        SlideshowComposeActivity::class.java.getDeclaredField("currentAlbums").apply {
            isAccessible = true
            set(activity, emptyList<String>())
        }
        SlideshowComposeActivity::class.java.getDeclaredField("controller").apply {
            isAccessible = true
            set(activity, controller)
        }
        SlideshowComposeActivity::class.java.getDeclaredField("slideshowContainer").apply {
            isAccessible = true
            set(activity, container)
        }

        activity.handleIncomingBroadcastMessage("Happy Birthday!", fromPoller = false)

        assertEquals("Happy Birthday!", prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))
    }

    @Test
    fun `cloudRelayPoller executes wake sleep volume and brightness without leaking banner`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
        ScreenControl.markAwake()

        CloudRelayPoller.dispatchCommand(app, "#sleep")
        assertTrue(ScreenControl.isAsleep)
        assertTrue(
            org.robolectric.Shadows.shadowOf(app).broadcastIntents
                .any { it.action == ConfigReceiver.ACTION_SLEEP }
        )

        CloudRelayPoller.dispatchCommand(app, "#wake")
        assertFalse(ScreenControl.isAsleep)
        assertTrue(
            org.robolectric.Shadows.shadowOf(app).broadcastIntents
                .any { it.action == ConfigReceiver.ACTION_WAKE }
        )

        CloudRelayPoller.dispatchCommand(app, "#volume:55")
        CloudRelayPoller.dispatchCommand(app, "#brightness:65")
        assertTrue(
            org.robolectric.Shadows.shadowOf(app).broadcastIntents
                .any { it.action == ConfigReceiver.ACTION_SET_BRIGHTNESS && it.getIntExtra("value", -1) == 65 }
        )
        assertNull(prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, null))
    }
}
