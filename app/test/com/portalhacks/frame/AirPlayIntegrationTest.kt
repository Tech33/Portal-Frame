package com.portalhacks.frame

import android.content.Context
import android.media.AudioManager
import com.portalhacks.frame.airplay.AirPlayController
import com.portalhacks.frame.airplay.AirPlayListener
import com.portalhacks.frame.airplay.AirPlayService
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
class AirPlayIntegrationTest {

    private class FakeAirPlayController : AirPlayController {
        override var isRunning: Boolean = false
        override var deviceName: String = ""
        override var isConnected: Boolean = false
        override var senderName: String? = null

        val listeners = mutableListOf<AirPlayListener>()
        val commands = mutableListOf<String>()
        val volumes = mutableListOf<Float>()

        override fun startAdvertising(deviceName: String): Boolean {
            this.deviceName = deviceName
            this.isRunning = true
            return true
        }

        override fun stopAdvertising() {
            isRunning = false
            isConnected = false
            senderName = null
        }

        override fun registerListener(listener: AirPlayListener) {
            if (!listeners.contains(listener)) listeners.add(listener)
        }

        override fun unregisterListener(listener: AirPlayListener) {
            listeners.remove(listener)
        }

        override fun sendCommand(command: String) {
            commands.add(command)
        }

        override fun setVolume(volume01: Float) {
            volumes.add(volume01)
        }
    }

    private lateinit var fakeController: FakeAirPlayController

    @Before
    fun setUp() {
        MediaMonitor.resetForTest()
        AirPlayManager.resetForTest()
        fakeController = FakeAirPlayController()
    }

    @After
    fun tearDown() {
        AirPlayManager.resetForTest()
        MediaMonitor.resetForTest()
    }

    @Test
    fun mediaMonitor_routesAirPlayActionsAndBidirectionalVolume() {
        AirPlayManager.attachController(fakeController)
        MediaMonitor.update(
            isPlaying = true,
            title = "Midnight City",
            artist = "M83",
            source = "AirPlay",
            volume = 40,
        )

        MediaMonitor.playPause()
        MediaMonitor.next()
        MediaMonitor.prev()
        MediaMonitor.setVolume(75)

        assertEquals(
            listOf(
                AirPlayService.CMD_PLAY_PAUSE,
                AirPlayService.CMD_NEXT,
                AirPlayService.CMD_PREV,
            ),
            fakeController.commands,
        )
        assertEquals(1, fakeController.volumes.size)
        assertEquals(0.75f, fakeController.volumes.first(), 0.001f)
        assertEquals(75, MediaMonitor.currentState.volume)
    }

    @Test
    fun mediaMonitor_doesNotInvokeAirPlayVolumeCallbackForSonosOrSendspin() {
        AirPlayManager.attachController(fakeController)

        MediaMonitor.update(isPlaying = true, title = "Sonos Track", artist = "Artist", source = "Sonos")
        MediaMonitor.setVolume(55)
        assertTrue(fakeController.volumes.isEmpty())

        MediaMonitor.update(isPlaying = true, title = "Sendspin Track", artist = "Artist", source = "Sendspin")
        MediaMonitor.setVolume(65)
        assertTrue(fakeController.volumes.isEmpty())
    }

    @Test
    fun airPlayManager_disconnectClearsOnlyWhenAirPlayActive() {
        AirPlayManager.attachController(fakeController)

        // 1. Connect and play via AirPlay -> disconnect clears MediaMonitor
        AirPlayManager.airPlayListener.onConnectionState(true, "Saurabh's iPhone")
        AirPlayManager.airPlayListener.onMetadata("Teardrop", "Massive Attack", "Mezzanine", 329_000L, 12_000L)
        AirPlayManager.airPlayListener.onPlaybackState(true)
        assertEquals("AirPlay", MediaMonitor.currentState.source)
        assertEquals("Teardrop", MediaMonitor.currentState.title)
        assertEquals("Massive Attack", MediaMonitor.currentState.artist)

        AirPlayManager.airPlayListener.onConnectionState(false, null)
        assertEquals("", MediaMonitor.currentState.title)
        assertEquals("", MediaMonitor.currentState.source)

        // 2. Sonos is active -> AirPlay disconnect must NOT clobber Sonos
        MediaMonitor.update(isPlaying = true, title = "Sonos Song", artist = "Sonos Artist", source = "Sonos")
        AirPlayManager.airPlayListener.onConnectionState(false, null)
        assertEquals("Sonos", MediaMonitor.currentState.source)
        assertEquals("Sonos Song", MediaMonitor.currentState.title)

        // 3. Sendspin is active -> AirPlay disconnect must NOT clobber Sendspin
        MediaMonitor.update(isPlaying = true, title = "MA Track", artist = "MA Artist", source = "Sendspin")
        AirPlayManager.airPlayListener.onConnectionState(false, null)
        assertEquals("Sendspin", MediaMonitor.currentState.source)
        assertEquals("MA Track", MediaMonitor.currentState.title)
    }

    @Test
    fun airPlayManager_volumeChangedUpdatesMediaMonitorState() {
        AirPlayManager.attachController(fakeController)
        AirPlayManager.airPlayListener.onConnectionState(true, "iPad")
        AirPlayManager.airPlayListener.onMetadata("Intro", "The xx", "xx", 127_000L, 0L)
        AirPlayManager.airPlayListener.onVolumeChanged(0.42f)

        assertEquals("AirPlay", MediaMonitor.currentState.source)
        assertEquals(42, MediaMonitor.currentState.volume)
    }

    @Test
    fun configReceiver_airPlayNameFallsBackToDeviceDisplayName() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().remove(ConfigReceiver.KEY_AIRPLAY_NAME).commit()

        assertEquals(ConfigReceiver.getDeviceDisplayName(ctx), ConfigReceiver.getAirPlayDeviceName(ctx))

        prefs.edit().putString(ConfigReceiver.KEY_AIRPLAY_NAME, "Kitchen AirPlay").commit()
        assertEquals("Kitchen AirPlay", ConfigReceiver.getAirPlayDeviceName(ctx))
    }

    @Test
    fun notificationListener_ignoresExternalAirPlayOnlyWhenBuiltInActive() {
        assertTrue(
            PortalMediaNotificationListener.shouldIgnoreExternalAirPlayNotification(
                pkgName = "com.waxrain.airplaydmr3",
                builtInAirPlayEnabled = true,
                builtInAirPlayActive = true,
            )
        )
        assertFalse(
            PortalMediaNotificationListener.shouldIgnoreExternalAirPlayNotification(
                pkgName = "com.waxrain.airplaydmr3",
                builtInAirPlayEnabled = false,
                builtInAirPlayActive = true,
            )
        )
        assertFalse(
            PortalMediaNotificationListener.shouldIgnoreExternalAirPlayNotification(
                pkgName = "com.spotify.music",
                builtInAirPlayEnabled = true,
                builtInAirPlayActive = true,
            )
        )
    }

    @Test
    fun airPlayService_detectsVoiceCallAudioModes() {
        assertTrue(AirPlayService.isVoiceCallAudioMode(AudioManager.MODE_IN_CALL))
        assertTrue(AirPlayService.isVoiceCallAudioMode(AudioManager.MODE_IN_COMMUNICATION))
        assertTrue(AirPlayService.isVoiceCallAudioMode(AudioManager.MODE_RINGTONE))
        assertFalse(AirPlayService.isVoiceCallAudioMode(AudioManager.MODE_NORMAL))
    }

    @Test
    fun airPlayService_mapsRemoteCommandsToDacpPaths() {
        assertEquals("playpause", AirPlayService.mapCommandToDacpPath(AirPlayService.CMD_PLAY_PAUSE))
        assertEquals("nextitem", AirPlayService.mapCommandToDacpPath(AirPlayService.CMD_NEXT))
        assertEquals("previtem", AirPlayService.mapCommandToDacpPath(AirPlayService.CMD_PREV))
        assertEquals("play", AirPlayService.mapCommandToDacpPath("play"))
        assertEquals("pause", AirPlayService.mapCommandToDacpPath("pause"))
        assertEquals(null, AirPlayService.mapCommandToDacpPath("unknown_cmd"))
    }

    @Test
    fun airPlayManager_artworkAndAudioCallbacksSafe() {
        AirPlayManager.attachController(fakeController)
        AirPlayManager.airPlayListener.onConnectionState(true, "MacBook Pro")
        AirPlayManager.airPlayListener.onMetadata("Song", "Artist", "Album", 180_000L, 15_000L)
        AirPlayManager.airPlayListener.onAudioFrame(ByteArray(352 * 4), AirPlayService.CT_PCM)
        AirPlayManager.airPlayListener.onAudioFlush()
        AirPlayManager.airPlayListener.onArtwork(byteArrayOf(0x01, 0x02), "image/jpeg")

        assertEquals("AirPlay", MediaMonitor.currentState.source)
        assertEquals("Song", MediaMonitor.currentState.title)
        assertEquals(180_000L, MediaMonitor.currentState.durationMs)
        assertEquals(15_000L, MediaMonitor.currentState.positionMs)
    }

    @Test
    fun coverFlowQueueCoordinator_transitionsSonosAirPlaySonosCleanly() {
        val coordinator = CoverFlowQueueCoordinator()

        val sonosState = MediaMonitor.State(
            isPlaying = true,
            title = "Track 1",
            artist = "Artist 1",
            source = "Sonos",
            subLabel = "Living Room",
            trackUri = "x-rincon-queue:RINCON_1#0",
        )
        val firstDirective = coordinator.evaluate(sonosState, isSonosSource = true, hasSonosSpeakers = true)
        assertTrue(firstDirective is CoverFlowQueueCoordinator.FetchDirective.FetchQueue)

        val airPlayState = MediaMonitor.State(
            isPlaying = true,
            title = "AirPlay Track",
            artist = "Apple Sender",
            source = "AirPlay",
            subLabel = "AirPlay • iPhone",
        )
        val airPlayDirective = coordinator.evaluate(airPlayState, isSonosSource = false, hasSonosSpeakers = true)
        assertTrue(airPlayDirective is CoverFlowQueueCoordinator.FetchDirective.ClearRightWings)

        val resumedSonosDirective = coordinator.evaluate(sonosState, isSonosSource = true, hasSonosSpeakers = true)
        assertTrue(resumedSonosDirective is CoverFlowQueueCoordinator.FetchDirective.FetchQueue)
        val firstEpoch = (firstDirective as CoverFlowQueueCoordinator.FetchDirective.FetchQueue).epoch
        val resumedEpoch = (resumedSonosDirective as CoverFlowQueueCoordinator.FetchDirective.FetchQueue).epoch
        assertTrue(resumedEpoch > firstEpoch)
    }

    @Test
    fun airPlayNative_enablesNoholdAndSuppressesStaleEvictionDisconnect() {
        val jniFile = sequenceOf(
            java.io.File("airplay/src/main/cpp/airplay_jni.cpp"),
            java.io.File("../airplay/src/main/cpp/airplay_jni.cpp"),
        ).firstOrNull { it.isFile }
        assertTrue("Expected airplay_jni.cpp to be present for regression check", jniFile != null)
        val source = jniFile!!.readText()

        // Regression: raop_init2(..., 0, ...) caused HTTP 409 permanent lockout when an iPhone
        // reconnected over a half-open socket after a dropped session.
        assertTrue(
            "Expected raop_init2 to enable nohold (1) so stale sockets can be evicted",
            source.contains("""raop_init2(raop, 1, ctx->deviceIdHex.c_str(), "")"""),
        )
        assertFalse(
            "raop_init2 must not disable nohold (0)",
            source.contains("""raop_init2(raop, 0, ctx->deviceIdHex.c_str(), "")"""),
        )
        // Regression: delayed conn_destroy for the evicted socket must not clobber the new client.
        assertTrue(source.contains("type == RESET_TYPE_NOHOLD"))
        assertTrue(source.contains("suppressNextConnDestroy.fetch_add(1)"))
        assertTrue(source.contains("suppressNextConnDestroy.compare_exchange_weak"))
        assertTrue(source.contains("suppressNextConnDestroy.store(0)"))
    }

    @Test
    fun airPlayManager_noholdHandoffReplacesSenderWithoutClobberingPlayback() {
        AirPlayManager.attachController(fakeController)

        // Initial session from iPhone A
        AirPlayManager.airPlayListener.onConnectionState(true, "Saurabh's iPhone 14 Pro")
        AirPlayManager.airPlayListener.onMetadata("Old Track", "Old Artist", "Old Album", 180_000L, 45_000L)
        AirPlayManager.airPlayListener.onPlaybackState(true)
        assertTrue(AirPlayManager.isConnected)
        assertEquals("Saurabh's iPhone 14 Pro", AirPlayManager.currentSenderName)

        // Direct handoff / reconnect via nohold (no intervening onConnectionState(false))
        AirPlayManager.airPlayListener.onConnectionState(true, "Saurabh's iPad")
        AirPlayManager.airPlayListener.onMetadata("New Track", "New Artist", "New Album", 210_000L, 5_000L)
        AirPlayManager.airPlayListener.onPlaybackState(true)

        assertTrue(AirPlayManager.isConnected)
        assertTrue(AirPlayManager.isPlaying)
        assertEquals("Saurabh's iPad", AirPlayManager.currentSenderName)
        assertEquals("New Track", MediaMonitor.currentState.title)
        assertEquals("AirPlay", MediaMonitor.currentState.source)

        // Clean disconnect afterwards still clears AirPlay state
        AirPlayManager.airPlayListener.onConnectionState(false, null)
        assertFalse(AirPlayManager.isConnected)
        assertFalse(AirPlayManager.isPlaying)
        assertEquals("", MediaMonitor.currentState.source)
    }

    @Test
    fun restartAirPlay_coalescesConcurrentRequestsAndEnforcesCooldown() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, true).commit()

        var fakeNowMs = 10_000L
        var teardownCount = 0
        var startCount = 0
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val completed = mutableListOf<AirPlayManager.RestartResult>()

        AirPlayManager.clockMsProviderForTest = { fakeNowMs }
        AirPlayManager.restartSchedulerForTest = { task, delayMs ->
            if (delayMs == 0L) task.run() else scheduled.add(delayMs to task)
        }
        AirPlayManager.restartTeardownHookForTest = { teardownCount++ }
        AirPlayManager.restartStartHookForTest = { startCount++ }

        val first = AirPlayManager.restartAirPlay(app, reason = "test_first") { completed.add(it) }
        assertEquals(AirPlayManager.RestartResult.STARTED, first)
        assertTrue(AirPlayManager.isRestarting)
        assertEquals(1, teardownCount)
        assertEquals(0, startCount)
        assertEquals(1, scheduled.size)
        assertEquals(AirPlayManager.RESTART_SETTLE_DELAY_MS, scheduled.first().first)

        // Concurrent tap while in-flight is coalesced without running another teardown.
        val second = AirPlayManager.restartAirPlay(app, reason = "test_concurrent") { completed.add(it) }
        assertEquals(AirPlayManager.RestartResult.COALESCED_IN_FLIGHT, second)
        assertEquals(1, teardownCount)
        assertEquals(0, startCount)
        assertEquals(listOf(AirPlayManager.RestartResult.COALESCED_IN_FLIGHT), completed)

        // Run delayed re-init.
        scheduled.removeAt(0).second.run()
        assertFalse(AirPlayManager.isRestarting)
        assertEquals(1, startCount)
        assertEquals(
            listOf(AirPlayManager.RestartResult.COALESCED_IN_FLIGHT, AirPlayManager.RestartResult.STARTED),
            completed,
        )

        // Immediate retry inside cooldown is rejected.
        fakeNowMs += 500L
        val duringCooldown = AirPlayManager.restartAirPlay(app, reason = "test_cooldown") { completed.add(it) }
        assertEquals(AirPlayManager.RestartResult.COOLDOWN, duringCooldown)
        assertEquals(1, teardownCount)

        // Once cooldown elapses, a new restart proceeds cleanly.
        fakeNowMs += AirPlayManager.RESTART_COOLDOWN_MS
        val afterCooldown = AirPlayManager.restartAirPlay(app, reason = "test_after_cooldown") { completed.add(it) }
        assertEquals(AirPlayManager.RestartResult.STARTED, afterCooldown)
        assertEquals(2, teardownCount)
        scheduled.removeAt(0).second.run()
        assertEquals(2, startCount)
    }

    @Test
    fun restartAirPlay_disabledStopsWithoutReinit_andExternalStopCancelsPendingReinit() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, false).commit()

        var startCount = 0
        val scheduled = mutableListOf<Runnable>()
        AirPlayManager.restartSchedulerForTest = { task, delayMs ->
            if (delayMs == 0L) task.run() else scheduled.add(task)
        }
        AirPlayManager.restartTeardownHookForTest = {}
        AirPlayManager.restartStartHookForTest = { startCount++ }

        val disabledResult = AirPlayManager.restartAirPlay(app, reason = "test_disabled")
        assertEquals(AirPlayManager.RestartResult.DISABLED, disabledResult)
        assertEquals(0, startCount)
        assertTrue(scheduled.isEmpty())

        // Re-enable, start a restart, then explicitly stop() before re-init fires.
        prefs.edit().putBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, true).commit()
        val started = AirPlayManager.restartAirPlay(app, reason = "test_cancel")
        assertEquals(AirPlayManager.RestartResult.STARTED, started)
        assertEquals(1, scheduled.size)

        AirPlayManager.stop(app)
        assertFalse(AirPlayManager.isRestarting)
        scheduled.removeAt(0).run()
        assertEquals("Pending re-init must not resurrect AirPlay after explicit stop()", 0, startCount)
    }

    @Test
    fun restartAirPlay_preservesActiveCallPrecedence() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, true).commit()

        var teardownCount = 0
        var startCount = 0
        AirPlayManager.audioModeProviderForTest = { AudioManager.MODE_IN_CALL }
        AirPlayManager.restartSchedulerForTest = { task, _ -> task.run() }
        AirPlayManager.restartTeardownHookForTest = { teardownCount++ }
        AirPlayManager.restartStartHookForTest = { startCount++ }

        val result = AirPlayManager.restartAirPlay(app, reason = "test_in_call")
        assertEquals(AirPlayManager.RestartResult.STARTED, result)
        assertEquals(1, teardownCount)
        assertEquals(1, startCount)
        assertFalse(AirPlayManager.isRestarting)
        assertEquals(null, org.robolectric.Shadows.shadowOf(app).nextStartedActivity)
    }
}
