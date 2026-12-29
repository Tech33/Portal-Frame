package com.portalhacks.frame

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class AirPlayAutoOpenAndDiagLoggerTest {

    private lateinit var app: Application
    private lateinit var tempLogFile: File

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        tempLogFile = File(app.cacheDir, "diag_test_${System.nanoTime()}.jsonl")
        DiagLogger.configureForTest(logFile = tempLogFile, maxBytes = DiagLogger.MAX_LOG_BYTES, enabled = true, uploadUrl = "")
        IdleReclaimCoordinator.resetReclaimState()
        AirPlayManager.resetForTest()
        MediaMonitor.clear()
        ScreenControl.markAwake()
    }

    @After
    fun tearDown() {
        AirPlayManager.resetForTest()
        IdleReclaimCoordinator.resetReclaimState()
        DiagLogger.resetForTest()
        if (tempLogFile.exists()) tempLogFile.delete()
        MediaMonitor.clear()
    }

    @Test
    fun `airPlayStart_opensFullPageCoverArt_whenIdleOnHomeScreen`() {
        AirPlayManager.attachContextForTest(app)
        AirPlayManager.audioModeProviderForTest = { AudioManager.MODE_NORMAL }
        AirPlayManager.foregroundPackageProviderForTest = { IdleReclaimCoordinator.LAUNCHER_PACKAGE }

        AirPlayManager.airPlayListener.onConnectionState(true, "Saurabh's iPhone")
        AirPlayManager.airPlayListener.onPlaybackState(true)

        val started = Shadows.shadowOf(app).nextStartedActivity
        assertNotNull("Expected AirPlay stream start to launch SlideshowComposeActivity", started)
        assertEquals(SlideshowComposeActivity::class.java.name, started.component?.className)
        assertEquals(ConfigReceiver.ACTION_WAKE, started.action)
        assertTrue(started.getBooleanExtra(ConfigReceiver.EXTRA_OPEN_FULL_NOW_PLAYING, false))
        assertTrue(AirPlayManager.autoOpenedForCurrentSession)
    }

    @Test
    fun `incomingOrActiveCall_strictlyBlocksAirPlayAutoOpen`() {
        val callModes = listOf(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
        )
        for (mode in callModes) {
            AirPlayManager.resetForTest()
            AirPlayManager.attachContextForTest(app)
            AirPlayManager.audioModeProviderForTest = { mode }
            AirPlayManager.foregroundPackageProviderForTest = { IdleReclaimCoordinator.LAUNCHER_PACKAGE }

            AirPlayManager.airPlayListener.onConnectionState(true, "iPhone")
            AirPlayManager.airPlayListener.onPlaybackState(true)

            assertNull(
                "Expected no Activity launch during audio mode $mode",
                Shadows.shadowOf(app).nextStartedActivity,
            )
            // Also verify direct launchFullNowPlaying enforces strict call precedence
            assertFalse(
                IdleReclaimCoordinator.launchFullNowPlaying(
                    context = app,
                    source = "AirPlay",
                    audioModeOverride = mode,
                    foregroundPackageOverride = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
                )
            )
        }

        // Call packages in MODE_NORMAL must also block auto-open
        for (pkg in listOf("com.whatsapp", "com.facebook.aloha.calling", "com.facebook.aloha.app.messenger")) {
            AirPlayManager.resetForTest()
            AirPlayManager.attachContextForTest(app)
            AirPlayManager.audioModeProviderForTest = { AudioManager.MODE_NORMAL }
            AirPlayManager.foregroundPackageProviderForTest = { pkg }

            AirPlayManager.airPlayListener.onConnectionState(true, "iPhone")
            AirPlayManager.airPlayListener.onPlaybackState(true)

            assertNull(
                "Expected no Activity launch while call package $pkg is foregrounded",
                Shadows.shadowOf(app).nextStartedActivity,
            )
        }
    }

    @Test
    fun `subsequentMetadataUpdatesInSameSession_doNotReHijackScreen`() {
        AirPlayManager.attachContextForTest(app)
        AirPlayManager.audioModeProviderForTest = { AudioManager.MODE_NORMAL }
        AirPlayManager.foregroundPackageProviderForTest = { "org.chromium.chrome" }

        // First transition idle -> playing launches full-page cover art once
        AirPlayManager.airPlayListener.onConnectionState(true, "iPhone")
        AirPlayManager.airPlayListener.onPlaybackState(true)
        assertNotNull(Shadows.shadowOf(app).nextStartedActivity)

        // User switches back to Chrome; subsequent metadata, artwork, volume, and play ticks must NOT relaunch
        AirPlayManager.airPlayListener.onMetadata("Song 1", "Artist 1", "Album 1", 180_000L, 10_000L)
        AirPlayManager.airPlayListener.onMetadata("Song 2", "Artist 2", "Album 2", 200_000L, 5_000L)
        AirPlayManager.airPlayListener.onArtwork(byteArrayOf(1, 2, 3), "image/jpeg")
        AirPlayManager.airPlayListener.onVolumeChanged(0.5f)
        AirPlayManager.airPlayListener.onPlaybackState(false)
        AirPlayManager.airPlayListener.onPlaybackState(true)
        assertNull(
            "Expected no re-hijack within the same connected AirPlay session",
            Shadows.shadowOf(app).nextStartedActivity,
        )

        // Disconnect resets the session latch so a brand-new stream session opens cleanly
        AirPlayManager.airPlayListener.onConnectionState(false, null)
        assertFalse(AirPlayManager.autoOpenedForCurrentSession)
        AirPlayManager.airPlayListener.onConnectionState(true, "iPhone")
        AirPlayManager.airPlayListener.onPlaybackState(true)
        assertNotNull(
            "Expected a new AirPlay session after disconnect to launch full-page cover art",
            Shadows.shadowOf(app).nextStartedActivity,
        )
    }

    @Test
    fun `diagLogger_rollingFileRespectsSizeCap_andKeepsNewestEntries`() {
        val capBytes = 1_024
        DiagLogger.configureForTest(logFile = tempLogFile, maxBytes = capBytes, enabled = true, uploadUrl = "")

        for (i in 1..40) {
            DiagLogger.appendLineSync("AirPlay", "tick", "seq=$i payload=${"x".repeat(40)}", timestampMs = 1_000L + i)
        }

        assertTrue("Expected log file to exist", tempLogFile.exists())
        assertTrue(
            "Expected log file (${tempLogFile.length()} bytes) to stay <= $capBytes bytes",
            tempLogFile.length() <= capBytes,
        )
        val lines = DiagLogger.readRecentLines(100)
        assertTrue("Expected newest entries retained", lines.isNotEmpty())
        assertTrue("Expected latest entry seq=40 in retained tail", lines.last().contains("seq=40"))
        assertFalse("Expected oldest entry seq=1 evicted", lines.any { it.contains("seq=1 ") })
    }

    @Test
    fun `diagLogger_unreachableUploadUrl_backsOffGracefully_andResetsOnSuccess`() {
        var attempts = 0
        var shouldSucceed = false
        DiagLogger.configureForTest(
            logFile = tempLogFile,
            maxBytes = 4096,
            enabled = true,
            uploadUrl = "https://unreachable.invalid/diag",
            uploader = { _, _ ->
                attempts++
                shouldSucceed
            },
        )

        DiagLogger.appendLineSync("Sendspin", "state_idle", "attempt=1", timestampMs = 10_000L)

        // First upload fails -> enters 60s backoff
        assertFalse(DiagLogger.flushUploadNow(nowMs = 10_000L))
        assertEquals(1, attempts)
        assertEquals(1, DiagLogger.consecutiveFailuresForTest())
        assertEquals(70_000L, DiagLogger.nextUploadAllowedMsForTest())

        // Attempt during backoff window is skipped
        assertFalse(DiagLogger.flushUploadNow(nowMs = 20_000L))
        assertEquals(1, attempts)

        // After backoff expires, next failure doubles backoff to 120s
        assertFalse(DiagLogger.flushUploadNow(nowMs = 70_000L))
        assertEquals(2, attempts)
        assertEquals(2, DiagLogger.consecutiveFailuresForTest())
        assertEquals(190_000L, DiagLogger.nextUploadAllowedMsForTest())

        // Success resets failure counter and backoff
        shouldSucceed = true
        assertTrue(DiagLogger.flushUploadNow(nowMs = 190_000L))
        assertEquals(3, attempts)
        assertEquals(0, DiagLogger.consecutiveFailuresForTest())
        assertEquals(0L, DiagLogger.nextUploadAllowedMsForTest())
    }

    @Test
    fun `configReceiver_validatesHttpsDiagUploadUrl_andTogglesEnabledFlag`() {
        val receiver = ConfigReceiver()
        val prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        // Non-HTTPS URL must be rejected
        receiver.onReceive(app, Intent().putExtra(ConfigReceiver.KEY_DIAG_UPLOAD_URL, "http://insecure.example/diag"))
        assertEquals("", prefs.getString(ConfigReceiver.KEY_DIAG_UPLOAD_URL, ""))

        // HTTPS URL is accepted
        receiver.onReceive(app, Intent().putExtra(ConfigReceiver.KEY_DIAG_UPLOAD_URL, "https://diag.example.com/ingest"))
        assertEquals("https://diag.example.com/ingest", prefs.getString(ConfigReceiver.KEY_DIAG_UPLOAD_URL, ""))

        // Boolean toggle via ConfigReceiver
        receiver.onReceive(app, Intent().putExtra("diag_logging_enabled", true))
        assertTrue(prefs.getBoolean(ConfigReceiver.KEY_DIAG_LOGGING_ENABLED, false))
        receiver.onReceive(app, Intent().putExtra("diag_logging_enabled", false))
        assertFalse(prefs.getBoolean(ConfigReceiver.KEY_DIAG_LOGGING_ENABLED, true))
    }

    @Test
    fun `foregroundAppIdleTimeoutPresets_roundTripFormatAndHandleNever`() {
        val expected = listOf(
            120_000L to "2 min",
            300_000L to "5 min",
            600_000L to "10 min",
            900_000L to "15 min",
            IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS to "Never",
        )
        assertEquals(expected.map { it.first }, IdleReclaimCoordinator.FOREGROUND_APP_IDLE_PRESETS_MS)

        expected.forEachIndexed { index, (ms, label) ->
            assertEquals(label, IdleReclaimCoordinator.formatForegroundAppIdleTimeout(ms))
            assertEquals(index, IdleReclaimCoordinator.foregroundAppIdleTimeoutToStepIndex(ms))
            assertEquals(ms, IdleReclaimCoordinator.stepIndexToForegroundAppIdleTimeout(index))
            assertEquals(ms, IdleReclaimCoordinator.writeForegroundAppIdleTimeoutMs(app, ms))
            assertEquals(ms, IdleReclaimCoordinator.readForegroundAppIdleTimeoutMs(app))
        }

        // Negative values normalize to Never (-1L); unknown positive values normalize to 5 min
        assertEquals(IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS, IdleReclaimCoordinator.normalizeForegroundAppIdleTimeoutMs(-42L))
        assertEquals("Never", IdleReclaimCoordinator.formatForegroundAppIdleTimeout(-42L))
        assertEquals(300_000L, IdleReclaimCoordinator.normalizeForegroundAppIdleTimeoutMs(123_456L))
    }

    @Test
    fun `diagLogger_settingsHelpers_validateUrlReportStatsAndFormatBytes`() {
        DiagLogger.resetForTest()
        DiagLogger.configureForTest(logFile = tempLogFile, maxBytes = 4096, enabled = null, uploadUrl = null)

        // Toggle persistence
        DiagLogger.setEnabled(app, true)
        assertTrue(DiagLogger.isEnabled(app))
        DiagLogger.setEnabled(app, false)
        assertFalse(DiagLogger.isEnabled(app))

        // URL validation rejects cleartext http://, accepts https:// and blank
        assertFalse(DiagLogger.setUploadUrl(app, "http://insecure.example/ingest"))
        assertEquals("", DiagLogger.getUploadUrl(app))
        assertTrue(DiagLogger.setUploadUrl(app, "https://logs.example.com/ingest"))
        assertEquals("https://logs.example.com/ingest", DiagLogger.getUploadUrl(app))
        assertTrue(DiagLogger.setUploadUrl(app, ""))
        assertEquals("", DiagLogger.getUploadUrl(app))

        // Stats and formatting
        DiagLogger.appendLineSync("AirPlay", "playing", "test=1", timestampMs = 1_000L)
        DiagLogger.appendLineSync("AirPlay", "paused", "test=2", timestampMs = 2_000L)
        val stats = DiagLogger.getLogStats(app)
        assertTrue(stats.fileExists)
        assertEquals(2, stats.eventCount)
        assertTrue(stats.sizeBytes > 0L)
        assertEquals("512 B", DiagLogger.formatBytes(512L))
        assertEquals("2.0 KB", DiagLogger.formatBytes(2048L))
        assertEquals("1.50 MB", DiagLogger.formatBytes((1.5 * 1024 * 1024).toLong()))

        // Search registry exposes both new Settings cards
        val diagSearch = SettingsActivity.filterSettings("diagnostic logging")
        assertTrue(diagSearch.any { it.id == "diagnostic_logging" })
        val fgSearch = SettingsActivity.filterSettings("foreground app idle")
        assertTrue(fgSearch.any { it.id == "foreground_app_idle_timeout" })
    }
}
