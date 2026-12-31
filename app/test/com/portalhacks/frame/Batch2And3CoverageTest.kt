package com.portalhacks.frame

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Batch 2 & 3: Focused Robolectric + seam tests for ConfigReceiver, ScreenControl,
 * AirPlayManager, AlbumServer, UpdateInstaller, AutoUpdateWorker, CompanionAppInstaller, and MqttManager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class Batch2And3CoverageTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        AirPlayManager.resetForTest()
        MediaMonitor.clear()
        ScreenControl.markAwake()
        UpdateInstaller.connectionFactoryForTest = null
        PortalAccessibilityService.instance = null
    }

    @After
    fun tearDown() {
        AirPlayManager.resetForTest()
        MediaMonitor.clear()
        ScreenControl.markAwake()
        UpdateInstaller.connectionFactoryForTest = null
        PortalAccessibilityService.instance = null
        File(ctx.cacheDir, "frame-update-9.9.9.apk").delete()
        ctx.externalCacheDir?.let { File(it, "frame-update-9.9.9.apk").delete() }
    }

    // -----------------------------------------------------------------------
    // Batch 2: ConfigReceiver additional extras & broadcasts
    // -----------------------------------------------------------------------

    @Test
    fun configReceiverHandlesChimeChannelNicknameTimeoutsTransitionAndHosts() {
        val receiver = ConfigReceiver()
        var transitionReceived: String? = null
        val trListener = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                transitionReceived = intent?.getStringExtra(ConfigReceiver.KEY_TRANSITION)
            }
        }
        ctx.registerReceiver(trListener, IntentFilter(ConfigReceiver.ACTION_SET_TRANSITION))

        try {
            receiver.onReceive(
                ctx,
                Intent(ctx, ConfigReceiver::class.java).apply {
                    putExtra(ConfigReceiver.KEY_CHIME_START_MIN, 480)
                    putExtra(ConfigReceiver.KEY_CHIME_END_MIN, -5) // negative ignored
                    putExtra("family", "  Living Room  ")
                    putExtra("nickname", "  Grandma Portal  ")
                    putExtra(ConfigReceiver.KEY_PRESENCE_TIMEOUT_MIN, 15)
                    putExtra(ConfigReceiver.KEY_FOREGROUND_APP_IDLE_TIMEOUT_MS, 120_000L)
                    putExtra("transition", "  SLIDE  ")
                    putExtra("ma_url", "  http://ha.local:8095  ")
                    putExtra("sendspin_server_host", "  192.168.1.50  ")
                    putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, "red")
                    putExtra("delay", 12_000L)
                    putExtra("restart_airplay", true)
                }
            )
            shadowOf(android.os.Looper.getMainLooper()).idle()

            val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            assertEquals(480, prefs.getInt(ConfigReceiver.KEY_CHIME_START_MIN, -1))
            assertEquals(-1, prefs.getInt(ConfigReceiver.KEY_CHIME_END_MIN, -1))
            assertEquals("living_room", prefs.getString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, null))
            assertEquals("Grandma Portal", prefs.getString(ConfigReceiver.KEY_CUSTOM_NICKNAME, null))
            assertEquals(15, prefs.getInt(ConfigReceiver.KEY_PRESENCE_TIMEOUT_MIN, -1))
            assertEquals(120_000L, prefs.getLong(ConfigReceiver.KEY_FOREGROUND_APP_IDLE_TIMEOUT_MS, -1L))
            assertEquals("slide", prefs.getString(ConfigReceiver.KEY_TRANSITION, null))
            assertEquals("slide", transitionReceived)
            assertEquals("http://ha.local:8095", prefs.getString(ConfigReceiver.KEY_MA_URL, null))
            assertEquals("192.168.1.50", prefs.getString(ConfigReceiver.KEY_SENDSPIN_MANUAL_HOST, null))
            assertEquals("192.168.1.50", prefs.getString(ConfigReceiver.KEY_SENDSPIN_HOST, null))
            assertEquals("red", prefs.getString(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, null))
            assertFalse(prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE_AUTO, true))
            assertEquals(12_000L, prefs.getLong(ConfigReceiver.KEY_DELAY_MS, -1L))

            // Unknown palette is ignored; "default" resets manual default palette
            receiver.onReceive(ctx, Intent(ctx, ConfigReceiver::class.java).apply {
                putExtra(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, "neon")
                putExtra("delay", 15_000) // Int overload
            })
            assertEquals("red", prefs.getString(ConfigReceiver.KEY_NIGHT_CLOCK_PALETTE, null))
            assertEquals(15_000L, prefs.getLong(ConfigReceiver.KEY_DELAY_MS, -1L))
        } finally {
            ctx.unregisterReceiver(trListener)
        }
    }

    // -----------------------------------------------------------------------
    // Batch 2: ScreenControl accessibility & notification listener detection
    // -----------------------------------------------------------------------

    @Test
    fun screenControlDetectsAccessibilityAndNotificationListenerEntries() {
        val fullAcc = "${ctx.packageName}/${PortalAccessibilityService::class.java.name}"
        val shortAcc = "${ctx.packageName}/.PortalAccessibilityService"

        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, null)
        assertFalse(ScreenControl.isAccessibilityEnabled(ctx))

        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "com.other/.Svc:$fullAcc")
        assertTrue(ScreenControl.isAccessibilityEnabled(ctx))

        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, shortAcc)
        assertTrue(ScreenControl.isAccessibilityEnabled(ctx))

        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "com.other/.Svc")
        assertFalse(ScreenControl.isAccessibilityEnabled(ctx))

        Settings.Secure.putString(ctx.contentResolver, "enabled_notification_listeners", null)
        assertFalse(ScreenControl.isNotificationListenerEnabled(ctx))

        Settings.Secure.putString(
            ctx.contentResolver,
            "enabled_notification_listeners",
            "${ctx.packageName}/.PortalMediaNotificationListener",
        )
        assertTrue(ScreenControl.isNotificationListenerEnabled(ctx))
    }

    // -----------------------------------------------------------------------
    // Batch 2: AirPlayManager pure decision helpers & callbacks
    // -----------------------------------------------------------------------

    @Test
    fun airPlayManagerAutoOpenPublishGuardsAndMediaCallbacks() {
        assertTrue(AirPlayManager.shouldAutoOpenCoverArt(wasPlaying = false, isPlaying = true, alreadyOpenedInSession = false, isCallActive = false))
        assertFalse(AirPlayManager.shouldAutoOpenCoverArt(wasPlaying = true, isPlaying = true, alreadyOpenedInSession = false, isCallActive = false))
        assertFalse(AirPlayManager.shouldAutoOpenCoverArt(wasPlaying = false, isPlaying = false, alreadyOpenedInSession = false, isCallActive = false))
        assertFalse(AirPlayManager.shouldAutoOpenCoverArt(wasPlaying = false, isPlaying = true, alreadyOpenedInSession = true, isCallActive = false))
        assertFalse(AirPlayManager.shouldAutoOpenCoverArt(wasPlaying = false, isPlaying = true, alreadyOpenedInSession = false, isCallActive = true))

        assertTrue(AirPlayManager.shouldPublishToMediaMonitor(airPlayIsPlaying = true, sendspinIsActivelyPlaying = true, currentMediaOrigin = MediaMonitor.PlaybackOrigin.SENDSPIN))
        assertFalse(AirPlayManager.shouldPublishToMediaMonitor(airPlayIsPlaying = false, sendspinIsActivelyPlaying = true, currentMediaOrigin = MediaMonitor.PlaybackOrigin.SENDSPIN))
        assertTrue(AirPlayManager.shouldPublishToMediaMonitor(airPlayIsPlaying = false, sendspinIsActivelyPlaying = true, currentMediaOrigin = MediaMonitor.PlaybackOrigin.AIRPLAY))
        assertTrue(AirPlayManager.shouldPublishToMediaMonitor(airPlayIsPlaying = false, sendspinIsActivelyPlaying = false, currentMediaOrigin = MediaMonitor.PlaybackOrigin.SENDSPIN))

        // maybeLaunchFullScreenCoverArt without context returns false
        assertFalse(AirPlayManager.maybeLaunchFullScreenCoverArt(null))

        // Callback registration/unregistration + volume clamping
        AirPlayManager.registerMediaCallbacks()
        assertNotNull(MediaMonitor.airPlayActionCallback)
        assertNotNull(MediaMonitor.airPlayVolumeCallback)
        MediaMonitor.airPlayVolumeCallback?.invoke(1.5f)
        assertEquals(100, AirPlayManager.currentVolumePercent)
        MediaMonitor.airPlayVolumeCallback?.invoke(-0.2f)
        assertEquals(0, AirPlayManager.currentVolumePercent)
        AirPlayManager.unregisterMediaCallbacks()
        assertNull(MediaMonitor.airPlayActionCallback)
        assertNull(MediaMonitor.airPlayVolumeCallback)

        // clearAirPlayMediaIfActive only clears when AirPlay is active
        MediaMonitor.update(isPlaying = true, title = "Song", artist = "Artist", source = "Sonos")
        AirPlayManager.clearAirPlayMediaIfActive()
        assertEquals("Song", MediaMonitor.currentState.title)

        MediaMonitor.update(isPlaying = true, title = "Cast", artist = "iPhone", source = "AirPlay")
        AirPlayManager.clearAirPlayMediaIfActive()
        assertEquals("", MediaMonitor.currentState.title)
    }

    // -----------------------------------------------------------------------
    // Batch 2: AlbumServer cloud URL builder with blank/custom channels
    // -----------------------------------------------------------------------

    @Test
    fun albumServerBuildCloudRemoteUrlUsesCustomChannelAndRejectsLoopbackHost() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, "  my_family  ").commit()

        val loopbackUrl = AlbumServer.buildCloudRemoteUrl(ctx, prefs, localIp = "localhost", port = 8080)
        assertTrue(loopbackUrl.contains("channel=my_family"))
        assertFalse(loopbackUrl.contains("&host="))
        assertTrue(loopbackUrl.contains("&v="))

        val lanUrl = AlbumServer.buildCloudRemoteUrl(ctx, prefs, localIp = "192.168.1.99", port = 8181)
        assertTrue(lanUrl.contains("&host=192.168.1.99:8181"))
    }

    // -----------------------------------------------------------------------
    // Batch 3: UpdateInstaller download, cache, SHA-256, non-HTTPS, HTTP errors
    // -----------------------------------------------------------------------

    @Test
    fun updateInstallerSha256CacheValidationAndDownloadPaths() {
        val payload = "fake-apk-bytes-1234567890".toByteArray()
        val expectedSha = UpdateInstaller.sha256Hex(payload)
        assertEquals(64, expectedSha.length)

        val validManifest = UpdateChecker.UpdateManifest(
            versionName = "9.9.9",
            versionCode = 999L,
            apkUrl = "https://github.com/Tech33/Portal-Frame/releases/download/v9.9.9/Frame.apk",
            releaseNotes = "notes",
            sha256 = expectedSha,
        )

        // 1. Non-HTTPS URL rejected
        val httpResult = UpdateInstaller.download(ctx, validManifest.copy(apkUrl = "http://insecure.test/a.apk"))
        assertTrue(httpResult is UpdateInstaller.Result.Error)
        assertTrue((httpResult as UpdateInstaller.Result.Error).message.contains("HTTPS", ignoreCase = true))

        // 2. HTTP 404 returns Error
        UpdateInstaller.connectionFactoryForTest = { FakeHttpConnection(it, code = 404, bytes = ByteArray(0)) }
        val r404 = UpdateInstaller.download(ctx, validManifest)
        assertTrue(r404 is UpdateInstaller.Result.Error)
        assertTrue((r404 as UpdateInstaller.Result.Error).message.contains("404"))

        // 3. HTTP 200 with SHA-256 mismatch deletes file and returns Error
        UpdateInstaller.connectionFactoryForTest = { FakeHttpConnection(it, code = 200, bytes = "corrupt".toByteArray()) }
        val rBadSha = UpdateInstaller.download(ctx, validManifest)
        assertTrue(rBadSha is UpdateInstaller.Result.Error)
        assertTrue((rBadSha as UpdateInstaller.Result.Error).message.contains("integrity", ignoreCase = true))
        assertFalse(UpdateInstaller.getApkFile(ctx, validManifest).exists())

        // 4. Network exception cleans up and returns Error
        UpdateInstaller.connectionFactoryForTest = { FakeHttpConnection(it, throwOnConnect = IOException("boom")) }
        val rEx = UpdateInstaller.download(ctx, validManifest)
        assertTrue(rEx is UpdateInstaller.Result.Error)

        // 5. HTTP 200 with matching SHA-256 succeeds and caches
        UpdateInstaller.connectionFactoryForTest = { FakeHttpConnection(it, code = 200, bytes = payload) }
        var lastPct = -1
        val rOk = UpdateInstaller.download(ctx, validManifest) { pct, _, _ -> lastPct = pct }
        assertTrue(rOk is UpdateInstaller.Result.Ready)
        assertEquals(100, lastPct)
        assertNotNull(UpdateInstaller.isCachedAndValid(ctx, validManifest))

        // 6. Second call hits valid cache without touching HTTP seam
        UpdateInstaller.connectionFactoryForTest = { throw AssertionError("Should hit cache") }
        val rCached = UpdateInstaller.download(ctx, validManifest)
        assertTrue(rCached is UpdateInstaller.Result.Ready)

        // 7. Mismatched SHA-256 on cached file invalidates & deletes it
        val wrongShaManifest = validManifest.copy(sha256 = "0".repeat(64))
        assertNull(UpdateInstaller.isCachedAndValid(ctx, wrongShaManifest))
        assertFalse(UpdateInstaller.getApkFile(ctx, validManifest).exists())

        // 8. promptInstall on non-existent file returns false
        assertFalse(UpdateInstaller.promptInstall(ctx, File(ctx.cacheDir, "does-not-exist.apk")))
    }

    // -----------------------------------------------------------------------
    // Batch 3: CompanionAppInstaller & MqttManager pure helpers
    // -----------------------------------------------------------------------

    @Test
    fun companionAppInstallerReportsUninstalledAndMqttResolvesTopicPrefix() {
        assertFalse(CompanionAppInstaller.isSpotifyInstalled(ctx))
        assertNull(CompanionAppInstaller.getInstalledSpotifyPackage(ctx))
        assertFalse(CompanionAppInstaller.isSonosInstalled(ctx))
        assertNull(CompanionAppInstaller.getInstalledSonosPackage(ctx))
        assertFalse(CompanionAppInstaller.launchSpotify(ctx))

        assertEquals("portal_abc123", MqttManager.resolveTopicPrefix("", "ABC123"))
        assertEquals("portal_abc123", MqttManager.resolveTopicPrefix("portal", "abc-123").replace("-", ""))
        assertEquals("portal_a1b2", MqttManager.resolveTopicPrefix(null, "A1:B2!"))
        assertEquals("portal", MqttManager.resolveTopicPrefix("", "   "))
        assertEquals("home/livingroom", MqttManager.resolveTopicPrefix(" /home/livingroom/ ", "abc"))

        val discovery = MqttManager.buildDisplayModeDiscoveryPayload("portal_x", "dev1")
        assertEquals("Display Mode", discovery.getString("name"))
        assertEquals("dev1_display_mode", discovery.getString("unique_id"))
        assertEquals("portal_x/display_mode/state", discovery.getString("state_topic"))
        assertEquals("portal_x/display_mode/set", discovery.getString("command_topic"))
        assertEquals(4, discovery.getJSONArray("options").length())
    }

    private class FakeHttpConnection(
        url: URL,
        private val code: Int = 200,
        private val bytes: ByteArray = ByteArray(0),
        private val throwOnConnect: IOException? = null,
    ) : HttpURLConnection(url) {
        override fun connect() {
            throwOnConnect?.let { throw it }
        }
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int {
            throwOnConnect?.let { throw it }
            return code
        }
        override fun getContentLength(): Int = bytes.size
        override fun getContentLengthLong(): Long = bytes.size.toLong()
        override fun getInputStream(): InputStream {
            throwOnConnect?.let { throw it }
            return ByteArrayInputStream(bytes)
        }
    }
}
