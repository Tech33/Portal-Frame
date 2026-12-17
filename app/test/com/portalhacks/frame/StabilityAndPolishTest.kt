package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class StabilityAndPolishTest {

    @Test
    fun `keepOpenTimer_countdownLabel_formatsRemainingMinutesAndSeconds`() {
        val state = NowPlayingStageController.KeepOpenTimerState(defaultGraceMs = 45_000L)
        state.cycleMode() // FIVE_MIN
        state.onPlaybackStopped(100_000L)

        assertEquals(292_000L, state.remainingMs(108_000L))
        assertEquals("⏱ 4:52", state.countdownLabel(108_000L))

        state.cycleMode() // FIFTEEN_MIN
        state.cycleMode() // PIN
        assertEquals("⏱ ∞", state.countdownLabel(108_000L))
    }

    @Test
    fun `sendspin_sanitizeServerName_stripsAddonSlug`() {
        assertEquals("Music Assistant", SendspinManager.sanitizeServerName("Music Assistant (d5369777-music-assistant)"))
        assertEquals("Music Assistant", SendspinManager.sanitizeServerName("  Music Assistant (addon_ma_123)  "))
        assertEquals("My Living Room MA", SendspinManager.sanitizeServerName("My Living Room MA"))
    }

    @Test
    fun `sendspin_debounceTransientDisconnect_withinGraceWindow`() {
        assertTrue(SendspinManager.shouldDebounceDisconnect(lastActiveMs = 100_000L, nowMs = 105_000L))
        assertFalse(SendspinManager.shouldDebounceDisconnect(lastActiveMs = 100_000L, nowMs = 112_000L))
    }

    @Test
    fun `mediaMonitor_isPlaceholderRecentTitle_filtersMusicAssistantAndBlank`() {
        assertTrue(MediaMonitor.isPlaceholderRecentTitle("Music Assistant"))
        assertTrue(MediaMonitor.isPlaceholderRecentTitle("Sendspin"))
        assertTrue(MediaMonitor.isPlaceholderRecentTitle("   "))
        assertFalse(MediaMonitor.isPlaceholderRecentTitle("Bohemian Rhapsody"))
    }

    @Test
    fun `sonosMonitor_deduplicateSpeakers_keepsUniqueRooms`() {
        val s1 = SonosMonitor.SpeakerSummary("192.168.1.10", "uuid:1", "Master Bedroom", true, true, false, 20, "Idle")
        val s2 = SonosMonitor.SpeakerSummary("192.168.1.10", "uuid:1", "Master Bedroom", true, true, false, 20, "Idle")
        val s3 = SonosMonitor.SpeakerSummary("192.168.1.11", "uuid:2", "Living Room", false, false, false, 30, "Idle")
        val deduped = SonosMonitor.deduplicateSpeakers(listOf(s1, s2, s3))
        assertEquals(2, deduped.size)
        assertEquals(listOf("Master Bedroom", "Living Room"), deduped.map { it.roomName })
    }

    @Test
    fun `clock24h_preference_roundTrip`() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, android.content.Context.MODE_PRIVATE)
        prefs.edit().putBoolean(ConfigReceiver.KEY_CLOCK_24H, false).apply()
        assertFalse(prefs.getBoolean(ConfigReceiver.KEY_CLOCK_24H, ConfigReceiver.DEFAULT_CLOCK_24H))
        prefs.edit().putBoolean(ConfigReceiver.KEY_CLOCK_24H, true).apply()
        assertTrue(prefs.getBoolean(ConfigReceiver.KEY_CLOCK_24H, ConfigReceiver.DEFAULT_CLOCK_24H))
    }

    @Test
    fun `sendspin_suppressIdleClear_protectsActiveHold`() {
        SendspinManager.suppressIdleClear = true
        assertTrue(SendspinManager.suppressIdleClear)
        SendspinManager.suppressIdleClear = false
        assertFalse(SendspinManager.suppressIdleClear)
    }
}
