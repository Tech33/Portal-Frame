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
import java.util.concurrent.CopyOnWriteArrayList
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
        var lastUpdated: Long = System.currentTimeMillis(),
        var invisible: Boolean = false,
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
        val coordinatorUuid: String = "",
        val invisible: Boolean = false,
    )

    data class BrowseItem(
        val id: String,
        val title: String,
        val subtitle: String,
        val uri: String,
        val metaXml: String,
        val artUrl: String,
        val trackNumber: Int,
        val isContainer: Boolean = false,
        val upnpClass: String = "",
        val durationSec: Int = 0,
        val codecLabel: String = "",
    )

    data class LibraryCapabilities(
        val hasNasFolders: Boolean = false,
        val hasLocalIndex: Boolean = false,
        val probeFailed: Boolean = false,
    )

    enum class RepeatMode { OFF, ALL, ONE }

    fun isShuffleMode(playMode: String?): Boolean =
        playMode?.trim()?.uppercase()?.contains("SHUFFLE") == true

    fun parseRepeatMode(playMode: String?): RepeatMode {
        val m = playMode?.trim()?.uppercase().orEmpty()
        return when {
            m == "REPEAT_ONE" || m == "SHUFFLE_REPEAT_ONE" -> RepeatMode.ONE
            m == "REPEAT_ALL" || m == "SHUFFLE" -> RepeatMode.ALL
            else -> RepeatMode.OFF
        }
    }

    fun computeNextShufflePlayMode(currentPlayMode: String?): String {
        val shuffle = isShuffleMode(currentPlayMode)
        val repeat = parseRepeatMode(currentPlayMode)
        val nextShuffle = !shuffle
        return when {
            nextShuffle && repeat == RepeatMode.ONE -> "SHUFFLE_REPEAT_ONE"
            nextShuffle && repeat == RepeatMode.ALL -> "SHUFFLE"
            nextShuffle -> "SHUFFLE_NOREPEAT"
            repeat == RepeatMode.ONE -> "REPEAT_ONE"
            repeat == RepeatMode.ALL -> "REPEAT_ALL"
            else -> "NORMAL"
        }
    }

    fun computeNextRepeatPlayMode(currentPlayMode: String?): String {
        val shuffle = isShuffleMode(currentPlayMode)
        val nextRepeat = when (parseRepeatMode(currentPlayMode)) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        return when {
            shuffle && nextRepeat == RepeatMode.ONE -> "SHUFFLE_REPEAT_ONE"
            shuffle && nextRepeat == RepeatMode.ALL -> "SHUFFLE"
            shuffle -> "SHUFFLE_NOREPEAT"
            nextRepeat == RepeatMode.ONE -> "REPEAT_ONE"
            nextRepeat == RepeatMode.ALL -> "REPEAT_ALL"
            else -> "NORMAL"
        }
    }

    data class BrowsePage(
        val items: List<BrowseItem>,
        val startingIndex: Int,
        val numberReturned: Int,
        val totalMatches: Int,
    ) {
        val hasMore: Boolean get() = numberReturned > 0 && startingIndex + numberReturned < totalMatches
    }

    data class SpeakerMiniState(
        val ip: String,
        val roomName: String,
        val isPlaying: Boolean,
        val title: String,
        val artist: String,
        val album: String,
        val artUrl: String,
        val artBitmap: Bitmap?,
        val volume: Int,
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
    var activeCoordinatorUuid: String? = null
        private set
    @Volatile
    private var pinnedSpeakerIp: String? = null
    @Volatile
    private var wasPlayingSonos: Boolean = false
    @Volatile
    private var pollCycleCount: Int = 0
    @Volatile
    private var stoppedPollStreak: Int = 0
    @Volatile
    private var stoppedSinceMs: Long = 0L
    @Volatile
    private var lastCoordinatorScanMs: Long = 0L
    @Volatile
    private var coordinatorHandoffUntilMs: Long = 0L

    private val actionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Sonos-Action").apply { isDaemon = true }
    }
    private val libraryExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "Sonos-Library").apply { isDaemon = true }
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
    internal data class OptimisticGroupOverride(
        val expectedCoordinatorUuid: String,
        val expiresAtMs: Long,
    )

    private const val OPTIMISTIC_SETTLE_WINDOW_MS = 3000L
    private const val COORDINATOR_SCAN_INTERVAL_MS = 4500L
    private const val STOPPED_SAFETY_CLEAR_MS = 65_000L
    private val optimisticOverrides = ConcurrentHashMap<String, OptimisticGroupOverride>()
    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile
    internal var clockMs: () -> Long = { System.currentTimeMillis() }
    @Volatile
    internal var retryDelaysMs: List<Long> = listOf(700L, 1500L)
    @Volatile
    internal var soapTransportForTest: ((ip: String, endpoint: String, service: String, action: String, bodyXml: String) -> String?)? = null

    fun addStateListener(listener: () -> Unit) {
        if (!stateListeners.contains(listener)) {
            stateListeners.add(listener)
        }
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    private fun notifyStateListeners() {
        mainHandler.post {
            onSpeakersDiscovered?.invoke()
            for (listener in stateListeners) {
                listener()
            }
        }
    }

    @Volatile
    var onSpeakersDiscovered: (() -> Unit)? = null
    @Volatile
    private var cachedFavorites: List<BrowseItem> = emptyList()
    @Volatile
    private var cachedQueue: List<BrowseItem> = emptyList()
    @Volatile
    private var lastLibraryWarmMs: Long = 0L

    internal data class TransportStateDecision(
        val isPlaying: Boolean,
        val shouldQueryPosition: Boolean,
        val resetPosition: Boolean,
    )

    internal fun parseCurrentTransportState(transportState: String?): TransportStateDecision {
        return when (transportState?.trim()?.uppercase()) {
            "PLAYING" -> TransportStateDecision(isPlaying = true, shouldQueryPosition = true, resetPosition = false)
            "PAUSED_PLAYBACK", "TRANSITIONING" -> TransportStateDecision(isPlaying = false, shouldQueryPosition = true, resetPosition = false)
            else -> TransportStateDecision(isPlaying = false, shouldQueryPosition = false, resetPosition = true)
        }
    }

    @Volatile
    private var optimisticPlayPauseUntilMs: Long = 0L
    @Volatile
    private var optimisticExpectedPlaying: Boolean = false
    private val optimisticPlayPauseSeq = java.util.concurrent.atomic.AtomicLong(0L)

    fun clearActiveSpeaker() {
        activeSpeakerIp = null
        activeCoordinatorUuid = null
        pinnedSpeakerIp = null
        wasPlayingSonos = false
        optimisticPlayPauseUntilMs = 0L
        coordinatorHandoffUntilMs = 0L
        stoppedSinceMs = 0L
    }

    private fun setActiveSpeakerInternal(ip: String?) {
        activeSpeakerIp = ip
        activeCoordinatorUuid = ip?.let { speakers[it]?.let { spk -> spk.coordinatorUuid.ifEmpty { spk.uuid } } }
    }

    internal fun resolveCoordinatorIp(ip: String): String {
        val spk = speakers[ip] ?: return ip
        val coordUuid = spk.coordinatorUuid
        if (coordUuid.isEmpty() || coordUuid == spk.uuid) return ip
        return speakers.values.firstOrNull { it.uuid == coordUuid }?.ip ?: ip
    }

    fun getSpeakerMiniState(targetIp: String? = null): SpeakerMiniState? {
        val ip = targetIp ?: activeSpeakerIp ?: preferredBrowseIp() ?: return null
        val coordIp = resolveCoordinatorIp(ip)
        val spk = speakers[coordIp] ?: speakers[ip] ?: return null
        val roomSpk = speakers[ip] ?: spk
        return SpeakerMiniState(
            ip = coordIp,
            roomName = roomSpk.roomName,
            isPlaying = spk.isPlaying,
            title = spk.title,
            artist = spk.artist,
            album = spk.album,
            artUrl = spk.artUrl,
            artBitmap = spk.artBitmap,
            volume = roomSpk.volume,
        )
    }

    fun setActiveSpeaker(ip: String, onUpdated: (() -> Unit)? = null) {
        if (!speakers.containsKey(ip)) return
        val coordIp = resolveCoordinatorIp(ip)
        pinnedSpeakerIp = coordIp
        setActiveSpeakerInternal(coordIp)
        actionExecutor.execute {
            pollSpeakers()
            val spk = speakers[coordIp]
            if (spk != null && !spk.isPlaying && spk.title.isEmpty()) {
                MediaMonitor.update(
                    isPlaying = false,
                    title = "",
                    artist = "",
                    album = "",
                    art = null,
                    source = "Sonos",
                    deviceName = "${spk.roomName} Sonos",
                    volume = getActiveGroupAverageVolume(),
                    elapsedSec = 0,
                    durationSec = 0,
                    subLabel = "",
                    groupLabel = getActiveGroupLabel(),
                    shuffleEnabled = false,
                    repeatEnabled = false,
                    sleepTimerSec = 0,
                    canSeek = false,
                    trackUri = "",
                    sonosMeta = "",
                    audioQuality = ""
                )
            }
            mainHandler.post {
                onSpeakersDiscovered?.invoke()
                onUpdated?.invoke()
            }
        }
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
                    "play_pause" -> togglePlayPause(ip)
                    else -> actionExecutor.execute {
                        when (action) {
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
        val pinned = pinnedSpeakerIp?.let { resolveCoordinatorIp(it) }?.takeIf { speakers.containsKey(it) }
        val active = activeSpeakerIp?.let { resolveCoordinatorIp(it) }?.takeIf { speakers.containsKey(it) }
        val orderedSpeakers = if (pinned != null) {
            listOfNotNull(speakers[pinned]) + speakers.values.filter { it.ip != pinned }
        } else {
            if (active != null) {
                listOfNotNull(speakers[active]) + speakers.values.filter { it.ip != active }
            } else {
                speakers.values.toList()
            }
        }

        val nowMs = clockMs()
        val inOptimisticWindow = nowMs < optimisticPlayPauseUntilMs
        val expectedOptimisticPlaying = optimisticExpectedPlaying
        val trackedIp = pinned ?: active
        val inCoordinatorHandoff = nowMs < coordinatorHandoffUntilMs
        val shouldScanOtherCoordinators = lastCoordinatorScanMs == 0L || (nowMs - lastCoordinatorScanMs >= COORDINATOR_SCAN_INTERVAL_MS)
        var scannedOtherCoordinator = false
        var promotedFromBackgroundScan = false

        for (speaker in orderedSpeakers) {
            val coordinatorIp = resolveCoordinatorIp(speaker.ip)
            if (coordinatorIp != speaker.ip && speakers.containsKey(coordinatorIp)) {
                speaker.isPlaying = false
                continue
            }
            val isTracked = trackedIp != null && speaker.ip == trackedIp
            if (trackedIp != null && !isTracked) {
                if (!shouldScanOtherCoordinators || inCoordinatorHandoff) {
                    continue
                }
                scannedOtherCoordinator = true
            } else if (trackedIp == null) {
                scannedOtherCoordinator = true
            }
            val stateXml = sendSoap(
                ip = coordinatorIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "GetTransportInfo",
                bodyXml = "<InstanceID>0</InstanceID>",
                timeoutMs = 800
            )
            if (stateXml == null) {
                if (!(inOptimisticWindow && coordinatorIp == active)) {
                    speaker.isPlaying = false
                }
                continue
            }
            speaker.lastUpdated = clockMs()

            val transportState = extractTag(stateXml, "CurrentTransportState")
            val decision = parseCurrentTransportState(transportState)
            var isTransportPlaying = decision.isPlaying

            if (inOptimisticWindow && coordinatorIp == active) {
                if (isTransportPlaying == expectedOptimisticPlaying) {
                    optimisticPlayPauseUntilMs = 0L
                } else {
                    // Hold optimistic state during the 2.0s settling window against stale in-flight polls.
                    isTransportPlaying = expectedOptimisticPlaying
                }
            }

            if (decision.resetPosition && !(inOptimisticWindow && coordinatorIp == active && expectedOptimisticPlaying)) {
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

            // Get Position & Track Metadata from the group coordinator
            val posXml = sendSoap(
                ip = coordinatorIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "GetPositionInfo",
                bodyXml = "<InstanceID>0</InstanceID>"
            )

            if (posXml == null) {
                if (!(inOptimisticWindow && coordinatorIp == active)) {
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
                }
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
            speaker.durationSec = extractDurationSec(posXml, decodedMeta)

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
                if (trackedIp == null || speaker.ip == trackedIp) {
                    foundPlayingSpeaker = speaker
                    break
                } else {
                    foundPlayingSpeaker = speaker
                    promotedFromBackgroundScan = true
                    break
                }
            } else if (speaker.ip == (pinned ?: activeSpeakerIp)) {
                foundPausedSpeaker = speaker
            }
        }
        if (scannedOtherCoordinator) {
            lastCoordinatorScanMs = nowMs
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
            val prevActiveIp = activeSpeakerIp
            if (promotedFromBackgroundScan) {
                pinnedSpeakerIp = null
                Log.i(TAG, "Auto-caught external Sonos playback on ${foundPlayingSpeaker.roomName} (${foundPlayingSpeaker.ip})")
            }
            setActiveSpeakerInternal(foundPlayingSpeaker.ip)
            wasPlayingSonos = true
            stoppedPollStreak = 0
            stoppedSinceMs = 0L
            if (promotedFromBackgroundScan || prevActiveIp != foundPlayingSpeaker.ip) {
                notifyStateListeners()
            }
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
            val isShuffle = isShuffleMode(foundPlayingSpeaker.playMode)
            val isRepeat = parseRepeatMode(foundPlayingSpeaker.playMode) != RepeatMode.OFF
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
                positionMs = foundPlayingSpeaker.elapsedSec * 1000L,
                durationMs = foundPlayingSpeaker.durationSec * 1000L,
                subLabel = detectSourceSubLabel(foundPlayingSpeaker.trackUri),
                groupLabel = getActiveGroupLabel(),
                shuffleEnabled = isShuffle,
                repeatEnabled = isRepeat,
                playMode = foundPlayingSpeaker.playMode,
                sleepTimerSec = foundPlayingSpeaker.sleepTimerSec,
                canSeek = foundPlayingSpeaker.durationSec > 0 && !isVirtualLineInUri(foundPlayingSpeaker.trackUri),
                trackUri = foundPlayingSpeaker.trackUri,
                sonosMeta = foundPlayingSpeaker.trackMetaXml,
                audioQuality = foundPlayingSpeaker.audioQuality
            )
        } else if (foundPausedSpeaker != null && foundPausedSpeaker.title.isNotEmpty() &&
            (wasPlayingSonos || MediaMonitor.currentState.source.contains("Sonos", ignoreCase = true) || pinned != null)
        ) {
            val current = MediaMonitor.currentState
            val ctrlPlaying = MediaMonitor.activeController?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING
            val isSendspinActive = current.isPlaying &&
                MediaMonitor.classifySource(current.source, current.packageName) == MediaMonitor.PlaybackOrigin.SENDSPIN
            if (ctrlPlaying || isSendspinActive) {
                return
            }
            wasPlayingSonos = false
            stoppedPollStreak = 0
            stoppedSinceMs = 0L
            val isShuffle = isShuffleMode(foundPausedSpeaker.playMode)
            val isRepeat = parseRepeatMode(foundPausedSpeaker.playMode) != RepeatMode.OFF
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
                positionMs = foundPausedSpeaker.elapsedSec * 1000L,
                durationMs = foundPausedSpeaker.durationSec * 1000L,
                subLabel = detectSourceSubLabel(foundPausedSpeaker.trackUri),
                groupLabel = getActiveGroupLabel(),
                shuffleEnabled = isShuffle,
                repeatEnabled = isRepeat,
                playMode = foundPausedSpeaker.playMode,
                sleepTimerSec = foundPausedSpeaker.sleepTimerSec,
                canSeek = foundPausedSpeaker.durationSec > 0 && !isVirtualLineInUri(foundPausedSpeaker.trackUri),
                trackUri = foundPausedSpeaker.trackUri,
                sonosMeta = foundPausedSpeaker.trackMetaXml,
                audioQuality = foundPausedSpeaker.audioQuality
            )
        } else if (foundPausedSpeaker == null) {
            // Sonos stopped completely, AirPlay disconnected, or all speakers idle
            val current = MediaMonitor.currentState
            if (inCoordinatorHandoff) {
                // Hold current media state during active coordinator handoff
            } else if (current.source.contains("Sonos", ignoreCase = true) && (current.isPlaying || current.title.isNotEmpty())) {
                if (wasPlayingSonos || current.isPlaying) {
                    wasPlayingSonos = false
                    stoppedPollStreak = 1
                    stoppedSinceMs = nowMs
                    MediaMonitor.update(
                        isPlaying = false,
                        title = current.title,
                        artist = current.artist,
                        album = current.album,
                        art = current.art,
                        source = current.source,
                        deviceName = current.deviceName,
                        volume = current.volume,
                        elapsedSec = 0,
                        durationSec = 0,
                        positionMs = 0L,
                        durationMs = 0L,
                        subLabel = current.subLabel,
                        groupLabel = current.groupLabel,
                        shuffleEnabled = current.shuffleEnabled,
                        repeatEnabled = current.repeatEnabled,
                        sleepTimerSec = 0,
                        canSeek = false,
                        trackUri = current.trackUri
                    )
                } else {
                    stoppedPollStreak++
                    if (stoppedSinceMs == 0L) stoppedSinceMs = nowMs
                    MediaDiagnostics.record("SonosMonitor", "stopped_streak", "streak=$stoppedPollStreak title='${current.title}'")
                    val shouldClearNow = if (isVirtualLineInUri(current.trackUri)) {
                        stoppedPollStreak >= 2
                    } else {
                        nowMs - stoppedSinceMs >= STOPPED_SAFETY_CLEAR_MS
                    }
                    if (shouldClearNow) {
                        stoppedPollStreak = 0
                        stoppedSinceMs = 0L
                        setActiveSpeakerInternal(null)
                        MediaDiagnostics.record("SonosMonitor", "stopped_clear", "cleared stale Sonos playback")
                        MediaMonitor.clear()
                    }
                }
            } else {
                wasPlayingSonos = false
                stoppedPollStreak = 0
                stoppedSinceMs = 0L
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

    fun play(ip: String): Boolean {
        val coordIp = resolveCoordinatorIp(ip)
        return sendSoap(
            ip = coordIp,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Play",
            bodyXml = "<InstanceID>0</InstanceID><Speed>1</Speed>"
        ) != null
    }

    fun pause(ip: String): Boolean {
        val coordIp = resolveCoordinatorIp(ip)
        return sendSoap(
            ip = coordIp,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Pause",
            bodyXml = "<InstanceID>0</InstanceID>"
        ) != null
    }

    /**
     * Optimistically toggles Play/Pause immediately, holds a ~2.0s settling window against
     * stale in-flight polls, and confirms via GetTransportInfo + GetPositionInfo on the
     * group coordinator (reverting only if UPnP fails).
     */
    fun togglePlayPause(targetIp: String? = null) {
        val rawIp = targetIp ?: activeSpeakerIp ?: preferredBrowseIp() ?: return
        val coordIp = resolveCoordinatorIp(rawIp)
        val spk = speakers[coordIp] ?: speakers[rawIp]
        val cur = MediaMonitor.currentState
        val isSonosState = cur.source.contains("Sonos", ignoreCase = true)
        val wasPlaying = if (isSonosState) cur.isPlaying else (spk?.isPlaying == true)
        val targetPlaying = !wasPlaying
        val nowMs = clockMs()
        val seq = optimisticPlayPauseSeq.incrementAndGet()

        val frozenPositionMs = if (isSonosState) {
            MediaMonitor.computeInterpolatedPositionMs(
                isPlaying = cur.isPlaying,
                positionMs = cur.positionMs,
                durationMs = cur.durationMs,
                stateUpdatedAtMs = cur.stateUpdatedAtMs,
                nowMs = nowMs,
            )
        } else {
            ((spk?.elapsedSec ?: 0).coerceAtLeast(0)) * 1000L
        }
        val currentDurationMs = if (isSonosState) cur.durationMs else ((spk?.durationSec ?: 0).coerceAtLeast(0)) * 1000L

        optimisticExpectedPlaying = targetPlaying
        optimisticPlayPauseUntilMs = nowMs + 2000L
        spk?.isPlaying = targetPlaying
        wasPlayingSonos = targetPlaying

        if (isSonosState || spk != null) {
            val title = if (isSonosState && cur.title.isNotBlank()) cur.title else spk?.title.orEmpty()
            val artist = if (isSonosState && cur.artist.isNotBlank()) cur.artist else spk?.artist.orEmpty()
            val album = if (isSonosState && cur.album.isNotBlank()) cur.album else spk?.album.orEmpty()
            val art = if (isSonosState) cur.art else spk?.artBitmap
            val deviceName = if (isSonosState && cur.deviceName.isNotBlank()) cur.deviceName else "${spk?.roomName ?: "Sonos"} Sonos"
            if (title.isNotBlank()) {
                MediaMonitor.update(
                    isPlaying = targetPlaying,
                    title = title,
                    artist = artist,
                    album = album,
                    art = art,
                    source = "Sonos",
                    deviceName = deviceName,
                    volume = if (isSonosState) cur.volume else getActiveGroupAverageVolume(),
                    elapsedSec = (frozenPositionMs / 1000L).toInt(),
                    durationSec = (currentDurationMs / 1000L).toInt(),
                    positionMs = frozenPositionMs,
                    durationMs = currentDurationMs,
                    stateUpdatedAtMs = nowMs,
                    subLabel = if (isSonosState) cur.subLabel else detectSourceSubLabel(spk?.trackUri.orEmpty()),
                    groupLabel = if (isSonosState && cur.groupLabel.isNotBlank()) cur.groupLabel else getActiveGroupLabel(),
                    shuffleEnabled = if (isSonosState) cur.shuffleEnabled else isShuffleMode(spk?.playMode),
                    repeatEnabled = if (isSonosState) cur.repeatEnabled else (parseRepeatMode(spk?.playMode) != RepeatMode.OFF),
                    playMode = if (isSonosState && cur.playMode.isNotEmpty()) cur.playMode else spk?.playMode.orEmpty(),
                    sleepTimerSec = if (isSonosState) cur.sleepTimerSec else (spk?.sleepTimerSec ?: 0),
                    canSeek = if (isSonosState) cur.canSeek else (currentDurationMs > 0L),
                    trackUri = if (isSonosState) cur.trackUri else spk?.trackUri.orEmpty(),
                    audioQuality = if (isSonosState) cur.audioQuality else spk?.audioQuality.orEmpty(),
                )
            }
        }

        actionExecutor.execute {
            val ok = if (targetPlaying) play(coordIp) else pause(coordIp)
            if (optimisticPlayPauseSeq.get() != seq) return@execute
            if (!ok) {
                // Revert optimistic state if UPnP failed
                optimisticPlayPauseUntilMs = 0L
                spk?.isPlaying = wasPlaying
                wasPlayingSonos = wasPlaying
                val revertCur = MediaMonitor.currentState
                if (revertCur.source.contains("Sonos", ignoreCase = true) && revertCur.title.isNotBlank()) {
                    MediaMonitor.update(
                        isPlaying = wasPlaying,
                        title = revertCur.title,
                        artist = revertCur.artist,
                        album = revertCur.album,
                        art = revertCur.art,
                        source = revertCur.source,
                        deviceName = revertCur.deviceName,
                        volume = revertCur.volume,
                        elapsedSec = (frozenPositionMs / 1000L).toInt(),
                        durationSec = (currentDurationMs / 1000L).toInt(),
                        positionMs = frozenPositionMs,
                        durationMs = currentDurationMs,
                        subLabel = revertCur.subLabel,
                        groupLabel = revertCur.groupLabel,
                        shuffleEnabled = revertCur.shuffleEnabled,
                        repeatEnabled = revertCur.repeatEnabled,
                        playMode = revertCur.playMode,
                        sleepTimerSec = revertCur.sleepTimerSec,
                        canSeek = revertCur.canSeek,
                        trackUri = revertCur.trackUri,
                        audioQuality = revertCur.audioQuality,
                    )
                }
                return@execute
            }

            try { Thread.sleep(250L) } catch (_: InterruptedException) {}
            if (optimisticPlayPauseSeq.get() != seq) return@execute
            confirmCoordinatorTransportState(coordIp, seq)
        }
    }

    private fun confirmCoordinatorTransportState(coordIp: String, seq: Long) {
        val stateXml = sendSoap(
            ip = coordIp,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "GetTransportInfo",
            bodyXml = "<InstanceID>0</InstanceID>",
            timeoutMs = 1000,
        ) ?: return
        if (optimisticPlayPauseSeq.get() != seq) return

        val rawState = extractTag(stateXml, "CurrentTransportState")
        val decision = parseCurrentTransportState(rawState)
        if (rawState.trim().equals("TRANSITIONING", ignoreCase = true)) {
            return
        }

        val posXml = if (decision.shouldQueryPosition) {
            sendSoap(
                ip = coordIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "GetPositionInfo",
                bodyXml = "<InstanceID>0</InstanceID>",
                timeoutMs = 1000,
            )
        } else null
        if (optimisticPlayPauseSeq.get() != seq) return

        val spk = speakers[coordIp]
        val elapsedSec = when {
            decision.resetPosition -> 0
            posXml != null -> parseHmsSeconds(extractTag(posXml, "RelTime"))
            else -> spk?.elapsedSec ?: 0
        }
        val durationSec = when {
            decision.resetPosition -> 0
            posXml != null -> extractDurationSec(posXml, unescapeXml(extractTag(posXml, "TrackMetaData")))
            else -> spk?.durationSec ?: 0
        }
        spk?.isPlaying = decision.isPlaying
        spk?.elapsedSec = elapsedSec
        spk?.durationSec = durationSec
        wasPlayingSonos = decision.isPlaying
        optimisticPlayPauseUntilMs = 0L

        val cur = MediaMonitor.currentState
        if (cur.source.contains("Sonos", ignoreCase = true) && cur.title.isNotBlank()) {
            MediaMonitor.update(
                isPlaying = decision.isPlaying,
                title = cur.title,
                artist = cur.artist,
                album = cur.album,
                art = cur.art,
                source = cur.source,
                deviceName = cur.deviceName,
                volume = cur.volume,
                elapsedSec = elapsedSec,
                durationSec = durationSec,
                positionMs = elapsedSec * 1000L,
                durationMs = durationSec * 1000L,
                subLabel = cur.subLabel,
                groupLabel = cur.groupLabel,
                shuffleEnabled = cur.shuffleEnabled,
                repeatEnabled = cur.repeatEnabled,
                sleepTimerSec = cur.sleepTimerSec,
                canSeek = durationSec > 0 && cur.canSeek,
                trackUri = cur.trackUri,
                audioQuality = cur.audioQuality,
            )
        }
    }

    fun next(ip: String) {
        val coordIp = resolveCoordinatorIp(ip)
        val res = sendSoap(
            ip = coordIp,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Next",
            bodyXml = "<InstanceID>0</InstanceID>"
        )
        if (res != null) {
            speakers[coordIp]?.let { coord ->
                try { Thread.sleep(200L) } catch (_: InterruptedException) {}
                pollSingleCoordinatorImmediately(coord)
            }
        }
    }

    fun prev(ip: String) {
        val coordIp = resolveCoordinatorIp(ip)
        val res = sendSoap(
            ip = coordIp,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Previous",
            bodyXml = "<InstanceID>0</InstanceID>"
        )
        if (res != null) {
            speakers[coordIp]?.let { coord ->
                try { Thread.sleep(200L) } catch (_: InterruptedException) {}
                pollSingleCoordinatorImmediately(coord)
            }
        }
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
        val safeSec = seconds.coerceAtLeast(0)
        val coordIp = resolveCoordinatorIp(ip)
        val target = formatHmsSeconds(safeSec)
        val res = sendSoap(
            ip = coordIp,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Seek",
            bodyXml = "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$target</Target>"
        )
        if (res != null) {
            speakers[coordIp]?.let { coord ->
                coord.elapsedSec = safeSec
                try { Thread.sleep(150L) } catch (_: InterruptedException) {}
                pollSingleCoordinatorImmediately(coord)
            }
        }
    }

    fun toggleShuffle(ip: String) {
        val coordIp = resolveCoordinatorIp(ip)
        val spk = speakers[coordIp] ?: speakers[ip] ?: return
        val targetMode = computeNextShufflePlayMode(spk.playMode)
        setPlayMode(coordIp, targetMode)
    }

    fun toggleRepeat(ip: String) {
        val coordIp = resolveCoordinatorIp(ip)
        val spk = speakers[coordIp] ?: speakers[ip] ?: return
        val targetMode = computeNextRepeatPlayMode(spk.playMode)
        setPlayMode(coordIp, targetMode)
    }

    internal fun setPlayMode(ip: String, mode: String): Boolean {
        val coordIp = resolveCoordinatorIp(ip)
        val spk = speakers[coordIp]
        val prevMode = spk?.playMode ?: "NORMAL"
        val normalized = mode.trim().uppercase()
        spk?.playMode = normalized
        pushPlayModeToMediaMonitor(normalized)
        val res = sendSoap(
            ip = coordIp,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "SetPlayMode",
            bodyXml = "<InstanceID>0</InstanceID><NewPlayMode>$normalized</NewPlayMode>"
        )
        if (res == null) {
            spk?.playMode = prevMode
            pushPlayModeToMediaMonitor(prevMode)
            return false
        }
        return true
    }

    private fun pushPlayModeToMediaMonitor(mode: String) {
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
                positionMs = cur.positionMs,
                durationMs = cur.durationMs,
                stateUpdatedAtMs = cur.stateUpdatedAtMs,
                subLabel = cur.subLabel,
                groupLabel = cur.groupLabel,
                shuffleEnabled = isShuffleMode(mode),
                repeatEnabled = parseRepeatMode(mode) != RepeatMode.OFF,
                playMode = mode,
                sleepTimerSec = cur.sleepTimerSec,
                canSeek = cur.canSeek,
                trackUri = cur.trackUri,
                audioQuality = cur.audioQuality,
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
        val active = activeIp?.let { speakers[it] }?.takeIf { !it.invisible }
            ?: speakers.values.firstOrNull { !it.invisible && it.isPlaying }
            ?: speakers.values.firstOrNull { !it.invisible && it.isCoordinator }
            ?: speakers.values.firstOrNull { !it.invisible }
            ?: return "Sonos"
        val coord = active.coordinatorUuid.ifEmpty { active.uuid }
        if (coord.isEmpty()) return active.roomName
        val members = speakers.values
            .filter { !it.invisible && (it.coordinatorUuid == coord || it.uuid == coord) }
            .sortedByDescending { it.uuid == coord || it.isCoordinator }
        if (members.size <= 1) return active.roomName
        val others = members.filter {
            if (active.uuid.isNotEmpty() && it.uuid.isNotEmpty()) it.uuid != active.uuid else it.ip != active.ip
        }.joinToString(", ") { it.roomName }
        return if (others.isNotEmpty()) "${active.roomName} + $others (${members.size})" else active.roomName
    }

    @JvmStatic
    fun deduplicateSpeakers(list: List<SpeakerSummary>): List<SpeakerSummary> {
        val seenUuids = HashSet<String>()
        val seenRooms = HashSet<String>()
        val out = ArrayList<SpeakerSummary>(list.size)
        for (s in list) {
            if (s.invisible) continue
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
        val visibleSpeakers = speakers.values.filter { !it.invisible }
        val active = activeIp?.let { speakers[it] }?.takeIf { !it.invisible }
            ?: visibleSpeakers.firstOrNull { it.isPlaying }
        val activeCoord = active?.let { it.coordinatorUuid.ifEmpty { it.uuid } } ?: ""
        return visibleSpeakers.map { s ->
            val sCoord = s.coordinatorUuid.ifEmpty { s.uuid }
            val joined = activeCoord.isNotEmpty() && (sCoord == activeCoord || s.uuid == activeCoord)
            val isActiveRoom = if (active != null && active.uuid.isNotEmpty() && s.uuid.isNotEmpty()) {
                s.uuid == active.uuid
            } else {
                s.ip == activeIp
            }
            val sub = when {
                isActiveRoom || (s.isCoordinator && s.isPlaying) -> "Coordinator · Playing"
                joined -> "Grouped"
                s.isPlaying -> "Playing separately"
                else -> "Idle"
            }
            SpeakerSummary(
                ip = s.ip,
                uuid = s.uuid,
                roomName = s.roomName,
                isCoordinator = isActiveRoom || (s.isCoordinator && joined),
                isJoinedToActive = joined,
                isPlaying = s.isPlaying,
                volume = s.volume,
                subtitle = sub,
                coordinatorUuid = sCoord,
                invisible = s.invisible,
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

    internal fun applyOptimisticGroupChange(
        memberUuid: String,
        memberIp: String,
        expectedCoordinatorUuid: String,
    ): String {
        val key = memberUuid.ifEmpty { memberIp }
        val spk = (if (memberUuid.isNotEmpty()) speakers.values.firstOrNull { it.uuid == memberUuid } else null)
            ?: speakers[memberIp]
        val previousCoord = spk?.coordinatorUuid?.ifEmpty { spk.uuid } ?: memberUuid
        if (key.isNotEmpty() && expectedCoordinatorUuid.isNotEmpty()) {
            optimisticOverrides[key] = OptimisticGroupOverride(
                expectedCoordinatorUuid = expectedCoordinatorUuid,
                expiresAtMs = clockMs() + OPTIMISTIC_SETTLE_WINDOW_MS,
            )
        }
        if (spk != null && expectedCoordinatorUuid.isNotEmpty()) {
            spk.coordinatorUuid = expectedCoordinatorUuid
            spk.isCoordinator = (spk.uuid == expectedCoordinatorUuid)
        }
        notifyStateListeners()
        return previousCoord
    }

    internal fun revertOptimisticGroupChange(
        memberUuid: String,
        memberIp: String,
        previousCoordinatorUuid: String,
    ) {
        val key = memberUuid.ifEmpty { memberIp }
        optimisticOverrides.remove(key)
        val spk = (if (memberUuid.isNotEmpty()) speakers.values.firstOrNull { it.uuid == memberUuid } else null)
            ?: speakers[memberIp]
        if (spk != null && previousCoordinatorUuid.isNotEmpty()) {
            spk.coordinatorUuid = previousCoordinatorUuid
            spk.isCoordinator = (spk.uuid == previousCoordinatorUuid)
        }
        notifyStateListeners()
    }

    fun joinSpeakerToGroup(
        memberIp: String,
        coordinatorUuid: String,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        if (memberIp.isBlank() || coordinatorUuid.isBlank()) {
            mainHandler.post { onDone?.invoke(false) }
            return
        }
        val memberSpk = speakers[memberIp]
        val memberUuid = memberSpk?.uuid.orEmpty()
        val previousCoord = applyOptimisticGroupChange(memberUuid, memberIp, coordinatorUuid)
        actionExecutor.execute {
            val res = sendSoap(
                ip = memberIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "SetAVTransportURI",
                bodyXml = buildJoinGroupSoapBody(coordinatorUuid),
            )
            var ok = false
            if (res != null) {
                ok = confirmTopologyForMember(
                    memberIp = memberIp,
                    memberUuid = memberUuid,
                    expectedCoordinatorUuid = coordinatorUuid,
                )
            }
            if (ok) {
                refreshGroupVolumesSync(coordinatorUuid)
                syncMediaMonitorGroupLabelAndVolume()
            } else {
                revertOptimisticGroupChange(memberUuid, memberIp, previousCoord)
            }
            notifyStateListeners()
            mainHandler.post {
                onDone?.invoke(ok)
            }
        }
    }

    fun ungroupSpeaker(
        memberIp: String,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        if (memberIp.isBlank()) {
            mainHandler.post { onDone?.invoke(false) }
            return
        }
        val memberSpk = speakers[memberIp]
        val memberUuid = memberSpk?.uuid.orEmpty()
        val coordUuid = memberSpk?.coordinatorUuid?.ifEmpty { memberUuid }.orEmpty()
        val isGroupCoordinator = memberSpk != null && (memberSpk.isCoordinator || (memberUuid.isNotEmpty() && memberUuid == coordUuid))
        val groupMembers = if (coordUuid.isNotEmpty()) {
            speakers.values.filter { !it.invisible && (it.coordinatorUuid == coordUuid || it.uuid == coordUuid) }
        } else emptyList()
        if (isGroupCoordinator && groupMembers.size > 1) {
            ungroupCoordinator(memberIp, onDone)
            return
        }
        val previousCoord = applyOptimisticGroupChange(memberUuid, memberIp, memberUuid)
        actionExecutor.execute {
            val res = sendSoap(
                ip = memberIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "BecomeCoordinatorOfStandaloneGroup",
                bodyXml = buildUngroupSoapBody(),
            )
            var ok = false
            if (res != null) {
                ok = confirmTopologyForMember(
                    memberIp = memberIp,
                    memberUuid = memberUuid,
                    expectedCoordinatorUuid = memberUuid,
                )
            }
            if (ok) {
                refreshGroupVolumesSync(previousCoord)
                refreshGroupVolumesSync(memberUuid)
                syncMediaMonitorGroupLabelAndVolume()
            } else {
                revertOptimisticGroupChange(memberUuid, memberIp, previousCoord)
            }
            notifyStateListeners()
            mainHandler.post {
                onDone?.invoke(ok)
            }
        }
    }

    fun ungroupCoordinator(
        coordinatorIp: String,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        val oldCoord = speakers[coordinatorIp]
        if (coordinatorIp.isBlank() || oldCoord == null) {
            mainHandler.post { onDone?.invoke(false) }
            return
        }
        val oldCoordUuid = oldCoord.coordinatorUuid.ifEmpty { oldCoord.uuid }
        val otherGroupMembers = speakers.values
            .filter { !it.invisible && (it.coordinatorUuid == oldCoordUuid || it.uuid == oldCoordUuid) && it.ip != oldCoord.ip && it.uuid.isNotEmpty() }
            .sortedBy { it.roomName }
        val newCoordinator = otherGroupMembers.firstOrNull()
        if (newCoordinator == null) {
            mainHandler.post { onDone?.invoke(false) }
            return
        }

        val prevActiveIp = activeSpeakerIp
        val prevActiveCoordUuid = activeCoordinatorUuid
        val prevPinnedIp = pinnedSpeakerIp
        val prevWasPlaying = oldCoord.isPlaying || wasPlayingSonos
        val prevStates = (listOf(oldCoord) + otherGroupMembers).map { Triple(it, it.coordinatorUuid, it.isCoordinator) }

        val settleUntil = clockMs() + OPTIMISTIC_SETTLE_WINDOW_MS
        coordinatorHandoffUntilMs = settleUntil
        val oldKey = oldCoord.uuid.ifEmpty { oldCoord.ip }
        if (oldCoord.uuid.isNotEmpty()) {
            optimisticOverrides[oldKey] = OptimisticGroupOverride(oldCoord.uuid, settleUntil)
            oldCoord.coordinatorUuid = oldCoord.uuid
        }
        oldCoord.isCoordinator = true
        oldCoord.isPlaying = false

        for (m in otherGroupMembers) {
            val mKey = m.uuid.ifEmpty { m.ip }
            optimisticOverrides[mKey] = OptimisticGroupOverride(newCoordinator.uuid, settleUntil)
            m.coordinatorUuid = newCoordinator.uuid
            m.isCoordinator = (m.uuid == newCoordinator.uuid)
        }
        newCoordinator.isPlaying = prevWasPlaying
        activeSpeakerIp = newCoordinator.ip
        activeCoordinatorUuid = newCoordinator.uuid
        if (pinnedSpeakerIp == oldCoord.ip) {
            pinnedSpeakerIp = newCoordinator.ip
        }
        notifyStateListeners()

        actionExecutor.execute {
            val delegated = sendSoap(
                ip = oldCoord.ip,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "DelegateGroupCoordinationTo",
                bodyXml = buildDelegateGroupCoordinationSoapBody(newCoordinator.uuid, rejoinGroup = false),
            )
            val fallbackRes = if (delegated == null) {
                sendSoap(
                    ip = oldCoord.ip,
                    endpoint = "/MediaRenderer/AVTransport/Control",
                    service = "AVTransport:1",
                    action = "BecomeCoordinatorOfStandaloneGroup",
                    bodyXml = buildUngroupSoapBody(),
                )
            } else null

            val ok = delegated != null || fallbackRes != null
            if (ok) {
                confirmTopologyForMember(
                    memberIp = newCoordinator.ip,
                    memberUuid = newCoordinator.uuid,
                    expectedCoordinatorUuid = newCoordinator.uuid,
                )
                pollSingleCoordinatorImmediately(newCoordinator)
                refreshGroupVolumesSync(newCoordinator.uuid)
                syncMediaMonitorGroupLabelAndVolume()
            } else {
                coordinatorHandoffUntilMs = 0L
                optimisticOverrides.remove(oldKey)
                for (m in otherGroupMembers) {
                    optimisticOverrides.remove(m.uuid.ifEmpty { m.ip })
                }
                for ((spk, prevCoord, prevIsCoord) in prevStates) {
                    spk.coordinatorUuid = prevCoord
                    spk.isCoordinator = prevIsCoord
                }
                oldCoord.isPlaying = prevWasPlaying
                newCoordinator.isPlaying = false
                activeSpeakerIp = prevActiveIp
                activeCoordinatorUuid = prevActiveCoordUuid
                pinnedSpeakerIp = prevPinnedIp
            }
            notifyStateListeners()
            mainHandler.post {
                onDone?.invoke(ok)
            }
        }
    }

    private fun pollSingleCoordinatorImmediately(coordinator: Speaker) {
        val stateXml = sendSoap(
            ip = coordinator.ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "GetTransportInfo",
            bodyXml = "<InstanceID>0</InstanceID>",
            timeoutMs = 1000,
        ) ?: return
        val transportState = extractTag(stateXml, "CurrentTransportState")
        val decision = parseCurrentTransportState(transportState)
        val isPlaying = decision.isPlaying
        val posXml = sendSoap(
            ip = coordinator.ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "GetPositionInfo",
            bodyXml = "<InstanceID>0</InstanceID>",
            timeoutMs = 1500,
        )
        if (posXml != null) {
            val trackUri = extractTag(posXml, "TrackURI").ifEmpty { extractTag(posXml, "URI") }
            val decodedMeta = unescapeXml(extractTag(posXml, "TrackMetaData"))
            val trackTitle = extractMetadataTag(decodedMeta, "dc:title")
            if (!shouldIgnoreTrack(trackUri, trackTitle, isPlaying)) {
                coordinator.isPlaying = isPlaying
                coordinator.trackUri = trackUri
                coordinator.trackMetaXml = decodedMeta
                coordinator.audioQuality = extractAudioQualityBadge(decodedMeta, trackUri)
                coordinator.queueTrackNumber = extractTag(posXml, "Track").toIntOrNull() ?: 0
                coordinator.title = trackTitle
                coordinator.artist = extractMetadataTag(decodedMeta, "dc:creator").ifEmpty {
                    extractMetadataTag(decodedMeta, "r:albumArtist")
                }
                coordinator.album = sanitizeAlbumText(extractTag(decodedMeta, "upnp:album"))
                coordinator.elapsedSec = parseHmsSeconds(extractTag(posXml, "RelTime"))
                coordinator.durationSec = extractDurationSec(posXml, decodedMeta)
                val rawArtPath = extractTag(decodedMeta, "upnp:albumArtURI").ifEmpty {
                    extractTag(decodedMeta, "r:albumArtURI")
                }
                val artPath = unescapeXml(rawArtPath).replace("&amp;", "&")
                if (artPath.isNotEmpty()) {
                    val fullArtUrl = if (artPath.startsWith("http")) artPath else "${httpBaseForIp(coordinator.ip)}$artPath"
                    if (fullArtUrl != coordinator.artUrl || coordinator.artBitmap == null) {
                        coordinator.artUrl = fullArtUrl
                        coordinator.artBitmap = fetchBitmap(fullArtUrl)
                    }
                }
            }
        }
        val current = MediaMonitor.currentState
        if (coordinator.title.isNotEmpty() || isPlaying) {
            val isShuffle = isShuffleMode(coordinator.playMode)
            val isRepeat = parseRepeatMode(coordinator.playMode) != RepeatMode.OFF
            MediaMonitor.update(
                isPlaying = isPlaying,
                title = coordinator.title.ifEmpty { current.title },
                artist = coordinator.artist.ifEmpty { current.artist },
                album = coordinator.album.ifEmpty { current.album },
                art = coordinator.artBitmap ?: current.art,
                source = "Sonos",
                deviceName = "${coordinator.roomName} Sonos",
                volume = getActiveGroupAverageVolume(),
                elapsedSec = coordinator.elapsedSec,
                durationSec = coordinator.durationSec,
                positionMs = coordinator.elapsedSec * 1000L,
                durationMs = coordinator.durationSec * 1000L,
                subLabel = detectSourceSubLabel(coordinator.trackUri).ifEmpty { current.subLabel },
                groupLabel = getActiveGroupLabel(),
                shuffleEnabled = isShuffle,
                repeatEnabled = isRepeat,
                playMode = coordinator.playMode,
                sleepTimerSec = coordinator.sleepTimerSec,
                canSeek = coordinator.durationSec > 0 && !isVirtualLineInUri(coordinator.trackUri),
                trackUri = coordinator.trackUri,
                sonosMeta = coordinator.trackMetaXml,
                audioQuality = coordinator.audioQuality,
            )
        }
    }

    private fun confirmTopologyForMember(
        memberIp: String,
        memberUuid: String,
        expectedCoordinatorUuid: String,
    ): Boolean {
        val delays = retryDelaysMs
        val attempts = 1 + delays.size
        for (attempt in 0 until attempts) {
            if (attempt > 0) {
                val delayMs = delays[attempt - 1]
                if (delayMs > 0) {
                    try {
                        Thread.sleep(delayMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
            }
            val groups = fetchZoneGroupStateWithFallback(preferredIp = memberIp)
            if (groups != null) {
                val matchedMember = groups.firstNotNullOfOrNull { g ->
                    val found = g.members.firstOrNull { m ->
                        !m.invisible && (if (memberUuid.isNotEmpty() && m.uuid.isNotEmpty()) m.uuid == memberUuid else m.ip == memberIp)
                    }
                    if (found != null) g to found else null
                }
                if (matchedMember != null) {
                    val (group, _) = matchedMember
                    val converged = if (expectedCoordinatorUuid.isNotEmpty()) {
                        group.coordinatorUuid == expectedCoordinatorUuid
                    } else {
                        group.coordinatorUuid == matchedMember.second.uuid
                    }
                    if (converged) {
                        applyZoneGroupState(groups)
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun refreshGroupVolumesSync(coordinatorUuid: String) {
        if (coordinatorUuid.isEmpty()) return
        val groupMembers = speakers.values.filter {
            !it.invisible && (it.coordinatorUuid == coordinatorUuid || it.uuid == coordinatorUuid)
        }
        for (s in groupMembers) {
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
        if (groupMembers.size > 1) {
            val coordSpk = groupMembers.firstOrNull { it.uuid == coordinatorUuid || it.isCoordinator }
            if (coordSpk != null) {
                sendSoap(
                    ip = coordSpk.ip,
                    endpoint = "/MediaRenderer/GroupRenderingControl/Control",
                    service = "GroupRenderingControl:1",
                    action = "GetGroupVolume",
                    bodyXml = "<InstanceID>0</InstanceID>",
                )
            }
        }
    }

    private fun syncMediaMonitorGroupLabelAndVolume() {
        val current = MediaMonitor.currentState
        if (MediaMonitor.classifySource(current.source, current.packageName) == MediaMonitor.PlaybackOrigin.SONOS) {
            MediaMonitor.update(
                isPlaying = current.isPlaying,
                title = current.title,
                artist = current.artist,
                album = current.album,
                art = current.art,
                source = current.source,
                packageName = current.packageName,
                deviceName = current.deviceName,
                volume = getActiveGroupAverageVolume(),
                groupLabel = getActiveGroupLabel(),
                audioQuality = current.audioQuality,
                subLabel = current.subLabel,
                trackUri = current.trackUri,
            )
        }
    }

    fun setGroupVolume(
        coordinatorIp: String,
        volumePct: Int,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        val clamped = volumePct.coerceIn(0, 100)
        actionExecutor.execute {
            val coordIp = resolveCoordinatorIp(coordinatorIp)
            val spk = speakers[coordIp]
            val coordUuid = spk?.coordinatorUuid?.ifEmpty { spk.uuid } ?: ""
            val groupMembers = if (coordUuid.isNotEmpty()) {
                speakers.values.filter { it.coordinatorUuid == coordUuid || it.uuid == coordUuid }
            } else {
                listOfNotNull(spk)
            }
            val groupRes = if (groupMembers.size > 1) {
                sendSoap(
                    ip = coordIp,
                    endpoint = "/MediaRenderer/GroupRenderingControl/Control",
                    service = "GroupRenderingControl:1",
                    action = "SnapshotGroupVolume",
                    bodyXml = buildSnapshotGroupVolumeSoapBody(),
                )
                sendSoap(
                    ip = coordIp,
                    endpoint = "/MediaRenderer/GroupRenderingControl/Control",
                    service = "GroupRenderingControl:1",
                    action = "SetGroupVolume",
                    bodyXml = buildSetGroupVolumeSoapBody(clamped),
                )
            } else null
            val ok = if (groupRes != null) {
                groupMembers.forEach { it.volume = clamped }
                true
            } else {
                val singleRes = sendSoap(
                    ip = coordIp,
                    endpoint = "/MediaRenderer/RenderingControl/Control",
                    service = "RenderingControl:1",
                    action = "SetVolume",
                    bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$clamped</DesiredVolume>",
                )
                if (singleRes != null) {
                    spk?.volume = clamped
                    true
                } else {
                    false
                }
            }
            mainHandler.post { onDone?.invoke(ok) }
        }
    }

    internal fun buildJoinGroupSoapBody(coordinatorUuid: String): String =
        "<InstanceID>0</InstanceID><CurrentURI>x-rincon:${escapeXml(coordinatorUuid)}</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>"

    internal fun buildUngroupSoapBody(): String = "<InstanceID>0</InstanceID>"

    internal fun buildDelegateGroupCoordinationSoapBody(
        newCoordinatorUuid: String,
        rejoinGroup: Boolean = false,
    ): String =
        "<InstanceID>0</InstanceID><NewCoordinator>${escapeXml(newCoordinatorUuid)}</NewCoordinator><RejoinGroup>${if (rejoinGroup) "true" else "false"}</RejoinGroup>"

    internal fun buildSnapshotGroupVolumeSoapBody(): String = "<InstanceID>0</InstanceID>"

    internal fun buildSetGroupVolumeSoapBody(volumePct: Int): String =
        "<InstanceID>0</InstanceID><DesiredVolume>${volumePct.coerceIn(0, 100)}</DesiredVolume>"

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

    fun isTrackInCachedFavorites(title: String, trackUri: String): Boolean {
        val cleanUri = trackUri.trim()
        val cleanTitle = title.trim()
        if (cleanUri.isEmpty() && cleanTitle.isEmpty()) return false
        return cachedFavorites.any { fav ->
            (cleanUri.isNotEmpty() && fav.uri.isNotEmpty() && fav.uri == cleanUri) ||
                (cleanTitle.isNotEmpty() && fav.title.equals(cleanTitle, ignoreCase = true))
        }
    }

    fun browseQueue(count: Int = 50, onResult: (List<BrowseItem>) -> Unit) {
        actionExecutor.execute {
            val rawIp = preferredBrowseIp()
            val ip = rawIp?.let { resolveCoordinatorIp(it) }
            val items = if (ip != null) browseContentDirectorySync(ip, "Q:0", count.coerceIn(1, 100), 0) else emptyList()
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

    internal fun detectCodecLabel(uri: String, protocolInfo: String = ""): String {
        val combined = "${uri.lowercase()} ${protocolInfo.lowercase()}"
        return when {
            combined.contains(".flac") || combined.contains("audio/flac") || combined.contains("x-flac") -> "FLAC"
            combined.contains(".alac") || combined.contains("audio/alac") -> "ALAC"
            combined.contains(".wav") || combined.contains("audio/wav") || combined.contains("x-wav") -> "WAV"
            combined.contains(".aiff") || combined.contains(".aif") || combined.contains("audio/aiff") -> "AIFF"
            combined.contains(".dsf") || combined.contains(".dff") || combined.contains("audio/dsd") -> "DSD"
            combined.contains(".m4a") || combined.contains(".aac") || combined.contains("audio/mp4") || combined.contains("audio/aac") -> "AAC"
            combined.contains(".ogg") || combined.contains("audio/ogg") -> "OGG"
            combined.contains(".mp3") || combined.contains("audio/mpeg") -> "MP3"
            else -> ""
        }
    }

    fun probeLibraryCapabilities(
        speakerIp: String?,
        onResult: (LibraryCapabilities) -> Unit,
    ) {
        libraryExecutor.execute {
            val primaryIp = speakerIp?.takeIf { speakers.containsKey(it) } ?: preferredBrowseIp()
            if (primaryIp == null) {
                mainHandler.post { onResult(LibraryCapabilities(hasNasFolders = false, hasLocalIndex = false, probeFailed = true)) }
                return@execute
            }
            val nasResp = browseContentDirectoryPageSync(ip = primaryIp, objectId = "S:", count = 1, startIndex = 0)
            val albumResp = browseContentDirectoryPageSync(ip = primaryIp, objectId = "A:ALBUM", count = 1, startIndex = 0)
            val caps = LibraryCapabilities(
                hasNasFolders = nasResp.totalMatches > 0 || nasResp.items.isNotEmpty(),
                hasLocalIndex = albumResp.totalMatches > 0 || albumResp.items.isNotEmpty(),
                probeFailed = false,
            )
            Log.i(TAG, "probeLibraryCapabilities ip=$primaryIp nas=${caps.hasNasFolders} localIndex=${caps.hasLocalIndex}")
            mainHandler.post { onResult(caps) }
        }
    }

    fun playTracksAsync(
        targetIp: String?,
        tracks: List<BrowseItem>,
        shuffle: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        val playable = tracks.filter { !it.isContainer && it.uri.isNotBlank() }
        if (playable.isEmpty()) {
            mainHandler.post { onResult?.invoke(false) }
            return
        }
        actionExecutor.execute {
            val rawIp = targetIp?.takeIf { speakers.containsKey(it) } ?: preferredBrowseIp()
            if (rawIp == null) {
                mainHandler.post { onResult?.invoke(false) }
                return@execute
            }
            val coordIp = resolveCoordinatorIp(rawIp)
            val spk = speakers[coordIp]
            if (spk == null || spk.uuid.isEmpty()) {
                mainHandler.post { onResult?.invoke(false) }
                return@execute
            }
            pinnedSpeakerIp = coordIp
            activeSpeakerIp = coordIp
            val queueTracks = if (shuffle) playable.shuffled() else playable
            sendSoap(
                ip = coordIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "RemoveAllTracksFromQueue",
                bodyXml = "<InstanceID>0</InstanceID>",
            )
            var addedAny = false
            for (t in queueTracks) {
                val addRes = sendSoap(
                    ip = coordIp,
                    endpoint = "/MediaRenderer/AVTransport/Control",
                    service = "AVTransport:1",
                    action = "AddURIToQueue",
                    bodyXml = "<InstanceID>0</InstanceID>" +
                        "<EnqueuedURI>${escapeXml(t.uri)}</EnqueuedURI>" +
                        "<EnqueuedURIMetaData>${escapeXml(t.metaXml)}</EnqueuedURIMetaData>" +
                        "<DesiredFirstTrackNumberEnqueued>0</DesiredFirstTrackNumberEnqueued>" +
                        "<EnqueueAsNext>0</EnqueueAsNext>"
                )
                if (addRes != null) addedAny = true
            }
            if (!addedAny) {
                mainHandler.post { onResult?.invoke(false) }
                return@execute
            }
            val coordUuid = spk.coordinatorUuid.ifEmpty { spk.uuid }
            sendSoap(
                ip = coordIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "SetAVTransportURI",
                bodyXml = "<InstanceID>0</InstanceID><CurrentURI>x-rincon-queue:${escapeXml(coordUuid)}#0</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>"
            )
            sendSoap(
                ip = coordIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "Seek",
                bodyXml = "<InstanceID>0</InstanceID><Unit>TRACK_NR</Unit><Target>1</Target>"
            )
            val playRes = sendSoap(
                ip = coordIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "Play",
                bodyXml = "<InstanceID>0</InstanceID><Speed>1</Speed>"
            )
            val ok = playRes != null
            if (ok) {
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {}
                speakers[coordIp]?.let { pollCoordinatorAfterPlaybackStart(it) }
                pollSpeakers()
            }
            mainHandler.post {
                onSpeakersDiscovered?.invoke()
                onResult?.invoke(ok)
            }
        }
    }

    fun browseLibraryPage(
        speakerIp: String?,
        objectId: String,
        startingIndex: Int = 0,
        requestedCount: Int = 50,
        onResult: (BrowsePage) -> Unit,
    ) {
        libraryExecutor.execute {
            val primaryIp = speakerIp?.takeIf { speakers.containsKey(it) } ?: preferredBrowseIp()
            if (primaryIp == null) {
                Log.w(TAG, "browseLibraryPage($objectId): no speaker IP available")
                mainHandler.post { onResult(BrowsePage(emptyList(), startingIndex, 0, 0)) }
                return@execute
            }
            var usedIp = primaryIp
            var page = browseContentDirectoryPageSync(
                ip = primaryIp,
                objectId = objectId,
                count = requestedCount.coerceIn(1, 100),
                startIndex = startingIndex.coerceAtLeast(0),
            )
            if (page.items.isEmpty() && startingIndex == 0) {
                val fallbackIp = preferredBrowseIp()?.takeIf { it != primaryIp }
                    ?: speakers.values.firstOrNull { it.ip != primaryIp }?.ip
                if (fallbackIp != null) {
                    val retry = browseContentDirectoryPageSync(
                        ip = fallbackIp,
                        objectId = objectId,
                        count = requestedCount.coerceIn(1, 100),
                        startIndex = 0,
                    )
                    if (retry.items.isNotEmpty()) {
                        usedIp = fallbackIp
                        page = retry
                    }
                }
            }
            if (page.items.isEmpty() && objectId == "FV:2" && startingIndex == 0 && cachedFavorites.isNotEmpty()) {
                page = BrowsePage(cachedFavorites, 0, cachedFavorites.size, cachedFavorites.size)
            }
            Log.i(TAG, "browseLibraryPage($objectId) ip=$usedIp start=$startingIndex returned=${page.items.size} total=${page.totalMatches}")
            if (objectId == "FV:2" && startingIndex == 0 && page.items.isNotEmpty()) {
                cachedFavorites = page.items
            } else if (objectId == "Q:0" && startingIndex == 0 && page.items.isNotEmpty()) {
                cachedQueue = page.items
            }
            mainHandler.post { onResult(page) }
        }
    }

    private fun browseContentDirectorySync(
        ip: String,
        objectId: String,
        count: Int,
        startIndex: Int = 0,
    ): List<BrowseItem> = browseContentDirectoryPageSync(ip, objectId, count, startIndex).items

    private fun browseContentDirectoryPageSync(
        ip: String,
        objectId: String,
        count: Int,
        startIndex: Int = 0,
    ): BrowsePage {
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
                "<SortCriteria></SortCriteria>",
            timeoutMs = 5000,
        )
        if (resp == null) {
            Log.w(TAG, "ContentDirectory Browse null response ip=$ip objectId=$objectId start=$startIndex")
            return BrowsePage(emptyList(), startIndex, 0, 0)
        }
        return parseContentDirectoryBrowseResponse(resp, ip, startIndex)
    }

    fun jumpToQueueTrackAsync(trackNumber1Based: Int) {
        actionExecutor.execute {
            val rawIp = activeSpeakerIp ?: speakers.keys.firstOrNull() ?: return@execute
            val coordIp = resolveCoordinatorIp(rawIp)
            val target = trackNumber1Based.coerceAtLeast(1)
            sendSoap(
                ip = coordIp,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "Seek",
                bodyXml = "<InstanceID>0</InstanceID><Unit>TRACK_NR</Unit><Target>$target</Target>"
            )
            play(coordIp)
        }
    }

    internal fun extractDurationSec(posXml: String, decodedMeta: String): Int {
        val rawTrackDuration = extractTag(posXml, "TrackDuration")
        val fromTrack = parseHmsSeconds(rawTrackDuration)
        if (fromTrack > 0) return fromTrack
        if (decodedMeta.isBlank()) return 0
        val resStart = decodedMeta.indexOf("<res")
        if (resStart < 0) return 0
        val resEnd = decodedMeta.indexOf('>', resStart)
        if (resEnd < 0) return 0
        val resAttrs = decodedMeta.substring(resStart, resEnd)
        return parseHmsSeconds(extractXmlAttr(resAttrs, "duration"))
    }

    internal fun pollCoordinatorAfterPlaybackStart(coord: Speaker) {
        pollSingleCoordinatorImmediately(coord)
        if (coord.durationSec <= 0) {
            mainHandler.postDelayed({
                actionExecutor.execute {
                    pollSingleCoordinatorImmediately(coord)
                }
            }, 500L)
        }
    }

    fun playUriAsync(uri: String, metaXml: String = "") {
        if (uri.isBlank()) return
        actionExecutor.execute {
            val ip = preferredBrowseIp() ?: return@execute
            val coordIp = resolveCoordinatorIp(ip)
            val ok = playUriSync(coordIp, uri, metaXml)
            if (ok) {
                speakers[coordIp]?.let { pollCoordinatorAfterPlaybackStart(it) }
            }
        }
    }

    fun playUriOnSpeakerAsync(
        targetIp: String?,
        uri: String,
        metaXml: String = "",
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        if (uri.isBlank()) {
            mainHandler.post { onResult?.invoke(false) }
            return
        }
        actionExecutor.execute {
            val rawIp = targetIp?.takeIf { speakers.containsKey(it) } ?: preferredBrowseIp()
            if (rawIp == null) {
                mainHandler.post { onResult?.invoke(false) }
                return@execute
            }
            val coordIp = resolveCoordinatorIp(rawIp)
            pinnedSpeakerIp = coordIp
            activeSpeakerIp = coordIp
            val ok = playUriSync(coordIp, uri, metaXml)
            if (ok) {
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {}
                speakers[coordIp]?.let { pollCoordinatorAfterPlaybackStart(it) }
                pollSpeakers()
            }
            mainHandler.post {
                onSpeakersDiscovered?.invoke()
                onResult?.invoke(ok)
            }
        }
    }

    private fun playUriSync(ip: String, uri: String, metaXml: String = ""): Boolean {
        if (uri.isBlank()) return false
        val spk = speakers[ip]
        if (isQueueableFavoriteUri(uri) && spk != null && spk.uuid.isNotEmpty()) {
            sendSoap(
                ip = ip,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "RemoveAllTracksFromQueue",
                bodyXml = "<InstanceID>0</InstanceID>",
            )
            val addRes = sendSoap(
                ip = ip,
                endpoint = "/MediaRenderer/AVTransport/Control",
                service = "AVTransport:1",
                action = "AddURIToQueue",
                bodyXml = "<InstanceID>0</InstanceID>" +
                    "<EnqueuedURI>${escapeXml(uri)}</EnqueuedURI>" +
                    "<EnqueuedURIMetaData>${escapeXml(metaXml)}</EnqueuedURIMetaData>" +
                    "<DesiredFirstTrackNumberEnqueued>0</DesiredFirstTrackNumberEnqueued>" +
                    "<EnqueueAsNext>0</EnqueueAsNext>"
            )
            if (addRes != null) {
                val firstTrack = (extractTag(addRes, "FirstTrackNumberEnqueued").toIntOrNull() ?: 1).coerceAtLeast(1)
                val coordUuid = spk.coordinatorUuid.ifEmpty { spk.uuid }
                sendSoap(
                    ip = ip,
                    endpoint = "/MediaRenderer/AVTransport/Control",
                    service = "AVTransport:1",
                    action = "SetAVTransportURI",
                    bodyXml = "<InstanceID>0</InstanceID><CurrentURI>x-rincon-queue:${escapeXml(coordUuid)}#0</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>"
                )
                sendSoap(
                    ip = ip,
                    endpoint = "/MediaRenderer/AVTransport/Control",
                    service = "AVTransport:1",
                    action = "Seek",
                    bodyXml = "<InstanceID>0</InstanceID><Unit>TRACK_NR</Unit><Target>$firstTrack</Target>"
                )
                val playRes = sendSoap(
                    ip = ip,
                    endpoint = "/MediaRenderer/AVTransport/Control",
                    service = "AVTransport:1",
                    action = "Play",
                    bodyXml = "<InstanceID>0</InstanceID><Speed>1</Speed>"
                )
                return playRes != null
            }
        }
        val setRes = sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "SetAVTransportURI",
            bodyXml = "<InstanceID>0</InstanceID>" +
                "<CurrentURI>${escapeXml(uri)}</CurrentURI>" +
                "<CurrentURIMetaData>${escapeXml(metaXml)}</CurrentURIMetaData>"
        )
        val playRes = sendSoap(
            ip = ip,
            endpoint = "/MediaRenderer/AVTransport/Control",
            service = "AVTransport:1",
            action = "Play",
            bodyXml = "<InstanceID>0</InstanceID><Speed>1</Speed>"
        )
        return setRes != null && playRes != null
    }

    private fun fetchZoneGroupStateWithFallback(preferredIp: String? = null): List<ZoneGroupInfo>? {
        val candidates = ArrayList<String>(speakers.size + 1)
        preferredIp?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
        activeSpeakerIp?.takeIf { it.isNotBlank() && it !in candidates }?.let { candidates.add(it) }
        for (k in speakers.keys) {
            if (k !in candidates) candidates.add(k)
        }
        var xml: String? = null
        for (probeIp in candidates) {
            xml = sendSoap(
                ip = probeIp,
                endpoint = "/ZoneGroupTopology/Control",
                service = "ZoneGroupTopology:1",
                action = "GetZoneGroupState",
                bodyXml = ""
            )
            if (xml != null) break
        }
        if (xml == null) return null
        val rawState = extractTag(xml, "ZoneGroupState")
        if (rawState.isEmpty()) return null
        return parseZoneGroupStateXml(unescapeXml(rawState))
    }

    private fun refreshTopologyInternal() {
        val groups = fetchZoneGroupStateWithFallback() ?: return
        applyZoneGroupState(groups)
        notifyStateListeners()
    }

    internal fun applyZoneGroupState(groups: List<ZoneGroupInfo>) {
        val now = clockMs()
        val visibleIps = HashSet<String>()
        val invisibleUuids = HashSet<String>()
        for (g in groups) {
            for (m in g.members) {
                if (m.invisible || m.ip.isEmpty()) {
                    if (m.uuid.isNotEmpty()) invisibleUuids.add(m.uuid)
                    continue
                }
                val existingKey = (if (m.uuid.isNotEmpty()) speakers.values.firstOrNull { it.uuid == m.uuid } else null)?.ip
                    ?: speakers.values.firstOrNull { it.ip == m.ip }?.ip
                    ?: speakers.values.firstOrNull {
                        it.ip.substringBefore(':') == m.ip && (it.uuid.isEmpty() || m.uuid.isEmpty())
                    }?.ip
                    ?: m.ip
                visibleIps.add(existingKey)
                val existing = speakers[existingKey] ?: Speaker(ip = existingKey).also { speakers[existingKey] = it }
                if (m.zoneName.isNotEmpty()) existing.roomName = m.zoneName
                if (m.uuid.isNotEmpty()) existing.uuid = m.uuid
                existing.invisible = false

                val overrideKey = m.uuid.ifEmpty { existingKey }
                val override = optimisticOverrides[overrideKey]
                val effectiveCoordUuid = if (override != null && now < override.expiresAtMs) {
                    if (g.coordinatorUuid == override.expectedCoordinatorUuid) {
                        optimisticOverrides.remove(overrideKey)
                        g.coordinatorUuid
                    } else {
                        override.expectedCoordinatorUuid
                    }
                } else {
                    if (override != null) optimisticOverrides.remove(overrideKey)
                    g.coordinatorUuid
                }
                existing.coordinatorUuid = effectiveCoordUuid
                existing.isCoordinator = (m.uuid == effectiveCoordUuid)
                existing.lastUpdated = now
            }
        }
        if (visibleIps.isNotEmpty()) {
            val it = speakers.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key !in visibleIps || entry.value.uuid in invisibleUuids) {
                    it.remove()
                    if (activeSpeakerIp == entry.key) activeSpeakerIp = null
                    if (pinnedSpeakerIp == entry.key) pinnedSpeakerIp = null
                }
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
        soapTransportForTest?.let { return it(ip, endpoint, service, action, bodyXml) }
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

            val code = conn.responseCode
            if (service.startsWith("GroupRenderingControl") ||
                service.startsWith("ZoneGroupTopology") ||
                action == "SetAVTransportURI" ||
                action == "BecomeCoordinatorOfStandaloneGroup" ||
                action == "DelegateGroupCoordinationTo" ||
                action == "Seek" ||
                action == "SetPlayMode"
            ) {
                Log.i(TAG, "UPnP $service#$action ip=$ip -> HTTP $code")
            }
            if (code in 200..299) {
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
        return !(lower.startsWith("x-sonosapi-stream:") ||
            lower.startsWith("x-sonosapi-hls:") ||
            lower.startsWith("x-sonosapi-hls-static:") ||
            lower.startsWith("x-sonosapi-radio:") ||
            lower.startsWith("x-rincon-mp3radio:") ||
            lower.startsWith("hls-radio:") ||
            lower.startsWith("aac:"))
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

    internal fun parseContentDirectoryBrowseResponse(
        soapResponseXml: String,
        speakerIp: String,
        startingIndex: Int = 0,
    ): BrowsePage {
        val rawResult = extractTag(soapResponseXml, "Result")
        val items = if (rawResult.isEmpty()) {
            emptyList()
        } else {
            parseDidlBrowseItems(unescapeXml(rawResult), speakerIp, startingIndex)
        }
        val returned = extractTag(soapResponseXml, "NumberReturned").toIntOrNull() ?: items.size
        val total = extractTag(soapResponseXml, "TotalMatches").toIntOrNull() ?: (startingIndex + items.size)
        return BrowsePage(
            items = items,
            startingIndex = startingIndex.coerceAtLeast(0),
            numberReturned = returned.coerceAtLeast(0),
            totalMatches = total.coerceAtLeast(items.size),
        )
    }

    internal fun parseDidlBrowseItems(didlXml: String, speakerIp: String, startIndex: Int = 0): List<BrowseItem> {
        val items = ArrayList<BrowseItem>()
        val nodeRegex = Regex("""<(item|container)\b([^>]*)>(.*?)</\1>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        var idx = startIndex.coerceAtLeast(0) + 1
        for (m in nodeRegex.findAll(didlXml)) {
            val isContainer = m.groupValues[1].equals("container", ignoreCase = true)
            val attrs = m.groupValues[2]
            val body = m.groupValues[3]
            val id = unescapeXml(extractXmlAttr(attrs, "id"))
            val title = extractMetadataTag(body, "dc:title")
            if (title.isEmpty()) continue
            val resMd = unescapeXml(extractTag(body, "r:resMD").trim())
            val creator = extractMetadataTag(body, "dc:creator")
                .ifEmpty { extractMetadataTag(body, "upnp:artist") }
                .ifEmpty { extractMetadataTag(body, "r:albumArtist") }
                .ifEmpty { extractMetadataTag(body, "r:description") }
                .ifEmpty {
                    if (resMd.isNotEmpty()) {
                        extractMetadataTag(resMd, "dc:creator")
                            .ifEmpty { extractMetadataTag(resMd, "upnp:artist") }
                            .ifEmpty { extractMetadataTag(resMd, "r:albumArtist") }
                            .ifEmpty { extractMetadataTag(resMd, "r:description") }
                    } else ""
                }
            val outerClass = extractMetadataTag(body, "upnp:class")
            val upnpClass = if (outerClass.contains("sonos-favorite", ignoreCase = true) && resMd.isNotEmpty()) {
                extractMetadataTag(resMd, "upnp:class").ifEmpty { outerClass }
            } else {
                outerClass.ifEmpty { if (resMd.isNotEmpty()) extractMetadataTag(resMd, "upnp:class") else "" }
            }
            val uri = unescapeXml(extractTag(body, "res").trim())
                .ifEmpty { if (resMd.isNotEmpty()) unescapeXml(extractTag(resMd, "res").trim()) else "" }
            val rawArt = unescapeXml(extractTag(body, "upnp:albumArtURI").ifEmpty { extractTag(body, "r:albumArtURI") })
                .ifEmpty {
                    if (resMd.isNotEmpty()) {
                        unescapeXml(extractTag(resMd, "upnp:albumArtURI").ifEmpty { extractTag(resMd, "r:albumArtURI") })
                    } else ""
                }
            val fullArt = when {
                rawArt.isEmpty() -> ""
                rawArt.startsWith("http", ignoreCase = true) -> rawArt
                speakerIp.isNotEmpty() -> {
                    val path = if (rawArt.startsWith("/")) rawArt else "/$rawArt"
                    "${httpBaseForIp(speakerIp)}$path"
                }
                else -> rawArt
            }
            val resAttrs = Regex("""<res\b([^>]*)>""", RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1).orEmpty()
                .ifEmpty {
                    if (resMd.isNotEmpty()) {
                        Regex("""<res\b([^>]*)>""", RegexOption.IGNORE_CASE).find(resMd)?.groupValues?.get(1).orEmpty()
                    } else ""
                }
            val durationSec = parseHmsSeconds(extractXmlAttr(resAttrs, "duration"))
            val protocolInfo = extractXmlAttr(resAttrs, "protocolInfo")
            val codecLabel = detectCodecLabel(uri, protocolInfo)
            val fullMeta = resMd.ifEmpty { "<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\">${m.value}</DIDL-Lite>" }
            items.add(
                BrowseItem(
                    id = id.ifEmpty { "item_$idx" },
                    title = title,
                    subtitle = creator.ifEmpty { "Sonos" },
                    uri = uri,
                    metaXml = fullMeta,
                    artUrl = fullArt,
                    trackNumber = idx,
                    isContainer = isContainer,
                    upnpClass = upnpClass,
                    durationSec = durationSec,
                    codecLabel = codecLabel,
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
        activeCoordinatorUuid = null
        pinnedSpeakerIp = null
        wasPlayingSonos = false
        pollCycleCount = 0
        stoppedPollStreak = 0
        stoppedSinceMs = 0L
        lastCoordinatorScanMs = 0L
        coordinatorHandoffUntilMs = 0L
        pendingGroupVolume.set(-1)
        groupVolumeSnapshot.clear()
        snapshotGroupKey = ""
        groupMuted = false
        needUnmuteOnNextVol.set(false)
        onSpeakersDiscovered = null
        stateListeners.clear()
        optimisticOverrides.clear()
        optimisticPlayPauseUntilMs = 0L
        optimisticExpectedPlaying = false
        optimisticPlayPauseSeq.set(0L)
        clockMs = { System.currentTimeMillis() }
        retryDelaysMs = listOf(700L, 1500L)
        soapTransportForTest = null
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
        invisible: Boolean = false,
    ) {
        speakers[ip] = Speaker(
            ip = ip,
            roomName = roomName,
            uuid = uuid,
            coordinatorUuid = coordinatorUuid,
            isCoordinator = isCoordinator,
            volume = volume,
            invisible = invisible,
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
