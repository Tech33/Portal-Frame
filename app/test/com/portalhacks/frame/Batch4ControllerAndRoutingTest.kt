package com.portalhacks.frame

import android.app.Application
import android.content.Context
import org.json.JSONObject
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
import org.robolectric.annotation.Config
import java.io.File

/**
 * Batch 4: Focused unit & Robolectric tests for SlideshowController timer/sync helpers,
 * SonosMonitor UPnP/DIDL/group/transport helpers, and AlbumServer routing/parsing/redaction helpers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class Batch4ControllerAndRoutingTest {

    private lateinit var ctx: Context
    private lateinit var crashFile: File

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        crashFile = File(ctx.filesDir, "last_crash.txt")
        crashFile.delete()
    }

    @After
    fun tearDown() {
        crashFile.delete()
    }

    // -----------------------------------------------------------------------
    // SlideshowController: timer gating & wall-clock sync math
    // -----------------------------------------------------------------------

    @Test
    fun slideshowControllerSyncedIndexAndNextDelayClampSafely() {
        // Empty item count returns 0
        assertEquals(0, SlideshowController.computeSyncedSlideSlotIndex(nowMs = 15_000L, intervalMs = 10_000L, itemCount = 0))
        // Negative nowMs clamped to 0, interval clamped to >= 1000ms
        assertEquals(0, SlideshowController.computeSyncedSlideSlotIndex(nowMs = -5_000L, intervalMs = 100L, itemCount = 5))
        assertEquals(3, SlideshowController.computeSyncedSlideSlotIndex(nowMs = 3_500L, intervalMs = 100L, itemCount = 5))
        assertEquals(1, SlideshowController.computeSyncedSlideSlotIndex(nowMs = 6_000L, intervalMs = 1_000L, itemCount = 5))

        // Next delay enforces minimum 250ms floor and wraps cleanly at boundary
        assertEquals(10_000L, SlideshowController.computeSyncedNextDelayMs(nowMs = 0L, intervalMs = 10_000L))
        assertEquals(2_500L, SlideshowController.computeSyncedNextDelayMs(nowMs = 7_500L, intervalMs = 10_000L))
        assertEquals(250L, SlideshowController.computeSyncedNextDelayMs(nowMs = 9_950L, intervalMs = 10_000L))
        assertEquals(1_000L, SlideshowController.computeSyncedNextDelayMs(nowMs = -100L, intervalMs = 200L))
    }

    @Test
    fun slideshowControllerShouldScheduleAutoAdvanceGatesAllPauseModes() {
        assertTrue(
            SlideshowController.shouldScheduleAutoAdvance(
                paused = false,
                overlayPaused = false,
                clockOnlyActive = false,
                nightClockActive = false,
                itemCount = 2,
            )
        )
        assertFalse(SlideshowController.shouldScheduleAutoAdvance(paused = true, overlayPaused = false, clockOnlyActive = false, nightClockActive = false, itemCount = 5))
        assertFalse(SlideshowController.shouldScheduleAutoAdvance(paused = false, overlayPaused = true, clockOnlyActive = false, nightClockActive = false, itemCount = 5))
        assertFalse(SlideshowController.shouldScheduleAutoAdvance(paused = false, overlayPaused = false, clockOnlyActive = true, nightClockActive = false, itemCount = 5))
        assertFalse(SlideshowController.shouldScheduleAutoAdvance(paused = false, overlayPaused = false, clockOnlyActive = false, nightClockActive = true, itemCount = 5))
        assertFalse(SlideshowController.shouldScheduleAutoAdvance(paused = false, overlayPaused = false, clockOnlyActive = false, nightClockActive = false, itemCount = 1))
        assertFalse(SlideshowController.shouldScheduleAutoAdvance(paused = false, overlayPaused = false, clockOnlyActive = false, nightClockActive = false, itemCount = 0))
    }

    // -----------------------------------------------------------------------
    // SonosMonitor: repeat/transport/volume/URI/HMS/DIDL/ZoneGroup parsing
    // -----------------------------------------------------------------------

    @Test
    fun sonosMonitorRepeatTransportAndGroupVolumeScaling() {
        assertEquals(SonosMonitor.RepeatMode.OFF, SonosMonitor.parseRepeatMode(null))
        assertEquals(SonosMonitor.RepeatMode.ALL, SonosMonitor.parseRepeatMode("REPEAT_ALL"))
        assertEquals(SonosMonitor.RepeatMode.ALL, SonosMonitor.parseRepeatMode("SHUFFLE"))
        assertEquals(SonosMonitor.RepeatMode.ONE, SonosMonitor.parseRepeatMode("REPEAT_ONE"))
        assertEquals(SonosMonitor.RepeatMode.ONE, SonosMonitor.parseRepeatMode("SHUFFLE_REPEAT_ONE"))
        assertEquals(SonosMonitor.RepeatMode.OFF, SonosMonitor.parseRepeatMode("SHUFFLE_NOREPEAT"))

        assertEquals(
            SonosMonitor.TransportStateDecision(isPlaying = true, shouldQueryPosition = true, resetPosition = false),
            SonosMonitor.parseCurrentTransportState("PLAYING"),
        )
        assertEquals(
            SonosMonitor.TransportStateDecision(isPlaying = false, shouldQueryPosition = true, resetPosition = false),
            SonosMonitor.parseCurrentTransportState("PAUSED_PLAYBACK"),
        )
        assertEquals(
            SonosMonitor.TransportStateDecision(isPlaying = false, shouldQueryPosition = true, resetPosition = false),
            SonosMonitor.parseCurrentTransportState("TRANSITIONING"),
        )
        assertEquals(
            SonosMonitor.TransportStateDecision(isPlaying = false, shouldQueryPosition = false, resetPosition = true),
            SonosMonitor.parseCurrentTransportState("STOPPED"),
        )
        assertEquals(
            SonosMonitor.TransportStateDecision(isPlaying = false, shouldQueryPosition = false, resetPosition = true),
            SonosMonitor.parseCurrentTransportState(null),
        )

        assertTrue(SonosMonitor.scaleGroupVolumes(emptyMap(), 50).isEmpty())
        val scaledUp = SonosMonitor.scaleGroupVolumes(mapOf("a" to 20, "b" to 40), targetAvg = 60)
        assertEquals(60.0, scaledUp.values.average(), 1.0)
        assertTrue(scaledUp["b"]!! > scaledUp["a"]!!)

        val scaledDown = SonosMonitor.scaleGroupVolumes(mapOf("a" to 20, "b" to 40), targetAvg = 15)
        assertEquals(10, scaledDown["a"])
        assertEquals(20, scaledDown["b"])

        assertEquals(mapOf("a" to 0, "b" to 0), SonosMonitor.scaleGroupVolumes(mapOf("a" to 20, "b" to 40), targetAvg = 0))
        assertEquals(mapOf("a" to 100, "b" to 100), SonosMonitor.scaleGroupVolumes(mapOf("a" to 0, "b" to 0), targetAvg = 150))

        // SOAP body builders clamp volume 0..100
        assertTrue(SonosMonitor.buildJoinGroupSoapBody("RINCON_123").contains("x-rincon:RINCON_123"))
        assertEquals("<InstanceID>0</InstanceID>", SonosMonitor.buildUngroupSoapBody())
        assertTrue(SonosMonitor.buildSetGroupVolumeSoapBody(140).contains("<DesiredVolume>100</DesiredVolume>"))
        assertTrue(SonosMonitor.buildSetGroupVolumeSoapBody(-10).contains("<DesiredVolume>0</DesiredVolume>"))
    }

    @Test
    fun sonosMonitorUriClassificationAudioQualityAndHmsHelpers() {
        assertTrue(SonosMonitor.isTvOrAuxUri("x-sonos-htastream:RINCON_1:spdif"))
        assertTrue(SonosMonitor.isTvOrAuxUri("x-rincon-stream:RINCON_1"))
        assertFalse(SonosMonitor.isTvOrAuxUri("x-sonos-spotify:spotify%3atrack%3a123"))

        assertEquals("AirPlay → Sonos", SonosMonitor.detectSourceSubLabel("x-sonos-vli:airplay:1"))
        assertEquals("Cast · Sonos", SonosMonitor.detectSourceSubLabel("x-sonos-vli:googlecast:1"))
        assertEquals("Spotify · Sonos", SonosMonitor.detectSourceSubLabel("x-sonos-spotify:sid=9"))
        assertEquals("Apple Music · Sonos", SonosMonitor.detectSourceSubLabel("x-sonos-http:sid=204"))
        assertEquals("Radio · Sonos", SonosMonitor.detectSourceSubLabel("x-sonosapi-stream:s1234"))
        assertEquals("Sonos", SonosMonitor.detectSourceSubLabel("x-file-cifs://nas/song.mp3"))

        assertFalse(SonosMonitor.isQueueableFavoriteUri(""))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("x-sonosapi-stream:s123"))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("x-rincon-mp3radio://stream"))
        assertTrue(SonosMonitor.isQueueableFavoriteUri("x-sonos-spotify:spotify%3atrack%3a123"))

        val flacMeta = """<DIDL-Lite><item><res protocolInfo="http-get:*:audio/flac:*" sampleFrequency="96000" bitsPerSample="24" bitrate="921600">x</res></item></DIDL-Lite>"""
        val badge = SonosMonitor.extractAudioQualityBadge(flacMeta, "file:///a.flac")
        assertTrue("Expected FLAC in '$badge'", badge.contains("FLAC"))
        assertTrue("Expected 24-bit/96kHz in '$badge'", badge.contains("24-bit/96kHz"))
        assertTrue("Expected kbps in '$badge'", badge.contains("kbps"))
        assertEquals("MP3 · 320 kbps", SonosMonitor.extractAudioQualityBadge("""<res bitrate="320">x</res>""", "song.mp3"))
        assertEquals("", SonosMonitor.extractAudioQualityBadge("", "unknown"))

        assertEquals(0, SonosMonitor.parseHmsSeconds(null))
        assertEquals(0, SonosMonitor.parseHmsSeconds("NOT_IMPLEMENTED"))
        assertEquals(3661, SonosMonitor.parseHmsSeconds("01:01:01"))
        assertEquals(125, SonosMonitor.parseHmsSeconds("02:05"))
        assertEquals(0, SonosMonitor.parseHmsSeconds("invalid"))
        assertEquals("01:01:01", SonosMonitor.formatHmsSeconds(3661))
        assertEquals("00:00:00", SonosMonitor.formatHmsSeconds(-5))
    }

    @Test
    fun sonosMonitorParsesZoneGroupStateXmlAndDidlTextHelpers() {
        val zgsXml = """
            <ZoneGroupState>
              <ZoneGroups>
                <ZoneGroup Coordinator="RINCON_A" ID="RINCON_A:1">
                  <ZoneGroupMember UUID="RINCON_A" ZoneName="Living Room" Location="http://192.168.1.10:1400/xml/device_description.xml" />
                  <ZoneGroupMember UUID="RINCON_B" ZoneName="Kitchen" Location="http://192.168.1.11:1400/xml/device_description.xml" />
                  <ZoneGroupMember UUID="RINCON_SUB" ZoneName="Sub" Invisible="1" Location="http://192.168.1.12:1400/xml/device_description.xml" />
                </ZoneGroup>
              </ZoneGroups>
            </ZoneGroupState>
        """.trimIndent()
        val groups = SonosMonitor.parseZoneGroupStateXml(zgsXml)
        assertEquals(1, groups.size)
        assertEquals("RINCON_A", groups[0].coordinatorUuid)
        assertTrue(groups[0].members.any { it.zoneName == "Living Room" })
        assertTrue(groups[0].members.any { it.zoneName == "Kitchen" })

        val didl = """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
              <item id="Q:0/1" parentID="Q:0" restricted="true">
                <dc:title>Test &amp; Track</dc:title>
                <dc:creator>Artist One</dc:creator>
                <upnp:album>Album One</upnp:album>
                <res duration="0:03:30">x-sonos-spotify:track1</res>
              </item>
            </DIDL-Lite>
        """.trimIndent()
        val items = SonosMonitor.parseDidlBrowseItems(didl, "192.168.1.10")
        assertEquals(1, items.size)
        assertEquals("Test & Track", items[0].title)
        assertEquals("Artist One", items[0].subtitle)
        assertTrue(items[0].uri.contains("track1"))

        assertEquals("Tom & Jerry's", SonosMonitor.cleanMetadataText("  Tom &amp;amp; Jerry&#39;s  "))
        assertEquals("", SonosMonitor.sanitizeAlbumText("http://192.168.1.10/getaa?s=1"))
        assertEquals("", SonosMonitor.sanitizeAlbumText("x-sonos-spotify:track:1"))
        assertEquals("", SonosMonitor.sanitizeAlbumText("NOT_IMPLEMENTED"))
        assertEquals("Abbey Road", SonosMonitor.sanitizeAlbumText("  Abbey Road  "))
        assertTrue(SonosMonitor.isDummyTitle("  "))
    }

    // -----------------------------------------------------------------------
    // AlbumServer: redaction, crash file, debug logs JSON, body value parsers
    // -----------------------------------------------------------------------

    @Test
    fun albumServerRedactsSecretsAndManagesCrashAndDebugJson() {
        val redacted = AlbumServer.redactSensitiveText("Authorization: Bearer abc123 token=secret42 password=pw!")
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("secret42"))
        assertFalse(redacted.contains("pw!"))
        assertTrue(redacted.contains("[REDACTED]"))

        assertNull(AlbumServer.readLastCrash(ctx))
        assertFalse(AlbumServer.clearLastCrash(ctx))

        crashFile.writeText("Crash token=topsecret\nNullPointerException")
        val crash = AlbumServer.readLastCrash(ctx)
        assertNotNull(crash)
        assertFalse(crash!!.contains("topsecret"))
        assertTrue(crash.contains("[REDACTED]"))
        assertTrue(AlbumServer.clearLastCrash(ctx))
        assertNull(AlbumServer.readLastCrash(ctx))

        val json = AlbumServer.buildDebugLogsJson(
            pid = 42,
            versionName = "1.8.7",
            versionCode = 109,
            uptimeMs = 5_000L,
            lastCrash = null,
            logcat = "ok",
        )
        assertEquals(42, json.getInt("pid"))
        assertTrue(json.isNull("lastCrash"))
        assertEquals("ok", json.getString("logcat"))
    }

    @Test
    fun albumServerBodyValueParsersHandleJsonFormAndMalformedInputs() {
        // parseIntValue
        assertNull(AlbumServer.parseIntValue(""))
        assertNull(AlbumServer.parseIntValue("""{"other":1}"""))
        assertEquals(75, AlbumServer.parseIntValue("""{"value":75}"""))
        assertEquals(-12, AlbumServer.parseIntValue("foo=1&value=-12&bar=2"))
        assertNull(AlbumServer.parseIntValue("value=abc"))

        // parseStringValue
        assertNull(AlbumServer.parseStringValue(""))
        assertNull(AlbumServer.parseStringValue("""{"value":null}"""))
        assertEquals("clock_only", AlbumServer.parseStringValue("""{"value":"clock_only"}"""))
        assertEquals("hello world", AlbumServer.parseStringValue("mode=1&value=hello+world"))
        assertEquals("amber", AlbumServer.parseStringValue("""{"palette":"amber"}""", key = "palette"))

        // parseBooleanValue
        assertNull(AlbumServer.parseBooleanValue(""))
        assertNull(AlbumServer.parseBooleanValue("""{"other":true}"""))
        assertEquals(true, AlbumServer.parseBooleanValue("""{"value":true}"""))
        assertEquals(false, AlbumServer.parseBooleanValue("""{"value":0}"""))
        assertEquals(true, AlbumServer.parseBooleanValue("""{"value":"on"}"""))
        assertEquals(false, AlbumServer.parseBooleanValue("""{"value":"false"}"""))
        assertEquals(true, AlbumServer.parseBooleanValue("value=1"))
    }
}
