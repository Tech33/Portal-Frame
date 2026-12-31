package com.portalhacks.frame

import android.content.Context
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class QrRemotePayloadAndFallbackTest {

    private lateinit var app: android.app.Application
    private lateinit var prefs: android.content.SharedPreferences

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        prefs = app.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, "family_test")
            .apply()
    }

    @Test
    fun `buildLanAndCloudUrls_rejectNullBlankAndLoopbackHosts`() {
        assertEquals("http://192.168.1.33:8080/", AlbumServer.buildLanRemoteUrl("192.168.1.33", 8080))
        assertNull(AlbumServer.buildLanRemoteUrl(null, 8080))
        assertNull(AlbumServer.buildLanRemoteUrl("", 8080))
        assertNull(AlbumServer.buildLanRemoteUrl("   ", 8080))
        assertNull(AlbumServer.buildLanRemoteUrl("127.0.0.1", 8080))
        assertNull(AlbumServer.buildLanRemoteUrl("127.0.1.1", 8080))
        assertNull(AlbumServer.buildLanRemoteUrl("localhost", 8080))
        assertNull(AlbumServer.buildLanRemoteUrl("LOCALHOST", 8080))
        assertNull(AlbumServer.buildLanRemoteUrl("::1", 8080))

        val expectedVersion = UpdateChecker.currentVersionName(app)
        for (badHost in listOf(null, "", "127.0.0.1", "localhost", "::1")) {
            val cloud = AlbumServer.buildCloudRemoteUrl(app, prefs, localIp = badHost, port = 8080)
            assertTrue("Expected githack URL for host=$badHost", cloud.startsWith("https://raw.githack.com/Tech33/Portal-Frame/main/remote.html?"))
            assertFalse("Unexpected host param for loopback/blank host=$badHost: $cloud", cloud.contains("host="))
            assertTrue("Expected current version in $cloud", cloud.contains("v=$expectedVersion"))
            assertFalse("Stale v=1.6.* found in $cloud", cloud.contains("v=1.6."))
        }

        val cloudWithLan = AlbumServer.buildCloudRemoteUrl(app, prefs, localIp = "192.168.1.33", port = 8080)
        assertTrue(cloudWithLan.contains("host=192.168.1.33:8080"))
        assertTrue(cloudWithLan.contains("v=$expectedVersion"))
        assertFalse(cloudWithLan.contains("v=1.6."))
    }

    @Test
    fun `settingsQrResolution_defaultsToLan_switchesToInternet_andAutoFallsBackWhenOffline`() {
        val (lanDefault, isInternetDefault) = AlbumServer.resolvePrimaryRemoteQrUrl(
            app, prefs, localIp = "192.168.1.33", preferInternet = false, port = 8080,
        )
        assertEquals("http://192.168.1.33:8080/", lanDefault)
        assertFalse(isInternetDefault)

        val expectedCloudWithHost = AlbumServer.buildCloudRemoteUrl(app, prefs, localIp = "192.168.1.33", port = 8080)
        val (toggledInternet, isInternetToggled) = AlbumServer.resolvePrimaryRemoteQrUrl(
            app, prefs, localIp = "192.168.1.33", preferInternet = true, port = 8080,
        )
        assertEquals(expectedCloudWithHost, toggledInternet)
        assertTrue(isInternetToggled)

        for (offlineHost in listOf(null, "", "127.0.0.1", "localhost")) {
            val expectedOfflineCloud = AlbumServer.buildCloudRemoteUrl(app, prefs, localIp = offlineHost, port = 8080)
            val (fallbackUrl, isInternetFallback) = AlbumServer.resolvePrimaryRemoteQrUrl(
                app, prefs, localIp = offlineHost, preferInternet = false, port = 8080,
            )
            assertEquals(expectedOfflineCloud, fallbackUrl)
            assertTrue("Expected auto-Internet mode for host=$offlineHost", isInternetFallback)
        }
    }

    @Test
    fun `slideshowControllerQrOverlay_usesLanWithDualLabels_andFallsBackToCloudWhenOffline`() {
        val root = FrameLayout(app)
        val controller = SlideshowController(app, root, ImageLoader(app))
        val qrScreen = SlideshowController::class.java
            .getDeclaredField("pauseRemoteQrScreen")
            .apply { isAccessible = true }
            .get(controller) as FullscreenQrScreen.Handle

        // LAN IP present -> Option A QR + both labels
        controller.localIpOverrideForTesting = { "192.168.1.33" }
        controller.showRemoteQrDialogForTesting()
        assertEquals("http://192.168.1.33:8080/", controller.lastRemoteQrPayloadForTesting)
        val lanSubtitle = qrScreen.subtitleView.text.toString()
        assertTrue("Subtitle missing Local Wi-Fi label: $lanSubtitle", lanSubtitle.contains("Local Wi-Fi"))
        assertTrue("Subtitle missing Internet / Cloud fallback label: $lanSubtitle", lanSubtitle.contains("Internet / Cloud fallback"))

        // null / loopback IP -> Option B cloud fallback
        for (badHost in listOf(null, "127.0.0.1", "localhost")) {
            controller.localIpOverrideForTesting = { badHost }
            controller.showRemoteQrDialogForTesting()
            val expected = AlbumServer.buildCloudRemoteUrl(app, prefs, localIp = badHost, port = 8080)
            assertEquals("Wrong QR payload for host=$badHost", expected, controller.lastRemoteQrPayloadForTesting)
            assertTrue(qrScreen.subtitleView.text.toString().contains("Cloud Relay"))
        }
    }

    @Test
    fun `photosActivityQr_usesLanWhenPresent_andFallsBackToCloudWhenOffline`() {
        val activity = Robolectric.buildActivity(PhotosActivity::class.java).create().get()

        activity.localIpOverrideForTesting = { "192.168.1.33" }
        activity.startAnnouncementScanForTesting()
        assertEquals("http://192.168.1.33:8080/", activity.lastRemoteQrPayloadForTesting)

        for (badHost in listOf(null, "127.0.0.1", "localhost")) {
            activity.localIpOverrideForTesting = { badHost }
            activity.startAnnouncementScanForTesting()
            val expected = AlbumServer.buildCloudRemoteUrl(app, prefs, localIp = badHost, port = 8080)
            assertEquals("Wrong QR payload for host=$badHost", expected, activity.lastRemoteQrPayloadForTesting)
        }
    }

    @Test
    fun `appSrc_containsNoStaleHardcodedGithackRemoteV16Urls`() {
        val candidates = listOf(
            File("src/com/portalhacks/frame"),
            File("app/src/com/portalhacks/frame"),
        )
        val srcDir = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/com/portalhacks/frame from cwd=${File(".").absolutePath}")

        val staleHits = mutableListOf<String>()
        srcDir.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .forEach { file ->
                file.readLines().forEachIndexed { idx, line ->
                    if (line.contains("raw.githack.com") && line.contains("v=1.6.")) {
                        staleHits.add("${file.path}:${idx + 1}: ${line.trim()}")
                    }
                }
            }

        assertTrue(
            "Found stale hardcoded raw.githack.com v=1.6.* URLs:\n${staleHits.joinToString("\n")}",
            staleHits.isEmpty(),
        )
    }
}
