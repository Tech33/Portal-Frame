package com.portalhacks.frame

import android.content.Context
import android.media.AudioManager
import com.sendspin.protocol.ClientState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class SendspinAudioFocusTest {

    private lateinit var ctx: Context
    private lateinit var audioManager: AudioManager

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        MediaMonitor.resetForTest()
        AirPlayManager.resetForTest()
        SendspinManager.stop()
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, true)
            .putString(ConfigReceiver.KEY_SENDSPIN_HOST, "")
            .commit()
    }

    @After
    fun tearDown() {
        SendspinManager.stop()
        AirPlayManager.resetForTest()
        MediaMonitor.resetForTest()
    }

    @Test
    fun startIfEnabled_inIdleDiscovery_doesNotRequestAudioFocus() {
        val shadowAudio = shadowOf(audioManager)
        SendspinManager.startIfEnabled(ctx)

        assertNull(
            "SendspinManager must NOT request AUDIOFOCUS_GAIN during startup/IDLE discovery",
            shadowAudio.lastAudioFocusRequest,
        )
    }

    @Test
    fun ensureConnected_whenIdleAndNotStreaming_doesNotRequestAudioFocus() {
        val shadowAudio = shadowOf(audioManager)
        SendspinManager.startIfEnabled(ctx)
        SendspinManager.ensureConnected(ctx)

        assertNull(
            "ensureConnected() must NOT steal audio focus while IDLE/discovering",
            shadowAudio.lastAudioFocusRequest,
        )
    }

    @Test
    fun restart_whenIdle_doesNotRequestAudioFocusOrClobberAirPlay() {
        val shadowAudio = shadowOf(audioManager)
        MediaMonitor.update(
            isPlaying = true,
            title = "AirPlay Song",
            artist = "iPhone",
            source = "AirPlay",
        )
        AirPlayManager.airPlayListener.onConnectionState(true, "Saurabh's iPhone")
        AirPlayManager.airPlayListener.onPlaybackState(true)

        SendspinManager.startIfEnabled(ctx)
        SendspinManager.restart(ctx, preserveAutoResume = true)

        assertNull(
            "Sendspin restart in IDLE must NOT request audio focus",
            shadowAudio.lastAudioFocusRequest,
        )
        assertEquals("AirPlay", MediaMonitor.currentState.source)
        assertTrue(MediaMonitor.currentState.isPlaying)
    }

    @Test
    fun shouldHoldAudioFocus_onlyWhenActivelyStreamingOrRendering() {
        assertFalse(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.IDLE,
                isGroupPlaying = false,
                isSinkPlaying = false,
                inCall = false,
            )
        )
        assertFalse(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.IDLE,
                isGroupPlaying = true,
                isSinkPlaying = false,
                inCall = false,
            )
        )
        assertFalse(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.CONNECTING,
                isGroupPlaying = true,
                isSinkPlaying = false,
                inCall = false,
            )
        )
        assertFalse(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.HANDSHAKING,
                isGroupPlaying = true,
                isSinkPlaying = false,
                inCall = false,
            )
        )
        assertFalse(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.DISCONNECTED,
                isGroupPlaying = true,
                isSinkPlaying = true,
                inCall = false,
            )
        )
        assertFalse(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.ERROR,
                isGroupPlaying = true,
                isSinkPlaying = true,
                inCall = false,
            )
        )
        assertFalse(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.CLOCK_SYNCING,
                isGroupPlaying = false,
                isSinkPlaying = false,
                inCall = false,
            )
        )
        assertFalse(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.CLOCK_SYNCING,
                isGroupPlaying = true,
                isSinkPlaying = false,
                inCall = false,
            )
        )
        assertTrue(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.CLOCK_SYNCING,
                isGroupPlaying = true,
                isSinkPlaying = true,
                inCall = false,
            )
        )
        assertTrue(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.STREAMING,
                isGroupPlaying = false,
                isSinkPlaying = false,
                inCall = false,
            )
        )
        assertFalse(
            SendspinManager.shouldHoldAudioFocus(
                state = ClientState.STREAMING,
                isGroupPlaying = true,
                isSinkPlaying = true,
                inCall = true,
            )
        )
    }

    @Test
    fun idleAndDisconnectedRecovery_useExponentialBackoffWithCap() {
        assertEquals(20_000L, SendspinManager.computeIdleBackoffMs(0))
        assertEquals(40_000L, SendspinManager.computeIdleBackoffMs(1))
        assertEquals(80_000L, SendspinManager.computeIdleBackoffMs(2))
        assertEquals(160_000L, SendspinManager.computeIdleBackoffMs(3))
        assertEquals(300_000L, SendspinManager.computeIdleBackoffMs(4))
        assertEquals(300_000L, SendspinManager.computeIdleBackoffMs(10))

        // Attempt 0: recovers at 20s, not at 18s
        assertFalse(SendspinManager.shouldRecoverClientState(ClientState.IDLE, 0L, 18_000L, idleBackoffAttempt = 0))
        assertTrue(SendspinManager.shouldRecoverClientState(ClientState.IDLE, 0L, 20_000L, idleBackoffAttempt = 0))

        // Attempt 1: recovers at 40s, not at 20s
        assertFalse(SendspinManager.shouldRecoverClientState(ClientState.IDLE, 0L, 20_000L, idleBackoffAttempt = 1))
        assertTrue(SendspinManager.shouldRecoverClientState(ClientState.IDLE, 0L, 40_000L, idleBackoffAttempt = 1))

        // Attempt 4: capped at 300s
        assertFalse(SendspinManager.shouldRecoverClientState(ClientState.IDLE, 0L, 299_000L, idleBackoffAttempt = 4))
        assertTrue(SendspinManager.shouldRecoverClientState(ClientState.IDLE, 0L, 300_000L, idleBackoffAttempt = 4))

        // Disconnected/ERROR also back off
        assertTrue(SendspinManager.shouldRecoverClientState(ClientState.DISCONNECTED, 5_000L, 0L, disconnectedBackoffAttempt = 0))
        assertFalse(SendspinManager.shouldRecoverClientState(ClientState.DISCONNECTED, 5_000L, 0L, disconnectedBackoffAttempt = 1))
        assertTrue(SendspinManager.shouldRecoverClientState(ClientState.DISCONNECTED, 10_000L, 0L, disconnectedBackoffAttempt = 1))
        assertTrue(SendspinManager.shouldRecoverClientState(ClientState.ERROR, 5_000L, 0L, disconnectedBackoffAttempt = 0))
    }

    @Test
    fun mediaMonitorCoexistence_idleSendspinDoesNotClobberActiveAirPlay() {
        assertFalse(
            SendspinManager.shouldPublishToMediaMonitor(
                sendspinIsPlaying = false,
                airPlayIsPlaying = true,
                currentMediaOrigin = MediaMonitor.PlaybackOrigin.AIRPLAY,
            )
        )
        assertTrue(
            SendspinManager.shouldPublishToMediaMonitor(
                sendspinIsPlaying = true,
                airPlayIsPlaying = true,
                currentMediaOrigin = MediaMonitor.PlaybackOrigin.AIRPLAY,
            )
        )
        assertTrue(
            SendspinManager.shouldPublishToMediaMonitor(
                sendspinIsPlaying = false,
                airPlayIsPlaying = false,
                currentMediaOrigin = MediaMonitor.PlaybackOrigin.AIRPLAY,
            )
        )
        assertTrue(
            SendspinManager.shouldPublishToMediaMonitor(
                sendspinIsPlaying = false,
                airPlayIsPlaying = true,
                currentMediaOrigin = MediaMonitor.PlaybackOrigin.SENDSPIN,
            )
        )
    }

    @Test
    fun airPlayPause_doesNotClobberActiveSendspinMediaMonitorState() {
        MediaMonitor.update(
            isPlaying = true,
            title = "MA Song",
            artist = "MA Artist",
            source = "Sendspin",
        )
        assertFalse(
            AirPlayManager.shouldPublishToMediaMonitor(
                airPlayIsPlaying = false,
                sendspinIsActivelyPlaying = true,
                currentMediaOrigin = MediaMonitor.PlaybackOrigin.SENDSPIN,
            )
        )
        assertTrue(
            AirPlayManager.shouldPublishToMediaMonitor(
                airPlayIsPlaying = true,
                sendspinIsActivelyPlaying = true,
                currentMediaOrigin = MediaMonitor.PlaybackOrigin.SENDSPIN,
            )
        )
        assertTrue(
            AirPlayManager.shouldPublishToMediaMonitor(
                airPlayIsPlaying = false,
                sendspinIsActivelyPlaying = false,
                currentMediaOrigin = MediaMonitor.PlaybackOrigin.AIRPLAY,
            )
        )
    }

    @Test
    fun manualHostParsing_supportsHostIpPortAndBlankMdnsFallback() {
        assertEquals(null, SendspinManager.resolveSendspinWsUrl(""))
        assertEquals(null, SendspinManager.resolveSendspinWsUrl("   "))
        assertEquals(
            "ws://homeassistant.local:${SendspinManager.DEFAULT_SENDSPIN_PORT}/sendspin",
            SendspinManager.resolveSendspinWsUrl("homeassistant.local"),
        )
        assertEquals(
            "ws://192.168.1.50:${SendspinManager.DEFAULT_SENDSPIN_PORT}/sendspin",
            SendspinManager.resolveSendspinWsUrl("192.168.1.50"),
        )
        assertEquals(
            "ws://192.168.1.50:8095/sendspin",
            SendspinManager.resolveSendspinWsUrl("192.168.1.50:8095"),
        )

        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().remove(ConfigReceiver.KEY_SENDSPIN_MANUAL_HOST).remove(ConfigReceiver.KEY_SENDSPIN_HOST).commit()
        assertEquals("", ConfigReceiver.getSendspinManualHost(ctx))

        prefs.edit().putString(ConfigReceiver.KEY_SENDSPIN_MANUAL_HOST, "  192.168.1.50:8095  ").commit()
        assertEquals("192.168.1.50:8095", ConfigReceiver.getSendspinManualHost(ctx))
    }

    @Test
    fun autoDisableForIdle_onlyTriggersAfterLimitWithNoManualHostAndNotConnected() {
        assertFalse(
            SendspinManager.shouldAutoDisableForIdle(
                enabled = true,
                state = ClientState.IDLE,
                manualHost = "",
                idleAttempts = SendspinManager.MAX_IDLE_AUTO_DISABLE_ATTEMPTS - 1,
            )
        )
        assertTrue(
            SendspinManager.shouldAutoDisableForIdle(
                enabled = true,
                state = ClientState.IDLE,
                manualHost = "",
                idleAttempts = SendspinManager.MAX_IDLE_AUTO_DISABLE_ATTEMPTS,
            )
        )
        // Manual host set -> never auto-disable
        assertFalse(
            SendspinManager.shouldAutoDisableForIdle(
                enabled = true,
                state = ClientState.IDLE,
                manualHost = "192.168.1.50:8095",
                idleAttempts = SendspinManager.MAX_IDLE_AUTO_DISABLE_ATTEMPTS + 5,
            )
        )
        // Connected or streaming -> never auto-disable
        assertFalse(
            SendspinManager.shouldAutoDisableForIdle(
                enabled = true,
                state = ClientState.CLOCK_SYNCING,
                manualHost = "",
                idleAttempts = SendspinManager.MAX_IDLE_AUTO_DISABLE_ATTEMPTS + 5,
            )
        )
        assertFalse(
            SendspinManager.shouldAutoDisableForIdle(
                enabled = true,
                state = ClientState.STREAMING,
                manualHost = "",
                idleAttempts = SendspinManager.MAX_IDLE_AUTO_DISABLE_ATTEMPTS + 5,
            )
        )
        // Already disabled -> no-op
        assertFalse(
            SendspinManager.shouldAutoDisableForIdle(
                enabled = false,
                state = ClientState.IDLE,
                manualHost = "",
                idleAttempts = SendspinManager.MAX_IDLE_AUTO_DISABLE_ATTEMPTS + 5,
            )
        )
    }

    @Test
    fun applyAutoDisableForIdle_disablesPrefRecordsStatusPreservesAirPlayAndClearsOnReenable() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, true)
            .putString(ConfigReceiver.KEY_SENDSPIN_MANUAL_HOST, "")
            .putString(ConfigReceiver.KEY_SENDSPIN_HOST, "")
            .putString(ConfigReceiver.KEY_SENDSPIN_LAST_STATUS, "")
            .commit()

        MediaMonitor.update(
            isPlaying = true,
            title = "AirPlay Track",
            artist = "iPhone",
            source = "AirPlay",
        )

        val disabled = SendspinManager.applyAutoDisableForIdle(
            ctx,
            attempts = SendspinManager.MAX_IDLE_AUTO_DISABLE_ATTEMPTS,
        )
        assertTrue(disabled)
        assertFalse(prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, true))
        assertEquals(
            SendspinManager.AUTO_DISABLED_STATUS_MESSAGE,
            prefs.getString(ConfigReceiver.KEY_SENDSPIN_LAST_STATUS, ""),
        )
        assertEquals(SendspinManager.AUTO_DISABLED_STATUS_MESSAGE, SendspinManager.statusSummary(ctx))
        // Must not clobber active AirPlay MediaMonitor state
        assertEquals("AirPlay", MediaMonitor.currentState.source)
        assertTrue(MediaMonitor.currentState.isPlaying)

        // Manual host present -> does NOT auto-disable
        prefs.edit()
            .putBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, true)
            .putString(ConfigReceiver.KEY_SENDSPIN_MANUAL_HOST, "192.168.1.50:8095")
            .putString(ConfigReceiver.KEY_SENDSPIN_LAST_STATUS, "")
            .commit()
        assertFalse(
            SendspinManager.applyAutoDisableForIdle(
                ctx,
                attempts = SendspinManager.MAX_IDLE_AUTO_DISABLE_ATTEMPTS + 2,
            )
        )
        assertTrue(prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, false))

        // Re-enabling / resetting clears status message
        prefs.edit()
            .putString(ConfigReceiver.KEY_SENDSPIN_LAST_STATUS, SendspinManager.AUTO_DISABLED_STATUS_MESSAGE)
            .putBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, false)
            .commit()
        SendspinManager.resetRetryAndClearAutoDisableStatus(ctx)
        assertEquals("", prefs.getString(ConfigReceiver.KEY_SENDSPIN_LAST_STATUS, "non-empty"))
        assertEquals("Disabled", SendspinManager.statusSummary(ctx))
    }
}
