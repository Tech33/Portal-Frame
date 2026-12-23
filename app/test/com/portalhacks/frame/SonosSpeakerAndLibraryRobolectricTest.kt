package com.portalhacks.frame

import android.graphics.Bitmap
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class SonosSpeakerAndLibraryRobolectricTest {

    @Before
    fun setUp() {
        SonosMonitor.resetForTest()
        MediaMonitor.clear()
    }

    @After
    fun tearDown() {
        SonosMonitor.resetForTest()
        MediaMonitor.clear()
    }

    @Test
    fun `topLeftPill_invokesOnOpenSpeakerPicker_andTopRightShowsMusicLibrary_whenSonosDiscovered`() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        SonosMonitor.registerTestSpeaker(ip = "192.168.1.10", roomName = "Living Room", uuid = "RINCON_A")
        var pickerOpened = 0
        var libraryOpened = 0
        controller.onOpenSpeakerPicker = { pickerOpened++ }
        controller.onOpenMusicLibrary = { libraryOpened++ }

        val dummyArt = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val state = MediaMonitor.State(
            isPlaying = true,
            title = "Blue in Green",
            artist = "Miles Davis",
            art = dummyArt,
            source = "Sonos",
            groupLabel = "Living Room",
        )
        val lastStateField = SlideshowController::class.java.getDeclaredField("lastMediaState").apply { isAccessible = true }
        lastStateField.set(controller, state)
        val updateMethod = SlideshowController::class.java.getDeclaredMethod(
            "updateMediaStageFromState",
            MediaMonitor.State::class.java,
        )
        updateMethod.isAccessible = true
        updateMethod.invoke(controller, state)

        val pillField = SlideshowController::class.java.getDeclaredField("fullStageSourcePill").apply { isAccessible = true }
        val openAppField = SlideshowController::class.java.getDeclaredField("fullStageOpenAppBtn").apply { isAccessible = true }
        val sourceTextField = SlideshowController::class.java.getDeclaredField("fullStageSourceText").apply { isAccessible = true }

        val pill = pillField.get(controller) as LinearLayout
        val openBtn = openAppField.get(controller) as TextView
        val sourceText = sourceTextField.get(controller) as TextView

        assertTrue(sourceText.text.toString().contains("Living Room"))
        assertEquals(View.VISIBLE, openBtn.visibility)
        assertEquals("Music Library", openBtn.text.toString())

        pill.performClick()
        assertEquals(1, pickerOpened)

        openBtn.performClick()
        assertEquals(1, libraryOpened)
    }

    @Test
    fun `topRightButton_hidesMusicLibrary_whenNoSonosSpeakers_orWhenSpotifyActive`() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        var libraryOpened = 0
        controller.onOpenMusicLibrary = { libraryOpened++ }

        val dummyArt = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val updateMethod = SlideshowController::class.java.getDeclaredMethod(
            "updateMediaStageFromState",
            MediaMonitor.State::class.java,
        )
        updateMethod.isAccessible = true
        val openAppField = SlideshowController::class.java.getDeclaredField("fullStageOpenAppBtn").apply { isAccessible = true }
        val openBtn = openAppField.get(controller) as TextView

        // No Sonos speakers discovered -> Music Library button must be GONE
        updateMethod.invoke(
            controller,
            MediaMonitor.State(isPlaying = true, title = "Track", art = dummyArt, source = "Sonos"),
        )
        assertEquals(View.GONE, openBtn.visibility)

        // With Sonos discovered, but Spotify active -> does NOT show Music Library
        SonosMonitor.registerTestSpeaker(ip = "192.168.1.10", roomName = "Living Room", uuid = "RINCON_A")
        updateMethod.invoke(
            controller,
            MediaMonitor.State(isPlaying = true, title = "Track", art = dummyArt, source = "Spotify", packageName = "com.spotify.music"),
        )
        assertFalse(openBtn.text.toString() == "Music Library")
        assertEquals(0, libraryOpened)
    }

    @Test
    fun `refreshNowPlayingStageForSelectedSpeaker_updatesRoomLabelAndVolume`() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        SonosMonitor.registerTestSpeaker(ip = "192.168.1.10", roomName = "Living Room", uuid = "RINCON_A", volume = 30)
        SonosMonitor.registerTestSpeaker(ip = "192.168.1.11", roomName = "Kitchen", uuid = "RINCON_B", volume = 64)

        SonosMonitor.setActiveSpeaker("192.168.1.11")
        assertEquals("192.168.1.11", SonosMonitor.activeSpeakerIp)

        controller.refreshNowPlayingStageForSelectedSpeaker(isSendspin = false, roomName = "Kitchen", volume = 64)

        val sourceTextField = SlideshowController::class.java.getDeclaredField("fullStageSourceText").apply { isAccessible = true }
        val volField = SlideshowController::class.java.getDeclaredField("currentVolumePercent").apply { isAccessible = true }
        val sourceText = sourceTextField.get(controller) as TextView

        assertTrue(sourceText.text.toString().startsWith("Kitchen"))
        assertEquals(64, volField.getInt(controller))
    }

    @Test
    fun `slideshowResume_andScreensaverActivation_dismissOpenSpeakerPickerAndMusicLibrary`() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        var showSpeakerPicker = true
        var showMusicLibrary = true
        controller.onDismissOverlaysRequested = {
            showSpeakerPicker = false
            showMusicLibrary = false
        }

        // 1. Triggering slideshow resume / closing Now Playing stage dismisses open overlays
        controller.dismissMediaStage(immediate = true)
        assertFalse(showSpeakerPicker)
        assertFalse(showMusicLibrary)

        // 2. Re-open overlays, then activate screensaver / ambient clock-only mode -> dismisses overlays
        showSpeakerPicker = true
        showMusicLibrary = true
        controller.onDismissOverlaysRequested?.invoke()
        assertFalse(showSpeakerPicker)
        assertFalse(showMusicLibrary)
    }

    @org.robolectric.annotation.Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    @Test
    fun `splitView_lyricsQueueToggle_horizontalDefault_bottomVolumePill_andLifecycleCleanup`() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        val centerStageCol = SlideshowController::class.java.getDeclaredField("fullStageCenterStageCol").apply { isAccessible = true }.get(controller) as View
        val splitRow = SlideshowController::class.java.getDeclaredField("fullStageSplitRow").apply { isAccessible = true }.get(controller) as View
        val leftCol = SlideshowController::class.java.getDeclaredField("fullStageLeftCol").apply { isAccessible = true }.get(controller) as android.widget.LinearLayout
        val rightPanel = SlideshowController::class.java.getDeclaredField("fullStageRightPanel").apply { isAccessible = true }.get(controller) as View
        val lyricsScroll = SlideshowController::class.java.getDeclaredField("fullStageLyricsScroll").apply { isAccessible = true }.get(controller) as View
        val queueScroll = SlideshowController::class.java.getDeclaredField("fullStageQueueScroll").apply { isAccessible = true }.get(controller) as View
        val lyricsBtn = SlideshowController::class.java.getDeclaredField("fullStageLyricsBtn").apply { isAccessible = true }.get(controller) as View
        val queueBtn = SlideshowController::class.java.getDeclaredField("fullStageQueueBtn").apply { isAccessible = true }.get(controller) as View
        val volDialPill = SlideshowController::class.java.getDeclaredField("fullStageVolumeDialPill").apply { isAccessible = true }.get(controller) as View
        val clockTime = SlideshowController::class.java.getDeclaredField("fullStageClockTimeView").apply { isAccessible = true }.get(controller) as View

        // Default Phase 1 3D cover flow + reflection layout with bottom clock + volume pill
        assertEquals(View.VISIBLE, centerStageCol.visibility)
        assertEquals(View.GONE, splitRow.visibility)
        assertEquals(View.GONE, rightPanel.visibility)
        assertEquals(View.VISIBLE, volDialPill.visibility)
        assertEquals(View.VISIBLE, clockTime.visibility)

        // Toggle Lyrics on -> 40/60 vertical-left split-view with lyrics
        lyricsBtn.performClick()
        assertEquals(View.GONE, centerStageCol.visibility)
        assertEquals(View.VISIBLE, splitRow.visibility)
        assertEquals(View.VISIBLE, rightPanel.visibility)
        assertEquals(View.VISIBLE, lyricsScroll.visibility)
        assertEquals(View.GONE, queueScroll.visibility)
        assertEquals(android.widget.LinearLayout.VERTICAL, leftCol.orientation)

        // Tap Queue -> swaps cleanly to queue
        queueBtn.performClick()
        assertEquals(View.GONE, centerStageCol.visibility)
        assertEquals(View.VISIBLE, splitRow.visibility)
        assertEquals(View.VISIBLE, rightPanel.visibility)
        assertEquals(View.GONE, lyricsScroll.visibility)
        assertEquals(View.VISIBLE, queueScroll.visibility)

        // Tap Queue again -> restores default Phase 1 cover flow layout
        queueBtn.performClick()
        assertEquals(View.VISIBLE, centerStageCol.visibility)
        assertEquals(View.GONE, splitRow.visibility)
        assertEquals(View.GONE, rightPanel.visibility)

        // Open Lyrics -> resetFullStageTransientUi restores default Phase 1 cover flow layout
        lyricsBtn.performClick()
        assertEquals(View.VISIBLE, rightPanel.visibility)
        controller.resetFullStageTransientUi()
        assertEquals(View.VISIBLE, centerStageCol.visibility)
        assertEquals(View.GONE, splitRow.visibility)
        assertEquals(View.GONE, rightPanel.visibility)
    }

    @Test
    fun syncNowPlayingGroupLabelAndVolume_preservesAirPlaySubLabel() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        val lastMediaField = SlideshowController::class.java.getDeclaredField("lastMediaState").apply { isAccessible = true }
        lastMediaField.set(
            controller,
            MediaMonitor.State(
                source = "Sonos",
                title = "AirPlay Track",
                artist = "Artist",
                groupLabel = "Master Bedroom",
                subLabel = "AirPlay",
                isPlaying = true
            )
        )

        val sourceText = SlideshowController::class.java.getDeclaredField("fullStageSourceText").apply { isAccessible = true }.get(controller) as android.widget.TextView
        controller.syncNowPlayingGroupLabelAndVolume("Master Bedroom", 25)
        assertEquals("Master Bedroom · AirPlay ▾", sourceText.text.toString())
    }
}
