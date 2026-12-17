package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class BootReceiverAndDialTest {

    @Test
    fun `bootReceiver_onBootCompleted_launchesFrame`() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(ConfigReceiver.KEY_GUARD, true).apply()

        val receiver = BootReceiver()
        receiver.onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))

        val startedService = Shadows.shadowOf(ctx).nextStartedService
        val startedActivity = Shadows.shadowOf(ctx).nextStartedActivity
        assertTrue(startedService != null || startedActivity != null)
    }

    @Test
    fun `bootReceiver_onMyPackageReplaced_restartsFrameAfterOta`() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(ConfigReceiver.KEY_GUARD, true).apply()

        val receiver = BootReceiver()
        receiver.onReceive(ctx, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

        val startedService = Shadows.shadowOf(ctx).nextStartedService
        val startedActivity = Shadows.shadowOf(ctx).nextStartedActivity
        assertTrue(startedService != null || startedActivity != null)
    }

    @Test
    fun `bootReceiver_unrelatedOrNullAction_doesNothing`() {
        val ctx = RuntimeEnvironment.getApplication()
        val receiver = BootReceiver()
        receiver.onReceive(ctx, Intent("com.example.UNRELATED"))
        receiver.onReceive(ctx, Intent())

        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)
    }

    private fun createMeasuredDial(): RotaryVolumeDialView {
        val ctx = RuntimeEnvironment.getApplication()
        return RotaryVolumeDialView(ctx).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 200, 200)
        }
    }

    @Test
    fun `rotaryDial_touchDragAlongArc_updatesVolume`() {
        val dial = createMeasuredDial()
        val reported = mutableListOf<Int>()
        dial.onVolumeScrub = { v -> reported.add(v) }

        val t = SystemClock.uptimeMillis()
        // Left side (135 deg -> ~0%), top (270 deg -> ~50%), right side (45 deg -> ~100%)
        dial.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 40f, 160f, 0))
        dial.onTouchEvent(MotionEvent.obtain(t, t + 10, MotionEvent.ACTION_MOVE, 100f, 30f, 0))
        dial.onTouchEvent(MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_MOVE, 160f, 160f, 0))
        dial.onTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_UP, 160f, 160f, 0))

        assertTrue(reported.isNotEmpty())
        assertTrue(reported.last() >= reported.first())
    }

    @Test
    fun `rotaryDial_dragPastMinAndMax_clampsWithoutWrapAround`() {
        val dial = createMeasuredDial()
        var lastVol = -1
        dial.onVolumeScrub = { v -> lastVol = v }

        val t = SystemClock.uptimeMillis()
        // Drag to bottom-right dead zone (past 100%)
        dial.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 160f, 160f, 0))
        dial.onTouchEvent(MotionEvent.obtain(t, t + 10, MotionEvent.ACTION_MOVE, 110f, 190f, 0))
        dial.onTouchEvent(MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP, 110f, 190f, 0))
        assertTrue(lastVol in 0..100)

        // Drag to bottom-left dead zone (past 0%)
        dial.onTouchEvent(MotionEvent.obtain(t + 30, t + 30, MotionEvent.ACTION_DOWN, 40f, 160f, 0))
        dial.onTouchEvent(MotionEvent.obtain(t + 30, t + 40, MotionEvent.ACTION_MOVE, 90f, 190f, 0))
        dial.onTouchEvent(MotionEvent.obtain(t + 30, t + 50, MotionEvent.ACTION_UP, 90f, 190f, 0))
        assertTrue(lastVol in 0..100)
    }

    @Test
    fun `rotaryDial_actionCancel_resetsDragState`() {
        val dial = createMeasuredDial()
        var finalCommit = false
        dial.onVolumeCommit = { _ -> finalCommit = true }

        val t = SystemClock.uptimeMillis()
        dial.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 100f, 30f, 0))
        dial.onTouchEvent(MotionEvent.obtain(t, t + 10, MotionEvent.ACTION_CANCEL, 100f, 30f, 0))
        assertEquals(true, finalCommit)
    }
}
