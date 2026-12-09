package com.portalhacks.frame

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log
import com.sendspin.protocol.AudioBuffer
import com.sendspin.protocol.AudioFormat
import com.sendspin.protocol.AudioPlayer
import com.sendspin.protocol.ArtworkChannel
import com.sendspin.protocol.ClientPreferences
import com.sendspin.protocol.ClientState
import com.sendspin.protocol.ClockSync
import com.sendspin.protocol.DiscoveryService
import com.sendspin.protocol.GroupPlaybackState
import com.sendspin.protocol.JsonOptionalAdapterFactory
import com.sendspin.protocol.NsdBrowser
import com.sendspin.protocol.NsdServiceEvent
import com.sendspin.protocol.OptionalRole
import com.sendspin.protocol.SendSpinClient
import com.sendspin.protocol.StreamFormat
import com.sendspin.protocol.orFallback
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Built-in Sendspin multi-room audio receiver for Music Assistant.
 *
 * Uses `sendspin-jvm` over WebSocket + NTP/Kalman clock synchronization with mDNS
 * (`_sendspin-server._tcp.`) discovery, pushing synchronized PCM playback, album art,
 * track metadata, volume, and transport controls directly to [MediaMonitor] without
 * requiring an external Snapcast APK.
 */
object SendspinManager {

    private const val TAG = "SendspinManager"
    const val DEFAULT_SENDSPIN_PORT = 8927
    private const val IDLE_CLEAR_DELAY_MS = 45_000L

    private var scope: CoroutineScope? = null
    private var connectJob: Job? = null
    private var idleClearJob: Job? = null
    private var client: SendSpinClient? = null
    @Volatile private var audioSink: PcmAudioSink? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var focusRequest: AudioFocusRequest? = null
    private var legacyFocusRegistered = false
    private var appCtx: Context? = null

    @Volatile var currentClientState: ClientState = ClientState.IDLE
        private set
    @Volatile var connectedServerName: String = ""
        private set
    @Volatile var currentTitle: String = ""
        private set
    @Volatile var currentArtist: String = ""
        private set
    @Volatile var currentAlbum: String = ""
        private set
    @Volatile private var currentArtwork: Bitmap? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> audioSink?.muteForSystem(false)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> audioSink?.muteForSystem(true)
            AudioManager.AUDIOFOCUS_LOSS -> {
                audioSink?.muteForSystem(true)
                runCatching {
                    if (client?.groupPlaybackState?.value == GroupPlaybackState.PLAYING) {
                        client?.sendControllerCommand("pause")
                    }
                }
            }
        }
    }

    /**
     * Parses a user-supplied Sendspin server address into a WebSocket URL
     * (`ws://host:port/sendspin`), returning null when blank (triggers mDNS auto-discovery).
     */
    internal fun resolveSendspinWsUrl(raw: String?, defaultPort: Int = DEFAULT_SENDSPIN_PORT): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        val explicitWs = trimmed.startsWith("ws://", ignoreCase = true) ||
            trimmed.startsWith("wss://", ignoreCase = true)
        val scheme = if (trimmed.startsWith("wss://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) "wss" else "ws"

        val withoutScheme = trimmed
            .replace(Regex("^(ws|wss|http|https)://", RegexOption.IGNORE_CASE), "")
            .trim()
        if (withoutScheme.isEmpty()) return null

        val slashIdx = withoutScheme.indexOf('/')
        val hostPart = (if (slashIdx >= 0) withoutScheme.substring(0, slashIdx) else withoutScheme).trim()
        val pathPart = if (slashIdx >= 0) withoutScheme.substring(slashIdx) else ""
        if (hostPart.isEmpty()) return null

        val normalizedHost = if (hostPart.startsWith("[")) {
            val endBracket = hostPart.indexOf(']')
            if (endBracket <= 1) return null
            val rest = hostPart.substring(endBracket + 1)
            if (rest.startsWith(":")) hostPart else "$hostPart:$defaultPort"
        } else {
            val colonIdx = hostPart.indexOf(':')
            if (colonIdx >= 0) hostPart else "$hostPart:$defaultPort"
        }

        val finalPath = if (explicitWs && pathPart.isNotEmpty() && pathPart != "/") pathPart else "/sendspin"
        return "$scheme://$normalizedHost$finalPath"
    }

    val isConnected: Boolean
        get() = currentClientState == ClientState.CLOCK_SYNCING || currentClientState == ClientState.STREAMING

    fun statusSummary(context: Context): String {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, ConfigReceiver.DEFAULT_SENDSPIN_ENABLED)) {
            return "Disabled"
        }
        return when (currentClientState) {
            ClientState.STREAMING -> if (connectedServerName.isNotEmpty()) "Streaming • $connectedServerName" else "Streaming"
            ClientState.CLOCK_SYNCING -> if (connectedServerName.isNotEmpty()) "Connected • $connectedServerName" else "Connected"
            ClientState.CONNECTING, ClientState.HANDSHAKING -> "Connecting…"
            ClientState.IDLE -> "Discovering Music Assistant…"
            ClientState.DISCONNECTED, ClientState.ERROR -> "Reconnecting…"
        }
    }

    @Synchronized
    fun startIfEnabled(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, ConfigReceiver.DEFAULT_SENDSPIN_ENABLED)) {
            stop()
            return
        }
        if (client != null && scope != null) return
        startInternal(ctx)
    }

    @Synchronized
    fun restart(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        stop()
        startIfEnabled(ctx)
    }

    @Synchronized
    fun stop() {
        idleClearJob?.cancel()
        idleClearJob = null
        connectJob?.cancel()
        connectJob = null
        MediaMonitor.sendspinActionCallback = null

        appCtx?.let { ctx ->
            val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { req -> runCatching { audio?.abandonAudioFocusRequest(req) } }
            } else if (legacyFocusRegistered) {
                @Suppress("DEPRECATION")
                runCatching { audio?.abandonAudioFocus(focusListener) }
            }
        }
        focusRequest = null
        legacyFocusRegistered = false

        runCatching { client?.disconnect("shutting_down") }
        client = null
        audioSink?.stop()
        audioSink = null

        scope?.cancel()
        scope = null

        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
        currentClientState = ClientState.IDLE
        connectedServerName = ""
    }

    private fun startInternal(ctx: Context) {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s

        runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("PortalFrame:SendspinMdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        val okHttp = OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        val moshi = Moshi.Builder()
            .add(JsonOptionalAdapterFactory())
            .addLast(KotlinJsonAdapterFactory())
            .build()

        val clientPrefs = ClientPreferences(
            supportedFormats = listOf(
                AudioFormat(codec = "pcm", channels = 2, sampleRate = 48000, bitDepth = 16),
                AudioFormat(codec = "pcm", channels = 2, sampleRate = 44100, bitDepth = 16),
            ),
            artworkChannels = listOf(
                ArtworkChannel(source = "album", format = "jpeg", mediaWidth = 800, mediaHeight = 800),
            ),
            supportedOptionalRoles = setOf(
                OptionalRole.PLAYER,
                OptionalRole.METADATA,
                OptionalRole.ARTWORK,
                OptionalRole.CONTROLLER,
            ),
        )

        val androidId = runCatching {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val stableId = if (androidId.isNotEmpty()) "portal_frame_$androidId" else "portal_frame_${ConfigReceiver.getDeviceShortId(ctx)}"

        val c = SendSpinClient(
            okHttpClient = okHttp,
            moshi = moshi,
            preferences = clientPrefs,
            clientId = stableId,
            clientName = ConfigReceiver.getDeviceDisplayName(ctx),
            manufacturer = "Meta",
            productName = "Portal Frame",
            softwareVersion = UpdateChecker.currentVersionName(ctx),
            audioPlayerFactory = { buffer, clock ->
                PcmAudioSink(buffer, clock).also { audioSink = it }
            },
        )
        client = c

        MediaMonitor.sendspinActionCallback = { action, arg ->
            when (action) {
                "play_pause" -> {
                    val cmd = if (c.groupPlaybackState.value == GroupPlaybackState.PLAYING) "pause" else "play"
                    c.sendControllerCommand(cmd)
                }
                "next" -> c.sendControllerCommand("next")
                "prev" -> c.sendControllerCommand("previous")
                "volume" -> {
                    val vol = (arg as? Int)?.coerceIn(0, 100)
                    if (vol != null) c.sendControllerCommand("volume", volume = vol)
                }
            }
        }

        requestAudioFocus(ctx)

        val configuredWsUrl = resolveSendspinWsUrl(
            prefs.getString(ConfigReceiver.KEY_SENDSPIN_HOST, ConfigReceiver.DEFAULT_SENDSPIN_HOST)
        )

        connectJob = if (configuredWsUrl != null) {
            s.launch {
                Log.i(TAG, "Connecting Sendspin directly to $configuredWsUrl")
                runCatching { c.connect(configuredWsUrl) }
                    .onFailure { Log.w(TAG, "Sendspin direct connect failed: ${it.message}") }
            }
        } else {
            s.launch {
                DiscoveryService(PortalNsdBrowser(ctx)).discover().collectLatest { servers ->
                    val target = servers.firstOrNull() ?: return@collectLatest
                    Log.i(TAG, "Sendspin mDNS discovered $target")
                    runCatching { c.connect(target.wsUrl) }
                        .onFailure { Log.w(TAG, "Sendspin connect failed: ${it.message}") }
                }
            }
        }

        s.launch {
            c.state.collect { st ->
                currentClientState = st
                connectedServerName = c.serverName.value
                Log.d(TAG, "Sendspin state=$st server=$connectedServerName")
            }
        }

        s.launch {
            c.serverName.collect { name ->
                connectedServerName = name
            }
        }

        s.launch {
            c.albumArtwork.collect { bytes ->
                if (bytes != null && bytes.isNotEmpty()) {
                    val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                    if (bmp != null) {
                        currentArtwork = bmp
                        if (currentTitle.isNotBlank() || c.groupPlaybackState.value == GroupPlaybackState.PLAYING) {
                            publishTrackToMediaMonitor(ctx, c.groupPlaybackState.value == GroupPlaybackState.PLAYING)
                        }
                    }
                } else {
                    currentArtwork = null
                }
            }
        }

        s.launch {
            c.serverState.collect { st ->
                val md = st.metadata ?: return@collect
                val prevTitle = currentTitle
                currentTitle = (md.title.orFallback(currentTitle) ?: "").trim()
                currentArtist = (md.artist.orFallback(currentArtist)
                    ?: md.albumArtist.orFallback(currentArtist)
                    ?: "").trim()
                currentAlbum = (md.album.orFallback(currentAlbum) ?: "").trim()
                if (currentTitle != prevTitle && currentTitle.isNotEmpty()) {
                    // Preserve fresh artwork if server sent artwork first, else await new binary frame
                }
                if (currentTitle.isBlank() && currentArtist.isBlank()) {
                    currentArtwork = null
                    if (MediaMonitor.classifySource(MediaMonitor.currentState.source) == MediaMonitor.PlaybackOrigin.SENDSPIN) {
                        MediaMonitor.clear()
                    }
                    return@collect
                }
                publishTrackToMediaMonitor(ctx, c.groupPlaybackState.value == GroupPlaybackState.PLAYING)
            }
        }

        s.launch {
            c.groupPlaybackState.collect { gs ->
                idleClearJob?.cancel()
                if (gs == null) return@collect
                if (currentTitle.isBlank() && currentArtist.isBlank()) {
                    if (gs == GroupPlaybackState.PLAYING) {
                        currentTitle = "Music Assistant"
                        currentArtist = connectedServerName.ifEmpty { "Sendspin" }
                        publishTrackToMediaMonitor(ctx, true)
                    }
                    return@collect
                }
                publishTrackToMediaMonitor(ctx, gs == GroupPlaybackState.PLAYING)
                if (gs == GroupPlaybackState.STOPPED) {
                    idleClearJob = s.launch {
                        delay(IDLE_CLEAR_DELAY_MS)
                        currentTitle = ""
                        currentArtist = ""
                        currentAlbum = ""
                        currentArtwork = null
                        if (MediaMonitor.classifySource(MediaMonitor.currentState.source) == MediaMonitor.PlaybackOrigin.SENDSPIN) {
                            MediaMonitor.clear()
                        }
                    }
                }
            }
        }
    }

    private fun publishTrackToMediaMonitor(ctx: Context, isPlaying: Boolean) {
        MediaMonitor.update(
            isPlaying = isPlaying,
            title = currentTitle,
            artist = currentArtist,
            album = currentAlbum,
            art = currentArtwork,
            source = "Sendspin",
            packageName = ctx.packageName,
            deviceName = ConfigReceiver.getDeviceDisplayName(ctx),
            volume = MediaMonitor.getStreamVolumePercent(ctx)
        )
    }

    private fun requestAudioFocus(ctx: Context) {
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener)
                .setWillPauseWhenDucked(false)
                .build()
            focusRequest = req
            runCatching { audio.requestAudioFocus(req) }
        } else {
            @Suppress("DEPRECATION")
            val res = runCatching {
                audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }.getOrNull()
            legacyFocusRegistered = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    /**
     * Clock-synced PCM [AudioPlayer] sink feeding Android's [AudioTrack].
     */
    private class PcmAudioSink(
        private val buffer: AudioBuffer,
        private val clock: ClockSync,
    ) : AudioPlayer {

        private var track: AudioTrack? = null
        private var currentFormat: StreamFormat? = null
        private var feederThread: Thread? = null

        @Volatile private var running = false
        @Volatile private var gain = 1f
        @Volatile private var systemMuted = false

        override val isPlaying: Boolean get() = running
        override val droppedDecodeFrames: Long get() = 0L

        override fun configure(format: StreamFormat) {
            if (format == currentFormat && track != null) {
                buffer.flush()
                runCatching {
                    track?.pause()
                    track?.flush()
                    if (running) track?.play()
                }
                return
            }
            val wasRunning = running
            stopFeeder()
            releaseTrack()
            buffer.flush()
            currentFormat = format

            if (!format.codec.equals("pcm", ignoreCase = true)) {
                Log.w(TAG, "Unsupported Sendspin codec '${format.codec}'; PCM required")
                return
            }

            val channelMask = if (format.channels >= 2) {
                AndroidAudioFormat.CHANNEL_OUT_STEREO
            } else {
                AndroidAudioFormat.CHANNEL_OUT_MONO
            }
            val encoding = when (format.bitDepth) {
                16 -> AndroidAudioFormat.ENCODING_PCM_16BIT
                8 -> AndroidAudioFormat.ENCODING_PCM_8BIT
                32 -> AndroidAudioFormat.ENCODING_PCM_FLOAT
                else -> AndroidAudioFormat.ENCODING_PCM_16BIT
            }
            val minBuf = AudioTrack.getMinBufferSize(format.sampleRate, channelMask, encoding).coerceAtLeast(8192)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AndroidAudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(format.sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .also { it.setVolume(if (systemMuted) 0f else gain) }

            Log.i(TAG, "Configured Sendspin AudioTrack ${format.sampleRate}Hz ${format.channels}ch ${format.bitDepth}bit")
            if (wasRunning) start()
        }

        override fun transition(format: StreamFormat) {
            configure(format)
        }

        override fun start() {
            val activeTrack = track ?: return
            if (running) return
            running = true
            runCatching { activeTrack.play() }
            feederThread = thread(name = "Sendspin-Audio", isDaemon = true) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                while (running) {
                    val chunk = buffer.poll(ClockSync.localMicros())
                    if (chunk != null) {
                        val written = runCatching { activeTrack.write(chunk.data, 0, chunk.data.size) }.getOrElse { -1 }
                        if (written < 0) {
                            runCatching { Thread.sleep(10) }
                        }
                        continue
                    }
                    val delayUs = buffer.nextChunkDelayMicros(ClockSync.localMicros())
                    val sleepMs = when {
                        delayUs == null -> 8L
                        delayUs > 15_000L -> 10L
                        delayUs > 2_000L -> delayUs / 1000L
                        else -> 1L
                    }
                    try {
                        Thread.sleep(sleepMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }

        override fun flush() {
            buffer.flush()
            runCatching {
                track?.pause()
                track?.flush()
                if (running) track?.play()
            }
        }

        override fun stop() {
            stopFeeder()
            buffer.flush()
            releaseTrack()
            currentFormat = null
        }

        override fun setVolume(gain: Float) {
            this.gain = gain.coerceIn(0f, 1f)
            applyVolume()
        }

        fun muteForSystem(muted: Boolean) {
            systemMuted = muted
            applyVolume()
        }

        private fun applyVolume() {
            runCatching { track?.setVolume(if (systemMuted) 0f else gain) }
        }

        private fun stopFeeder() {
            running = false
            feederThread?.interrupt()
            runCatching { feederThread?.join(300) }
            feederThread = null
        }

        private fun releaseTrack() {
            runCatching { track?.pause(); track?.flush(); track?.stop() }
            runCatching { track?.release() }
            track = null
        }
    }

    /**
     * Sequential Android [NsdManager] browser adapter required by Sendspin's [DiscoveryService].
     */
    private class PortalNsdBrowser(context: Context) : NsdBrowser {
        private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

        override fun browse(serviceType: String): Flow<NsdServiceEvent> = callbackFlow {
            val pending = ConcurrentLinkedQueue<NsdServiceInfo>()
            val resolving = AtomicBoolean(false)

            fun drainQueue() {
                if (!resolving.compareAndSet(false, true)) return
                val nextInfo = pending.poll()
                if (nextInfo == null) {
                    resolving.set(false)
                    return
                }
                @Suppress("DEPRECATION")
                nsd.resolveService(nextInfo, object : NsdManager.ResolveListener {
                    private fun done() {
                        resolving.set(false)
                        drainQueue()
                    }
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        done()
                    }
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = info.host?.hostAddress
                        if (host != null) {
                            trySend(NsdServiceEvent.ServiceResolved(info.serviceName, host, info.port))
                        }
                        done()
                    }
                })
            }

            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    trySend(NsdServiceEvent.BrowseError(errorCode))
                }
                override fun onServiceFound(info: NsdServiceInfo) {
                    trySend(NsdServiceEvent.ServiceFound(info.serviceName))
                    pending.add(info)
                    drainQueue()
                }
                override fun onServiceLost(info: NsdServiceInfo) {
                    trySend(NsdServiceEvent.ServiceLost(info.serviceName))
                }
            }

            runCatching { nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
                .onFailure { trySend(NsdServiceEvent.BrowseError(-1)) }

            awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
        }
    }
}
