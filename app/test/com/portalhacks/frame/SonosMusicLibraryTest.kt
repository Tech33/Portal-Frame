package com.portalhacks.frame

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SonosMusicLibraryTest {

    @Before
    fun setUp() {
        SonosMonitor.resetForTest()
    }

    @After
    fun tearDown() {
        SonosMonitor.resetForTest()
    }

    @Test
    fun `parseContentDirectoryBrowseResponse parses Sonos Favorites with relative and absolute art and resMD fallback`() {
        val didl = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
              <item id="FV:2/0" parentID="FV:2" restricted="true">
                <dc:title>Chill Mix</dc:title>
                <upnp:class>object.itemobject.item.sonos-favorite</upnp:class>
                <r:description>Apple Music</r:description>
                <upnp:albumArtURI>/getaa?s=1&amp;u=x-sonos-http%3atest</upnp:albumArtURI>
                <res protocolInfo="x-rincon-cpcontainer:*:*:*">x-rincon-cpcontainer:1006206cpl%3a123</res>
                <r:resMD>&lt;DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/"&gt;&lt;container id="1006206cpl:123"&gt;&lt;dc:title&gt;Chill Mix&lt;/dc:title&gt;&lt;/container&gt;&lt;/DIDL-Lite&gt;</r:resMD>
              </item>
              <item id="FV:2/1" parentID="FV:2" restricted="true">
                <dc:title>KEXP 90.3 FM</dc:title>
                <r:description>TuneIn</r:description>
                <r:resMD>&lt;DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;&lt;item id="R:0/0/1"&gt;&lt;dc:title&gt;KEXP 90.3 FM&lt;/dc:title&gt;&lt;upnp:albumArtURI&gt;https://cdn.example.com/kexp.png&lt;/upnp:albumArtURI&gt;&lt;res&gt;x-sonosapi-stream:s32537?sid=254&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</r:resMD>
              </item>
            </DIDL-Lite>
        """.trimIndent()

        val soap = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
                  <Result>${escapeXml(didl)}</Result>
                  <NumberReturned>2</NumberReturned>
                  <TotalMatches>12</TotalMatches>
                </u:BrowseResponse>
              </s:Body>
            </s:Envelope>
        """.trimIndent()

        val page = SonosMonitor.parseContentDirectoryBrowseResponse(soap, "192.168.1.45", startingIndex = 0)
        assertEquals(2, page.items.size)
        assertEquals(2, page.numberReturned)
        assertEquals(12, page.totalMatches)
        assertTrue(page.hasMore)

        val fav0 = page.items[0]
        assertEquals("FV:2/0", fav0.id)
        assertEquals("Chill Mix", fav0.title)
        assertEquals("Apple Music", fav0.subtitle)
        assertEquals("http://192.168.1.45:1400/getaa?s=1&u=x-sonos-http%3atest", fav0.artUrl)
        assertEquals("x-rincon-cpcontainer:1006206cpl%3a123", fav0.uri)

        val fav1 = page.items[1]
        assertEquals("FV:2/1", fav1.id)
        assertEquals("KEXP 90.3 FM", fav1.title)
        assertEquals("TuneIn", fav1.subtitle)
        assertEquals("https://cdn.example.com/kexp.png", fav1.artUrl)
        assertEquals("x-sonosapi-stream:s32537?sid=254", fav1.uri)
    }

    @Test
    fun `parseContentDirectoryBrowseResponse parses Sonos Playlists and Albums containers and pagination end`() {
        val didl = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
              <container id="SQ:1" parentID="SQ:" restricted="true">
                <dc:title>Dinner Jazz</dc:title>
                <upnp:class>object.container.playlistContainer</upnp:class>
                <res protocolInfo="x-rincon-playlist:*:*:*">file:///jffs/settings/savedqueues.rsq#1</res>
                <upnp:albumArtURI>/getaa?s=1&amp;u=savedq1</upnp:albumArtURI>
              </container>
              <container id="A:ALBUM/Kind%20of%20Blue" parentID="A:ALBUM" restricted="true">
                <dc:title>Kind of Blue</dc:title>
                <upnp:artist>Miles Davis</upnp:artist>
                <upnp:class>object.container.album.musicAlbum</upnp:class>
                <res protocolInfo="x-rincon-playlist:*:*:*">x-rincon-playlist:RINCON_123#A:ALBUM/Kind%20of%20Blue</res>
              </container>
            </DIDL-Lite>
        """.trimIndent()

        val soap = """
            <u:BrowseResponse>
              <Result>${escapeXml(didl)}</Result>
              <NumberReturned>2</NumberReturned>
              <TotalMatches>52</TotalMatches>
            </u:BrowseResponse>
        """.trimIndent()

        val page = SonosMonitor.parseContentDirectoryBrowseResponse(soap, "192.168.1.50", startingIndex = 50)
        assertFalse(page.hasMore)
        assertEquals(2, page.items.size)

        val playlist = page.items[0]
        assertTrue(playlist.isContainer)
        assertEquals("Dinner Jazz", playlist.title)
        assertEquals("file:///jffs/settings/savedqueues.rsq#1", playlist.uri)
        assertTrue(SonosMonitor.isQueueableFavoriteUri(playlist.uri))

        val album = page.items[1]
        assertTrue(album.isContainer)
        assertEquals("Kind of Blue", album.title)
        assertEquals("Miles Davis", album.subtitle)
        assertEquals("object.container.album.musicAlbum", album.upnpClass)
        assertTrue(SonosMonitor.isQueueableFavoriteUri(album.uri))
    }

    @Test
    fun `isQueueableFavoriteUri distinguishes radio streams from queueable playlists and tracks`() {
        assertFalse(SonosMonitor.isQueueableFavoriteUri("x-sonosapi-stream:s1234?sid=254"))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("x-sonosapi-radio:sonos:123"))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("x-sonosapi-hls:live?sid=1"))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("x-sonosapi-hls-static:vod?sid=1"))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("x-rincon-mp3radio://example.com/live"))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("hls-radio://example.com/stream.m3u8"))
        assertFalse(SonosMonitor.isQueueableFavoriteUri("aac://example.com/stream.aac"))

        assertTrue(SonosMonitor.isQueueableFavoriteUri("x-rincon-cpcontainer:1006206cplaylist"))
        assertTrue(SonosMonitor.isQueueableFavoriteUri("file:///jffs/settings/savedqueues.rsq#4"))
        assertTrue(SonosMonitor.isQueueableFavoriteUri("x-rincon-playlist:RINCON_ABC#A:ALBUM/Test"))
        assertTrue(SonosMonitor.isQueueableFavoriteUri("x-sonos-spotify:spotify%3atrack%3a123"))
        assertTrue(SonosMonitor.isQueueableFavoriteUri("x-sonos-vli:RINCON_ABC:123"))
        assertTrue(SonosMonitor.isQueueableFavoriteUri("x-sonosprog-http:song%3a123.mp4?sid=204"))
        assertTrue(SonosMonitor.isQueueableFavoriteUri("x-sonos-http:track%3a456.mp3?sid=284"))
    }

    @Test
    fun `resolveCoordinatorIp resolves grouped slave to its coordinator`() {
        SonosMonitor.registerTestSpeaker(ip = "192.168.1.10", roomName = "Living Room", uuid = "RINCON_A", coordinatorUuid = "RINCON_A")
        SonosMonitor.registerTestSpeaker(ip = "192.168.1.11", roomName = "Kitchen", uuid = "RINCON_B", coordinatorUuid = "RINCON_A")

        assertEquals("192.168.1.10", SonosMonitor.resolveCoordinatorIp("192.168.1.11"))
        assertEquals("192.168.1.10", SonosMonitor.resolveCoordinatorIp("192.168.1.10"))
    }

    @Test
    fun `buildSpeakerOptionsList includes Sendspin when active and highlights selected room`() {
        val sonos = listOf(
            SonosMonitor.SpeakerSummary("192.168.1.10", "RINCON_A", "Living Room", isCoordinator = true, isJoinedToActive = true, isPlaying = true, volume = 42, subtitle = "Coordinator · Playing"),
            SonosMonitor.SpeakerSummary("192.168.1.11", "RINCON_B", "Kitchen", isCoordinator = false, isJoinedToActive = false, isPlaying = false, volume = 25, subtitle = "Idle"),
        )
        val options = SlideshowComposeActivity.buildSpeakerOptionsList(
            sonosSpeakers = sonos,
            activeSonosIp = "192.168.1.11",
            sendspinActive = true,
            sendspinSelected = false,
            sendspinServerName = "Connected · Home MA",
        )
        assertEquals(3, options.size)
        assertTrue(options[0].isSendspin)
        assertFalse(options[0].isActive)
        assertEquals("Living Room", options[1].name)
        assertFalse(options[1].isActive)
        assertEquals("Kitchen", options[2].name)
        assertTrue(options[2].isActive)
        assertEquals(25, options[2].volumePercent)
    }

    @Test
    fun `parseZoneGroupStateXml parses coordinator, grouped members, and invisible devices`() {
        val zoneStateXml = """
            <ZoneGroupState>
              <ZoneGroups>
                <ZoneGroup Coordinator="RINCON_MB_1" ID="RINCON_MB_1:10">
                  <ZoneGroupMember UUID="RINCON_MB_1" Location="http://192.168.50.63:1400/xml/device_description.xml" ZoneName="Master Bedroom" />
                  <ZoneGroupMember UUID="RINCON_LR_2" Location="http://192.168.50.171:1400/xml/device_description.xml" ZoneName="Living Room" />
                  <ZoneGroupMember UUID="RINCON_SUB_3" Location="http://192.168.50.172:1400/xml/device_description.xml" ZoneName="Living Room" Invisible="1" />
                </ZoneGroup>
              </ZoneGroups>
            </ZoneGroupState>
        """.trimIndent()

        val groups = SonosMonitor.parseZoneGroupStateXml(zoneStateXml)
        assertEquals(1, groups.size)
        assertEquals("RINCON_MB_1", groups[0].coordinatorUuid)
        assertEquals(3, groups[0].members.size)
        assertEquals("192.168.50.63", groups[0].members[0].ip)
        assertFalse(groups[0].members[0].invisible)
        assertEquals("192.168.50.171", groups[0].members[1].ip)
        assertTrue(groups[0].members[2].invisible)
    }

    @Test
    fun `join, ungroup, and setGroupVolume SOAP payloads match Sonos UPnP spec`() {
        val joinBody = SonosMonitor.buildJoinGroupSoapBody("RINCON_MB_1")
        assertTrue(joinBody.contains("<CurrentURI>x-rincon:RINCON_MB_1</CurrentURI>"))
        assertTrue(joinBody.contains("<InstanceID>0</InstanceID>"))

        val ungroupBody = SonosMonitor.buildUngroupSoapBody()
        assertEquals("<InstanceID>0</InstanceID>", ungroupBody)

        val volBody = SonosMonitor.buildSetGroupVolumeSoapBody(42)
        assertEquals("<InstanceID>0</InstanceID><DesiredVolume>42</DesiredVolume>", volBody)
        assertEquals("<InstanceID>0</InstanceID><DesiredVolume>100</DesiredVolume>", SonosMonitor.buildSetGroupVolumeSoapBody(130))
        assertEquals("<InstanceID>0</InstanceID><DesiredVolume>0</DesiredVolume>", SonosMonitor.buildSetGroupVolumeSoapBody(-5))
        assertEquals("<InstanceID>0</InstanceID>", SonosMonitor.buildSnapshotGroupVolumeSoapBody())
    }

    @Test
    fun `buildSpeakerOptionsList excludes Sendspin for Sonos Library and marks grouped members`() {
        val sonos = listOf(
            SonosMonitor.SpeakerSummary("192.168.50.63", "RINCON_MB_1", "Master Bedroom", isCoordinator = true, isJoinedToActive = true, isPlaying = true, volume = 30, subtitle = "Coordinator · Playing", coordinatorUuid = "RINCON_MB_1"),
            SonosMonitor.SpeakerSummary("192.168.50.171", "RINCON_LR_2", "Living Room", isCoordinator = false, isJoinedToActive = true, isPlaying = false, volume = 25, subtitle = "Grouped", coordinatorUuid = "RINCON_MB_1"),
        )
        val options = SlideshowComposeActivity.buildSpeakerOptionsList(
            sonosSpeakers = sonos,
            activeSonosIp = "192.168.50.63",
            sendspinActive = false,
            sendspinSelected = false,
        )
        assertEquals(2, options.size)
        assertTrue(options.none { it.isSendspin })
        assertTrue(options[0].isActive)
        assertTrue(options[1].isJoinedToActive)
        assertEquals("RINCON_MB_1", options[1].coordinatorUuid)
    }

    @Test
    fun `parseContentDirectoryBrowseResponse unwraps upnp class from resMD for sonos-favorite`() {
        val didl = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
              <item id="FV:2/9" parentID="FV:2" restricted="true">
                <dc:title>Discover Weekly</dc:title>
                <upnp:class>object.itemobject.item.sonos-favorite</upnp:class>
                <r:description>Spotify</r:description>
                <res protocolInfo="x-rincon-cpcontainer:*:*:*">x-rincon-cpcontainer:1006206cspotify%3aplaylist%3a37i9dQZEVXcJZyENOWUFo7</res>
                <r:resMD>&lt;DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;&lt;container id="1006206cspotify:playlist:37i9dQZEVXcJZyENOWUFo7"&gt;&lt;dc:title&gt;Discover Weekly&lt;/dc:title&gt;&lt;upnp:class&gt;object.container.playlistContainer&lt;/upnp:class&gt;&lt;/container&gt;&lt;/DIDL-Lite&gt;</r:resMD>
              </item>
            </DIDL-Lite>
        """.trimIndent()
        val soap = "<u:BrowseResponse><Result>${escapeXml(didl)}</Result><NumberReturned>1</NumberReturned><TotalMatches>1</TotalMatches></u:BrowseResponse>"
        val page = SonosMonitor.parseContentDirectoryBrowseResponse(soap, "192.168.50.63")
        assertEquals(1, page.items.size)
        assertEquals("object.container.playlistContainer", page.items[0].upnpClass)
        assertEquals("Spotify", page.items[0].subtitle)
        assertTrue(SonosMonitor.isQueueableFavoriteUri(page.items[0].uri))
    }

    @Test
    fun `buildSpeakerOptionsList excludes Sendspin when Sonos context is active`() {
        val sonos = listOf(
            SonosMonitor.SpeakerSummary("192.168.50.10", "RINCON_ROAM", "Roam 2", isCoordinator = true, isJoinedToActive = true, isPlaying = true, volume = 40, subtitle = "Coordinator · Playing", coordinatorUuid = "RINCON_ROAM"),
            SonosMonitor.SpeakerSummary("192.168.50.11", "RINCON_LR", "Living Room", isCoordinator = false, isJoinedToActive = false, isPlaying = false, volume = 30, subtitle = "Idle", coordinatorUuid = "RINCON_LR"),
        )
        val options = SlideshowComposeActivity.buildSpeakerOptionsList(
            sonosSpeakers = sonos,
            activeSonosIp = "192.168.50.10",
            sendspinActive = true,
            sendspinSelected = true,
            sendspinServerName = "Connected · Home MA",
            isSonosContext = true,
        )
        assertEquals(2, options.size)
        assertTrue(options.none { it.isSendspin })
        assertTrue(options[0].isActive)
        assertEquals("Roam 2", options[0].name)
    }

    @Test
    fun `applyZoneGroupState excludes Invisible satellites and subs from groupable rooms`() {
        val groups = listOf(
            SonosMonitor.ZoneGroupInfo(
                coordinatorUuid = "RINCON_LR",
                members = listOf(
                    SonosMonitor.ZoneGroupMemberInfo(uuid = "RINCON_LR", zoneName = "Living Room", ip = "192.168.50.11", invisible = false),
                    SonosMonitor.ZoneGroupMemberInfo(uuid = "RINCON_SUB", zoneName = "Living Room", ip = "192.168.50.12", invisible = true),
                    SonosMonitor.ZoneGroupMemberInfo(uuid = "RINCON_SUR_L", zoneName = "Living Room", ip = "192.168.50.13", invisible = true),
                ),
            ),
            SonosMonitor.ZoneGroupInfo(
                coordinatorUuid = "RINCON_ROAM",
                members = listOf(
                    SonosMonitor.ZoneGroupMemberInfo(uuid = "RINCON_ROAM", zoneName = "Roam 2", ip = "192.168.50.10", invisible = false),
                ),
            ),
        )
        SonosMonitor.applyZoneGroupState(groups)
        val snapshot = SonosMonitor.getSpeakersSnapshot()
        assertEquals(2, snapshot.size)
        assertTrue(snapshot.none { it.uuid == "RINCON_SUB" || it.uuid == "RINCON_SUR_L" })
        assertEquals(setOf("Living Room", "Roam 2"), snapshot.map { it.roomName }.toSet())
    }

    @Test
    fun `selecting coordinator Roam 2 or grouped Living Room resolves same activeCoordinatorUuid and marks other grouped`() {
        val sonos = listOf(
            SonosMonitor.SpeakerSummary("192.168.50.10", "RINCON_ROAM", "Roam 2", isCoordinator = true, isJoinedToActive = true, isPlaying = true, volume = 40, subtitle = "Coordinator · Playing", coordinatorUuid = "RINCON_ROAM"),
            SonosMonitor.SpeakerSummary("192.168.50.11", "RINCON_LR", "Living Room", isCoordinator = false, isJoinedToActive = true, isPlaying = false, volume = 35, subtitle = "Grouped", coordinatorUuid = "RINCON_ROAM"),
            SonosMonitor.SpeakerSummary("192.168.50.14", "RINCON_KIT", "Kitchen", isCoordinator = true, isJoinedToActive = false, isPlaying = false, volume = 20, subtitle = "Idle", coordinatorUuid = "RINCON_KIT"),
        )

        val whenRoamActive = SlideshowComposeActivity.buildSpeakerOptionsList(
            sonosSpeakers = sonos,
            activeSonosIp = "192.168.50.10",
            sendspinActive = false,
            sendspinSelected = false,
            isSonosContext = true,
        )
        val roamOpt1 = whenRoamActive.first { it.uuid == "RINCON_ROAM" }
        val lrOpt1 = whenRoamActive.first { it.uuid == "RINCON_LR" }
        val kitOpt1 = whenRoamActive.first { it.uuid == "RINCON_KIT" }
        assertTrue(roamOpt1.isActive)
        assertEquals("RINCON_ROAM", roamOpt1.coordinatorUuid)
        assertTrue(lrOpt1.isJoinedToActive)
        assertEquals("RINCON_ROAM", lrOpt1.coordinatorUuid)
        assertFalse(kitOpt1.isJoinedToActive)

        val whenLivingRoomActive = SlideshowComposeActivity.buildSpeakerOptionsList(
            sonosSpeakers = sonos,
            activeSonosIp = "192.168.50.11",
            sendspinActive = false,
            sendspinSelected = false,
            isSonosContext = true,
        )
        val roamOpt2 = whenLivingRoomActive.first { it.uuid == "RINCON_ROAM" }
        val lrOpt2 = whenLivingRoomActive.first { it.uuid == "RINCON_LR" }
        val kitOpt2 = whenLivingRoomActive.first { it.uuid == "RINCON_KIT" }
        assertTrue(lrOpt2.isActive)
        assertEquals("RINCON_ROAM", lrOpt2.coordinatorUuid)
        assertTrue(roamOpt2.isJoinedToActive)
        assertEquals("RINCON_ROAM", roamOpt2.coordinatorUuid)
        assertFalse(kitOpt2.isJoinedToActive)
    }

    @Test
    fun `optimistic settling guard ignores stale ZoneGroupState polls and reverts on UPnP failure`() {
        var nowMs = 10_000L
        SonosMonitor.clockMs = { nowMs }
        SonosMonitor.retryDelaysMs = listOf(1L, 1L)
        SonosMonitor.registerTestSpeaker(ip = "192.168.50.10", roomName = "Roam 2", uuid = "RINCON_ROAM", coordinatorUuid = "RINCON_ROAM")
        SonosMonitor.registerTestSpeaker(ip = "192.168.50.11", roomName = "Living Room", uuid = "RINCON_LR", coordinatorUuid = "RINCON_LR")

        // Apply optimistic join of Living Room -> Roam 2
        val prevCoord = SonosMonitor.applyOptimisticGroupChange("RINCON_LR", "192.168.50.11", "RINCON_ROAM")
        assertEquals("RINCON_LR", prevCoord)
        assertEquals("RINCON_ROAM", SonosMonitor.getSpeakersSnapshot().first { it.uuid == "RINCON_LR" }.coordinatorUuid)

        // Stale background poll within 3s window says Living Room is still standalone -> ignored
        nowMs = 11_500L
        val staleGroups = listOf(
            SonosMonitor.ZoneGroupInfo("RINCON_ROAM", listOf(SonosMonitor.ZoneGroupMemberInfo("RINCON_ROAM", "Roam 2", "192.168.50.10", false))),
            SonosMonitor.ZoneGroupInfo("RINCON_LR", listOf(SonosMonitor.ZoneGroupMemberInfo("RINCON_LR", "Living Room", "192.168.50.11", false))),
        )
        SonosMonitor.applyZoneGroupState(staleGroups)
        assertEquals("RINCON_ROAM", SonosMonitor.getSpeakersSnapshot().first { it.uuid == "RINCON_LR" }.coordinatorUuid)

        // Revert back to standalone, then verify UPnP failure during joinSpeakerToGroup reverts to RINCON_LR
        SonosMonitor.revertOptimisticGroupChange("RINCON_LR", "192.168.50.11", "RINCON_LR")
        assertEquals("RINCON_LR", SonosMonitor.getSpeakersSnapshot().first { it.uuid == "RINCON_LR" }.coordinatorUuid)

        SonosMonitor.soapTransportForTest = { _, _, _, _, _ -> null }
        SonosMonitor.joinSpeakerToGroup("192.168.50.11", "RINCON_ROAM")
        SonosMonitor.drainExecutorsForTest()
        assertEquals("RINCON_LR", SonosMonitor.getSpeakersSnapshot().first { it.uuid == "RINCON_LR" }.coordinatorUuid)
    }

    @Test
    fun `parseCurrentTransportState strictly treats only PLAYING as isPlaying and resets on STOPPED or NO_MEDIA_PRESENT`() {
        val playing = SonosMonitor.parseCurrentTransportState("PLAYING")
        assertTrue(playing.isPlaying)
        assertTrue(playing.shouldQueryPosition)
        assertFalse(playing.resetPosition)

        val paused = SonosMonitor.parseCurrentTransportState("PAUSED_PLAYBACK")
        assertFalse(paused.isPlaying)
        assertTrue(paused.shouldQueryPosition)
        assertFalse(paused.resetPosition)

        val transitioning = SonosMonitor.parseCurrentTransportState("TRANSITIONING")
        assertFalse(transitioning.isPlaying)
        assertTrue(transitioning.shouldQueryPosition)
        assertFalse(transitioning.resetPosition)

        val stopped = SonosMonitor.parseCurrentTransportState("STOPPED")
        assertFalse(stopped.isPlaying)
        assertFalse(stopped.shouldQueryPosition)
        assertTrue(stopped.resetPosition)

        val noMedia = SonosMonitor.parseCurrentTransportState("NO_MEDIA_PRESENT")
        assertFalse(noMedia.isPlaying)
        assertFalse(noMedia.shouldQueryPosition)
        assertTrue(noMedia.resetPosition)

        val empty = SonosMonitor.parseCurrentTransportState("")
        assertFalse(empty.isPlaying)
        assertTrue(empty.resetPosition)
    }

    @Test
    fun `progress interpolation halts when paused or stopped and never advances past durationMs`() {
        // Playing: advances with elapsed time, clamped to durationMs
        assertTrue(MediaMonitor.shouldAdvanceProgressTicker(isPlaying = true, positionMs = 30_000L, durationMs = 180_000L))
        assertEquals(
            35_000L,
            MediaMonitor.computeInterpolatedPositionMs(
                isPlaying = true,
                positionMs = 30_000L,
                durationMs = 180_000L,
                stateUpdatedAtMs = 1_000L,
                nowMs = 6_000L,
            )
        )
        assertEquals(
            180_000L,
            MediaMonitor.computeInterpolatedPositionMs(
                isPlaying = true,
                positionMs = 175_000L,
                durationMs = 180_000L,
                stateUpdatedAtMs = 1_000L,
                nowMs = 20_000L,
            )
        )
        assertFalse(MediaMonitor.shouldAdvanceProgressTicker(isPlaying = true, positionMs = 180_000L, durationMs = 180_000L))
        assertFalse(MediaMonitor.shouldAdvanceProgressTicker(isPlaying = true, positionMs = 0L, durationMs = 0L))

        // Paused (isPlaying = false): freezes at reported positionMs even as nowMs advances
        assertFalse(MediaMonitor.shouldAdvanceProgressTicker(isPlaying = false, positionMs = 42_000L, durationMs = 180_000L))
        assertEquals(
            42_000L,
            MediaMonitor.computeInterpolatedPositionMs(
                isPlaying = false,
                positionMs = 42_000L,
                durationMs = 180_000L,
                stateUpdatedAtMs = 1_000L,
                nowMs = 15_000L,
            )
        )

        // Stopped (positionMs = 0, isPlaying = false): stays at 0
        assertFalse(MediaMonitor.shouldAdvanceProgressTicker(isPlaying = false, positionMs = 0L, durationMs = 0L))
        assertEquals(
            0L,
            MediaMonitor.computeInterpolatedPositionMs(
                isPlaying = false,
                positionMs = 0L,
                durationMs = 0L,
                stateUpdatedAtMs = 1_000L,
                nowMs = 15_000L,
            )
        )
    }

    @Test
    fun `togglePlayPause queries coordinator IP, freezes progress on pause, and reverts on UPnP failure`() {
        MediaMonitor.resetForTest()
        SonosMonitor.registerTestSpeaker(ip = "192.168.50.10", roomName = "Roam 2", uuid = "RINCON_ROAM", coordinatorUuid = "RINCON_ROAM")
        SonosMonitor.registerTestSpeaker(ip = "192.168.50.11", roomName = "Living Room", uuid = "RINCON_LR", coordinatorUuid = "RINCON_ROAM")

        MediaMonitor.update(
            isPlaying = true,
            title = "Blue in Green",
            artist = "Miles Davis",
            source = "Sonos",
            deviceName = "Roam 2 Sonos",
            elapsedSec = 45,
            durationSec = 327,
            positionMs = 45_000L,
            durationMs = 327_000L,
        )

        val calledIpsAndActions = mutableListOf<Pair<String, String>>()
        SonosMonitor.soapTransportForTest = { ip, _, _, action, _ ->
            calledIpsAndActions.add(ip to action)
            when (action) {
                "Pause" -> "<u:PauseResponse/>"
                "GetTransportInfo" -> "<CurrentTransportState>PAUSED_PLAYBACK</CurrentTransportState>"
                "GetPositionInfo" -> "<RelTime>0:00:45</RelTime><TrackDuration>0:05:27</TrackDuration>"
                else -> "<ok/>"
            }
        }

        // Toggle from a grouped slave IP -> must resolve coordinator 192.168.50.10 and flip to paused immediately
        SonosMonitor.togglePlayPause("192.168.50.11")
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertFalse(MediaMonitor.stateFlow.value.isPlaying)

        SonosMonitor.drainExecutorsForTest()
        assertTrue(calledIpsAndActions.isNotEmpty())
        assertTrue(calledIpsAndActions.all { it.first == "192.168.50.10" })
        assertTrue(calledIpsAndActions.any { it.second == "Pause" })
        assertTrue(calledIpsAndActions.any { it.second == "GetTransportInfo" })
        assertTrue(calledIpsAndActions.any { it.second == "GetPositionInfo" })
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals(45_000L, MediaMonitor.currentState.positionMs)

        // Now simulate UPnP failure when toggling back to Play -> must revert to paused.
        // Hold the failing transport call open so we deterministically verify the optimistic
        // state before the background revert executes (avoids CI race when transport returns null immediately).
        val playStarted = java.util.concurrent.CountDownLatch(1)
        val releasePlay = java.util.concurrent.CountDownLatch(1)
        SonosMonitor.soapTransportForTest = { _, _, _, action, _ ->
            if (action == "Play") {
                playStarted.countDown()
                releasePlay.await(2, java.util.concurrent.TimeUnit.SECONDS)
            }
            null
        }
        SonosMonitor.togglePlayPause("192.168.50.11")
        assertTrue(playStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(MediaMonitor.currentState.isPlaying) // optimistic flip while UPnP is in flight
        releasePlay.countDown()
        SonosMonitor.drainExecutorsForTest()
        assertFalse(MediaMonitor.currentState.isPlaying) // reverted on failure
        MediaMonitor.resetForTest()
    }

    @Test
    fun `DelegateGroupCoordinationTo SOAP payload and immediate optimistic activeSpeakerIp switchover`() {
        MediaMonitor.resetForTest()
        SonosMonitor.retryDelaysMs = emptyList()
        SonosMonitor.registerTestSpeaker(
            ip = "192.168.50.10",
            roomName = "Living Room",
            uuid = "RINCON_LIVING",
            coordinatorUuid = "RINCON_LIVING",
            isCoordinator = true,
        )
        SonosMonitor.registerTestSpeaker(
            ip = "192.168.50.11",
            roomName = "Kitchen",
            uuid = "RINCON_KITCHEN",
            coordinatorUuid = "RINCON_LIVING",
            isCoordinator = false,
        )
        SonosMonitor.setActiveSpeaker("192.168.50.10")
        SonosMonitor.drainExecutorsForTest()

        val soapBody = SonosMonitor.buildDelegateGroupCoordinationSoapBody("RINCON_KITCHEN", rejoinGroup = false)
        assertTrue(soapBody.contains("<InstanceID>0</InstanceID>"))
        assertTrue(soapBody.contains("<NewCoordinator>RINCON_KITCHEN</NewCoordinator>"))
        assertTrue(soapBody.contains("<RejoinGroup>false</RejoinGroup>"))

        val recordedCalls = mutableListOf<Triple<String, String, String>>()
        SonosMonitor.soapTransportForTest = { ip, _, _, action, body ->
            recordedCalls.add(Triple(ip, action, body))
            when (action) {
                "DelegateGroupCoordinationTo" -> "<u:DelegateGroupCoordinationToResponse/>"
                "GetZoneGroupState" -> """
                    <ZoneGroupState>${escapeXml("""
                        <ZoneGroupState><ZoneGroups>
                          <ZoneGroup Coordinator="RINCON_LIVING" ID="G1">
                            <ZoneGroupMember UUID="RINCON_LIVING" Location="http://192.168.50.10:1400/xml/device_description.xml" ZoneName="Living Room" Invisible="0"/>
                          </ZoneGroup>
                          <ZoneGroup Coordinator="RINCON_KITCHEN" ID="G2">
                            <ZoneGroupMember UUID="RINCON_KITCHEN" Location="http://192.168.50.11:1400/xml/device_description.xml" ZoneName="Kitchen" Invisible="0"/>
                          </ZoneGroup>
                        </ZoneGroups></ZoneGroupState>
                    """.trimIndent())}</ZoneGroupState>
                """.trimIndent()
                "GetTransportInfo" -> "<CurrentTransportState>PLAYING</CurrentTransportState>"
                "GetPositionInfo" -> """
                    <Track>1</Track><RelTime>0:01:02</RelTime><TrackDuration>0:05:00</TrackDuration>
                    <TrackURI>x-sonos-spotify:spotify%3Atrack%3A1</TrackURI>
                    <TrackMetaData>${escapeXml("<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><item><dc:title>So What</dc:title><dc:creator>Miles Davis</dc:creator></item></DIDL-Lite>")}</TrackMetaData>
                """.trimIndent()
                else -> "<ok/>"
            }
        }

        var doneResult: Boolean? = null
        SonosMonitor.ungroupCoordinator("192.168.50.10") { ok -> doneResult = ok }

        // Immediate optimistic switchover before executor completes
        assertEquals("192.168.50.11", SonosMonitor.activeSpeakerIp)
        assertEquals("RINCON_KITCHEN", SonosMonitor.activeCoordinatorUuid)

        SonosMonitor.drainExecutorsForTest()
        val delegateCall = recordedCalls.firstOrNull { it.second == "DelegateGroupCoordinationTo" }
        assertTrue(delegateCall != null)
        assertEquals("192.168.50.10", delegateCall!!.first)
        assertTrue(delegateCall.third.contains("<NewCoordinator>RINCON_KITCHEN</NewCoordinator>"))
        assertTrue(delegateCall.third.contains("<RejoinGroup>false</RejoinGroup>"))
        assertTrue(recordedCalls.any { it.first == "192.168.50.11" && it.second == "GetTransportInfo" })
        assertTrue(recordedCalls.any { it.first == "192.168.50.11" && it.second == "GetPositionInfo" })
        assertEquals("192.168.50.11", SonosMonitor.activeSpeakerIp)
        assertEquals("RINCON_KITCHEN", SonosMonitor.activeCoordinatorUuid)
        assertTrue(MediaMonitor.currentState.isPlaying)
        assertEquals("Kitchen Sonos", MediaMonitor.currentState.deviceName)
        MediaMonitor.resetForTest()
    }

    @Test
    fun `coordinator checkbox enabled when groupMembers size greater than 1 and disabled when standalone`() {
        val livingCoord = SpeakerOption(
            id = "sonos_192.168.50.10",
            name = "Living Room",
            subtitle = "Coordinator · Playing",
            volumePercent = 40,
            isActive = true,
            isPlaying = true,
            isSendspin = false,
            ip = "192.168.50.10",
            uuid = "RINCON_LIVING",
            coordinatorUuid = "RINCON_LIVING",
            isJoinedToActive = true,
        )
        val kitchenSlave = SpeakerOption(
            id = "sonos_192.168.50.11",
            name = "Kitchen",
            subtitle = "Joined",
            volumePercent = 35,
            isActive = false,
            isPlaying = false,
            isSendspin = false,
            ip = "192.168.50.11",
            uuid = "RINCON_KITCHEN",
            coordinatorUuid = "RINCON_LIVING",
            isJoinedToActive = true,
        )

        // Standalone (1 member in group): coordinator checkbox MUST be disabled
        assertFalse(
            isGroupMemberRowEnabled(
                candidate = livingCoord,
                active = livingCoord,
                groupMemberCount = 1,
                isPending = false,
            )
        )
        // Grouped (2 members in group): coordinator checkbox MUST be enabled
        assertTrue(
            isGroupMemberRowEnabled(
                candidate = livingCoord,
                active = livingCoord,
                groupMemberCount = 2,
                isPending = false,
            )
        )
        // Grouped slave is enabled unless pending
        assertTrue(
            isGroupMemberRowEnabled(
                candidate = kitchenSlave,
                active = livingCoord,
                groupMemberCount = 2,
                isPending = false,
            )
        )
        assertFalse(
            isGroupMemberRowEnabled(
                candidate = livingCoord,
                active = livingCoord,
                groupMemberCount = 2,
                isPending = true,
            )
        )
    }

    @Test
    fun `background coordinator scan detects PLAYING on another Sonos room while active room is STOPPED and auto-switches activeSpeakerIp`() {
        MediaMonitor.resetForTest()
        var nowMs = 10_000L
        SonosMonitor.clockMs = { nowMs }
        SonosMonitor.registerTestSpeaker(
            ip = "192.168.50.10",
            roomName = "Living Room",
            uuid = "RINCON_LIVING",
            coordinatorUuid = "RINCON_LIVING",
            isCoordinator = true,
        )
        SonosMonitor.registerTestSpeaker(
            ip = "192.168.50.11",
            roomName = "Kitchen",
            uuid = "RINCON_KITCHEN",
            coordinatorUuid = "RINCON_KITCHEN",
            isCoordinator = true,
        )
        SonosMonitor.setActiveSpeaker("192.168.50.10")
        SonosMonitor.drainExecutorsForTest()

        var livingState = "STOPPED"
        var kitchenState = "STOPPED"
        SonosMonitor.soapTransportForTest = { ip, _, _, action, _ ->
            when (action) {
                "GetZoneGroupState" -> """
                    <ZoneGroupState>${escapeXml("""
                        <ZoneGroupState><ZoneGroups>
                          <ZoneGroup Coordinator="RINCON_LIVING" ID="G1">
                            <ZoneGroupMember UUID="RINCON_LIVING" Location="http://192.168.50.10:1400/xml/device_description.xml" ZoneName="Living Room" Invisible="0"/>
                          </ZoneGroup>
                          <ZoneGroup Coordinator="RINCON_KITCHEN" ID="G2">
                            <ZoneGroupMember UUID="RINCON_KITCHEN" Location="http://192.168.50.11:1400/xml/device_description.xml" ZoneName="Kitchen" Invisible="0"/>
                          </ZoneGroup>
                        </ZoneGroups></ZoneGroupState>
                    """.trimIndent())}</ZoneGroupState>
                """.trimIndent()
                "GetTransportInfo" -> {
                    val st = if (ip == "192.168.50.10") livingState else kitchenState
                    "<CurrentTransportState>$st</CurrentTransportState>"
                }
                "GetPositionInfo" -> """
                    <Track>1</Track><RelTime>0:00:25</RelTime><TrackDuration>0:04:10</TrackDuration>
                    <TrackURI>x-sonos-spotify:spotify%3Atrack%3A99</TrackURI>
                    <TrackMetaData>${escapeXml("<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><item><dc:title>Midnight City</dc:title><dc:creator>M83</dc:creator></item></DIDL-Lite>")}</TrackMetaData>
                """.trimIndent()
                else -> "<ok/>"
            }
        }

        // First poll: both stopped
        SonosMonitor.pollSpeakersForTest()
        assertEquals("192.168.50.10", SonosMonitor.activeSpeakerIp)

        // Start playback on Kitchen externally and advance clock by 5s
        kitchenState = "PLAYING"
        nowMs += 5_000L
        SonosMonitor.pollSpeakersForTest()

        assertEquals("192.168.50.11", SonosMonitor.activeSpeakerIp)
        assertEquals("RINCON_KITCHEN", SonosMonitor.activeCoordinatorUuid)
        assertTrue(MediaMonitor.stateFlow.value.isPlaying)
        assertEquals("Midnight City", MediaMonitor.stateFlow.value.title)
        assertEquals("Kitchen", MediaMonitor.stateFlow.value.groupLabel)
        MediaMonitor.resetForTest()
    }

    @Test
    fun `60-second grace period timer holds mini pill on pause or stop and cancels on resume`() {
        MediaMonitor.resetForTest()
        var nowMs = 100_000L
        SonosMonitor.clockMs = { nowMs }
        val sonosPaused = MediaMonitor.State(
            isPlaying = false,
            title = "Blue in Green",
            artist = "Miles Davis",
            source = "Sonos",
        )
        // Even with a 15s default idle timeout, Sonos mini pill uses at least 60s grace period
        assertEquals(60_000L, SlideshowController.computeMediaPillIdleTimeoutMs(sonosPaused, 15_000L))
        // Non-Sonos keeps configured 15s timeout
        val spotifyPaused = sonosPaused.copy(source = "Spotify")
        assertEquals(15_000L, SlideshowController.computeMediaPillIdleTimeoutMs(spotifyPaused, 15_000L))

        // Verify SonosMonitor keeps stopped Sonos track metadata in MediaMonitor for the 60s grace period
        SonosMonitor.registerTestSpeaker(
            ip = "192.168.50.10",
            roomName = "Living Room",
            uuid = "RINCON_LIVING",
            coordinatorUuid = "RINCON_LIVING",
            isCoordinator = true,
        )
        SonosMonitor.setActiveSpeaker("192.168.50.10")
        SonosMonitor.drainExecutorsForTest()
        var transport = "PLAYING"
        SonosMonitor.soapTransportForTest = { _, _, _, action, _ ->
            when (action) {
                "GetTransportInfo" -> "<CurrentTransportState>$transport</CurrentTransportState>"
                "GetPositionInfo" -> """
                    <Track>1</Track><RelTime>0:00:30</RelTime><TrackDuration>0:05:00</TrackDuration>
                    <TrackURI>x-sonos-spotify:spotify%3Atrack%3A1</TrackURI>
                    <TrackMetaData>${escapeXml("<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><item><dc:title>Blue in Green</dc:title><dc:creator>Miles Davis</dc:creator></item></DIDL-Lite>")}</TrackMetaData>
                """.trimIndent()
                else -> "<ok/>"
            }
        }

        SonosMonitor.pollSpeakersForTest()
        assertTrue(MediaMonitor.stateFlow.value.isPlaying)
        assertEquals("Blue in Green", MediaMonitor.stateFlow.value.title)

        // Transition to STOPPED: after 30s, MediaMonitor still retains the track for the mini pill
        transport = "STOPPED"
        nowMs += 2_000L
        SonosMonitor.pollSpeakersForTest()
        assertFalse(MediaMonitor.stateFlow.value.isPlaying)
        assertEquals("Blue in Green", MediaMonitor.stateFlow.value.title)

        nowMs += 30_000L
        SonosMonitor.pollSpeakersForTest()
        assertFalse(MediaMonitor.stateFlow.value.isPlaying)
        assertEquals("Blue in Green", MediaMonitor.stateFlow.value.title)

        // Resume before 60s expires -> playback resumes seamlessly
        transport = "PLAYING"
        nowMs += 5_000L
        SonosMonitor.pollSpeakersForTest()
        assertTrue(MediaMonitor.stateFlow.value.isPlaying)
        assertEquals("Blue in Green", MediaMonitor.stateFlow.value.title)
        MediaMonitor.resetForTest()
    }

    @Test
    fun `parseLrc parses timestamps multi-timestamps metadata and Devanagari UTF-8`() {
        val raw = """
            [ar:Arijit Singh]
            [ti:Tum Hi Ho]
            [al:Aashiqui 2]
            [00:12.34]हम तेरे बिन अब रह नहीं सकते
            [00:18.5][01:02.120]तेरे बिना क्या वजूद मेरा
            [00:24]तुझसे जुदा गर हो जाएंगे
            [00:30.00]
        """.trimIndent()

        val lines = LyricsClient.parseLrc(raw)
        assertEquals(4, lines.size)
        assertEquals(12_340L, lines[0].timeMs)
        assertEquals("हम तेरे बिन अब रह नहीं सकते", lines[0].text)
        assertEquals(18_500L, lines[1].timeMs)
        assertEquals("तेरे बिना क्या वजूद मेरा", lines[1].text)
        assertEquals(24_000L, lines[2].timeMs)
        assertEquals("तुझसे जुदा गर हो जाएंगे", lines[2].text)
        assertEquals(62_120L, lines[3].timeMs)
        assertEquals("तेरे बिना क्या वजूद मेरा", lines[3].text)
    }

    @Test
    fun `findActiveLineIndex tracks positionMs accurately across boundaries`() {
        val lines = listOf(
            LyricsClient.LyricLine(10_000L, "Line 1"),
            LyricsClient.LyricLine(20_500L, "Line 2"),
            LyricsClient.LyricLine(35_000L, "Line 3"),
        )
        assertEquals(-1, LyricsClient.findActiveLineIndex(emptyList(), 5_000L))
        assertEquals(-1, LyricsClient.findActiveLineIndex(lines, 0L))
        assertEquals(-1, LyricsClient.findActiveLineIndex(lines, 9_999L))
        assertEquals(0, LyricsClient.findActiveLineIndex(lines, 10_000L))
        assertEquals(0, LyricsClient.findActiveLineIndex(lines, 20_499L))
        assertEquals(1, LyricsClient.findActiveLineIndex(lines, 20_500L))
        assertEquals(2, LyricsClient.findActiveLineIndex(lines, 35_000L))
        assertEquals(2, LyricsClient.findActiveLineIndex(lines, 999_000L))
    }

    @Test
    fun `SetPlayMode shuffle and repeat transitions preserve orthogonal state`() {
        // Shuffle toggles preserve repeat mode
        assertEquals("SHUFFLE_NOREPEAT", SonosMonitor.computeNextShufflePlayMode("NORMAL"))
        assertEquals("NORMAL", SonosMonitor.computeNextShufflePlayMode("SHUFFLE_NOREPEAT"))
        assertEquals("SHUFFLE", SonosMonitor.computeNextShufflePlayMode("REPEAT_ALL"))
        assertEquals("REPEAT_ALL", SonosMonitor.computeNextShufflePlayMode("SHUFFLE"))
        assertEquals("SHUFFLE_REPEAT_ONE", SonosMonitor.computeNextShufflePlayMode("REPEAT_ONE"))
        assertEquals("REPEAT_ONE", SonosMonitor.computeNextShufflePlayMode("SHUFFLE_REPEAT_ONE"))

        // Repeat cycles NORMAL -> REPEAT_ALL -> REPEAT_ONE -> NORMAL while preserving shuffle
        assertEquals("REPEAT_ALL", SonosMonitor.computeNextRepeatPlayMode("NORMAL"))
        assertEquals("REPEAT_ONE", SonosMonitor.computeNextRepeatPlayMode("REPEAT_ALL"))
        assertEquals("NORMAL", SonosMonitor.computeNextRepeatPlayMode("REPEAT_ONE"))
        assertEquals("SHUFFLE", SonosMonitor.computeNextRepeatPlayMode("SHUFFLE_NOREPEAT"))
        assertEquals("SHUFFLE_REPEAT_ONE", SonosMonitor.computeNextRepeatPlayMode("SHUFFLE"))
        assertEquals("SHUFFLE_NOREPEAT", SonosMonitor.computeNextRepeatPlayMode("SHUFFLE_REPEAT_ONE"))

        assertEquals(SonosMonitor.RepeatMode.OFF, SonosMonitor.parseRepeatMode("NORMAL"))
        assertEquals(SonosMonitor.RepeatMode.OFF, SonosMonitor.parseRepeatMode("SHUFFLE_NOREPEAT"))
        assertEquals(SonosMonitor.RepeatMode.ALL, SonosMonitor.parseRepeatMode("REPEAT_ALL"))
        assertEquals(SonosMonitor.RepeatMode.ALL, SonosMonitor.parseRepeatMode("SHUFFLE"))
        assertEquals(SonosMonitor.RepeatMode.ONE, SonosMonitor.parseRepeatMode("REPEAT_ONE"))
        assertEquals(SonosMonitor.RepeatMode.ONE, SonosMonitor.parseRepeatMode("SHUFFLE_REPEAT_ONE"))
    }

    @Test
    fun `setPlayMode routes to coordinator and reverts on SOAP failure`() {
        SonosMonitor.registerTestSpeaker(
            ip = "192.168.50.10",
            roomName = "Living Room",
            uuid = "RINCON_COORD",
            coordinatorUuid = "RINCON_COORD",
            isCoordinator = true,
        )
        SonosMonitor.registerTestSpeaker(
            ip = "192.168.50.11",
            roomName = "Kitchen",
            uuid = "RINCON_MEMBER",
            coordinatorUuid = "RINCON_COORD",
            isCoordinator = false,
        )
        val calls = ArrayList<Pair<String, String>>()
        SonosMonitor.soapTransportForTest = { ip, _, _, action, body ->
            calls.add(ip to "$action:$body")
            if (body.contains("REPEAT_ONE")) null else "<u:SetPlayModeResponse/>"
        }

        // Calling toggleShuffle on follower IP must send SetPlayMode to coordinator IP
        SonosMonitor.toggleShuffle("192.168.50.11")
        assertEquals("192.168.50.10", calls.last().first)
        assertTrue(calls.last().second.contains("SHUFFLE_NOREPEAT"))

        // Calling setPlayMode with failing SOAP must return false and revert
        assertFalse(SonosMonitor.setPlayMode("192.168.50.11", "REPEAT_ONE"))
        SonosMonitor.toggleShuffle("192.168.50.11")
        assertTrue(calls.last().second.contains("NORMAL"))
    }

    @Test
    fun `parseDidlBrowseItems extracts track durationSec from res duration attribute`() {
        val didl = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
              <item id="Q:0/1" parentID="Q:0" restricted="true">
                <dc:title>Kesariya</dc:title>
                <dc:creator>Arijit Singh</dc:creator>
                <res duration="0:04:28" protocolInfo="sonos.com-spotify:*:*:*">x-sonos-spotify:spotify%3Atrack%3Aabc</res>
              </item>
            </DIDL-Lite>
        """.trimIndent()

        val items = SonosMonitor.parseDidlBrowseItems(didl, "192.168.50.10", startIndex = 0)
        assertEquals(1, items.size)
        assertEquals(268, items[0].durationSec)
        assertEquals("Kesariya", items[0].title)
    }

    @Test
    fun `shouldShowFolderBadge and cardSubtitle only mark NAS Folders containers as Folder`() {
        val containerFav = SonosMonitor.BrowseItem(
            id = "FV:2/0",
            title = "Chandni raatein",
            subtitle = "Apple Music",
            uri = "x-rincon-cpcontainer:123",
            metaXml = "",
            artUrl = "",
            isContainer = true,
            upnpClass = "object.container.playlistContainer",
            trackNumber = 0,
        )
        val blankFav = containerFav.copy(subtitle = "")
        val albumItem = SonosMonitor.BrowseItem(
            id = "A:ALBUM/Dil%20Se",
            title = "Dil Se",
            subtitle = "A. R. Rahman",
            uri = "x-rincon-playlist:RINCON_1#A:ALBUM/Dil%20Se",
            metaXml = "",
            artUrl = "",
            isContainer = true,
            upnpClass = "object.container.album.musicAlbum",
            trackNumber = 0,
        )
        val blankAlbum = albumItem.copy(subtitle = "")
        val playlistItem = SonosMonitor.BrowseItem(
            id = "SQ:1",
            title = "Evening Mix",
            subtitle = "",
            uri = "file:///jffs/settings/savedqueues.rsq#1",
            metaXml = "",
            artUrl = "",
            isContainer = true,
            upnpClass = "object.container.playlistContainer",
            trackNumber = 0,
        )
        val nasFolder = SonosMonitor.BrowseItem(
            id = "S://nas/music",
            title = "Bollywood",
            subtitle = "",
            uri = "",
            metaXml = "",
            artUrl = "",
            isContainer = true,
            upnpClass = "object.container.storageFolder",
            trackNumber = 0,
        )

        // Favorites / Albums / Playlists must NOT get folder badge or "Folder" subtitle
        assertFalse(MusicLibraryLogic.shouldShowFolderBadge(SonosLibrarySection.FAVORITES, containerFav))
        assertEquals("Apple Music", MusicLibraryLogic.cardSubtitle(SonosLibrarySection.FAVORITES, containerFav))
        assertEquals("Favorite", MusicLibraryLogic.cardSubtitle(SonosLibrarySection.FAVORITES, blankFav))

        assertFalse(MusicLibraryLogic.shouldShowFolderBadge(SonosLibrarySection.ALBUMS, albumItem))
        assertEquals("A. R. Rahman", MusicLibraryLogic.cardSubtitle(SonosLibrarySection.ALBUMS, albumItem))
        assertEquals("Album", MusicLibraryLogic.cardSubtitle(SonosLibrarySection.ALBUMS, blankAlbum))

        assertFalse(MusicLibraryLogic.shouldShowFolderBadge(SonosLibrarySection.PLAYLISTS, playlistItem))
        assertEquals("Playlist", MusicLibraryLogic.cardSubtitle(SonosLibrarySection.PLAYLISTS, playlistItem))

        // Only NAS_FOLDERS containers get folder badge and "Folder" subtitle
        assertTrue(MusicLibraryLogic.shouldShowFolderBadge(SonosLibrarySection.NAS_FOLDERS, nasFolder))
        assertEquals("Folder", MusicLibraryLogic.cardSubtitle(SonosLibrarySection.NAS_FOLDERS, nasFolder))
    }

    @Test
    fun `shouldShowPlayAllAndShuffle hides buttons on root grids and shows inside drilled containers or Queue`() {
        assertFalse(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.FAVORITES, navStackDepth = 0, playableTrackCount = 5))
        assertFalse(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.ALBUMS, navStackDepth = 0, playableTrackCount = 5))
        assertFalse(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.ARTISTS, navStackDepth = 0, playableTrackCount = 5))
        assertFalse(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.PLAYLISTS, navStackDepth = 0, playableTrackCount = 5))
        assertFalse(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.NAS_FOLDERS, navStackDepth = 0, playableTrackCount = 5))

        // Inside a folder / album / playlist with playable tracks -> visible
        assertTrue(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.FAVORITES, navStackDepth = 1, playableTrackCount = 5))
        assertTrue(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.ALBUMS, navStackDepth = 1, playableTrackCount = 3))
        assertTrue(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.PLAYLISTS, navStackDepth = 1, playableTrackCount = 1))
        assertTrue(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.NAS_FOLDERS, navStackDepth = 1, playableTrackCount = 2))

        // Queue root with tracks -> visible; empty -> hidden
        assertTrue(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.QUEUE, navStackDepth = 0, playableTrackCount = 4))
        assertFalse(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.QUEUE, navStackDepth = 0, playableTrackCount = 0))
        assertFalse(MusicLibraryLogic.shouldShowPlayAllAndShuffle(SonosLibrarySection.ALBUMS, navStackDepth = 1, playableTrackCount = 0))
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
