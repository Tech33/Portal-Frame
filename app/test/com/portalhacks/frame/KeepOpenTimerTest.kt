package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepOpenTimerTest {

    @Test
    fun `cycleMode follows AUTO to 5m to 15m to PIN to AUTO`() {
        val state = NowPlayingStageController.KeepOpenTimerState()
        assertEquals(NowPlayingStageController.KeepOpenMode.AUTO, state.mode)
        assertEquals("⏱", state.label())

        assertEquals(NowPlayingStageController.KeepOpenMode.FIVE_MIN, state.cycleMode())
        assertEquals("⏱ 5m", state.label())

        assertEquals(NowPlayingStageController.KeepOpenMode.FIFTEEN_MIN, state.cycleMode())
        assertEquals("⏱ 15m", state.label())

        assertEquals(NowPlayingStageController.KeepOpenMode.PIN, state.cycleMode())
        assertEquals("⏱ ∞", state.label())

        assertEquals(NowPlayingStageController.KeepOpenMode.AUTO, state.cycleMode())
        assertEquals("⏱", state.label())
    }

    @Test
    fun `grace period and touch reset behave accurately`() {
        val state = NowPlayingStageController.KeepOpenTimerState(defaultGraceMs = 45_000L)
        state.onPlaybackStopped(100_000L)

        assertFalse(state.shouldAutoClose(140_000L))
        // Touch at 130_000L resets the 45s countdown
        state.onTouch(130_000L)
        assertFalse(state.shouldAutoClose(160_000L))
        assertTrue(state.shouldAutoClose(175_000L))
    }

    @Test
    fun `pin suppresses auto-close and resetToAuto clears on manual close`() {
        val state = NowPlayingStageController.KeepOpenTimerState(defaultGraceMs = 45_000L)
        state.cycleMode() // 5m
        state.cycleMode() // 15m
        state.cycleMode() // PIN
        state.onPlaybackStopped(100_000L)

        assertFalse(state.shouldAutoClose(999_999_999L))

        state.resetToAuto()
        assertEquals(NowPlayingStageController.KeepOpenMode.AUTO, state.mode)
        assertFalse(state.shouldAutoClose(999_999_999L))
    }
}
