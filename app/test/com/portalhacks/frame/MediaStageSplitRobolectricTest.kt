package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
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
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class, qualifiers = "w1280dp-h800dp-land-mdpi")
class MediaStageSplitRobolectricTest {

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        SonosMonitor.resetForTest()
        MediaMonitor.clear()
    }

    @After
    fun tearDown() {
        SonosMonitor.resetForTest()
        MediaMonitor.clear()
    }

    private fun getField(controller: SlideshowController, name: String): Any? =
        SlideshowController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(controller)

    private fun setField(controller: SlideshowController, name: String, value: Any?) {
        SlideshowController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)
    }

    private fun callUpdateFromState(controller: SlideshowController, state: MediaMonitor.State) {
        val m = SlideshowController::class.java.getDeclaredMethod(
            "updateMediaStageFromState",
            MediaMonitor.State::class.java
        )
        m.isAccessible = true
        m.invoke(controller, state)
    }

    @Test
    fun mediaStageMode_fromPref_defaultsToHalfSplit() {
        assertEquals(SlideshowController.MediaStageMode.HALF_SPLIT, SlideshowController.MediaStageMode.fromPref(null))
        assertEquals(SlideshowController.MediaStageMode.HALF_SPLIT, SlideshowController.MediaStageMode.fromPref(""))
        assertEquals(SlideshowController.MediaStageMode.HALF_SPLIT, SlideshowController.MediaStageMode.fromPref("bogus"))
        assertEquals(SlideshowController.MediaStageMode.PILL, SlideshowController.MediaStageMode.fromPref("pill"))
        assertEquals(SlideshowController.MediaStageMode.HALF_SPLIT, SlideshowController.MediaStageMode.fromPref("HALF_SPLIT"))
        assertEquals(SlideshowController.MediaStageMode.FULL, SlideshowController.MediaStageMode.fromPref("Full"))
    }

    @Test
    fun transitions_pill_halfSplit_full_andViewportRestoresTo100Percent() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        val viewport = getField(controller, "slideshowViewport") as FrameLayout
        val backdrop = getField(controller, "nowPlayingStageBackdrop") as FrameLayout
        val fullRoot = getField(controller, "fullStageRoot") as FrameLayout
        val halfRoot = getField(controller, "halfStageRoot") as FrameLayout
        val fullSplitBtn = getField(controller, "fullStageSplitBtn") as TextView
        val halfExpandBtn = getField(controller, "halfStageExpandBtn") as TextView
        val halfMinimizeBtn = getField(controller, "halfStageMinimizeBtn") as TextView

        // Initial state: PILL, full-width viewport
        assertEquals(SlideshowController.MediaStageMode.PILL, controller.getMediaStageMode())
        assertEquals(SlideshowController.MediaStageMode.HALF_SPLIT, controller.getDefaultMediaStageMode())
        assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, viewport.layoutParams.width)
        assertFalse(controller.isOverlayPauseActive())

        // PILL -> HALF_SPLIT (via default)
        controller.openDefaultMediaStage(animate = false)
        assertEquals(SlideshowController.MediaStageMode.HALF_SPLIT, controller.getMediaStageMode())
        assertEquals(View.VISIBLE, backdrop.visibility)
        assertEquals(View.VISIBLE, halfRoot.visibility)
        assertEquals(View.GONE, fullRoot.visibility)
        assertEquals(640, viewport.layoutParams.width)
        val halfBackdropLp = backdrop.layoutParams as FrameLayout.LayoutParams
        assertEquals(640, halfBackdropLp.width)
        assertEquals(Gravity.END, halfBackdropLp.gravity)
        val infoView = getField(controller, "info") as TextView
        assertEquals("Caption must hide in HALF_SPLIT to avoid overlapping clock", View.GONE, infoView.visibility)
        assertFalse("Slideshow must keep running in HALF_SPLIT", controller.isOverlayPauseActive())

        // HALF_SPLIT -> FULL via Expand button
        halfExpandBtn.performClick()
        assertEquals(SlideshowController.MediaStageMode.FULL, controller.getMediaStageMode())
        assertEquals(View.VISIBLE, fullRoot.visibility)
        assertEquals(View.GONE, halfRoot.visibility)
        assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, viewport.layoutParams.width)
        val fullBackdropLp = backdrop.layoutParams as FrameLayout.LayoutParams
        assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, fullBackdropLp.width)
        assertTrue("Slideshow should pause quietly in FULL", controller.isOverlayPauseActive())

        // FULL -> HALF_SPLIT via Split button
        fullSplitBtn.performClick()
        assertEquals(SlideshowController.MediaStageMode.HALF_SPLIT, controller.getMediaStageMode())
        assertEquals(View.VISIBLE, halfRoot.visibility)
        assertEquals(View.GONE, fullRoot.visibility)
        assertEquals(640, viewport.layoutParams.width)
        assertFalse(controller.isOverlayPauseActive())

        // HALF_SPLIT -> PILL via Minimize button
        halfMinimizeBtn.performClick()
        assertEquals(SlideshowController.MediaStageMode.PILL, controller.getMediaStageMode())
        assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, viewport.layoutParams.width)
        assertFalse(controller.isOverlayPauseActive())
    }

    @Test
    fun defaultMediaStageMode_prefControlsMiniPillTapTarget() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        // FULL preference
        prefs.edit().putString(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, "FULL").commit()
        controller.reloadSettings()
        assertEquals(SlideshowController.MediaStageMode.FULL, controller.getDefaultMediaStageMode())
        controller.openDefaultMediaStage(animate = false)
        assertEquals(SlideshowController.MediaStageMode.FULL, controller.getMediaStageMode())

        controller.dismissMediaStage(immediate = true)
        assertEquals(SlideshowController.MediaStageMode.PILL, controller.getMediaStageMode())

        // PILL preference -> stays in PILL
        prefs.edit().putString(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, "PILL").commit()
        controller.reloadSettings()
        assertEquals(SlideshowController.MediaStageMode.PILL, controller.getDefaultMediaStageMode())
        controller.openDefaultMediaStage(animate = false)
        assertEquals(SlideshowController.MediaStageMode.PILL, controller.getMediaStageMode())
        assertFalse(controller.isMediaStageOpen())
    }

    @Test
    fun metadata_art_codec_speaker_andVolume_staySynchronizedAcrossHalfAndFull() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        SonosMonitor.registerTestSpeaker(ip = "192.168.1.20", roomName = "Living Room", uuid = "RINCON_LR", volume = 42)
        val art = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val state = MediaMonitor.State(
            isPlaying = true,
            title = "So What",
            artist = "Miles Davis",
            album = "Kind of Blue",
            art = art,
            source = "Sonos",
            groupLabel = "Living Room",
            audioQuality = "FLAC",
            durationMs = 562_000L,
            positionMs = 120_000L,
            volume = 42,
        )
        setField(controller, "lastMediaState", state)
        callUpdateFromState(controller, state)

        val fullTitle = getField(controller, "fullStageTitleView") as TextView
        val halfTitle = getField(controller, "halfStageTitleView") as TextView
        val fullArtist = getField(controller, "fullStageArtistView") as TextView
        val halfArtist = getField(controller, "halfStageArtistView") as TextView
        val fullBadge = getField(controller, "fullStageQualityBadge") as TextView
        val halfBadge = getField(controller, "halfStageQualityBadge") as TextView
        val fullSource = getField(controller, "fullStageSourceText") as TextView
        val halfSource = getField(controller, "halfStageSourceText") as TextView
        val fullVol = getField(controller, "fullStageVolumePctText") as TextView
        val halfVol = getField(controller, "halfStageVolumePctText") as TextView

        assertEquals(fullTitle.text.toString(), halfTitle.text.toString())
        assertEquals("So What", halfTitle.text.toString())
        assertEquals(fullArtist.text.toString(), halfArtist.text.toString())
        assertEquals(fullBadge.text.toString(), halfBadge.text.toString())
        assertEquals("FLAC", halfBadge.text.toString())
        assertEquals(View.VISIBLE, halfBadge.visibility)
        assertEquals(fullSource.text.toString(), halfSource.text.toString())
        assertTrue(halfSource.text.toString().contains("Living Room"))

        controller.syncNowPlayingGroupLabelAndVolume("Kitchen", 67)
        assertEquals("67%", fullVol.text.toString())
        assertEquals("67%", halfVol.text.toString())
        assertEquals(fullSource.text.toString(), halfSource.text.toString())
    }

    @Test
    fun configReceiver_validatesAndPersistsDefaultMediaStageMode() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val receiver = ConfigReceiver()

        receiver.onReceive(ctx, Intent().putExtra("default_media_stage_mode", "full"))
        assertEquals("FULL", prefs.getString(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, null))

        // Invalid value must be ignored
        receiver.onReceive(ctx, Intent().putExtra("default_media_stage_mode", "invalid_mode"))
        assertEquals("FULL", prefs.getString(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, null))
    }

    @Test
    fun dismissMediaStage_resetsTransientLyricsPanelAndRestoresViewport() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        val lyricsBtn = getField(controller, "fullStageLyricsBtn") as View
        val centerStageCol = getField(controller, "fullStageCenterStageCol") as View
        val splitRow = getField(controller, "fullStageSplitRow") as View
        val viewport = getField(controller, "slideshowViewport") as FrameLayout

        controller.openNowPlayingStage(SlideshowController.MediaStageMode.FULL, animate = false)
        lyricsBtn.performClick()
        assertEquals(View.VISIBLE, splitRow.visibility)
        assertEquals(View.GONE, centerStageCol.visibility)

        controller.dismissMediaStage(immediate = true)
        assertEquals(SlideshowController.MediaStageMode.PILL, controller.getMediaStageMode())
        assertEquals(View.VISIBLE, centerStageCol.visibility)
        assertEquals(View.GONE, splitRow.visibility)
        assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, viewport.layoutParams.width)
    }

    @Test
    fun halfSplitVolumeButtons_stepByOne_andSyncWithFull() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        setField(controller, "currentVolumePercent", 20)
        setField(controller, "isVolumeMuted", false)
        controller.openNowPlayingStage(SlideshowController.MediaStageMode.HALF_SPLIT, animate = false)

        val minusBtn = getField(controller, "halfStageVolumeMinusBtn") as TextView
        val plusBtn = getField(controller, "halfStageVolumePlusBtn") as TextView
        val halfVol = getField(controller, "halfStageVolumePctText") as TextView
        val fullVol = getField(controller, "fullStageVolumePctText") as TextView

        plusBtn.performClick()
        assertEquals(21, getField(controller, "currentVolumePercent"))
        assertEquals("21%", halfVol.text.toString())
        assertEquals("21%", fullVol.text.toString())

        plusBtn.performClick()
        assertEquals(22, getField(controller, "currentVolumePercent"))
        assertEquals("22%", halfVol.text.toString())
        assertEquals("22%", fullVol.text.toString())

        minusBtn.performClick()
        assertEquals(21, getField(controller, "currentVolumePercent"))
        assertEquals("21%", halfVol.text.toString())
        assertEquals("21%", fullVol.text.toString())
    }

    @Test
    fun halfSplitVolumePill_opensKnobOverlay_withoutDismissingSplit_andDialSyncsLabels() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        setField(controller, "currentVolumePercent", 30)
        setField(controller, "isVolumeMuted", false)
        controller.openNowPlayingStage(SlideshowController.MediaStageMode.HALF_SPLIT, animate = false)

        val halfVol = getField(controller, "halfStageVolumePctText") as TextView
        val fullVol = getField(controller, "fullStageVolumePctText") as TextView
        val halfRoot = getField(controller, "halfStageRoot") as FrameLayout
        val knobOverlay = getField(controller, "fullStageKnobOverlay") as FrameLayout
        val dialView = getField(controller, "fullStageKnobDialView") as RotaryVolumeDialView

        halfVol.performClick()
        assertEquals(View.VISIBLE, knobOverlay.visibility)
        assertEquals(View.VISIBLE, halfRoot.visibility)
        assertEquals(SlideshowController.MediaStageMode.HALF_SPLIT, controller.getMediaStageMode())

        dialView.onVolumeCommit?.invoke(45)
        assertEquals("45%", halfVol.text.toString())
        assertEquals("45%", fullVol.text.toString())

        // Dismissing stage also hides knob overlay cleanly
        controller.dismissMediaStage(immediate = true)
        assertEquals(View.GONE, knobOverlay.visibility)
    }

    @Test
    fun knobOverlay_resetsAutoFadeOnInteraction_andAutoFadesAfterInactivity() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))

        setField(controller, "currentVolumePercent", 30)
        setField(controller, "isVolumeMuted", false)
        controller.openNowPlayingStage(SlideshowController.MediaStageMode.HALF_SPLIT, animate = false)
        setField(controller, "stageLaunchedAsSonosHub", true)
        setField(controller, "lastMediaState", MediaMonitor.State(title = "Test", artist = "Artist", album = "Album", isPlaying = true, source = "Sonos", packageName = "com.sonos.acr2"))

        val halfVol = getField(controller, "halfStageVolumePctText") as TextView
        val knobOverlay = getField(controller, "fullStageKnobOverlay") as FrameLayout
        val dialView = getField(controller, "fullStageKnobDialView") as RotaryVolumeDialView
        val twistRing = getField(controller, "sonosTwistRingView") as SonosTwistRingView

        halfVol.performClick()
        assertEquals(View.VISIBLE, knobOverlay.visibility)
        assertEquals(View.GONE, twistRing.visibility)

        // Advance 3s (still before 3.5s idle timeout), then scrub dial to reset timer
        ShadowLooper.idleMainLooper(3_000L, TimeUnit.MILLISECONDS)
        assertEquals("Should still be visible after 3s (mode=${controller.getMediaStageMode()})", View.VISIBLE, knobOverlay.visibility)
        dialView.onVolumeScrub?.invoke(42)

        // Another 3s after reset: must STILL be visible
        ShadowLooper.idleMainLooper(3_000L, TimeUnit.MILLISECONDS)
        assertEquals("Interaction must reset auto-fade timer", View.VISIBLE, knobOverlay.visibility)

        // Advance past remaining 500ms + 250ms fade
        ShadowLooper.idleMainLooper(900L, TimeUnit.MILLISECONDS)
        assertEquals("Knob overlay must auto-fade to GONE after inactivity", View.GONE, knobOverlay.visibility)
        assertEquals(1f, knobOverlay.alpha, 0.01f)
    }
}
