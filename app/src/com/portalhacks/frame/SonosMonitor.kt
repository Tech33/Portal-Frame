package com.portalhacks.frame

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Direct native local Wi-Fi Sonos discovery and playback controller for Portal-Frame.
 *
 * Uses UPnP / SSDP on port 1900 to discover Sonos ZonePlayer speakers on the home subnet,
 * and AVTransport / RenderingControl SOAP endpoints on port 1400 to query live playback metadata,
 * album artwork, and volume, delivering unified transport control directly to the Nest Hub card.
 */
object SonosMonitor {

    private const val TAG = "SonosMonitor"
    private const val SSDP_PORT = 1900
    private const val SSDP_ADDRESS = "239.255.255.250"
    private const val SONOS_PORT = 1400

    private const val STALE_SPEAKER_MAX_AGE_MS = 24L * 60L * 60L * 1000L
    private const val MAX_ART_DIM_PX = 512

    data class Speaker(
        val ip: String,
        var roomName: String = "Sonos",
        var uuid: String = "",
        var coordinatorUuid: String = "",
        var isCoordinator: Boolean = true,
        var isPlaying: Boolean = false,
        var title: String = "",
        var artist: String = "",
        var album: String = "",
        var artUrl: String = "",
        var artBitmap: Bitmap? = null,
        var volume: Int = 50,
        var trackUri: String = "",
        var trackMetaXml: String = "",
        var elapsedSec: Int = 0,
        var durationSec: Int = 0,
        var playMode: String = "NORMAL",
        var sleepTimerSec: Int = 0,
        var lastUpdated: Long = System.currentTimeMillis()
    )

    data class SpeakerSummary(
        val ip: String,
        val uuid: String,
        val roomName: String,
        val isCoordinator: Boolean,
        val isJoinedToActive: Boolean,
        val isPlaying: Boolean,
        val volume: Int,
        val subtitle: String,
    )

    data class BrowseItem(
        val id: String,
        val title: String,
        val subtitle: String,
        val uri: String,
        val metaXml: String,
        val artUrl: String,
        val trackNumber: Int,
    )

    data class ZoneGroupMemberInfo(
        val uuid: String,
        val zoneName: String,
        val ip: String,
        val invisible: Boolean,
    )

    data class ZoneGroupInfo(
        val coordinatorUuid: String,
        val members: List<ZoneGroupMemberInfo>,
    )

    private val speakers = ConcurrentHashMap<String, Speaker>()
    @Volatile
    var activeSpeakerIp: String? = null
        private set
    @Volatile
    private var wasPlayingSonos: Boolean = false
    @Volatile
    private var pollCycleCount: Int = 0

    private val actionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Sonos-Action").apply { isDaemon = true }
    }
    private val resolveExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "Sonos-Resolve").apply { isDaemon = true }
    }
    private val artCache = LruCache<String, Bitmap>(10)

    fun clearActiveSpeaker() {
        activeSpeakerIp = null
        wasPlayingSonos = false
    }

    private val isRunning = AtomicBoolean(false)
    private var multicastLock: WifiManager.MulticastLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun start(context: Context) {
        if (isRunning.getAndSet(true)) return
        Log.i(TAG, "Starting Sonos native Wi-Fi monitor")

        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("portal_sonos_multicast")?.apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire multicast lock for SSDP", e)
        }

        // Register action callback with unified MediaMonitor
        MediaMonitor.sonosActionCallback = { action, arg ->
            val ip = activeSpeakerIp ?: speakers.keys.firstOrNull()
            if (ip != null) {
                actionExecutor.execute {
                    when (action) {
                        "play_pause" -> {
                            val spk = speakers[ip]
                            if (spk?.isPlaying == true) pause(ip) else play(ip)
                        }
                        "next" -> next(ip)
                        "prev" -> prev(ip)
                        "volume" -> if (arg is Int) setActiveGroupVolume(arg)
                        "seek" -> if (arg is Int) seekToSeconds(ip, arg)
                        "toggle_shuffle" -> toggleShuffle(ip)
                        "toggle_repeat" -> toggleRepeat(ip)
                        "cycle_sleep" -> cycleSleepTimer(ip)
                    }
                }
            }
        }

        // Background worker loop
        thread(name = "SonosMonitor-Worker", isDaemon = true) {
            var lastDiscoveryMs = 0L
            while (isRunning.get()) {
                val now = System.currentTimeMillis()

                // Discover speakers every 45 seconds or if none known
                if (speakers.isEmpty() || now - lastDiscoveryMs > 45000L) {
                    pruneStaleSpeakers(now)
                    discoverSpeakers()
                    lastDiscoveryMs = now
                }

                // Poll active and known speakers
                pollSpeakers()

                try {
                    Thread.sleep(3000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    fun stop() {
        isRunning.set(false)
        try {
            multicastLock?.release()
        } catch (_: Exception) {}
        multicastLock = null
        artCache.evictAll()
    }

    private fun pruneStaleSpeakers(nowMs: Long) {
        val it = speakers.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowMs - entry.value.lastUpdated > STALE_SPEAKER_MAX_AGE_MS && entry.key != activeSpeakerIp) {
                entry.value.artBitmap = null
                it.remove()
            }
        }
    }

    private fun discoverSpeakers() {
        try {
            val query = ("M-SEARCH * HTTP/1.1\r\n" +
                "HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:ZonePlayer:1\r\n\r\n").toByteArray(Charsets.UTF_8)

            val group = InetAddress.getByName(SSDP_ADDRESS)
            val socket = DatagramSocket().apply {
                soTimeout = 2000
                broadcast = true
            }

            val packet = DatagramPacket(query, query.size, group, SSDP_PORT)
            socket.send(packet)

            val buf = ByteArray(2048)
            val endAt = System.currentTimeMillis() + 2200L

            while (System.currentTimeMillis() < endAt) {
                try {
                    val resp = DatagramPacket(buf, buf.size)
                    socket.receive(resp)
                    val ip = resp.address.hostAddress ?: continue
                    if (!speakers.containsKey(ip)) {
                        val speaker = Speaker(ip = ip)
                        speakers[ip] = speaker
                        resolveSpeakerRoomName(speaker)
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    break
                } catch (_: Exception) {
                    break
                }
            }
            socket.close()
        } catch (e: Exception) {
            Log.d(TAG, "SSDP search finished: ${speakers.size} Sonos speakers known")
        }
    }

    private fun resolveSpeakerRoomName(speaker: Speaker) {
        resolveExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("http://${speaker.ip}:$SONOS_PORT/xml/device_description.xml")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3000
                    readTimeout = 3000
                }
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val room = extractTag(body, "roomName").ifEmpty { extractTag(body, "friendlyName") }
                    if (room.isNotEmpty()) {
                        speaker.roomName = room
                    }
                    val rawUdn = extractTag(body, "UDN")
                    val cleanUuid = rawUdn.removePrefix("uuid:").trim()
                    if (cleanUuid.isNotEmpty()) {
                        speaker.uuid = cleanUuid
                    }
                    speaker.lastUpdated = System.currentTimeMillis()
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun pollSpeakers() {
        if (speakers.isEmpty()) return

        if (pollCycleCount++ % 2 == 0) {
            refreshTopologyInternal()
        }

        // If local player on Portal is actively playing, don't override with Sonos
        if (MediaMonitor.activeController?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING) {
            return
        }

        var foundPlayingSpeaker: Speaker? = null
        var foundPausedSpeaker: Speaker? = null

        for ((_, speaker) in speakers) {
            val stateXml = sendSoap(
                ip = speaker.ip,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "GetTransportInfo",
                bodyXml = "<InstanceID>0</InstanceID>"
            )
            if (stateXml == null) {
                speaker.isPlaying = false
                continue
            }
            speaker.lastUpdated = System.currentTimeMillis()

            val transportState = extractTag(stateXml, "CurrentTransportState").uppercase()
            val isTransportPlaying = (transportState == "PLAYING" || transportState == "TRANSITIONING")
            val isTransportPaused = (transportState == "PAUSED_PLAYBACK")

            if (!isTransportPlaying && !isTransportPaused) {
                speaker.isPlaying = false
                speaker.title = ""
                speaker.artist = ""
                speaker.album = ""
                speaker.artBitmap = null
                speaker.artUrl = ""
                speaker.trackUri = ""
                speaker.trackMetaXml = ""
                speaker.elapsedSec = 0
                speaker.durationSec = 0
                continue
            }

            // Get Position & Track Metadata
            val posXml = sendSoap(
                ip = speaker.ip,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "GetPositionInfo",
                bodyXml = "<InstanceID>0</InstanceID>"
            )

            if (posXml == null) {
                speaker.isPlaying = false
                speaker.title = ""
                speaker.artist = ""
                speaker.album = ""
                speaker.artBitmap = null
                speaker.artUrl = ""
                speaker.trackUri = ""
                speaker.trackMetaXml = ""
                speaker.elapsedSec = 0
                speaker.durationSec = 0
                continue
            }

            // Check TrackURI for TV / line-in / auxiliary standby streams (and slave x-rincon URIs)
            val trackUri = extractTag(posXml, "TrackURI").ifEmpty { extractTag(posXml, "URI") }
            val rawMeta = extractTag(posXml, "TrackMetaData")
            val decodedMeta = unescapeXml(rawMeta)
            val trackTitle = extractMetadataTag(decodedMeta, "dc:title")

            if (shouldIgnoreTrack(trackUri, trackTitle, isTransportPlaying)) {
                speaker.isPlaying = false
                speaker.title = ""
                speaker.artist = ""
                speaker.album = ""
                speaker.artBitmap = null
                speaker.artUrl = ""
                speaker.trackUri = ""
                speaker.trackMetaXml = ""
                speaker.elapsedSec = 0
                speaker.durationSec = 0
                continue
            }

            // Valid music playback detected
            speaker.isPlaying = isTransportPlaying
            speaker.trackUri = trackUri
            speaker.trackMetaXml = decodedMeta
            speaker.title = trackTitle
            speaker.artist = extractMetadataTag(decodedMeta, "dc:creator").ifEmpty {
                extractMetadataTag(decodedMeta, "r:albumArtist")
            }
            speaker.album = sanitizeAlbumText(extractTag(decodedMeta, "upnp:album"))
            speaker.elapsedSec = parseHmsSeconds(extractTag(posXml, "RelTime"))
            speaker.durationSec = parseHmsSeconds(extractTag(posXml, "TrackDuration"))

            val rawArtPath = extractTag(decodedMeta, "upnp:albumArtURI").ifEmpty {
                extractTag(decodedMeta, "r:albumArtURI")
            }
            val artPath = unescapeXml(rawArtPath).replace("&amp;", "&")
            if (artPath.isNotEmpty()) {
                val fullArtUrl = if (artPath.startsWith("http")) artPath else "http://${speaker.ip}:$SONOS_PORT$artPath"
                if (fullArtUrl != speaker.artUrl || speaker.artBitmap == null) {
                    speaker.artUrl = fullArtUrl
                    speaker.artBitmap = fetchBitmap(fullArtUrl)
                }
            } else {
                speaker.artUrl = ""
                speaker.artBitmap = null
            }

            // Get Volume
            val volXml = sendSoap(
                ip = speaker.ip,
                endpoint = "/MediaRenderer/RenderingControl/Control",
                service = "RenderingControl:1",
                action = "GetVolume",
                bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel>"
            )
            if (volXml != null) {
                val volStr = extractTag(volXml, "CurrentVolume")
                speaker.volume = volStr.toIntOrNull() ?: speaker.volume
            }

            if (isTransportPlaying) {
                foundPlayingSpeaker = speaker
                break
            } else if (speaker.ip == activeSpeakerIp) {
                foundPausedSpeaker = speaker
            }
        }

        if (foundPlayingSpeaker != null) {
            val current = MediaMonitor.currentState
            val localIsPlaying = current.isPlaying && !current.source.contains("Sonos", ignoreCase = true)
            if (localIsPlaying) {
                // Do not hijack active local playback (e.g. Spotify playing on Portal)
                return
            }
            activeSpeakerIp = foundPlayingSpeaker.ip
            wasPlayingSonos = true
            fetchPlayModeAndSleepTimer(foundPlayingSpeaker)
            val isShuffle = foundPlayingSpeaker.playMode.contains("SHUFFLE", ignoreCase = true)
            val isRepeat = foundPlayingSpeaker.playMode.contains("REPEAT", ignoreCase = true)
            MediaMonitor.update(
                isPlaying = true,
                title = foundPlayingSpeaker.title,
                artist = foundPlayingSpeaker.artist,
                album = foundPlayingSpeaker.album,
                art = foundPlayingSpeaker.artBitmap,
                source = "Sonos",
                deviceName = "${foundPlayingSpeaker.roomName} Sonos",
                volume = foundPlayingSpeaker.volume,
                elapsedSec = foundPlayingSpeaker.elapsedSec,
                durationSec = foundPlayingSpeaker.durationSec,
                subLabel = detectSourceSubLabel(foundPlayingSpeaker.trackUri),
                groupLabel = getActiveGroupLabel(),
                shuffleEnabled = isShuffle,
                repeatEnabled = isRepeat,
                sleepTimerSec = foundPlayingSpeaker.sleepTimerSec,
                canSeek = foundPlayingSpeaker.durationSec > 0 && !isVirtualLineInUri(foundPlayingSpeaker.trackUri),
                trackUri = foundPlayingSpeaker.trackUri,
                sonosMeta = foundPlayingSpeaker.trackMetaXml
            )
        } else if (wasPlayingSonos && activeSpeakerIp != null && foundPausedSpeaker != null && foundPausedSpeaker.title.isNotEmpty()) {
            // Sonos was actively streaming and just transitioned to paused; report once
            wasPlayingSonos = false
            val isShuffle = foundPausedSpeaker.playMode.contains("SHUFFLE", ignoreCase = true)
            val isRepeat = foundPausedSpeaker.playMode.contains("REPEAT", ignoreCase = true)
            MediaMonitor.update(
                isPlaying = false,
                title = foundPausedSpeaker.title,
                artist = foundPausedSpeaker.artist,
                album = foundPausedSpeaker.album,
                art = foundPausedSpeaker.artBitmap,
                source = "Sonos",
                deviceName = "${foundPausedSpeaker.roomName} Sonos",
                volume = foundPausedSpeaker.volume,
                elapsedSec = foundPausedSpeaker.elapsedSec,
                durationSec = foundPausedSpeaker.durationSec,
                subLabel = detectSourceSubLabel(foundPausedSpeaker.trackUri),
                groupLabel = getActiveGroupLabel(),
                shuffleEnabled = isShuffle,
                repeatEnabled = isRepeat,
                sleepTimerSec = foundPausedSpeaker.sleepTimerSec,
                canSeek = foundPausedSpeaker.durationSec > 0 && !isVirtualLineInUri(foundPausedSpeaker.trackUri),
                trackUri = foundPausedSpeaker.trackUri,
                sonosMeta = foundPausedSpeaker.trackMetaXml
            )
        } else if (wasPlayingSonos && activeSpeakerIp != null) {
            // Sonos was playing, but now stopped completely / empty track
            wasPlayingSonos = false
            val lastState = MediaMonitor.currentState
            if (lastState.isPlaying && lastState.source.contains("Sonos", ignoreCase = true)) {
                MediaMonitor.update(
                    isPlaying = false,
                    title = lastState.title,
                    artist = lastState.artist,
                    album = lastState.album,
                    art = lastState.art,
                    source = lastState.source,
                    deviceName = lastState.deviceName,
                    volume = lastState.volume,
                    elapsedSec = lastState.elapsedSec,
                    durationSec = lastState.durationSec,
                    subLabel = lastState.subLabel,
                    groupLabel = lastState.groupLabel,
                    shuffleEnabled = lastState.shuffleEnabled,
                    repeatEnabled = lastState.repeatEnabled,
                    sleepTimerSec = 0,
                    canSeek = lastState.canSeek,
                    trackUri = lastState.trackUri
                )
            }
        }
    }

    private fun fetchPlayModeAndSleepTimer(speaker: Speaker) {
        val tsXml = sendSoap(
            ip = speaker.ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "GetTransportSettings",
            bodyXml = "<InstanceID>0</InstanceID>"
        )
        if (tsXml != null) {
            val pm = extractTag(tsXml, "PlayMode").uppercase()
            if (pm.isNotEmpty()) speaker.playMode = pm
        }
        val sleepXml = sendSoap(
            ip = speaker.ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "GetRemainingSleepTimerDuration",
            bodyXml = "<InstanceID>0</InstanceID>"
        )
        if (sleepXml != null) {
            val rem = extractTag(sleepXml, "RemainingSleepTimerDuration")
            speaker.sleepTimerSec = parseHmsSeconds(rem)
        }
    }

    fun play(ip: String) {
        sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Play",
            bodyXml = "<InstanceID>0</InstanceID><Speed>1</Speed>"
        )
    }

    fun pause(ip: String) {
        sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Pause",
            bodyXml = "<InstanceID>0</InstanceID>"
        )
    }

    fun next(ip: String) {
        sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Next",
            bodyXml = "<InstanceID>0</InstanceID>"
        )
    }

    fun prev(ip: String) {
        sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Previous",
            bodyXml = "<InstanceID>0</InstanceID>"
        )
    }

    fun setVolume(ip: String, volume: Int) {
        val safe = volume.coerceIn(0, 100)
        speakers[ip]?.volume = safe
        sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/RenderingControl/Control",
            service = "RenderingControl:1",
            action = "SetVolume",
            bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$safe</DesiredVolume>"
        )
    }

    fun setSpeakerVolumeAsync(ip: String, volume: Int) {
        actionExecutor.execute { setVolume(ip, volume) }
    }

    private fun setActiveGroupVolume(volume: Int) {
        val ip = activeSpeakerIp ?: speakers.keys.firstOrNull() ?: return
        val safe = volume.coerceIn(0, 100)
        val spk = speakers[ip]
        val hasMembers = spk != null && spk.uuid.isNotEmpty() &&
            speakers.values.count { !it.coordinatorUuid.isEmpty() && it.coordinatorUuid == spk.coordinatorUuid } > 1
        if (hasMembers) {
            val res = sendSoap(
                ip = ip,
                endpoint = "/MediaRenderer/GroupRenderingControl/Control",
                service = "GroupRenderingControl:1",
                action = "SetGroupVolume",
                bodyXml = "<InstanceID>0</InstanceID><DesiredVolume>$safe</DesiredVolume>"
            )
            if (res != null) return
        }
        setVolume(ip, safe)
    }

    fun seekToSeconds(ip: String, seconds: Int) {
        val target = formatHmsSeconds(seconds.coerceAtLeast(0))
        sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Seek",
            bodyXml = "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$target</Target>"
        )
    }

    fun toggleShuffle(ip: String) {
        val spk = speakers[ip] ?: return
        val cur = spk.playMode.uppercase()
        val hasRepeat = cur.contains("REPEAT")
        val nextShuffle = !cur.contains("SHUFFLE")
        val targetMode = when {
            nextShuffle && hasRepeat -> "SHUFFLE"
            nextShuffle -> "SHUFFLE_NOREPEAT"
            hasRepeat -> "REPEAT_ALL"
            else -> "NORMAL"
        }
        setPlayMode(ip, targetMode)
    }

    fun toggleRepeat(ip: String) {
        val spk = speakers[ip] ?: return
        val cur = spk.playMode.uppercase()
        val hasShuffle = cur.contains("SHUFFLE")
        val nextRepeat = !cur.contains("REPEAT")
        val targetMode = when {
            hasShuffle && nextRepeat -> "SHUFFLE"
            hasShuffle -> "SHUFFLE_NOREPEAT"
            nextRepeat -> "REPEAT_ALL"
            else -> "NORMAL"
        }
        setPlayMode(ip, targetMode)
    }

    private fun setPlayMode(ip: String, mode: String) {
        speakers[ip]?.playMode = mode
        sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "SetPlayMode",
            bodyXml = "<InstanceID>0</InstanceID><NewPlayMode>$mode</NewPlayMode>"
        )
        val cur = MediaMonitor.currentState
        if (cur.source.contains("Sonos", ignoreCase = true)) {
            MediaMonitor.update(
                isPlaying = cur.isPlaying,
                title = cur.title,
                artist = cur.artist,
                album = cur.album,
                art = cur.art,
                source = cur.source,
                deviceName = cur.deviceName,
                volume = cur.volume,
                elapsedSec = cur.elapsedSec,
                durationSec = cur.durationSec,
                subLabel = cur.subLabel,
                groupLabel = cur.groupLabel,
                shuffleEnabled = mode.contains("SHUFFLE"),
                repeatEnabled = mode.contains("REPEAT"),
                sleepTimerSec = cur.sleepTimerSec,
                canSeek = cur.canSeek,
                trackUri = cur.trackUri
            )
        }
    }

    fun cycleSleepTimer(ip: String) {
        val spk = speakers[ip] ?: return
        val curMin = spk.sleepTimerSec / 60
        val nextMin = when {
            curMin <= 0 -> 15
            curMin <= 16 -> 30
            curMin <= 31 -> 60
            else -> 0
        }
        val durationArg = if (nextMin == 0) "" else formatHmsSeconds(nextMin * 60)
        spk.sleepTimerSec = nextMin * 60
        sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "ConfigureSleepTimer",
            bodyXml = "<InstanceID>0</InstanceID><NewSleepTimerDuration>$durationArg</NewSleepTimerDuration>"
        )
        val cur = MediaMonitor.currentState
        if (cur.source.contains("Sonos", ignoreCase = true)) {
            MediaMonitor.update(
                isPlaying = cur.isPlaying,
                title = cur.title,
                artist = cur.artist,
                album = cur.album,
                art = cur.art,
                source = cur.source,
                deviceName = cur.deviceName,
                volume = cur.volume,
                elapsedSec = cur.elapsedSec,
                durationSec = cur.durationSec,
                subLabel = cur.subLabel,
                groupLabel = cur.groupLabel,
                shuffleEnabled = cur.shuffleEnabled,
                repeatEnabled = cur.repeatEnabled,
                sleepTimerSec = nextMin * 60,
                canSeek = cur.canSeek,
                trackUri = cur.trackUri
            )
        }
    }

    fun hasDiscoveredSpeakers(): Boolean = speakers.isNotEmpty()

    fun getActiveGroupLabel(): String {
        val activeIp = activeSpeakerIp
        val active = activeIp?.let { speakers[it] } ?: speakers.values.firstOrNull { it.isPlaying } ?: return "Sonos"
        val coord = active.coordinatorUuid.ifEmpty { active.uuid }
        if (coord.isEmpty()) return active.roomName
        val members = speakers.values.filter { it.coordinatorUuid == coord || it.uuid == coord }
            .sortedByDescending { it.isCoordinator }
        if (members.size <= 1) return active.roomName
        val others = members.filter { it.ip != active.ip }.joinToString(", ") { it.roomName }
        return if (others.isNotEmpty()) "${active.roomName} + $others (${members.size})" else active.roomName
    }

    fun getSpeakersSnapshot(): List<SpeakerSummary> {
        val activeIp = activeSpeakerIp
        val active = activeIp?.let { speakers[it] } ?: speakers.values.firstOrNull { it.isPlaying }
        val activeCoord = active?.let { it.coordinatorUuid.ifEmpty { it.uuid } } ?: ""
        return speakers.values.map { s ->
            val joined = activeCoord.isNotEmpty() && (s.coordinatorUuid == activeCoord || s.uuid == activeCoord)
            val sub = when {
                s.ip == activeIp || (s.isCoordinator && s.isPlaying) -> "Coordinator · Playing"
                joined -> "Grouped"
                s.isPlaying -> "Playing separately"
                else -> "Idle"
            }
            SpeakerSummary(
                ip = s.ip,
                uuid = s.uuid,
                roomName = s.roomName,
                isCoordinator = s.ip == activeIp || (s.isCoordinator && joined),
                isJoinedToActive = joined,
                isPlaying = s.isPlaying,
                volume = s.volume,
                subtitle = sub,
            )
        }.sortedWith(compareByDescending<SpeakerSummary> { it.isCoordinator }.thenByDescending { it.isJoinedToActive }.thenBy { it.roomName })
    }

    fun refreshSpeakersAndVolumes(onResult: (List<SpeakerSummary>) -> Unit) {
        actionExecutor.execute {
            refreshTopologyInternal()
            for ((_, s) in speakers) {
                val volXml = sendSoap(
                    ip = s.ip,
                    endpoint = "/MediaRenderer/RenderingControl/Control",
                    service = "RenderingControl:1",
                    action = "GetVolume",
                    bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel>"
                )
                if (volXml != null) {
                    s.volume = extractTag(volXml, "CurrentVolume").toIntOrNull() ?: s.volume
                }
            }
            val snap = getSpeakersSnapshot()
            mainHandler.post { onResult(snap) }
        }
    }

    fun joinSpeakerToActive(targetIp: String, onDone: (() -> Unit)? = null) {
        actionExecutor.execute {
            val activeIp = activeSpeakerIp ?: speakers.keys.firstOrNull()
            val activeSpk = activeIp?.let { speakers[it] }
            val coordUuid = activeSpk?.coordinatorUuid?.ifEmpty { activeSpk.uuid } ?: ""
            if (coordUuid.isNotEmpty() && targetIp != activeIp) {
                sendSoap(
                    ip = targetIp,
                    endpoint = "/MediaRenderer/AVTransport/Control",
                    service = "AVTransport:1",
                    action = "SetAVTransportURI",
                    bodyXml = "<InstanceID>0</InstanceID><CurrentURI>x-rincon:${escapeXml(coordUuid)}</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>"
                )
                refreshTopologyInternal()
            }
            mainHandler.post { onDone?.invoke() }
        }
    }

    fun leaveGroup(targetIp: String, onDone: (() -> Unit)? = null) {
        actionExecutor.execute {
            sendSoap(
                ip = targetIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "BecomeCoordinatorOfStandaloneGroup",
                bodyXml = "<InstanceID>0</InstanceID>"
            )
            refreshTopologyInternal()
            mainHandler.post { onDone?.invoke() }
        }
    }

    fun browseQueue(count: Int = 25, onResult: (List<BrowseItem>) -> Unit) {
        browseContentDirectory("Q:0", count.coerceIn(1, 25), onResult)
    }

    fun browseFavorites(count: Int = 25, onResult: (List<BrowseItem>) -> Unit) {
        actionExecutor.execute {
            val ip = activeSpeakerIp ?: speakers.keys.firstOrNull()
            if (ip == null) {
                mainHandler.post { onResult(emptyList()) }
                return@execute
            }
            val favs = browseContentDirectorySync(ip, "FV:2", count.coerceIn(1, 25))
            val combined = if (favs.isNotEmpty()) favs else browseContentDirectorySync(ip, "SQ:", count.coerceIn(1, 25))
            mainHandler.post { onResult(combined) }
        }
    }

    private fun browseContentDirectory(objectId: String, count: Int, onResult: (List<BrowseItem>) -> Unit) {
        actionExecutor.execute {
            val ip = activeSpeakerIp ?: speakers.keys.firstOrNull()
            val items = if (ip != null) browseContentDirectorySync(ip, objectId, count) else emptyList()
            mainHandler.post { onResult(items) }
        }
    }

    private fun browseContentDirectorySync(ip: String, objectId: String, count: Int): List<BrowseItem> {
        val resp = sendSoap(
            ip = ip,
            endpoint = "/MediaServer/ContentDirectory/Control",
            service = "ContentDirectory:1",
            action = "Browse",
            bodyXml = "<ObjectID>${escapeXml(objectId)}</ObjectID>" +
                "<BrowseFlag>BrowseDirectChildren</BrowseFlag>" +
                "<Filter>*</Filter>" +
                "<StartingIndex>0</StartingIndex>" +
                "<RequestedCount>$count</RequestedCount>" +
                "<SortCriteria></SortCriteria>"
        ) ?: return emptyList()
        val rawResult = extractTag(resp, "Result")
        if (rawResult.isEmpty()) return emptyList()
        return parseDidlBrowseItems(unescapeXml(rawResult), ip)
    }

    fun jumpToQueueTrackAsync(trackNumber1Based: Int) {
        actionExecutor.execute {
            val ip = activeSpeakerIp ?: speakers.keys.firstOrNull() ?: return@execute
            sendSoap(
                ip = ip,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "Seek",
                bodyXml = "<InstanceID>0</InstanceID><Unit>TRACK_NR</Unit><Target>${trackNumber1Based.coerceAtLeast(1)}</Target>"
            )
            play(ip)
        }
    }

    fun playUriAsync(uri: String, metaXml: String = "") {
        if (uri.isBlank()) return
        actionExecutor.execute {
            val ip = activeSpeakerIp ?: speakers.keys.firstOrNull() ?: return@execute
            val spk = speakers[ip]
            if (isQueueableFavoriteUri(uri) && spk != null && spk.uuid.isNotEmpty()) {
                val addRes = sendSoap(
                    ip = ip,
                    endpoint = "/MediaRenderer/AVTransport/Control",
                    service = "AVTransport:1",
                    action = "AddURIToQueue",
                    bodyXml = "<InstanceID>0</InstanceID>" +
                        "<EnqueuedURI>${escapeXml(uri)}</EnqueuedURI>" +
                        "<EnqueuedURIMetaData>${escapeXml(metaXml)}</EnqueuedURIMetaData>" +
                        "<DesiredFirstTrackNumberEnqueued>0</DesiredFirstTrackNumberEnqueued>" +
                        "<EnqueueAsNext>1</EnqueueAsNext>"
                )
                val firstTrack = addRes?.let { extractTag(it, "FirstTrackNumberEnqueued").toIntOrNull() } ?: 0
                val coordUuid = spk.coordinatorUuid.ifEmpty { spk.uuid }
                sendSoap(
                    ip = ip,
                    endpoint = "/MediaRenderer/AVTransport/Control",
                    service = "AVTransport:1",
                    action = "SetAVTransportURI",
                    bodyXml = "<InstanceID>0</InstanceID><CurrentURI>x-rincon-queue:${escapeXml(coordUuid)}#0</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>"
                )
                if (firstTrack > 0) {
                    sendSoap(
                        ip = ip,
                        endpoint = "/MediaRenderer/AVTransport/Control",
                        service = "AVTransport:1",
                        action = "Seek",
                        bodyXml = "<InstanceID>0</InstanceID><Unit>TRACK_NR</Unit><Target>$firstTrack</Target>"
                    )
                }
                play(ip)
            } else {
                sendSoap(
                    ip = ip,
                    endpoint = "/MediaRenderer/AVTransport/Control",
                    service = "AVTransport:1",
                    action = "SetAVTransportURI",
                    bodyXml = "<InstanceID>0</InstanceID>" +
                        "<CurrentURI>${escapeXml(uri)}</CurrentURI>" +
                        "<CurrentURIMetaData>${escapeXml(metaXml)}</CurrentURIMetaData>"
                )
                play(ip)
            }
        }
    }

    private fun refreshTopologyInternal() {
        val probeIp = activeSpeakerIp ?: speakers.keys.firstOrNull() ?: return
        val xml = sendSoap(
            ip = probeIp,
            endpoint = "/ZoneGroupTopology/Control",
            service = "ZoneGroupTopology:1",
            action = "GetZoneGroupState",
            bodyXml = ""
        ) ?: return
        val rawState = extractTag(xml, "ZoneGroupState")
        if (rawState.isEmpty()) return
        val groups = parseZoneGroupStateXml(unescapeXml(rawState))
        for (g in groups) {
            for (m in g.members) {
                if (m.invisible || m.ip.isEmpty()) continue
                val existing = speakers[m.ip] ?: Speaker(ip = m.ip).also { speakers[m.ip] = it }
                if (m.zoneName.isNotEmpty()) existing.roomName = m.zoneName
                if (m.uuid.isNotEmpty()) existing.uuid = m.uuid
                existing.coordinatorUuid = g.coordinatorUuid
                existing.isCoordinator = (m.uuid == g.coordinatorUuid)
                existing.lastUpdated = System.currentTimeMillis()
            }
        }
    }

    private fun sendSoap(
        ip: String,
        endpoint: String,
        service: String,
        action: String,
        bodyXml: String
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://$ip:$SONOS_PORT$endpoint")
            conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 2500
            conn.readTimeout = 2500
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            conn.setRequestProperty("SOAPACTION", "\"urn:schemas-upnp-org:service:$service#$action\"")

            val envelope = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:$action xmlns:u=\"urn:schemas-upnp-org:service:$service\">" +
                bodyXml +
                "</u:$action></s:Body></s:Envelope>").toByteArray(Charsets.UTF_8)

            conn.outputStream.use { it.write(envelope) }

            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun fetchBitmap(urlStr: String): Bitmap? {
        artCache.get(urlStr)?.let { cached ->
            if (!cached.isRecycled) return cached
        }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PortalFrame/1.0")
                connectTimeout = 3500
                readTimeout = 4500
            }
            if (conn.responseCode in 200..299) {
                val decoded = conn.inputStream.use { stream ->
                    MediaMonitor.decodeDownsampledBitmap(stream, MAX_ART_DIM_PX)
                }
                if (decoded != null) {
                    artCache.put(urlStr, decoded)
                }
                decoded
            } else null
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    internal fun isTvOrAuxUri(uri: String): Boolean {
        val lower = uri.lowercase()
        return lower.contains("x-sonos-htastream") ||
            lower.contains(":spdif") ||
            lower.contains("x-rincon:") ||
            lower.contains("x-rincon-stream") ||
            lower.contains("x-rincon-audiodoc") ||
            (lower.contains("x-sonos-http") && lower.contains("linein")) ||
            lower.startsWith("netbios:")
    }

    internal fun detectSourceSubLabel(trackUri: String): String {
        val lower = trackUri.lowercase()
        return when {
            lower.contains("x-sonos-vli") && lower.contains("airplay") -> "AirPlay → Sonos"
            lower.contains("x-sonos-vli") -> "Cast · Sonos"
            lower.contains("spotify") || lower.contains("sid=9") || lower.contains("sid=12") -> "Spotify · Sonos"
            lower.contains("apple") || lower.contains("sid=204") -> "Apple Music · Sonos"
            lower.contains("x-sonosapi-stream") || lower.contains("x-sonosapi-radio") || lower.contains("sid=254") -> "Radio · Sonos"
            else -> "Sonos"
        }
    }

    internal fun isQueueableFavoriteUri(uri: String): Boolean {
        val lower = uri.trim().lowercase()
        if (lower.isEmpty()) return false
        if (lower.startsWith("x-sonosapi-stream:") ||
            lower.startsWith("x-sonosapi-hls:") ||
            lower.startsWith("x-sonosapi-radio:") ||
            lower.startsWith("hls-radio:") ||
            lower.startsWith("aac:")
        ) {
            return false
        }
        return lower.startsWith("x-rincon-cpcontainer:") ||
            lower.startsWith("x-sonos-spotify:") ||
            lower.startsWith("x-sonos-http:") ||
            lower.startsWith("x-file-cifs:") ||
            lower.contains(":playlist:") ||
            lower.contains(":album:")
    }

    internal fun parseHmsSeconds(hms: String?): Int {
        val clean = hms?.trim().orEmpty()
        if (clean.isEmpty() || clean.equals("NOT_IMPLEMENTED", ignoreCase = true)) return 0
        val parts = clean.split(":")
        return try {
            when (parts.size) {
                3 -> parts[0].toInt() * 3600 + parts[1].toInt() * 60 + parts[2].toInt()
                2 -> parts[0].toInt() * 60 + parts[1].toInt()
                else -> 0
            }.coerceAtLeast(0)
        } catch (_: Exception) {
            0
        }
    }

    internal fun formatHmsSeconds(seconds: Int): String {
        val safe = seconds.coerceAtLeast(0)
        val h = safe / 3600
        val m = (safe % 3600) / 60
        val s = safe % 60
        return "%02d:%02d:%02d".format(java.util.Locale.US, h, m, s)
    }

    internal fun parseZoneGroupStateXml(xml: String): List<ZoneGroupInfo> {
        val groups = ArrayList<ZoneGroupInfo>()
        val groupRegex = Regex("""<ZoneGroup\b([^>]*)>(.*?)</ZoneGroup>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val memberRegex = Regex("""<ZoneGroupMember\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
        for (gm in groupRegex.findAll(xml)) {
            val gAttrs = gm.groupValues[1]
            val gBody = gm.groupValues[2]
            val coord = extractXmlAttr(gAttrs, "Coordinator")
            if (coord.isEmpty()) continue
            val members = ArrayList<ZoneGroupMemberInfo>()
            for (mm in memberRegex.findAll(gBody)) {
                val mAttrs = mm.groupValues[1]
                val uuid = extractXmlAttr(mAttrs, "UUID")
                val zoneName = extractXmlAttr(mAttrs, "ZoneName")
                val location = extractXmlAttr(mAttrs, "Location")
                val invisible = extractXmlAttr(mAttrs, "Invisible") == "1"
                val ip = Regex("""https?://([^/:]+):""", RegexOption.IGNORE_CASE).find(location)?.groupValues?.get(1) ?: ""
                if (uuid.isNotEmpty()) {
                    members.add(ZoneGroupMemberInfo(uuid = uuid, zoneName = zoneName, ip = ip, invisible = invisible))
                }
            }
            if (members.isNotEmpty()) {
                groups.add(ZoneGroupInfo(coordinatorUuid = coord, members = members))
            }
        }
        return groups
    }

    internal fun parseDidlBrowseItems(didlXml: String, speakerIp: String): List<BrowseItem> {
        val items = ArrayList<BrowseItem>()
        val nodeRegex = Regex("""<(item|container)\b([^>]*)>(.*?)</\1>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        var idx = 1
        for (m in nodeRegex.findAll(didlXml)) {
            val attrs = m.groupValues[2]
            val body = m.groupValues[3]
            val id = extractXmlAttr(attrs, "id")
            val title = extractMetadataTag(body, "dc:title")
            if (title.isEmpty()) continue
            val creator = extractMetadataTag(body, "dc:creator")
                .ifEmpty { extractMetadataTag(body, "upnp:artist") }
                .ifEmpty { extractMetadataTag(body, "r:albumArtist") }
                .ifEmpty { extractMetadataTag(body, "r:description") }
            val uri = unescapeXml(extractTag(body, "res").trim())
            val resMd = unescapeXml(extractTag(body, "r:resMD").trim())
            val rawArt = unescapeXml(extractTag(body, "upnp:albumArtURI").ifEmpty { extractTag(body, "r:albumArtURI") })
            val fullArt = when {
                rawArt.isEmpty() -> ""
                rawArt.startsWith("http", ignoreCase = true) -> rawArt
                speakerIp.isNotEmpty() -> "http://$speakerIp:$SONOS_PORT$rawArt"
                else -> rawArt
            }
            val fullMeta = resMd.ifEmpty { "<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\">${m.value}</DIDL-Lite>" }
            items.add(
                BrowseItem(
                    id = id.ifEmpty { "item_$idx" },
                    title = title,
                    subtitle = creator.ifEmpty { "Sonos" },
                    uri = uri,
                    metaXml = fullMeta,
                    artUrl = fullArt,
                    trackNumber = idx
                )
            )
            idx++
        }
        return items
    }

    private fun extractXmlAttr(attrs: String, name: String): String {
        val m = Regex("""\b$name="([^"]*)"""", RegexOption.IGNORE_CASE).find(attrs)
        return m?.groupValues?.get(1)?.trim() ?: ""
    }

    private fun escapeXml(text: String): String {
        return text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    internal fun isVirtualLineInUri(uri: String): Boolean {
        return uri.lowercase().contains("x-sonos-vli")
    }

    internal fun shouldIgnoreTrack(
        trackUri: String,
        trackTitle: String,
        isTransportPlaying: Boolean
    ): Boolean {
        if (isTvOrAuxUri(trackUri) || isDummyTitle(trackTitle)) {
            return true
        }
        // Sonos AirPlay / virtual line-in sessions often linger in PAUSED_PLAYBACK after disconnect;
        // accept them while actively playing/transitioning with real metadata, but ignore paused leftovers.
        return isVirtualLineInUri(trackUri) && !isTransportPlaying
    }

    internal fun isDummyTitle(title: String): Boolean {
        val t = title.trim()
        return t.isEmpty() ||
            t.equals("TV", ignoreCase = true) ||
            t.equals("Audio In", ignoreCase = true) ||
            t.equals("Line-in", ignoreCase = true) ||
            t.equals("Line In", ignoreCase = true) ||
            t.equals("NOT_IMPLEMENTED", ignoreCase = true) ||
            t.equals("Playing on Sonos", ignoreCase = true) ||
            t.equals("Sonos", ignoreCase = true) ||
            t.equals("Silence", ignoreCase = true)
    }

    internal fun extractTag(xml: String, tag: String): String {
        val open = "<$tag"
        val close = "</$tag>"
        var searchFrom = 0
        while (searchFrom < xml.length) {
            val startIdx = xml.indexOf(open, searchFrom)
            if (startIdx == -1) return ""
            val boundaryIdx = startIdx + open.length
            if (boundaryIdx >= xml.length) return ""
            val boundaryChar = xml[boundaryIdx]
            if (boundaryChar != '>' && !boundaryChar.isWhitespace() && boundaryChar != '/') {
                searchFrom = boundaryIdx
                continue
            }
            val closeGt = xml.indexOf('>', boundaryIdx)
            if (closeGt == -1) return ""
            if (closeGt > boundaryIdx && xml[closeGt - 1] == '/') {
                searchFrom = closeGt + 1
                continue
            }
            val contentStart = closeGt + 1
            val endIdx = xml.indexOf(close, contentStart)
            if (endIdx == -1) return ""
            return xml.substring(contentStart, endIdx).trim()
        }
        return ""
    }

    internal fun extractMetadataTag(xml: String, tag: String): String {
        return cleanMetadataText(extractTag(xml, tag))
    }

    internal fun cleanMetadataText(raw: String): String {
        if (raw.isEmpty()) return ""
        var text = raw.trim()
        repeat(2) {
            val decoded = unescapeXml(text)
                .replace("&#39;", "'")
                .replace("&#x27;", "'", ignoreCase = true)
                .replace("&#38;", "&")
                .replace("&#x26;", "&", ignoreCase = true)
            if (decoded == text) return@repeat
            text = decoded
        }
        return text.trim()
    }

    internal fun sanitizeAlbumText(raw: String): String {
        val cleaned = cleanMetadataText(raw)
        if (cleaned.isEmpty()) return ""
        val lower = cleaned.lowercase()
        if (lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.contains("://") ||
            lower.contains("/getaa") ||
            lower.startsWith("x-sonos-") ||
            lower.startsWith("x-rincon-") ||
            cleaned.equals("NOT_IMPLEMENTED", ignoreCase = true)
        ) {
            return ""
        }
        return cleaned
    }

    private fun unescapeXml(text: String): String {
        return text.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
    }
}
