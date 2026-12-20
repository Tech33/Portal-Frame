package com.portalhacks.frame

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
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
import kotlin.math.cos
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class, qualifiers = "w1280dp-h800dp-land-mdpi")
class TwoFingerVolumeTwistRobolectricTest {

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

    private fun layoutTree(view: View, width: Int = 1280, height: Int = 800) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
    }

    private fun makeController(withActiveMedia: Boolean = true): Pair<FrameLayout, SlideshowController> {
        val ctx = RuntimeEnvironment.getApplication()
        val root = FrameLayout(ctx)
        val controller = SlideshowController(ctx, root, ImageLoader(ctx))
        if (withActiveMedia) {
            val state = MediaMonitor.State(
                title = "Test Track",
                artist = "Test Artist",
                album = "Test Album",
                isPlaying = true,
                source = "Sonos",
                packageName = "com.sonos.acr2"
            )
            setField(controller, "lastMediaState", state)
            setField(controller, "currentVolumePercent", 40)
            setField(controller, "isVolumeMuted", false)
        }
        layoutTree(root)
        return root to controller
    }

    private fun twoFingerEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float
    ): MotionEvent {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
            MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
            MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f }
        )
        return MotionEvent.obtain(downTime, eventTime, action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
    }

    private fun oneFingerEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        pointerId: Int,
        x: Float,
        y: Float
    ): MotionEvent {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply { id = pointerId; toolType = MotionEvent.TOOL_TYPE_FINGER }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
        )
        return MotionEvent.obtain(downTime, eventTime, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
    }

    private fun performTwoFingerTwist(root: FrameLayout, cx: Float = 640f, cy: Float = 400f, radius: Float = 150f, degEnd: Float = 30f): Long {
        val t0 = SystemClock.uptimeMillis()
        val down = oneFingerEvent(t0, t0, MotionEvent.ACTION_DOWN, 0, cx - radius, cy)
        root.dispatchTouchEvent(down); down.recycle()

        val pDown = twoFingerEvent(
            t0, t0 + 10L,
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            cx - radius, cy, cx + radius, cy
        )
        root.dispatchTouchEvent(pDown); pDown.recycle()

        val steps = 3
        for (i in 1..steps) {
            val rad = Math.toRadians((degEnd * i / steps).toDouble())
            val dx = (cos(rad) * radius).toFloat()
            val dy = (sin(rad) * radius).toFloat()
            val move = twoFingerEvent(
                t0, t0 + 10L + i * 20L,
                MotionEvent.ACTION_MOVE,
                cx - dx, cy - dy, cx + dx, cy + dy
            )
            root.dispatchTouchEvent(move); move.recycle()
        }
        return t0
    }

    @Test
    fun twistActivatesTwistRingOnly_inPill_halfSplit_andFull() {
        // 1. PILL mode
        run {
            val (root, controller) = makeController()
            val twistRing = getField(controller, "sonosTwistRingView") as SonosTwistRingView
            val knobOverlay = getField(controller, "fullStageKnobOverlay") as FrameLayout
            assertEquals(SlideshowController.MediaStageMode.PILL, controller.getMediaStageMode())
            assertEquals(View.GONE, twistRing.visibility)
            assertEquals(View.GONE, knobOverlay.visibility)

            performTwoFingerTwist(root)
            assertEquals("PILL mode twist must open SonosTwistRingView", View.VISIBLE, twistRing.visibility)
            assertEquals("PILL mode twist must NOT open fullStageKnobOverlay", View.GONE, knobOverlay.visibility)
        }

        // 2. HALF_SPLIT mode
        run {
            val (root, controller) = makeController(withActiveMedia = false)
            controller.openDefaultMediaStage(animate = false)
            setField(controller, "lastMediaState", MediaMonitor.State(title = "Test Track", artist = "Test Artist", album = "Test Album", isPlaying = true, source = "Sonos", packageName = "com.sonos.acr2"))
            setField(controller, "currentVolumePercent", 40)
            setField(controller, "isVolumeMuted", false)
            layoutTree(root)
            val twistRing = getField(controller, "sonosTwistRingView") as SonosTwistRingView
            val knobOverlay = getField(controller, "fullStageKnobOverlay") as FrameLayout
            assertEquals(SlideshowController.MediaStageMode.HALF_SPLIT, controller.getMediaStageMode())

            // Twist on left photo half
            performTwoFingerTwist(root, cx = 320f, cy = 400f, radius = 100f)
            assertEquals("HALF_SPLIT mode twist must open SonosTwistRingView", View.VISIBLE, twistRing.visibility)
            assertEquals("HALF_SPLIT mode twist must NOT open fullStageKnobOverlay", View.GONE, knobOverlay.visibility)
        }

        // 3. FULL mode
        run {
            val (root, controller) = makeController(withActiveMedia = false)
            controller.openDefaultMediaStage(animate = false)
            (getField(controller, "halfStageExpandBtn") as View).performClick()
            setField(controller, "lastMediaState", MediaMonitor.State(title = "Test Track", artist = "Test Artist", album = "Test Album", isPlaying = true, source = "Sonos", packageName = "com.sonos.acr2"))
            setField(controller, "currentVolumePercent", 40)
            setField(controller, "isVolumeMuted", false)
            layoutTree(root)
            val twistRing = getField(controller, "sonosTwistRingView") as SonosTwistRingView
            val knobOverlay = getField(controller, "fullStageKnobOverlay") as FrameLayout
            assertEquals(SlideshowController.MediaStageMode.FULL, controller.getMediaStageMode())

            performTwoFingerTwist(root)
            assertEquals("FULL mode twist must open SonosTwistRingView", View.VISIBLE, twistRing.visibility)
            assertEquals("FULL mode twist must NOT open fullStageKnobOverlay", View.GONE, knobOverlay.visibility)
        }
    }

    @Test
    fun oneFingerContinuation_keepsTwistRingActiveAndUpdatesVolumeUntilActionUp_thenAutoFades() {
        val (root, controller) = makeController()
        val twistRing = getField(controller, "sonosTwistRingView") as SonosTwistRingView
        val knobOverlay = getField(controller, "fullStageKnobOverlay") as FrameLayout
        val t0 = performTwoFingerTwist(root, cx = 640f, cy = 400f, radius = 150f, degEnd = 30f)

        assertEquals(View.VISIBLE, twistRing.visibility)
        assertEquals(View.GONE, knobOverlay.visibility)
        assertTrue(getField(controller, "knobTwistActive") as Boolean)
        val volAfterTwoFinger = getField(controller, "currentVolumePercent") as Int

        // Lift pointer 0 (keep pointer 1)
        val rad30 = Math.toRadians(30.0)
        val dx30 = (cos(rad30) * 150.0).toFloat()
        val dy30 = (sin(rad30) * 150.0).toFloat()
        val pUp = twoFingerEvent(
            t0, t0 + 100L,
            MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            640f - dx30, 400f - dy30, 640f + dx30, 400f + dy30
        )
        root.dispatchTouchEvent(pUp); pUp.recycle()

        // Must still be active after ACTION_POINTER_UP
        assertTrue("Twist must remain active for one-finger continuation", getField(controller, "knobTwistActive") as Boolean)

        // Continue rotating pointer 1 clockwise to 70 deg around pivot (640, 400)
        val rad70 = Math.toRadians(70.0)
        val move1 = oneFingerEvent(
            t0, t0 + 140L,
            MotionEvent.ACTION_MOVE,
            1,
            640f + (cos(rad70) * 150.0).toFloat(),
            400f + (sin(rad70) * 150.0).toFloat()
        )
        root.dispatchTouchEvent(move1); move1.recycle()

        val volAfterOneFinger = getField(controller, "currentVolumePercent") as Int
        assertTrue(
            "Volume should increase during one-finger continuation (was $volAfterTwoFinger, now $volAfterOneFinger)",
            volAfterOneFinger > volAfterTwoFinger
        )

        // Release final finger
        val up = oneFingerEvent(t0, t0 + 180L, MotionEvent.ACTION_UP, 1, 640f, 550f)
        root.dispatchTouchEvent(up); up.recycle()

        assertFalse("Twist must end on ACTION_UP", getField(controller, "knobTwistActive") as Boolean)
        assertEquals("Twist ring should hold briefly after release", View.VISIBLE, twistRing.visibility)

        // Advance past hold (1200ms) + fade (250ms)
        ShadowLooper.idleMainLooper(1_600L, TimeUnit.MILLISECONDS)
        assertEquals("Twist ring must auto-fade to GONE after hold + fade", View.GONE, twistRing.visibility)
        assertEquals(1f, twistRing.alpha, 0.01f)
    }

    @Test
    fun twistOver10Deg_doesNotTriggerDismiss() {
        val (root, controller) = makeController()
        var dismissed = false
        setField(controller, "onDismiss", Runnable { dismissed = true })

        val t0 = performTwoFingerTwist(root, cx = 640f, cy = 400f, radius = 150f, degEnd = 30f)
        val pUp = twoFingerEvent(
            t0, t0 + 100L,
            MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            500f, 400f, 780f, 400f
        )
        root.dispatchTouchEvent(pUp); pUp.recycle()
        val up = oneFingerEvent(t0, t0 + 120L, MotionEvent.ACTION_UP, 0, 500f, 400f)
        root.dispatchTouchEvent(up); up.recycle()

        assertFalse("A >10° twist must never trigger onDismiss / exitToHome()", dismissed)
    }

    @Test
    fun quickTwoFingerTap_stillTriggersDismiss() {
        val (root, controller) = makeController()
        var dismissed = false
        setField(controller, "onDismiss", Runnable { dismissed = true })

        val t0 = SystemClock.uptimeMillis()
        val down = oneFingerEvent(t0, t0, MotionEvent.ACTION_DOWN, 0, 600f, 400f)
        root.dispatchTouchEvent(down); down.recycle()

        val pDown = twoFingerEvent(
            t0, t0 + 10L,
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            600f, 400f, 680f, 400f
        )
        root.dispatchTouchEvent(pDown); pDown.recycle()

        val pUp = twoFingerEvent(
            t0, t0 + 80L,
            MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            602f, 401f, 681f, 399f
        )
        root.dispatchTouchEvent(pUp); pUp.recycle()

        val up = oneFingerEvent(t0, t0 + 100L, MotionEvent.ACTION_UP, 0, 602f, 401f)
        root.dispatchTouchEvent(up); up.recycle()

        assertTrue("Quick 2-finger tap (<10°, <25dp, <500ms) must still trigger onDismiss", dismissed)
    }

    @Test
    fun twistIgnoredDuringClockOrDateEditMode() {
        // Clock edit mode
        run {
            val (root, controller) = makeController()
            setField(controller, "editingClock", true)
            val twistRing = getField(controller, "sonosTwistRingView") as SonosTwistRingView
            val knobOverlay = getField(controller, "fullStageKnobOverlay") as FrameLayout

            performTwoFingerTwist(root)
            assertEquals("Twist must be ignored while editingClock", View.GONE, twistRing.visibility)
            assertEquals("Twist must be ignored while editingClock", View.GONE, knobOverlay.visibility)
        }

        // Date edit mode
        run {
            val (root, controller) = makeController()
            setField(controller, "editingDate", true)
            val twistRing = getField(controller, "sonosTwistRingView") as SonosTwistRingView
            val knobOverlay = getField(controller, "fullStageKnobOverlay") as FrameLayout

            performTwoFingerTwist(root)
            assertEquals("Twist must be ignored while editingDate", View.GONE, twistRing.visibility)
            assertEquals("Twist must be ignored while editingDate", View.GONE, knobOverlay.visibility)
        }
    }
}
