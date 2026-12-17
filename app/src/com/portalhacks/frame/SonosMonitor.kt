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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.roundToInt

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
    private const val LIBRARY_CACHE_TTL_MS = 45_000L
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
        var audioQuality: String = "",
        var queueTrackNumber: Int = 0,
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
    @Volatile
    private var stoppedPollStreak: Int = 0

    private val actionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Sonos-Action").apply { isDaemon = true }
    }
    private val resolveExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "Sonos-Resolve").apply { isDaemon = true }
    }
    private val volumeThreadIdx = AtomicInteger(1)
    private val volumePool = Executors.newFixedThreadPool(6) { r ->
        Thread(r, "sonos-vol-${volumeThreadIdx.getAndIncrement()}").apply { isDaemon = true }
    }
    private val pendingGroupVolume = AtomicInteger(-1)
    private val volumeWorkerRunning = AtomicBoolean(false)
    private val groupVolumeSnapshot = ConcurrentHashMap<String, Int>()
    @Volatile
    private var snapshotGroupKey: String = ""
    @Volatile
    private var groupMuted: Boolean = false
    private val needUnmuteOnNextVol = AtomicBoolean(false)
    private val artCache = LruCache<String, Bitmap>(10)
    @Volatile
    var onSpeakersDiscovered: (() -> Unit)? = null
    @Volatile
    private var cachedFavorites: List<BrowseItem> = emptyList()
    @Volatile
    private var cachedQueue: List<BrowseItem> = emptyList()
    @Volatile
    private var lastLibraryWarmMs: Long = 0L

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
                when (action) {
                    "volume" -> if (arg is Int) scheduleActiveGroupVolume(arg)
                    "mute_set" -> if (arg is Boolean) {
                        volumePool.execute { setActiveGroupMute(arg) }
                    }
                    else -> actionExecutor.execute {
                        when (action) {
                            "play_pause" -> {
                                val spk = speakers[ip]
                                if (spk?.isPlaying == true) pause(ip) else play(ip)
                            }
                            "next" -> next(ip)
                            "prev" -> prev(ip)
                            "seek" -> if (arg is Int) seekToSeconds(ip, arg)
                            "toggle_shuffle" -> toggleShuffle(ip)
                            "toggle_repeat" -> toggleRepeat(ip)
                            "cycle_sleep" -> cycleSleepTimer(ip)
                        }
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
                warmLibraryCachesSync(force = false)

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
        onSpeakersDiscovered = null
        cachedFavorites = emptyList()
        cachedQueue = emptyList()
        lastLibraryWarmMs = 0L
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
                        onSpeakersDiscovered?.invoke()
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

    internal fun httpBaseForIp(ip: String): String =
        if (ip.contains(':')) "http://$ip" else "http://$ip:$SONOS_PORT"

    private fun resolveSpeakerRoomName(speaker: Speaker) {
        resolveExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("${httpBaseForIp(speaker.ip)}/xml/device_description.xml")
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
                    onSpeakersDiscovered?.invoke()
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun pollSpeakers() {
        if (speakers.isEmpty()) return
        MediaDiagnostics.recordSonosPoll()

        if (pollCycleCount++ % 2 == 0) {
            refreshTopologyInternal()
        }

        // If local player on Portal is actively playing, don't override with Sonos
        val earlyCtrl = MediaMonitor.activeController
        if (earlyCtrl?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING) {
            MediaDiagnostics.recordSonosDefer("early_local_ctrl:${earlyCtrl.packageName}")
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
                bodyXml = "<InstanceID>0</InstanceID>",
                timeoutMs = 800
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
                speaker.audioQuality = ""
                speaker.queueTrackNumber = 0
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
                speaker.audioQuality = ""
                speaker.queueTrackNumber = 0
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
                speaker.audioQuality = ""
                speaker.queueTrackNumber = 0
                speaker.elapsedSec = 0
                speaker.durationSec = 0
                continue
            }

            // Valid music playback detected
            speaker.isPlaying = isTransportPlaying
            speaker.trackUri = trackUri
            speaker.trackMetaXml = decodedMeta
            speaker.audioQuality = extractAudioQualityBadge(decodedMeta, trackUri)
            speaker.queueTrackNumber = extractTag(posXml, "Track").toIntOrNull() ?: 0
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
                val fullArtUrl = if (artPath.startsWith("http")) artPath else "${httpBaseForIp(speaker.ip)}$artPath"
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
            val ctrlPlaying = MediaMonitor.activeController?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING
            val isSendspinActive = current.isPlaying &&
                MediaMonitor.classifySource(current.source, current.packageName) == MediaMonitor.PlaybackOrigin.SENDSPIN
            if (ctrlPlaying || isSendspinActive) {
                // Do not hijack active local playback (Spotify/AirPlay MediaController or Sendspin on Portal)
                val reason = if (ctrlPlaying) "playing_ctrl:${MediaMonitor.activeController?.packageName}" else "active_sendspin:${current.source}"
                MediaDiagnostics.recordSonosDefer(reason)
                return
            }
            MediaDiagnostics.clearSonosDefer()
            activeSpeakerIp = foundPlayingSpeaker.ip
            wasPlayingSonos = true
            stoppedPollStreak = 0
            fetchPlayModeAndSleepTimer(foundPlayingSpeaker)
            if (pendingGroupVolume.get() < 0) {
                for (m in getActiveGroupMembers()) {
                    if (m.ip != foundPlayingSpeaker.ip) {
                        val mVolXml = sendSoap(
                            ip = m.ip,
                            endpoint = "/MediaRenderer/RenderingControl/Control",
                            service = "RenderingControl:1",
                            action = "GetVolume",
                            bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel>",
                            timeoutMs = 1000
                        )
                        if (mVolXml != null) {
                            m.volume = extractTag(mVolXml, "CurrentVolume").toIntOrNull() ?: m.volume
                        }
                    }
                }
            }
            val groupAvgVol = getActiveGroupAverageVolume()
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
                volume = groupAvgVol,
                elapsedSec = foundPlayingSpeaker.elapsedSec,
                durationSec = foundPlayingSpeaker.durationSec,
                subLabel = detectSourceSubLabel(foundPlayingSpeaker.trackUri),
                groupLabel = getActiveGroupLabel(),
                shuffleEnabled = isShuffle,
                repeatEnabled = isRepeat,
                sleepTimerSec = foundPlayingSpeaker.sleepTimerSec,
                canSeek = foundPlayingSpeaker.durationSec > 0 && !isVirtualLineInUri(foundPlayingSpeaker.trackUri),
                trackUri = foundPlayingSpeaker.trackUri,
                sonosMeta = foundPlayingSpeaker.trackMetaXml,
                audioQuality = foundPlayingSpeaker.audioQuality
            )
        } else if (wasPlayingSonos && activeSpeakerIp != null && foundPausedSpeaker != null && foundPausedSpeaker.title.isNotEmpty()) {
            // Sonos was actively streaming and just transitioned to paused; report once
            wasPlayingSonos = false
            stoppedPollStreak = 0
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
                volume = getActiveGroupAverageVolume(),
                elapsedSec = foundPausedSpeaker.elapsedSec,
                durationSec = foundPausedSpeaker.durationSec,
                subLabel = detectSourceSubLabel(foundPausedSpeaker.trackUri),
                groupLabel = getActiveGroupLabel(),
                shuffleEnabled = isShuffle,
                repeatEnabled = isRepeat,
                sleepTimerSec = foundPausedSpeaker.sleepTimerSec,
                canSeek = foundPausedSpeaker.durationSec > 0 && !isVirtualLineInUri(foundPausedSpeaker.trackUri),
                trackUri = foundPausedSpeaker.trackUri,
                sonosMeta = foundPausedSpeaker.trackMetaXml,
                audioQuality = foundPausedSpeaker.audioQuality
            )
        } else if (foundPausedSpeaker == null) {
            // Sonos stopped completely, AirPlay disconnected, or all speakers idle
            val current = MediaMonitor.currentState
            if (current.source.contains("Sonos", ignoreCase = true) && (current.isPlaying || current.title.isNotEmpty())) {
                if (wasPlayingSonos) {
                    wasPlayingSonos = false
                    stoppedPollStreak = 1
                    if (current.isPlaying) {
                        MediaMonitor.update(
                            isPlaying = false,
                            title = current.title,
                            artist = current.artist,
                            album = current.album,
                            art = current.art,
                            source = current.source,
                            deviceName = current.deviceName,
                            volume = current.volume,
                            elapsedSec = current.elapsedSec,
                            durationSec = current.durationSec,
                            subLabel = current.subLabel,
                            groupLabel = current.groupLabel,
                            shuffleEnabled = current.shuffleEnabled,
                            repeatEnabled = current.repeatEnabled,
                            sleepTimerSec = 0,
                            canSeek = current.canSeek,
                            trackUri = current.trackUri
                        )
                    }
                } else {
                    stoppedPollStreak++
                    MediaDiagnostics.record("SonosMonitor", "stopped_streak", "streak=$stoppedPollStreak title='${current.title}'")
                    if (stoppedPollStreak >= 2) {
                        stoppedPollStreak = 0
                        activeSpeakerIp = null
                        MediaDiagnostics.record("SonosMonitor", "stopped_clear", "cleared stale Sonos playback")
                        MediaMonitor.clear()
                    }
                }
            } else {
                wasPlayingSonos = false
                stoppedPollStreak = 0
            }
        } else {
            stoppedPollStreak = 0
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
            bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$safe</DesiredVolume>",
            timeoutMs = 900
        )
    }

    fun setMute(ip: String, muted: Boolean) {
        val desired = if (muted) "1" else "0"
        sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/RenderingControl/Control",
            service = "RenderingControl:1",
            action = "SetMute",
            bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>$desired</DesiredMute>",
            timeoutMs = 900
        )
    }

    fun setSpeakerVolumeAsync(ip: String, volume: Int) {
        val safe = volume.coerceIn(0, 100)
        speakers[ip]?.volume = safe
        groupVolumeSnapshot[ip] = safe
        groupMuted = false
        volumePool.execute {
            if (safe > 0) setMute(ip, false)
            setVolume(ip, safe)
        }
    }

    fun getActiveGroupMembers(): List<Speaker> {
        val activeIp = activeSpeakerIp ?: speakers.keys.firstOrNull() ?: return emptyList()
        val active = speakers[activeIp] ?: return emptyList()
        val coord = active.coordinatorUuid.ifEmpty { active.uuid }
        if (coord.isEmpty()) return listOf(active)
        val joined = speakers.values.filter { it.coordinatorUuid == coord || it.uuid == coord }
        return if (joined.isNotEmpty()) joined else listOf(active)
    }

    fun getActiveGroupAverageVolume(): Int {
        val members = getActiveGroupMembers()
        if (members.isEmpty()) return 0
        return members.map { it.volume }.average().roundToInt().coerceIn(0, 100)
    }

    fun isGroupMutedNow(): Boolean = groupMuted

    private fun ensureGroupSnapshot(members: List<Speaker>): Map<String, Int> {
        val key = members.map { it.ip }.sorted().joinToString("|")
        if (key != snapshotGroupKey || groupVolumeSnapshot.size != members.size) {
            snapshotGroupKey = key
            groupVolumeSnapshot.clear()
            for (m in members) {
                groupVolumeSnapshot[m.ip] = m.volume.coerceIn(0, 100)
            }
        }
        return LinkedHashMap(groupVolumeSnapshot)
    }

    private fun scheduleActiveGroupVolume(volume: Int) {
        val safe = volume.coerceIn(0, 100)
        val members = getActiveGroupMembers()
        val snap = ensureGroupSnapshot(members)
        val targets = scaleGroupVolumes(snap, safe)
        for ((ip, target) in targets) {
            speakers[ip]?.volume = target
        }
        if (safe > 0 && groupMuted) {
            groupMuted = false
        }
        pendingGroupVolume.set(safe)
        if (volumeWorkerRunning.compareAndSet(false, true)) {
            volumePool.execute { drainPendingGroupVolume() }
        }
    }

    private fun drainPendingGroupVolume() {
        try {
            while (true) {
                val targetAvg = pendingGroupVolume.getAndSet(-1)
                if (targetAvg < 0) break
                val members = getActiveGroupMembers()
                val snap = ensureGroupSnapshot(members)
                val targets = scaleGroupVolumes(snap, targetAvg)
                val unmuteAll = targetAvg > 0 && needUnmuteOnNextVol.getAndSet(false)
                val latch = CountDownLatch(targets.size)
                for ((memberIp, memberVol) in targets) {
                    volumePool.execute {
                        try {
                            if (unmuteAll) setMute(memberIp, false)
                            setVolume(memberIp, memberVol)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                latch.await(1100, TimeUnit.MILLISECONDS)
            }
        } finally {
            volumeWorkerRunning.set(false)
            if (pendingGroupVolume.get() >= 0 && volumeWorkerRunning.compareAndSet(false, true)) {
                volumePool.execute { drainPendingGroupVolume() }
            }
        }
    }

    private fun setActiveGroupMute(muted: Boolean) {
        groupMuted = muted
        needUnmuteOnNextVol.set(muted)
        val members = getActiveGroupMembers()
        if (members.isEmpty()) return
        if (muted) {
            ensureGroupSnapshot(members)
        }
        val latch = CountDownLatch(members.size)
        for (m in members) {
            volumePool.execute {
                try {
                    setMute(m.ip, muted)
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await(1100, TimeUnit.MILLISECONDS)
    }

    fun normalizeGroupVolumeAsync(targetVolume: Int, onDone: ((List<SpeakerSummary>) -> Unit)? = null) {
        val safe = targetVolume.coerceIn(0, 100)
        groupMuted = safe == 0
        val members = getActiveGroupMembers()
        snapshotGroupKey = members.map { it.ip }.sorted().joinToString("|")
        groupVolumeSnapshot.clear()
        for (m in members) {
            m.volume = safe
            groupVolumeSnapshot[m.ip] = safe
        }
        volumePool.execute {
            val latch = CountDownLatch(members.size)
            for (m in members) {
                volumePool.execute {
                    try {
                        if (safe > 0) setMute(m.ip, false)
                        setVolume(m.ip, safe)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await(1200, TimeUnit.MILLISECONDS)
            val snap = getSpeakersSnapshot()
            mainHandler.post { onDone?.invoke(snap) }
        }
    }

    internal fun scaleGroupVolumes(snapshot: Map<String, Int>, targetAvg: Int): Map<String, Int> {
        if (snapshot.isEmpty()) return emptyMap()
        val safeTarget = targetAvg.coerceIn(0, 100)
        if (safeTarget == 0) return snapshot.mapValues { 0 }
        if (safeTarget == 100) return snapshot.mapValues { 100 }
        val snapAvg = snapshot.values.average()
        if (snapAvg <= 0.0) return snapshot.mapValues { safeTarget }
        val out = LinkedHashMap<String, Int>(snapshot.size)
        if (safeTarget <= snapAvg) {
            val ratio = safeTarget / snapAvg
            for ((ip, v) in snapshot) {
                out[ip] = (v * ratio).roundToInt().coerceIn(0, 100)
            }
        } else {
            val denom = (100.0 - snapAvg).coerceAtLeast(1.0)
            val t = ((safeTarget - snapAvg) / denom).coerceIn(0.0, 1.0)
            for ((ip, v) in snapshot) {
                out[ip] = (v + (100 - v) * t).roundToInt().coerceIn(0, 100)
            }
        }
        return out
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

    @JvmStatic
    fun deduplicateSpeakers(list: List<SpeakerSummary>): List<SpeakerSummary> {
        val seenUuids = HashSet<String>()
        val seenRooms = HashSet<String>()
        val out = ArrayList<SpeakerSummary>(list.size)
        for (s in list) {
            val uKey = s.uuid.trim()
            val rKey = s.roomName.trim().lowercase()
            if (uKey.isNotEmpty() && !seenUuids.add(uKey)) continue
            if (rKey.isNotEmpty() && !seenRooms.add(rKey)) continue
            out.add(s)
        }
        return out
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

    private fun preferredBrowseIp(): String? =
        activeSpeakerIp ?: speakers.values.firstOrNull { it.isCoordinator }?.ip ?: speakers.keys.firstOrNull()

    fun getCachedFavorites(): List<BrowseItem> = cachedFavorites

    fun getCachedQueue(): List<BrowseItem> = cachedQueue

    internal fun warmLibraryCachesSync(force: Boolean = false) {
        val ip = preferredBrowseIp() ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastLibraryWarmMs < LIBRARY_CACHE_TTL_MS) return
        lastLibraryWarmMs = now
        val q = browseContentDirectorySync(ip, "Q:0", 25, 0)
        if (q.isNotEmpty()) cachedQueue = q
        val favs = browseContentDirectorySync(ip, "FV:2", 25, 0)
            .ifEmpty { browseContentDirectorySync(ip, "SQ:", 25, 0) }
        if (favs.isNotEmpty()) cachedFavorites = favs
    }

    fun getActiveQueueTrackNumber(): Int {
        val ip = activeSpeakerIp ?: return 0
        return speakers[ip]?.queueTrackNumber ?: 0
    }

    fun browseQueue(count: Int = 25, onResult: (List<BrowseItem>) -> Unit) {
        actionExecutor.execute {
            val ip = preferredBrowseIp()
            val items = if (ip != null) browseContentDirectorySync(ip, "Q:0", count.coerceIn(1, 25), 0) else emptyList()
            if (items.isNotEmpty()) cachedQueue = items
            mainHandler.post { onResult(items) }
        }
    }

    fun browseUpcomingQueue(count: Int = 6, onResult: (List<BrowseItem>) -> Unit) {
        actionExecutor.execute {
            val items = browseUpcomingQueueSync(count)
            mainHandler.post { onResult(items) }
        }
    }

    internal fun browseUpcomingQueueSync(count: Int = 6): List<BrowseItem> {
        val ip = preferredBrowseIp() ?: return emptyList()
        val curTrack = (speakers[ip]?.queueTrackNumber ?: 0).coerceAtLeast(0)
        val startIdx = (curTrack - 1).coerceAtLeast(0)
        val items = browseContentDirectorySync(ip, "Q:0", count.coerceIn(1, 25), startIdx)
        MediaDiagnostics.recordSonosQueueFetch(items.size, curTrack, error = items.isEmpty() && curTrack > 0)
        return items
    }

    fun forcePollNow() {
        actionExecutor.execute {
            MediaDiagnostics.record("SonosMonitor", "manual_repoll", "triggered via diagnostics/remote")
            pollSpeakers()
            warmLibraryCachesSync(force = true)
        }
    }

    fun browseFavorites(count: Int = 25, onResult: (List<BrowseItem>) -> Unit) {
        actionExecutor.execute {
            val ip = preferredBrowseIp()
            if (ip == null) {
                mainHandler.post { onResult(emptyList()) }
                return@execute
            }
            val favs = browseContentDirectorySync(ip, "FV:2", count.coerceIn(1, 25))
            val combined = if (favs.isNotEmpty()) favs else browseContentDirectorySync(ip, "SQ:", count.coerceIn(1, 25))
            if (combined.isNotEmpty()) cachedFavorites = combined
            mainHandler.post { onResult(combined) }
        }
    }

    fun resumeOrPlayDefaultAsync() {
        actionExecutor.execute {
            val ip = preferredBrowseIp() ?: return@execute
            activeSpeakerIp = ip
            warmLibraryCachesSync(force = cachedQueue.isEmpty() && cachedFavorites.isEmpty())
            val firstFav = cachedFavorites.firstOrNull()
            if (cachedQueue.isNotEmpty() || firstFav == null) {
                MediaDiagnostics.record("SonosMonitor", "quick_resume_queue", "ip=$ip q=${cachedQueue.size}")
                play(ip)
            } else {
                MediaDiagnostics.record("SonosMonitor", "quick_play_fav", "ip=$ip title='${firstFav.title}'")
                playUriSync(ip, firstFav.uri, firstFav.metaXml)
            }
        }
    }

    private fun browseContentDirectorySync(
        ip: String,
        objectId: String,
        count: Int,
        startIndex: Int = 0,
    ): List<BrowseItem> {
        val resp = sendSoap(
            ip = ip,
            endpoint = "/MediaServer/ContentDirectory/Control",
            service = "ContentDirectory:1",
            action = "Browse",
            bodyXml = "<ObjectID>${escapeXml(objectId)}</ObjectID>" +
                "<BrowseFlag>BrowseDirectChildren</BrowseFlag>" +
                "<Filter>*</Filter>" +
                "<StartingIndex>${startIndex.coerceAtLeast(0)}</StartingIndex>" +
                "<RequestedCount>$count</RequestedCount>" +
                "<SortCriteria></SortCriteria>"
        ) ?: return emptyList()
        val rawResult = extractTag(resp, "Result")
        if (rawResult.isEmpty()) return emptyList()
        return parseDidlBrowseItems(unescapeXml(rawResult), ip, startIndex)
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
            val ip = preferredBrowseIp() ?: return@execute
            playUriSync(ip, uri, metaXml)
        }
    }

    private fun playUriSync(ip: String, uri: String, metaXml: String = "") {
        if (uri.isBlank()) return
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
                val existingKey = (if (m.uuid.isNotEmpty()) speakers.values.firstOrNull { it.uuid == m.uuid } else null)?.ip
                    ?: speakers.values.firstOrNull { it.ip == m.ip }?.ip
                    ?: speakers.values.firstOrNull {
                        it.ip.substringBefore(':') == m.ip && (it.uuid.isEmpty() || m.uuid.isEmpty())
                    }?.ip
                    ?: m.ip
                val existing = speakers[existingKey] ?: Speaker(ip = existingKey).also { speakers[existingKey] = it }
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
        bodyXml: String,
        timeoutMs: Int = 2500,
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${httpBaseForIp(ip)}$endpoint")
            conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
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

    /**
     * Extracts real audio format/bitrate/sample-rate telemetry from DIDL-Lite `<res ...>` attributes
     * (never fabricates bitrates when the upstream stream omits them).
     */
    internal fun extractAudioQualityBadge(trackMetaXml: String, trackUri: String): String {
        val resAttrs = Regex("""<res\b([^>]*)>""", RegexOption.IGNORE_CASE).find(trackMetaXml)?.groupValues?.get(1).orEmpty()
        val proto = extractXmlAttr(resAttrs, "protocolInfo").lowercase()
        val uriLower = trackUri.lowercase()

        val codec = when {
            proto.contains("flac") || uriLower.endsWith(".flac") -> "FLAC"
            proto.contains("alac") || uriLower.endsWith(".m4a") && proto.contains("alac") -> "ALAC"
            proto.contains("wav") || proto.contains("l16") || uriLower.endsWith(".wav") -> "PCM"
            proto.contains("aac") || proto.contains("mp4") || uriLower.endsWith(".aac") -> "AAC"
            proto.contains("mpeg") || proto.contains("mp3") || uriLower.endsWith(".mp3") -> "MP3"
            proto.contains("ogg") || proto.contains("vorbis") || uriLower.endsWith(".ogg") -> "OGG"
            proto.contains("opus") || uriLower.endsWith(".opus") -> "OPUS"
            else -> ""
        }

        val sampleFreq = extractXmlAttr(resAttrs, "sampleFrequency").toIntOrNull() ?: 0
        val bitDepth = extractXmlAttr(resAttrs, "bitsPerSample").toIntOrNull() ?: 0
        val rawBitrate = extractXmlAttr(resAttrs, "bitrate").toIntOrNull() ?: 0
        val kbps = when {
            rawBitrate > 4000 -> ((rawBitrate * 8L) / 1000L).toInt()
            rawBitrate in 32..4000 -> rawBitrate
            else -> 0
        }

        val sampleSpec = if (sampleFreq > 0) {
            val khz = if (sampleFreq % 1000 == 0) {
                "${sampleFreq / 1000}kHz"
            } else {
                String.format(java.util.Locale.US, "%.1fkHz", sampleFreq / 1000f)
            }
            if (bitDepth > 0) "$bitDepth-bit/$khz" else khz
        } else ""

        val parts = ArrayList<String>(3)
        if (codec.isNotEmpty()) parts.add(codec)
        if (sampleSpec.isNotEmpty()) parts.add(sampleSpec)
        if (kbps > 0) parts.add("$kbps kbps")
        return parts.joinToString(" · ")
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

    internal fun parseDidlBrowseItems(didlXml: String, speakerIp: String, startIndex: Int = 0): List<BrowseItem> {
        val items = ArrayList<BrowseItem>()
        val nodeRegex = Regex("""<(item|container)\b([^>]*)>(.*?)</\1>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        var idx = startIndex.coerceAtLeast(0) + 1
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
                speakerIp.isNotEmpty() -> "${httpBaseForIp(speakerIp)}$rawArt"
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

    fun buildDiagnosticsJson(): org.json.JSONObject {
        val spkArr = org.json.JSONArray()
        for (s in speakers.values.sortedBy { it.roomName.lowercase() }) {
            spkArr.put(
                org.json.JSONObject()
                    .put("ip", s.ip)
                    .put("roomName", s.roomName)
                    .put("uuid", s.uuid)
                    .put("isCoordinator", s.isCoordinator)
                    .put("isPlaying", s.isPlaying)
                    .put("volume", s.volume)
                    .put("title", s.title)
                    .put("queueTrackNumber", s.queueTrackNumber)
                    .put("trackUri", s.trackUri)
                    .put("playMode", s.playMode)
            )
        }
        return org.json.JSONObject()
            .put("activeSpeakerIp", activeSpeakerIp ?: "")
            .put("wasPlayingSonos", wasPlayingSonos)
            .put("stoppedPollStreak", stoppedPollStreak)
            .put("groupMuted", groupMuted)
            .put("groupLabel", getActiveGroupLabel())
            .put("queueTrackNumber", getActiveQueueTrackNumber())
            .put("speakers", spkArr)
    }

    internal fun drainExecutorsForTest(timeoutMs: Long = 2000L) {
        val latch = CountDownLatch(1)
        actionExecutor.execute { latch.countDown() }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    internal fun resetForTest() {
        speakers.clear()
        activeSpeakerIp = null
        wasPlayingSonos = false
        pollCycleCount = 0
        stoppedPollStreak = 0
        pendingGroupVolume.set(-1)
        groupVolumeSnapshot.clear()
        snapshotGroupKey = ""
        groupMuted = false
        needUnmuteOnNextVol.set(false)
        onSpeakersDiscovered = null
        cachedFavorites = emptyList()
        cachedQueue = emptyList()
        lastLibraryWarmMs = 0L
    }

    internal fun registerTestSpeaker(
        ip: String,
        roomName: String,
        uuid: String,
        coordinatorUuid: String = uuid,
        isCoordinator: Boolean = (uuid == coordinatorUuid),
        volume: Int = 50,
    ) {
        speakers[ip] = Speaker(
            ip = ip,
            roomName = roomName,
            uuid = uuid,
            coordinatorUuid = coordinatorUuid,
            isCoordinator = isCoordinator,
            volume = volume,
        )
    }

    internal fun pollSpeakersForTest() = pollSpeakers()

    internal fun setActiveGroupMuteForTest(muted: Boolean) = setActiveGroupMute(muted)

    internal fun applyAndSendGroupVolumeForTest(targetAvg: Int) {
        val safe = targetAvg.coerceIn(0, 100)
        val members = getActiveGroupMembers()
        val snap = ensureGroupSnapshot(members)
        val targets = scaleGroupVolumes(snap, safe)
        for ((ip, v) in targets) {
            speakers[ip]?.volume = v
            setVolume(ip, v)
        }
    }
}
