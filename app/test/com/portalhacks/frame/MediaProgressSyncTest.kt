package com.portalhacks.frame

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
class MediaProgressSyncTest {

    @Before
    fun setUp() {
        MediaMonitor.clear()
    }

    @Test
    fun trackChange_resetsStalePositionAndDuration() {
        val t0 = 1_000_000L
        // Old track at 03:40 / 04:00
        MediaMonitor.update(
            isPlaying = true,
            title = "Track One",
            artist = "Artist A",
            source = "Sonos",
            elapsedSec = 220,
            durationSec = 240,
            positionMs = 220_000L,
            durationMs = 240_000L,
            stateUpdatedAtMs = t0,
            trackUri = "x-sonos-spotify:track1",
        )
        assertEquals(220_000L, MediaMonitor.currentState.positionMs)
        assertEquals(240_000L, MediaMonitor.currentState.durationMs)

        // New track starts at 00:02 / 05:00
        val t1 = t0 + 1_000L
        MediaMonitor.update(
            isPlaying = true,
            title = "Track Two",
            artist = "Artist B",
            source = "Sonos",
            elapsedSec = 2,
            durationSec = 300,
            positionMs = 2_000L,
            durationMs = 300_000L,
            stateUpdatedAtMs = t1,
            trackUri = "x-sonos-spotify:track2",
        )
        val state = MediaMonitor.currentState
        assertEquals("Track Two", state.title)
        assertEquals(2_000L, state.positionMs)
        assertEquals(300_000L, state.durationMs)
        assertEquals(2, state.elapsedSec)
        assertEquals(300, state.durationSec)

        // Interpolation 3s later must advance from 2s -> 5s, never carrying over 220s
        val interpolated = MediaMonitor.computeInterpolatedPositionMs(
            isPlaying = state.isPlaying,
            positionMs = state.positionMs,
            durationMs = state.durationMs,
            stateUpdatedAtMs = state.stateUpdatedAtMs,
            nowMs = t1 + 3_000L,
        )
        assertEquals(5_000L, interpolated)
    }

    @Test
    fun midTrackJump_forwardAndBackward_reanchorsInterpolation() {
        val t0 = 2_000_000L
        // Forward jump to 02:15 / 05:00
        MediaMonitor.update(
            isPlaying = true,
            title = "Long Track",
            artist = "Artist",
            source = "Sonos",
            elapsedSec = 135,
            durationSec = 300,
            positionMs = 135_000L,
            durationMs = 300_000L,
            stateUpdatedAtMs = t0,
            trackUri = "x-sonos-spotify:long",
        )
        assertEquals(
            139_000L,
            MediaMonitor.computeInterpolatedPositionMs(
                isPlaying = true,
                positionMs = MediaMonitor.currentState.positionMs,
                durationMs = MediaMonitor.currentState.durationMs,
                stateUpdatedAtMs = MediaMonitor.currentState.stateUpdatedAtMs,
                nowMs = t0 + 4_000L,
            ),
        )

        // Backward jump to 00:45 / 05:00
        val t1 = t0 + 5_000L
        MediaMonitor.update(
            isPlaying = true,
            title = "Long Track",
            artist = "Artist",
            source = "Sonos",
            elapsedSec = 45,
            durationSec = 300,
            positionMs = 45_000L,
            durationMs = 300_000L,
            stateUpdatedAtMs = t1,
            trackUri = "x-sonos-spotify:long",
        )
        val afterBackward = MediaMonitor.computeInterpolatedPositionMs(
            isPlaying = true,
            positionMs = MediaMonitor.currentState.positionMs,
            durationMs = MediaMonitor.currentState.durationMs,
            stateUpdatedAtMs = MediaMonitor.currentState.stateUpdatedAtMs,
            nowMs = t1 + 2_000L,
        )
        assertEquals(47_000L, afterBackward)
    }

    @Test
    fun shouldAdvanceProgressTicker_clampsAtDuration() {
        assertTrue(MediaMonitor.shouldAdvanceProgressTicker(true, 10_000L, 180_000L))
        assertFalse(MediaMonitor.shouldAdvanceProgressTicker(false, 10_000L, 180_000L))
        assertFalse(MediaMonitor.shouldAdvanceProgressTicker(true, 180_000L, 180_000L))
        assertFalse(MediaMonitor.shouldAdvanceProgressTicker(true, 0L, 0L))
    }

    @Test
    fun squigglySeekBar_dualStageProgressFormattingAndBounds() {
        val ctx = RuntimeEnvironment.getApplication()
        val fullBar = SquigglySeekBarView(ctx)
        val halfBar = SquigglySeekBarView(ctx)

        fullBar.setProgressState(135, 300, isPlayingNow = true, seekEnabled = true)
        halfBar.setProgressState(135, 300, isPlayingNow = true, seekEnabled = true)

        assertEquals("2:15", SquigglySeekBarView.formatMmSs(135))
        assertEquals("5:00", SquigglySeekBarView.formatMmSs(300))
        assertEquals(150, SquigglySeekBarView.fractionToSeconds(0.5f, 300))
        assertEquals(0, SquigglySeekBarView.fractionToSeconds(-0.2f, 300))
        assertEquals(300, SquigglySeekBarView.fractionToSeconds(1.5f, 300))
    }
}
