package com.portalhacks.frame

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Unified media monitor and transport hub for Portal-Frame.
 *
 * Consolidates media updates from:
 * 1. Background Android media apps (Spotify Connect, SmartTube, YouTube Music) via NotificationListenerService.
 * 2. Native AirPlay 1 audio receiver streams from Apple devices.
 *
 * Provides media state to SlideshowController's Now Playing pill and AlbumServer's fleet dashboard.
 */
object MediaMonitor {

    private const val TAG = "MediaMonitor"
    private const val MAX_RECENT_TRACKS = 25
    private const val MAX_THUMB_CACHE = 24
    private const val THUMB_SIZE_PX = 80
    private const val MAX_COVER_DIM_PX = 512

    data class State(
        val isPlaying: Boolean = false,
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val art: Bitmap? = null,
        val source: String = "", // "Spotify", "Sonos", "AirPlay", "YouTube", etc.
        val packageName: String = "",
        val deviceName: String = "",
        val volume: Int = -1, // 0 - 100, -1 if unknown
        val timestamp: Long = System.currentTimeMillis(),
        val elapsedSec: Int = 0,
        val durationSec: Int = 0,
        val positionMs: Long = elapsedSec.coerceAtLeast(0) * 1000L,
        val durationMs: Long = durationSec.coerceAtLeast(0) * 1000L,
        val stateUpdatedAtMs: Long = timestamp,
        val subLabel: String = "",
        val groupLabel: String = "",
        val shuffleEnabled: Boolean = false,
        val repeatEnabled: Boolean = false,
        val playMode: String = "",
        val sleepTimerSec: Int = 0,
        val canSeek: Boolean = false,
        val trackUri: String = "",
        val audioQuality: String = ""
    )

    data class RecentTrack(
        val key: String,
        val title: String,
        val artist: String,
        val album: String,
        val source: String,
        val subLabel: String,
        val durationSec: Int,
        val thumbKey: String,
        val sonosUri: String = "",
        val sonosMeta: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    )

    interface Listener {
        fun onMediaStateChanged(state: State)
    }

    @Volatile
    var currentState: State = State()
        private set

    private val _stateFlow = MutableStateFlow(currentState)
    val stateFlow: StateFlow<State> = _stateFlow.asStateFlow()

    private fun setState(state: State) {
        currentState = state
        _stateFlow.value = state
    }

    fun shouldAdvanceProgressTicker(
        isPlaying: Boolean,
        positionMs: Long,
        durationMs: Long,
    ): Boolean = isPlaying && durationMs > 0L && positionMs < durationMs

    fun computeInterpolatedPositionMs(
        isPlaying: Boolean,
        positionMs: Long,
        durationMs: Long,
        stateUpdatedAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val safeDur = durationMs.coerceAtLeast(0L)
        val clampedBase = if (safeDur > 0L) positionMs.coerceIn(0L, safeDur) else positionMs.coerceAtLeast(0L)
        if (!isPlaying || safeDur <= 0L || clampedBase >= safeDur) {
            return clampedBase
        }
        val elapsedSinceUpdate = (nowMs - stateUpdatedAtMs).coerceAtLeast(0L)
        return (clampedBase + elapsedSinceUpdate).coerceIn(0L, safeDur)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val artExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "media-art-fetch").apply { isDaemon = true }
    }
    private val historyLock = Any()
    private val recentTracks = ArrayDeque<RecentTrack>(MAX_RECENT_TRACKS + 1)
    private val thumbCache = object : LruCache<String, Bitmap>(MAX_THUMB_CACHE) {
        // Let GC release displaced small thumbnails naturally without pulling bitmaps out under active ImageViews
        override fun entryRemoved(evicted: Boolean, key: String?, oldValue: Bitmap?, newValue: Bitmap?) {}
    }
    @Volatile
    private var lastExternalArtUrl: String = ""

    @Volatile
    var isListenerConnected: Boolean = false

    @Volatile
    var activeController: MediaController? = null

    @Volatile
    var airPlayActionCallback: ((action: String) -> Unit)? = null

    @Volatile
    var airPlayVolumeCallback: ((volume01: Float) -> Unit)? = null

    @Volatile
    var sonosActionCallback: ((action: String, arg: Any?) -> Unit)? = null

    @Volatile
    var sendspinActionCallback: ((action: String, arg: Any?) -> Unit)? = null

    @Volatile
    var externalActionCallback: ((action: String, arg: Any?) -> Unit)? = null

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
            listener.onMediaStateChanged(currentState)
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun update(
        isPlaying: Boolean,
        title: String,
        artist: String,
        album: String = "",
        art: Bitmap? = null,
        source: String = "",
        packageName: String = "",
        deviceName: String = "",
        volume: Int = -1,
        elapsedSec: Int = -1,
        durationSec: Int = -1,
        positionMs: Long = -1L,
        durationMs: Long = -1L,
        stateUpdatedAtMs: Long = System.currentTimeMillis(),
        subLabel: String = "",
        groupLabel: String = "",
        shuffleEnabled: Boolean? = null,
        repeatEnabled: Boolean? = null,
        playMode: String? = null,
        sleepTimerSec: Int = -1,
        canSeek: Boolean? = null,
        trackUri: String = "",
        sonosMeta: String = "",
        audioQuality: String = ""
    ) {
        val isSonos = source.contains("Sonos", ignoreCase = true)
        val cleanTitle = SonosMonitor.cleanMetadataText(title)
        val cleanArtist = SonosMonitor.cleanMetadataText(artist)
        val cleanAlbum = SonosMonitor.sanitizeAlbumText(album)
        val isDummySonos = isSonos && (
            cleanTitle.isEmpty() ||
            cleanTitle.equals("Playing on Sonos", ignoreCase = true) ||
            cleanTitle.equals("Sonos", ignoreCase = true) ||
            cleanTitle.equals("TV", ignoreCase = true) ||
            cleanTitle.equals("Audio In", ignoreCase = true) ||
            cleanTitle.equals("Line-in", ignoreCase = true) ||
            cleanTitle.equals("NOT_IMPLEMENTED", ignoreCase = true)
        )

        val safeTitle = if (isDummySonos) {
            ""
        } else {
            cleanTitle.ifEmpty {
                if (isPlaying) (if (source.isNotEmpty()) source else "Playing Media") else ""
            }
        }
        val effectiveIsPlaying = if (isSonos && (safeTitle.isEmpty() || isDummySonos)) false else isPlaying
        val safeArtist = cleanArtist.ifEmpty {
            if (safeTitle.isNotEmpty()) "Audio Playback" else ""
        }
        val effectiveDevice = deviceName.ifEmpty {
            if (isSonos) "Sonos Speaker" else "Portal Living Room"
        }
        val effectiveDurationMs = when {
            durationMs >= 0L -> durationMs
            durationSec >= 0 -> durationSec * 1000L
            !isSonos && safeTitle.isNotEmpty() -> getDuration().coerceAtLeast(0L)
            else -> 0L
        }
        val rawPositionMs = when {
            positionMs >= 0L -> positionMs
            elapsedSec >= 0 -> elapsedSec * 1000L
            !isSonos && safeTitle.isNotEmpty() -> getPlaybackPosition().coerceAtLeast(0L)
            else -> 0L
        }
        val effectivePositionMs = if (effectiveDurationMs > 0L) {
            rawPositionMs.coerceIn(0L, effectiveDurationMs)
        } else {
            rawPositionMs.coerceAtLeast(0L)
        }
        val effectiveElapsed = (effectivePositionMs / 1000L).toInt()
        val effectiveDuration = (effectiveDurationMs / 1000L).toInt()
        val effectiveArt = art ?: if (safeTitle.isNotEmpty() && safeTitle == currentState.title) currentState.art else null
        val newState = State(
            isPlaying = effectiveIsPlaying,
            title = safeTitle,
            artist = safeArtist,
            album = cleanAlbum,
            art = effectiveArt,
            source = source,
            packageName = packageName,
            deviceName = effectiveDevice,
            volume = if (volume >= 0) volume else currentState.volume,
            timestamp = stateUpdatedAtMs,
            elapsedSec = effectiveElapsed,
            durationSec = effectiveDuration.coerceAtLeast(0),
            positionMs = effectivePositionMs,
            durationMs = effectiveDurationMs,
            stateUpdatedAtMs = stateUpdatedAtMs,
            subLabel = subLabel.trim(),
            groupLabel = groupLabel.trim(),
            shuffleEnabled = shuffleEnabled ?: if (isSonos) false else currentState.shuffleEnabled,
            repeatEnabled = repeatEnabled ?: if (isSonos) false else currentState.repeatEnabled,
            playMode = playMode ?: if (isSonos) currentState.playMode else "",
            sleepTimerSec = if (sleepTimerSec >= 0) sleepTimerSec else 0,
            canSeek = canSeek ?: (effectiveDuration > 0 && (isSonos || activeController != null)),
            trackUri = trackUri.ifEmpty {
                if (safeTitle == currentState.title && subLabel.trim().equals(currentState.subLabel, ignoreCase = true)) {
                    currentState.trackUri
                } else {
                    ""
                }
            },
            audioQuality = audioQuality.trim().ifEmpty {
                if (safeTitle == currentState.title && subLabel.trim().equals(currentState.subLabel, ignoreCase = true)) {
                    currentState.audioQuality
                } else {
                    ""
                }
            }
        )
        setState(newState)
        MediaDiagnostics.recordMediaStateTransition(newState, classifySource(source, packageName))
        if (effectiveIsPlaying && safeTitle.isNotEmpty() && !isDummySonos) {
            recordHistory(newState, sonosMeta)
        }
        notifyListeners()
    }

    internal fun applyExternalMedia(
        isPlaying: Boolean,
        title: String,
        artist: String = "",
        album: String = "",
        source: String = "Music Assistant",
        artUrl: String = "",
        deviceName: String = "",
        volume: Int = -1,
        context: Context? = null
    ) {
        val cleanTitle = title.trim()
        if (!isPlaying && cleanTitle.isEmpty()) {
            lastExternalArtUrl = ""
            clear()
            return
        }

        val effectiveSource = source.trim().ifEmpty { "Music Assistant" }
        val effectiveDevice = deviceName.trim()
            .ifEmpty { context?.let { ConfigReceiver.getDeviceDisplayName(it) } ?: "Portal" }
        val cleanArtUrl = artUrl.trim()
        val pkg = ""
        if (cleanArtUrl.isEmpty()) lastExternalArtUrl = ""

        update(
            isPlaying = isPlaying,
            title = cleanTitle,
            artist = artist,
            album = album,
            art = null,
            source = effectiveSource,
            packageName = pkg,
            deviceName = effectiveDevice,
            volume = volume
        )

        if (cleanArtUrl.startsWith("http://", ignoreCase = true) || cleanArtUrl.startsWith("https://", ignoreCase = true)) {
            if (cleanArtUrl != lastExternalArtUrl || currentState.art == null) {
                lastExternalArtUrl = cleanArtUrl
                fetchExternalAlbumArt(cleanArtUrl, cleanTitle)
            }
        }
    }

    /**
     * Parses external media state pushed from Home Assistant / Music Assistant
     * (`POST /api/media/update` or MQTT `$prefix/media/set`) and fetches artwork when given.
     */
    fun updateFromExternalJson(
        rawJson: String,
        context: Context? = null,
        defaultSource: String = "Music Assistant"
    ): Boolean {
        return try {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty() || trimmed.equals("clear", ignoreCase = true) || trimmed.equals("idle", ignoreCase = true)) {
                lastExternalArtUrl = ""
                clear()
                return true
            }
            val json = JSONObject(trimmed)
            val stateStr = (json.optString("state", "") as String?)?.trim() ?: ""
            val isPlaying = when {
                json.has("isPlaying") -> json.optBoolean("isPlaying", false)
                json.has("playing") -> json.optBoolean("playing", false)
                stateStr.isNotEmpty() -> stateStr.equals("playing", ignoreCase = true)
                else -> true
            }
            val title = ((json.optString("title", "") as String?)?.ifEmpty { json.optString("track", "") as String? })?.trim() ?: ""
            val artist = (json.optString("artist", "") as String?)?.trim() ?: ""
            val album = (json.optString("album", "") as String?)?.trim() ?: ""
            val source = ((json.optString("source", "") as String?)?.trim() ?: "").ifEmpty { defaultSource }
            val deviceName = ((json.optString("deviceName", "") as String?)?.ifEmpty { json.optString("player", "") as String? })?.trim() ?: ""
            val artUrl = ((json.optString("artUrl", "") as String?)?.ifEmpty { json.optString("entity_picture", "") as String? })?.trim() ?: ""
            val rawVol = if (json.has("volume")) json.optDouble("volume", -1.0) else -1.0
            val vol = when {
                rawVol > 0.0 && rawVol <= 1.0 && !json.optBoolean("volume_is_percent", false) ->
                    (rawVol * 100.0).toInt().coerceIn(0, 100)
                rawVol >= 0.0 -> rawVol.toInt().coerceIn(0, 100)
                else -> -1
            }

            applyExternalMedia(
                isPlaying = isPlaying,
                title = title,
                artist = artist,
                album = album,
                source = source,
                artUrl = artUrl,
                deviceName = deviceName,
                volume = vol,
                context = context
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed parsing external media JSON: ${e.message}")
            false
        }
    }

    private fun fetchExternalAlbumArt(artUrl: String, expectedTitle: String) {
        artExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(artUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 8000
                    instanceFollowRedirects = true
                }
                if (conn.responseCode in 200..299) {
                    val bmp = conn.inputStream.use { stream ->
                        decodeDownsampledBitmap(stream, MAX_COVER_DIM_PX)
                    }
                    if (bmp != null && currentState.title == expectedTitle) {
                        setState(currentState.copy(art = bmp))
                        cacheThumbFromBitmap("${currentState.title}|${currentState.artist}".lowercase(), bmp)
                        notifyListeners()
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Failed fetching external album art ($artUrl): ${e.message}")
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    internal fun decodeDownsampledBitmap(stream: InputStream, maxDimPx: Int = MAX_COVER_DIM_PX): Bitmap? {
        return try {
            val out = ByteArrayOutputStream(16_384)
            val buf = ByteArray(8192)
            var read: Int
            var total = 0
            val maxBytes = 6 * 1024 * 1024
            while (stream.read(buf).also { read = it } != -1) {
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            val target = maxDimPx.coerceAtLeast(32)
            while ((w / sample) > target * 2 || (h / sample) > target * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        }
    }

    private fun cacheThumbFromBitmap(key: String, bmp: Bitmap?) {
        if (bmp == null || bmp.isRecycled || key.isBlank()) return
        try {
            if (thumbCache.get(key) != null) return
            val w = bmp.width
            val h = bmp.height
            if (w <= 0 || h <= 0) return
            val scale = (THUMB_SIZE_PX.toFloat() / maxOf(w, h)).coerceAtMost(1f)
            val tw = (w * scale).toInt().coerceAtLeast(16)
            val th = (h * scale).toInt().coerceAtLeast(16)
            val small = if (w <= THUMB_SIZE_PX && h <= THUMB_SIZE_PX) bmp else Bitmap.createScaledBitmap(bmp, tw, th, true)
            thumbCache.put(key, small)
        } catch (_: Exception) {}
    }

    internal fun recordHistory(state: State, sonosMeta: String = "") {
        val cleanTitle = state.title.trim()
        if (cleanTitle.isEmpty()) return
        val key = "${cleanTitle.lowercase()}|${state.artist.trim().lowercase()}"
        cacheThumbFromBitmap(key, state.art)
        val entry = RecentTrack(
            key = key,
            title = cleanTitle,
            artist = state.artist.trim(),
            album = state.album.trim(),
            source = state.source,
            subLabel = state.subLabel.ifEmpty { state.source },
            durationSec = state.durationSec,
            thumbKey = key,
            sonosUri = state.trackUri,
            sonosMeta = sonosMeta,
            timestampMs = System.currentTimeMillis()
        )
        synchronized(historyLock) {
            val existing = recentTracks.firstOrNull { it.key == key }
            if (existing != null) {
                recentTracks.remove(existing)
            }
            recentTracks.addFirst(entry)
            while (recentTracks.size > MAX_RECENT_TRACKS) {
                recentTracks.removeLast()
            }
        }
    }

    @JvmStatic
    fun isPlaceholderRecentTitle(title: String): Boolean {
        val clean = title.trim()
        return clean.isEmpty() ||
            clean.equals("Music Assistant", ignoreCase = true) ||
            clean.equals("Sendspin", ignoreCase = true)
    }

    fun getRecentTracks(): List<RecentTrack> = synchronized(historyLock) {
        recentTracks.filterNot { isPlaceholderRecentTitle(it.title) }
    }

    fun getCachedThumb(thumbKey: String): Bitmap? = if (thumbKey.isBlank()) null else thumbCache.get(thumbKey)

    fun loadThumbAsync(cacheKey: String, urlStr: String?, onLoaded: (Bitmap?) -> Unit) {
        if (cacheKey.isBlank()) {
            onLoaded(null)
            return
        }
        thumbCache.get(cacheKey)?.let { cached ->
            if (!cached.isRecycled) {
                onLoaded(cached)
                return
            }
        }
        if (urlStr.isNullOrBlank()) {
            onLoaded(null)
            return
        }
        artExecutor.execute {
            var conn: HttpURLConnection? = null
            var loaded: Bitmap? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 2500
                    readTimeout = 3500
                    instanceFollowRedirects = true
                }
                if (conn.responseCode in 200..299) {
                    conn.inputStream.use { stream ->
                        val bmp = decodeDownsampledBitmap(stream, THUMB_SIZE_PX)
                        if (bmp != null) {
                            cacheThumbFromBitmap(cacheKey, bmp)
                            loaded = thumbCache.get(cacheKey) ?: bmp
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            mainHandler.post { onLoaded(loaded) }
        }
    }

    fun clearHistoryAndThumbs() {
        synchronized(historyLock) {
            recentTracks.clear()
        }
        thumbCache.evictAll()
    }

    fun clear() {
        setState(State())
        MediaDiagnostics.recordMediaClear("clear_called")
        mainHandler.post {
            for (l in listeners) {
                l.onMediaStateChanged(currentState)
            }
        }
    }

    internal fun resetForTest() {
        activeController = null
        lastExternalArtUrl = ""
        isListenerConnected = false
        airPlayActionCallback = null
        airPlayVolumeCallback = null
        clearHistoryAndThumbs()
        setState(State())
    }

    fun playPause(context: Context? = null) {
        if (currentState.source.contains("Sonos", ignoreCase = true)) {
            sonosActionCallback?.invoke("play_pause", null)
            return
        }
        if (currentState.source.equals("AirPlay", ignoreCase = true)) {
            airPlayActionCallback?.invoke("play_pause")
            return
        }
        if (classifySource(currentState.source, currentState.packageName) == PlaybackOrigin.SENDSPIN && sendspinActionCallback != null) {
            sendspinActionCallback?.invoke("play_pause", null)
            return
        }
        val ctrl = activeController
        if (ctrl != null) {
            val pbState = ctrl.playbackState?.state
            if (pbState == PlaybackState.STATE_PLAYING) {
                ctrl.transportControls.pause()
            } else {
                ctrl.transportControls.play()
            }
        } else {
            externalActionCallback?.invoke("play_pause", null)
            if (context != null) {
                sendMediaKeyEvent(context, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            }
        }
    }

    fun next(context: Context? = null) {
        if (currentState.source.contains("Sonos", ignoreCase = true)) {
            sonosActionCallback?.invoke("next", null)
            return
        }
        if (currentState.source.equals("AirPlay", ignoreCase = true)) {
            airPlayActionCallback?.invoke("next")
            return
        }
        if (classifySource(currentState.source, currentState.packageName) == PlaybackOrigin.SENDSPIN && sendspinActionCallback != null) {
            sendspinActionCallback?.invoke("next", null)
            return
        }
        if (activeController != null) {
            activeController?.transportControls?.skipToNext()
        } else {
            externalActionCallback?.invoke("next", null)
            if (context != null) {
                sendMediaKeyEvent(context, android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
            }
        }
    }

    fun prev(context: Context? = null) {
        if (currentState.source.contains("Sonos", ignoreCase = true)) {
            sonosActionCallback?.invoke("prev", null)
            return
        }
        if (currentState.source.equals("AirPlay", ignoreCase = true)) {
            airPlayActionCallback?.invoke("prev")
            return
        }
        if (classifySource(currentState.source, currentState.packageName) == PlaybackOrigin.SENDSPIN && sendspinActionCallback != null) {
            sendspinActionCallback?.invoke("prev", null)
            return
        }
        if (activeController != null) {
            activeController?.transportControls?.skipToPrevious()
        } else {
            externalActionCallback?.invoke("prev", null)
            if (context != null) {
                sendMediaKeyEvent(context, android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            }
        }
    }

    fun setVolume(volPercent: Int, context: Context? = null) {
        val safeVol = volPercent.coerceIn(0, 100)
        if (currentState.source.contains("Sonos", ignoreCase = true)) {
            sonosActionCallback?.invoke("volume", safeVol)
            setState(currentState.copy(volume = safeVol))
            notifyListeners()
            return
        }
        if (context != null) {
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                if (am != null) {
                    val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                    val target = (safeVol / 100f * max).toInt().coerceIn(0, max)
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed setting audio stream volume", e)
            }
        }
        if (classifySource(currentState.source, currentState.packageName) == PlaybackOrigin.AIRPLAY) {
            airPlayVolumeCallback?.invoke(safeVol / 100f)
        }
        if (classifySource(currentState.source, currentState.packageName) == PlaybackOrigin.SENDSPIN) {
            sendspinActionCallback?.invoke("volume", safeVol)
        }
        if (activeController == null) {
            externalActionCallback?.invoke("volume", safeVol)
        }
        setState(currentState.copy(volume = safeVol))
        notifyListeners()
    }

    fun setMute(muted: Boolean, context: Context? = null) {
        if (currentState.source.contains("Sonos", ignoreCase = true)) {
            sonosActionCallback?.invoke("mute_set", muted)
            return
        }
        val targetVol = if (muted) 0 else currentState.volume.takeIf { it > 0 } ?: 30
        setVolume(targetVol, context)
    }

    fun getStreamVolumePercent(context: Context): Int {
        if (currentState.source.contains("Sonos", ignoreCase = true) && currentState.volume >= 0) {
            return currentState.volume
        }
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return 50
            val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            if (max > 0) ((cur.toFloat() / max) * 100).toInt() else 50
        } catch (_: Exception) {
            50
        }
    }

    enum class PlaybackOrigin {
        SONOS,
        AIRPLAY,
        SENDSPIN,
        SPOTIFY,
        OTHER,
    }

    fun classifySource(source: String, packageName: String = ""): PlaybackOrigin = when {
        source.contains("Sonos", ignoreCase = true) || packageName.contains("sonos", ignoreCase = true) -> PlaybackOrigin.SONOS
        source.equals("AirPlay", ignoreCase = true) -> PlaybackOrigin.AIRPLAY
        source.contains("Sendspin", ignoreCase = true) ||
            source.contains("Music Assistant", ignoreCase = true) -> PlaybackOrigin.SENDSPIN
        source.contains("Spotify", ignoreCase = true) || packageName.contains("spotify", ignoreCase = true) -> PlaybackOrigin.SPOTIFY
        else -> PlaybackOrigin.OTHER
    }

    fun launchApp(context: Context) {
        try {
            val origin = classifySource(currentState.source, currentState.packageName)

            if (origin == PlaybackOrigin.SONOS) {
                for (sonosPkg in listOf("com.sonos.acr2", "com.sonos.acr")) {
                    val intent = context.packageManager.getLaunchIntentForPackage(sonosPkg)
                    if (intent != null) {
                        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                        return
                    }
                }
                val webIntent = android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(ConfigReceiver.SONOS_WEB_URL)
                ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(webIntent)
                return
            }

            if (origin == PlaybackOrigin.AIRPLAY) {
                android.widget.Toast.makeText(context, "Streaming via AirPlay", android.widget.Toast.LENGTH_SHORT).show()
                return
            }

            if (origin == PlaybackOrigin.SENDSPIN) {
                android.widget.Toast.makeText(context, "Streaming via Music Assistant (Sendspin)", android.widget.Toast.LENGTH_SHORT).show()
                return
            }

            val ctrl = activeController
            val sessionAct = ctrl?.sessionActivity
            if (sessionAct != null) {
                sessionAct.send()
                return
            }
            val installedSpotify = CompanionAppInstaller.getInstalledSpotifyPackage(context)

            if (origin == PlaybackOrigin.SPOTIFY) {
                if (CompanionAppInstaller.launchSpotify(context)) return
            }

            val targetPkg = currentState.packageName.ifEmpty {
                if (origin == PlaybackOrigin.SPOTIFY) (installedSpotify ?: "com.spotify.music") else (installedSpotify ?: "")
            }
            if (targetPkg.isNotEmpty()) {
                val intent = context.packageManager.getLaunchIntentForPackage(targetPkg)
                if (intent != null) {
                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return
                }
            }
            // Fallback for Spotify standalone on Portal
            if (CompanionAppInstaller.launchSpotify(context)) return

            android.widget.Toast.makeText(context, "Music player is not installed on this Portal", android.widget.Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.w(TAG, "Failed launching media app", e)
        }
    }

    fun getPlaybackPosition(): Long {
        return activeController?.playbackState?.position ?: 0L
    }

    fun getDuration(): Long {
        return try {
            activeController?.metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun seekTo(posMs: Long) {
        val sec = (posMs / 1000L).toInt().coerceAtLeast(0)
        if (currentState.source.contains("Sonos", ignoreCase = true)) {
            sonosActionCallback?.invoke("seek", sec)
            setState(
                currentState.copy(
                    elapsedSec = sec,
                    positionMs = sec * 1000L,
                    stateUpdatedAtMs = System.currentTimeMillis(),
                )
            )
            notifyListeners()
            return
        }
        if (classifySource(currentState.source, currentState.packageName) == PlaybackOrigin.SENDSPIN && sendspinActionCallback != null) {
            sendspinActionCallback?.invoke("seek", sec)
            setState(
                currentState.copy(
                    elapsedSec = sec,
                    positionMs = sec * 1000L,
                    stateUpdatedAtMs = System.currentTimeMillis(),
                )
            )
            notifyListeners()
            return
        }
        try {
            activeController?.transportControls?.seekTo(posMs)
        } catch (e: Exception) {
            Log.w(TAG, "Failed seeking to $posMs ms", e)
        }
    }

    fun toggleShuffle() {
        if (currentState.source.contains("Sonos", ignoreCase = true)) {
            sonosActionCallback?.invoke("toggle_shuffle", null)
        }
    }

    fun toggleRepeat() {
        if (currentState.source.contains("Sonos", ignoreCase = true)) {
            sonosActionCallback?.invoke("toggle_repeat", null)
        }
    }

    fun cycleSleepTimer() {
        if (currentState.source.contains("Sonos", ignoreCase = true)) {
            sonosActionCallback?.invoke("cycle_sleep", null)
        }
    }

    private fun notifyListeners() {
        mainHandler.post {
            for (l in listeners) {
                try {
                    l.onMediaStateChanged(currentState)
                } catch (_: Exception) {}
            }
        }
    }

    private fun sendMediaKeyEvent(context: Context, keyCode: Int) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            am?.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, keyCode))
            am?.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, keyCode))
        } catch (e: Exception) {
            Log.w(TAG, "Failed dispatching media key event $keyCode", e)
        }
    }
}

