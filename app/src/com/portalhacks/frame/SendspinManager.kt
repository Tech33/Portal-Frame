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
import android.os.SystemClock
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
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
    private const val WATCHDOG_INTERVAL_MS = 2_500L
    private const val RECOVERY_COOLDOWN_MS = 5_000L
    internal const val BASE_IDLE_RECOVERY_DELAY_MS = 20_000L
    internal const val MAX_IDLE_RECOVERY_DELAY_MS = 300_000L
    internal const val BASE_DISCONNECTED_RECOVERY_DELAY_MS = 5_000L
    internal const val MAX_DISCONNECTED_RECOVERY_DELAY_MS = 60_000L
    internal const val BASE_CONNECTING_RECOVERY_DELAY_MS = 18_000L
    internal const val MAX_IDLE_AUTO_DISABLE_ATTEMPTS = 5
    internal const val AUTO_DISABLED_STATUS_MESSAGE = "Auto-disabled: no server found"

    private var scope: CoroutineScope? = null
    private var connectJob: Job? = null
    private var idleClearJob: Job? = null
    private var client: SendSpinClient? = null
    @Volatile private var audioSink: PcmAudioSink? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var focusRequest: AudioFocusRequest? = null
    private var legacyFocusRegistered = false
    private var appCtx: Context? = null
    @Volatile private var lastServerWsUrl: String? = null
    @Volatile private var activeTargetUrl: String? = null
    @Volatile private var hasAudioFocus = false
    @Volatile private var lostAudioFocus = false
    @Volatile private var wasInCall = false
    @Volatile private var resumePlaybackAfterCall = false
    @Volatile private var lastFocusLossWhilePlayingAtMs = 0L
    @Volatile private var lastRecoveryAtMs = 0L
    @Volatile private var lightweightReconnectTried = false
    @Volatile private var idleRecoveryAttempts = 0
    @Volatile private var disconnectedRecoveryAttempts = 0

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
    @Volatile var currentAudioQuality: String = ""
        private set
    @Volatile var currentElapsedSec: Int = 0
        private set
    @Volatile var currentDurationSec: Int = 0
        private set
    @Volatile private var currentArtwork: Bitmap? = null

    interface StateListener {
        fun onSendspinStateChanged(connected: Boolean, state: ClientState, serverName: String)
    }

    private val stateListeners = CopyOnWriteArrayList<StateListener>()

    fun addStateListener(listener: StateListener) {
        if (!stateListeners.contains(listener)) {
            stateListeners.add(listener)
            listener.onSendspinStateChanged(isConnected, currentClientState, connectedServerName)
        }
    }

    fun removeStateListener(listener: StateListener) {
        stateListeners.remove(listener)
    }

    private fun notifyStateChanged() {
        val connected = isConnected
        val state = currentClientState
        val server = connectedServerName
        stateListeners.forEach { l ->
            runCatching { l.onSendspinStateChanged(connected, state, server) }
        }
    }

    @Volatile
    var suppressIdleClear: Boolean = false

    @Volatile
    private var lastActivePlaybackMs: Long = 0L

    @JvmStatic
    fun sanitizeServerName(raw: String): String {
        return raw.replace(Regex("\\s*\\([^)]*\\)"), "").trim()
    }

    @JvmStatic
    fun shouldDebounceDisconnect(lastActiveMs: Long, nowMs: Long, graceMs: Long = 9_000L): Boolean {
        if (lastActiveMs <= 0L) return false
        return (nowMs - lastActiveMs) < graceMs
    }

    private fun clearSendspinMediaIfActive() {
        idleClearJob?.cancel()
        idleClearJob = null
        currentTitle = ""
        currentArtist = ""
        currentAlbum = ""
        currentArtwork = null
        if (MediaMonitor.classifySource(MediaMonitor.currentState.source) == MediaMonitor.PlaybackOrigin.SENDSPIN) {
            MediaMonitor.clear()
        }
    }

    internal fun isVoiceCallAudioMode(mode: Int): Boolean =
        mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE

    internal fun computeIdleBackoffMs(
        attempt: Int,
        baseDelayMs: Long = BASE_IDLE_RECOVERY_DELAY_MS,
        maxDelayMs: Long = MAX_IDLE_RECOVERY_DELAY_MS,
    ): Long {
        val safeAttempt = attempt.coerceIn(0, 10)
        val shifted = baseDelayMs shl safeAttempt.coerceAtMost(6)
        return shifted.coerceAtMost(maxDelayMs).coerceAtLeast(baseDelayMs)
    }

    internal fun shouldHoldAudioFocus(
        state: ClientState,
        isGroupPlaying: Boolean,
        isSinkPlaying: Boolean,
        inCall: Boolean,
    ): Boolean {
        if (inCall) return false
        return state == ClientState.STREAMING ||
            (state == ClientState.CLOCK_SYNCING && isGroupPlaying && isSinkPlaying)
    }

    internal fun shouldPublishToMediaMonitor(
        sendspinIsPlaying: Boolean,
        airPlayIsPlaying: Boolean,
        currentMediaOrigin: MediaMonitor.PlaybackOrigin,
    ): Boolean {
        if (sendspinIsPlaying) return true
        if (airPlayIsPlaying && currentMediaOrigin == MediaMonitor.PlaybackOrigin.AIRPLAY) return false
        return true
    }

    internal fun shouldAutoDisableForIdle(
        enabled: Boolean,
        state: ClientState,
        manualHost: String,
        idleAttempts: Int,
        maxAttempts: Int = MAX_IDLE_AUTO_DISABLE_ATTEMPTS,
    ): Boolean {
        if (!enabled) return false
        if (manualHost.trim().isNotEmpty()) return false
        if (state == ClientState.CLOCK_SYNCING || state == ClientState.STREAMING) return false
        return idleAttempts >= maxAttempts
    }

    internal fun shouldRecoverClientState(
        state: ClientState,
        disconnectedDurationMs: Long,
        connectingDurationMs: Long,
        idleBackoffAttempt: Int = 0,
        disconnectedBackoffAttempt: Int = 0,
    ): Boolean = when (state) {
        ClientState.DISCONNECTED, ClientState.ERROR ->
            disconnectedDurationMs >= computeIdleBackoffMs(
                disconnectedBackoffAttempt,
                BASE_DISCONNECTED_RECOVERY_DELAY_MS,
                MAX_DISCONNECTED_RECOVERY_DELAY_MS,
            )
        ClientState.CONNECTING, ClientState.HANDSHAKING ->
            connectingDurationMs >= BASE_CONNECTING_RECOVERY_DELAY_MS
        ClientState.IDLE ->
            connectingDurationMs >= computeIdleBackoffMs(idleBackoffAttempt)
        ClientState.CLOCK_SYNCING, ClientState.STREAMING -> false
    }

    internal fun shouldAutoResumeAfterCall(
        resumeRequested: Boolean,
        isGroupPlaying: Boolean,
        inCall: Boolean,
        isConnected: Boolean,
    ): Boolean = resumeRequested && !isGroupPlaying && !inCall && isConnected

    private fun isDeviceInVoiceCall(ctx: Context?): Boolean {
        val am = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return isVoiceCallAudioMode(am.mode)
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                lostAudioFocus = false
                if (!isDeviceInVoiceCall(appCtx)) {
                    audioSink?.muteForSystem(false)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> audioSink?.muteForSystem(true)
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                lostAudioFocus = true
                audioSink?.muteForSystem(true)
                runCatching {
                    if (client?.groupPlaybackState?.value == GroupPlaybackState.PLAYING) {
                        if (isDeviceInVoiceCall(appCtx)) {
                            resumePlaybackAfterCall = true
                        } else {
                            lastFocusLossWhilePlayingAtMs = SystemClock.elapsedRealtime()
                        }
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
    internal fun activeServerHost(): String? {
        val raw = lastServerWsUrl ?: activeTargetUrl ?: appCtx?.let { ConfigReceiver.getSendspinManualHost(it) }
        return extractHostFromEndpoint(raw)
    }

    internal fun extractHostFromEndpoint(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val noScheme = trimmed.replace(Regex("^(ws|wss|http|https)://", RegexOption.IGNORE_CASE), "").trim()
        val hostPort = noScheme.substringBefore('/').trim()
        if (hostPort.isEmpty()) return null
        return if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end > 1) hostPort.substring(1, end) else null
        } else {
            hostPort.substringBefore(':').trim().ifEmpty { null }
        }
    }

    /**
     * Resolves the URL opened by the Music Assistant shortcut pill / "Library / Flow" action.
     * Priority:
     * 1. Explicit Music Assistant or HA `homeii-music-flow` dashboard URL (`KEY_MA_URL`)
     * 2. Auto-discovered or configured Sendspin host on Music Assistant port 8095
     * 3. Configured Home Assistant host on port 8095
     */
    internal fun resolveMusicAssistantWebUrl(
        explicitMaUrl: String?,
        sendspinHostOrUrl: String?,
        haUrl: String?,
        defaultPort: Int = 8095,
    ): String? {
        val explicit = explicitMaUrl?.trim().orEmpty()
        if (explicit.isNotEmpty()) {
            return if (explicit.startsWith("http://", ignoreCase = true) ||
                explicit.startsWith("https://", ignoreCase = true)
            ) explicit else "http://$explicit"
        }
        val host = extractHostFromEndpoint(sendspinHostOrUrl) ?: extractHostFromEndpoint(haUrl) ?: return null
        val formattedHost = if (host.contains(':')) "[$host]" else host
        return "http://$formattedHost:$defaultPort"
    }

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

    fun buildDiagnosticsJson(): org.json.JSONObject =
        org.json.JSONObject()
            .put("connected", isConnected)
            .put("state", currentClientState.name)
            .put("serverName", connectedServerName)
            .put("host", activeServerHost() ?: "")
            .put("title", currentTitle)
            .put("inCall", wasInCall)
            .put("resumePending", resumePlaybackAfterCall)

    internal fun progressMsToSec(ms: Long): Int =
        if (ms > 0L) (ms / 1000L).toInt().coerceAtLeast(0) else 0

    internal fun formatAudioQuality(codec: String, sampleRate: Int, bitDepth: Int, channels: Int): String {
        if (sampleRate <= 0 || bitDepth <= 0 || channels <= 0) return ""
        val kbps = ((sampleRate.toLong() * bitDepth * channels) / 1000L).toInt().coerceAtLeast(1)
        val khz = if (sampleRate % 1000 == 0) {
            "${sampleRate / 1000}kHz"
        } else {
            String.format(java.util.Locale.US, "%.1fkHz", sampleRate / 1000f)
        }
        val cleanCodec = codec.trim().uppercase(java.util.Locale.US).ifEmpty { "PCM" }
        return "$cleanCodec $bitDepth-bit/$khz · $kbps kbps"
    }

    val isConnected: Boolean
        get() = currentClientState == ClientState.CLOCK_SYNCING || currentClientState == ClientState.STREAMING

    val isActivelyPlaying: Boolean
        get() = currentClientState == ClientState.STREAMING ||
            (isConnected && audioSink?.isPlaying == true)

    internal fun formatStatusSummary(
        enabled: Boolean,
        state: ClientState,
        serverName: String,
        lastStatus: String = "",
    ): String {
        if (!enabled) return lastStatus.trim().ifEmpty { "Disabled" }
        return when (state) {
            ClientState.STREAMING -> if (serverName.isNotEmpty()) "Streaming • $serverName" else "Streaming"
            ClientState.CLOCK_SYNCING -> if (serverName.isNotEmpty()) "Connected • $serverName" else "Connected"
            ClientState.CONNECTING, ClientState.HANDSHAKING -> "Connecting…"
            ClientState.IDLE -> "Discovering Music Assistant…"
            ClientState.DISCONNECTED, ClientState.ERROR -> "Reconnecting…"
        }
    }

    fun statusSummary(context: Context): String {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, ConfigReceiver.DEFAULT_SENDSPIN_ENABLED)
        val lastStatus = prefs.getString(ConfigReceiver.KEY_SENDSPIN_LAST_STATUS, ConfigReceiver.DEFAULT_SENDSPIN_LAST_STATUS).orEmpty()
        return formatStatusSummary(enabled, currentClientState, connectedServerName, lastStatus)
    }

    fun resetRetryAndClearAutoDisableStatus(context: Context) {
        idleRecoveryAttempts = 0
        disconnectedRecoveryAttempts = 0
        lastRecoveryAtMs = 0L
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(ConfigReceiver.KEY_SENDSPIN_LAST_STATUS, ConfigReceiver.DEFAULT_SENDSPIN_LAST_STATUS)
            .apply()
    }

    internal fun applyAutoDisableForIdle(ctx: Context, attempts: Int): Boolean {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, ConfigReceiver.DEFAULT_SENDSPIN_ENABLED)
        val manualHost = ConfigReceiver.getSendspinManualHost(ctx)
        if (!shouldAutoDisableForIdle(enabled, currentClientState, manualHost, attempts)) {
            return false
        }
        Log.w(TAG, "Auto-disabling Sendspin after $attempts failed IDLE discovery attempts")
        MediaDiagnostics.record("Sendspin", "auto_disabled_idle", "attempts=$attempts")
        DiagLogger.log("Sendspin", "auto_disabled_idle", "attempts=$attempts", urgent = true)
        prefs.edit()
            .putBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, false)
            .putString(ConfigReceiver.KEY_SENDSPIN_LAST_STATUS, AUTO_DISABLED_STATUS_MESSAGE)
            .apply()
        stop(clearAutoResume = true, resetBackoff = false)
        return true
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
    fun restart(
        context: Context,
        preserveAutoResume: Boolean = false,
        preserveBackoff: Boolean = false,
    ) {
        val ctx = context.applicationContext
        appCtx = ctx
        stop(clearAutoResume = !preserveAutoResume, resetBackoff = !preserveBackoff)
        startIfEnabled(ctx)
    }

    /**
     * Ensures Sendspin is running and recovers audio focus / dropped connections
     * after events such as a Portal WhatsApp call or activity backgrounding.
     */
    fun ensureConnected(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, ConfigReceiver.DEFAULT_SENDSPIN_ENABLED)) {
            stop()
            return
        }
        val activeClient = client
        val activeScope = scope
        if (activeClient == null || activeScope == null) {
            startIfEnabled(ctx)
            return
        }
        if (!isDeviceInVoiceCall(ctx)) {
            val shouldFocus = shouldHoldAudioFocus(
                state = currentClientState,
                isGroupPlaying = activeClient.groupPlaybackState.value == GroupPlaybackState.PLAYING,
                isSinkPlaying = audioSink?.isPlaying == true,
                inCall = false,
            )
            if (shouldFocus && (lostAudioFocus || audioSink?.isSystemMuted == true || !hasAudioFocus)) {
                requestAudioFocus(ctx)
                audioSink?.muteForSystem(false)
            } else if (!shouldFocus && hasAudioFocus) {
                abandonAudioFocus(ctx)
            }
            if (!isConnected) {
                val now = SystemClock.elapsedRealtime()
                val elapsedSinceRecovery = now - lastRecoveryAtMs
                val minBackoff = if (currentClientState == ClientState.IDLE) {
                    computeIdleBackoffMs(idleRecoveryAttempts)
                } else {
                    RECOVERY_COOLDOWN_MS
                }
                if (currentClientState != ClientState.IDLE || elapsedSinceRecovery >= minBackoff) {
                    activeScope.launch { recoverConnection(ctx, forceFullRestart = false) }
                }
            } else if (resumePlaybackAfterCall) {
                activeScope.launch { maybeAutoResumeAfterCall(ctx, activeClient) }
            }
        }
    }

    @Synchronized
    fun stop(clearAutoResume: Boolean = true, resetBackoff: Boolean = true) {
        idleClearJob?.cancel()
        idleClearJob = null
        connectJob?.cancel()
        connectJob = null
        MediaMonitor.sendspinActionCallback = null

        abandonAudioFocus(appCtx)
        lostAudioFocus = false
        wasInCall = false
        if (clearAutoResume) {
            resumePlaybackAfterCall = false
            lastFocusLossWhilePlayingAtMs = 0L
        }
        if (resetBackoff) {
            idleRecoveryAttempts = 0
            disconnectedRecoveryAttempts = 0
        }
        activeTargetUrl = null
        lightweightReconnectTried = false

        runCatching { client?.disconnect("shutting_down") }
        client = null
        audioSink?.stop()
        audioSink = null

        scope?.cancel()
        scope = null

        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
        currentClientState = ClientState.IDLE
        connectedServerName = ""
        currentElapsedSec = 0
        currentDurationSec = 0
        clearSendspinMediaIfActive()
        notifyStateChanged()
    }

    private fun startInternal(ctx: Context) {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        lightweightReconnectTried = false

        runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("PortalFrame:SendspinMdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PortalFrame:SendspinWifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        val okHttp = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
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
                PcmAudioSink(
                    buffer = buffer,
                    clock = clock,
                    onPlaybackStarted = { onSinkPlaybackStarted(ctx) },
                    onPlaybackStopped = { onSinkPlaybackStopped(ctx) },
                ).also { audioSink = it }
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
                "seek" -> {
                    val sec = (arg as? Int)?.coerceAtLeast(0) ?: 0
                    currentElapsedSec = sec
                    c.sendSeek(sec * 1000L)
                }
            }
        }

        val configuredWsUrl = resolveSendspinWsUrl(ConfigReceiver.getSendspinManualHost(ctx))

        connectJob = if (configuredWsUrl != null) {
            lastServerWsUrl = configuredWsUrl
            activeTargetUrl = configuredWsUrl
            s.launch {
                Log.i(TAG, "Connecting Sendspin directly to $configuredWsUrl")
                runCatching { c.connect(configuredWsUrl) }
                    .onFailure { Log.w(TAG, "Sendspin direct connect failed: ${it.message}") }
            }
        } else {
            s.launch {
                DiscoveryService(PortalNsdBrowser(ctx)).discover().collectLatest { servers ->
                    val target = servers.firstOrNull() ?: return@collectLatest
                    lastServerWsUrl = target.wsUrl
                    if (isConnected && target.wsUrl == activeTargetUrl) return@collectLatest
                    activeTargetUrl = target.wsUrl
                    Log.i(TAG, "Sendspin mDNS discovered $target")
                    runCatching { c.connect(target.wsUrl) }
                        .onFailure { Log.w(TAG, "Sendspin connect failed: ${it.message}") }
                }
            }
        }

        s.launch {
            c.state.collect { st ->
                currentClientState = st
                connectedServerName = sanitizeServerName(c.serverName.value)
                if (st == ClientState.CLOCK_SYNCING || st == ClientState.STREAMING) {
                    lightweightReconnectTried = false
                    idleRecoveryAttempts = 0
                    disconnectedRecoveryAttempts = 0
                    if (st == ClientState.STREAMING && !isDeviceInVoiceCall(ctx)) {
                        requestAudioFocus(ctx)
                        audioSink?.muteForSystem(false)
                    } else if (!shouldHoldAudioFocus(
                            state = st,
                            isGroupPlaying = c.groupPlaybackState.value == GroupPlaybackState.PLAYING,
                            isSinkPlaying = audioSink?.isPlaying == true,
                            inCall = isDeviceInVoiceCall(ctx),
                        )
                    ) {
                        abandonAudioFocus(ctx)
                    }
                    if (resumePlaybackAfterCall && !isDeviceInVoiceCall(ctx)) {
                        delay(500)
                        maybeAutoResumeAfterCall(ctx, c)
                    }
                } else {
                    abandonAudioFocus(ctx)
                    if (st == ClientState.DISCONNECTED || st == ClientState.ERROR) {
                        clearSendspinMediaIfActive()
                    }
                }
                notifyStateChanged()
                MediaDiagnostics.record("Sendspin", "state_${st.name.lowercase()}", "server='$connectedServerName' host='${activeServerHost() ?: ""}'")
                DiagLogger.log("Sendspin", "state_${st.name.lowercase()}", "host='${activeServerHost() ?: ""}'")
                Log.d(TAG, "Sendspin state=$st server=$connectedServerName")
            }
        }

        s.launch {
            var stateEnteredAtMs = SystemClock.elapsedRealtime()
            var trackedState = currentClientState
            wasInCall = isDeviceInVoiceCall(ctx)
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                val now = SystemClock.elapsedRealtime()
                val st = currentClientState
                if (st != trackedState) {
                    trackedState = st
                    stateEnteredAtMs = now
                }
                val inCall = isDeviceInVoiceCall(ctx)
                if (inCall && !wasInCall) {
                    wasInCall = true
                    val recentFocusLossForCall = (now - lastFocusLossWhilePlayingAtMs) <= 4_000L
                    if (c.groupPlaybackState.value == GroupPlaybackState.PLAYING || recentFocusLossForCall) {
                        resumePlaybackAfterCall = true
                    }
                    audioSink?.muteForSystem(true)
                    if (c.groupPlaybackState.value == GroupPlaybackState.PLAYING) {
                        runCatching { c.sendControllerCommand("pause") }
                    }
                    Log.i(TAG, "Portal entered voice call; yielded Sendspin audio focus/track (autoResume=$resumePlaybackAfterCall)")
                    MediaDiagnostics.record("Sendspin", "voice_call_yield", "autoResume=$resumePlaybackAfterCall")
                    DiagLogger.log("CallState", "sendspin_voice_call_yield", "autoResume=$resumePlaybackAfterCall")
                    continue
                }
                if (!inCall && wasInCall) {
                    wasInCall = false
                    Log.i(TAG, "Portal exited voice call; restoring Sendspin connection")
                    delay(500)
                    val shouldFocus = shouldHoldAudioFocus(
                        state = currentClientState,
                        isGroupPlaying = c.groupPlaybackState.value == GroupPlaybackState.PLAYING,
                        isSinkPlaying = audioSink?.isPlaying == true,
                        inCall = false,
                    )
                    if (shouldFocus) {
                        requestAudioFocus(ctx)
                        audioSink?.muteForSystem(false)
                    }
                    if (!isConnected) {
                        recoverConnection(ctx, forceFullRestart = false)
                        stateEnteredAtMs = now
                    } else if (resumePlaybackAfterCall) {
                        maybeAutoResumeAfterCall(ctx, c)
                    }
                    continue
                }
                if (inCall) continue

                val elapsed = now - stateEnteredAtMs
                val disconnectedElapsed = if (st == ClientState.DISCONNECTED || st == ClientState.ERROR) elapsed else 0L
                val connectingElapsed = if (st == ClientState.CONNECTING || st == ClientState.HANDSHAKING || st == ClientState.IDLE) elapsed else 0L
                if (shouldRecoverClientState(
                        state = st,
                        disconnectedDurationMs = disconnectedElapsed,
                        connectingDurationMs = connectingElapsed,
                        idleBackoffAttempt = idleRecoveryAttempts,
                        disconnectedBackoffAttempt = disconnectedRecoveryAttempts,
                    )
                ) {
                    Log.w(TAG, "Sendspin connection stalled in $st for ${elapsed}ms (idleAttempt=$idleRecoveryAttempts); recovering")
                    recoverConnection(ctx, forceFullRestart = false)
                    stateEnteredAtMs = now
                }
            }
        }

        s.launch {
            c.serverName.collect { name ->
                connectedServerName = sanitizeServerName(name)
                notifyStateChanged()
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
                    // Preserve currentArtwork during transient empty binary frames for the same track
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
                val prog = md.progress
                if (prog != null) {
                    currentElapsedSec = progressMsToSec(prog.trackProgress)
                    currentDurationSec = progressMsToSec(prog.trackDuration)
                } else if (currentTitle != prevTitle) {
                    currentElapsedSec = 0
                    currentDurationSec = 0
                }
                if (currentTitle != prevTitle && currentTitle.isNotEmpty()) {
                    // Preserve fresh artwork if server sent artwork first, else await new binary frame
                }
                if (currentTitle.isBlank() && currentArtist.isBlank()) {
                    // Preserve currentArtwork during transient empty binary frames for the same track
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
                if (gs == null) {
                    abandonAudioFocus(ctx)
                    clearSendspinMediaIfActive()
                    return@collect
                }
                val isGroupPlaying = gs == GroupPlaybackState.PLAYING
                val shouldFocus = shouldHoldAudioFocus(
                    state = currentClientState,
                    isGroupPlaying = isGroupPlaying,
                    isSinkPlaying = audioSink?.isPlaying == true,
                    inCall = isDeviceInVoiceCall(ctx),
                )
                if (shouldFocus) {
                    if (!hasAudioFocus || lostAudioFocus || audioSink?.isSystemMuted == true) {
                        requestAudioFocus(ctx)
                        audioSink?.muteForSystem(false)
                    }
                } else {
                    abandonAudioFocus(ctx)
                }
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
                        if (suppressIdleClear) return@launch
                        currentTitle = ""
                        currentArtist = ""
                        currentAlbum = ""
                        currentElapsedSec = 0
                        currentDurationSec = 0
                        // Preserve currentArtwork during transient empty binary frames for the same track
                        if (MediaMonitor.classifySource(MediaMonitor.currentState.source) == MediaMonitor.PlaybackOrigin.SENDSPIN) {
                            MediaMonitor.clear()
                        }
                    }
                }
            }
        }
    }

    private fun publishTrackToMediaMonitor(ctx: Context, isPlaying: Boolean) {
        val currentOrigin = MediaMonitor.classifySource(
            MediaMonitor.currentState.source,
            MediaMonitor.currentState.packageName,
        )
        if (!shouldPublishToMediaMonitor(
                sendspinIsPlaying = isPlaying,
                airPlayIsPlaying = AirPlayManager.isPlaying,
                currentMediaOrigin = currentOrigin,
            )
        ) {
            return
        }
        MediaMonitor.update(
            isPlaying = isPlaying,
            title = currentTitle,
            artist = currentArtist,
            album = currentAlbum,
            art = currentArtwork,
            source = "Sendspin",
            packageName = ctx.packageName,
            deviceName = ConfigReceiver.getDeviceDisplayName(ctx),
            volume = MediaMonitor.getStreamVolumePercent(ctx),
            elapsedSec = currentElapsedSec,
            durationSec = currentDurationSec,
            canSeek = currentDurationSec > 0,
            audioQuality = currentAudioQuality
        )
    }

    private fun maybeAutoResumeAfterCall(ctx: Context, c: SendSpinClient) {
        val inCall = isDeviceInVoiceCall(ctx)
        val groupPlaying = c.groupPlaybackState.value == GroupPlaybackState.PLAYING
        if (groupPlaying) {
            resumePlaybackAfterCall = false
            return
        }
        if (AirPlayManager.isPlaying) {
            resumePlaybackAfterCall = false
            Log.i(TAG, "Skipping Sendspin post-call auto-resume because AirPlay is actively playing")
            return
        }
        if (shouldAutoResumeAfterCall(resumePlaybackAfterCall, groupPlaying, inCall, isConnected)) {
            resumePlaybackAfterCall = false
            requestAudioFocus(ctx)
            audioSink?.muteForSystem(false)
            Log.i(TAG, "Sendspin auto-resuming Music Assistant playback after call")
            MediaDiagnostics.record("Sendspin", "voice_call_auto_resume", "server='$connectedServerName'")
            runCatching { c.sendControllerCommand("play") }
        }
    }

    private fun recoverConnection(ctx: Context, forceFullRestart: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAtMs < RECOVERY_COOLDOWN_MS) return
        lastRecoveryAtMs = now

        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, ConfigReceiver.DEFAULT_SENDSPIN_ENABLED)) {
            stop()
            return
        }

        abandonAudioFocus(ctx)

        val st = currentClientState
        if (st == ClientState.IDLE) {
            idleRecoveryAttempts = (idleRecoveryAttempts + 1).coerceAtMost(10)
            if (applyAutoDisableForIdle(ctx, idleRecoveryAttempts)) {
                return
            }
            val nextDelaySec = computeIdleBackoffMs(idleRecoveryAttempts) / 1000L
            Log.i(TAG, "Sendspin IDLE discovery retry #$idleRecoveryAttempts (next backoff ${nextDelaySec}s)")
        } else if (st == ClientState.DISCONNECTED || st == ClientState.ERROR) {
            disconnectedRecoveryAttempts = (disconnectedRecoveryAttempts + 1).coerceAtMost(10)
        }

        val c = client
        val resumeUrl = resolveSendspinWsUrl(ConfigReceiver.getSendspinManualHost(ctx))
            ?: lastServerWsUrl ?: activeTargetUrl

        if (!forceFullRestart && !lightweightReconnectTried && c != null && resumeUrl != null &&
            (st == ClientState.DISCONNECTED || st == ClientState.ERROR)
        ) {
            lightweightReconnectTried = true
            activeTargetUrl = resumeUrl
            Log.i(TAG, "Attempting lightweight Sendspin reconnect to $resumeUrl")
            runCatching { c.connect(resumeUrl) }
                .onSuccess { return }
                .onFailure { Log.w(TAG, "Lightweight reconnect failed; doing full restart", it) }
        }

        Log.i(TAG, "Restarting SendspinManager to re-establish discovery & WebSocket (preserveBackoff=true)")
        restart(ctx, preserveAutoResume = true, preserveBackoff = true)
    }

    private fun onSinkPlaybackStarted(ctx: Context) {
        if (!isDeviceInVoiceCall(ctx) &&
            (currentClientState == ClientState.STREAMING || currentClientState == ClientState.CLOCK_SYNCING)
        ) {
            requestAudioFocus(ctx)
            audioSink?.muteForSystem(false)
        }
    }

    private fun onSinkPlaybackStopped(ctx: Context) {
        val isGroupPlaying = client?.groupPlaybackState?.value == GroupPlaybackState.PLAYING
        if (!shouldHoldAudioFocus(currentClientState, isGroupPlaying, isSinkPlaying = false, inCall = isDeviceInVoiceCall(ctx))) {
            abandonAudioFocus(ctx)
        }
    }

    private fun requestAudioFocus(ctx: Context) {
        if (isDeviceInVoiceCall(ctx)) return
        if (hasAudioFocus && !lostAudioFocus) return
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener)
                .setWillPauseWhenDucked(false)
                .build()
                .also { focusRequest = it }
            runCatching { audio.requestAudioFocus(req) }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            val res = runCatching {
                audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }.getOrNull()
            legacyFocusRegistered = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            res
        }
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        hasAudioFocus = granted
        lostAudioFocus = !granted
    }

    private fun abandonAudioFocus(ctx: Context?) {
        if (!hasAudioFocus && focusRequest == null && !legacyFocusRegistered) return
        val audio = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { req -> runCatching { audio?.abandonAudioFocusRequest(req) } }
        } else if (legacyFocusRegistered) {
            @Suppress("DEPRECATION")
            runCatching { audio?.abandonAudioFocus(focusListener) }
        }
        focusRequest = null
        legacyFocusRegistered = false
        hasAudioFocus = false
    }

    /**
     * Clock-synced PCM [AudioPlayer] sink feeding Android's [AudioTrack].
     */
    private class PcmAudioSink(
        private val buffer: AudioBuffer,
        private val clock: ClockSync,
        private val onPlaybackStarted: () -> Unit = {},
        private val onPlaybackStopped: () -> Unit = {},
    ) : AudioPlayer {

        private val trackLock = Any()
        private var track: AudioTrack? = null
        private var currentFormat: StreamFormat? = null
        private var feederThread: Thread? = null

        @Volatile private var running = false
        @Volatile private var gain = 1f
        @Volatile var isSystemMuted = false
            private set

        override val isPlaying: Boolean get() = running
        override val droppedDecodeFrames: Long get() = 0L

        override fun configure(format: StreamFormat) {
            synchronized(trackLock) {
                if (format == currentFormat && track != null) {
                    buffer.flush()
                    runCatching {
                        track?.pause()
                        track?.flush()
                        if (running && !isSystemMuted) track?.play()
                    }
                    return
                }
            }
            val wasRunning = running
            stopFeeder()
            synchronized(trackLock) {
                releaseTrackLocked()
                buffer.flush()
                currentFormat = format
                currentAudioQuality = formatAudioQuality(format.codec, format.sampleRate, format.bitDepth, format.channels)
                createTrackLocked(format)
            }
            if (currentTitle.isNotBlank() && MediaMonitor.classifySource(MediaMonitor.currentState.source) == MediaMonitor.PlaybackOrigin.SENDSPIN) {
                appCtx?.let { publishTrackToMediaMonitor(it, isPlaying) }
            }
            if (wasRunning) start()
        }

        private fun createTrackLocked(format: StreamFormat): AudioTrack? {
            if (!format.codec.equals("pcm", ignoreCase = true)) {
                Log.w(TAG, "Unsupported Sendspin codec '${format.codec}'; PCM required")
                return null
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
            val created = runCatching {
                AudioTrack.Builder()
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
            }.getOrNull()
            track = created?.also { it.setVolume(if (isSystemMuted) 0f else gain) }
            Log.i(TAG, "Configured Sendspin AudioTrack ${format.sampleRate}Hz ${format.channels}ch ${format.bitDepth}bit (ok=${track != null})")
            return track
        }

        private fun rebuildTrack() {
            synchronized(trackLock) {
                val fmt = currentFormat ?: return
                releaseTrackLocked()
                val rebuilt = createTrackLocked(fmt)
                if (running && !isSystemMuted) {
                    runCatching { rebuilt?.play() }
                }
            }
        }

        override fun transition(format: StreamFormat) {
            configure(format)
        }

        override fun start() {
            onPlaybackStarted()
            synchronized(trackLock) {
                if (track == null) {
                    currentFormat?.let { createTrackLocked(it) }
                }
                val activeTrack = track ?: return
                if (!isSystemMuted) {
                    runCatching { activeTrack.play() }
                }
                if (running) return
                running = true
            }
            feederThread = thread(name = "Sendspin-Audio", isDaemon = true) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                while (running) {
                    val chunk = buffer.poll(ClockSync.localMicros())
                    if (chunk != null) {
                        if (isSystemMuted) {
                            // Drain buffer in real time without touching AudioHAL while call holds focus
                            continue
                        }
                        val activeTrack = synchronized(trackLock) { track }
                        val written = if (activeTrack != null) {
                            runCatching { activeTrack.write(chunk.data, 0, chunk.data.size) }.getOrElse { -1 }
                        } else {
                            -1
                        }
                        if (written < 0 && running && !isSystemMuted) {
                            Log.w(TAG, "Sendspin AudioTrack write error ($written); recreating AudioTrack")
                            rebuildTrack()
                            runCatching { Thread.sleep(40) }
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
            synchronized(trackLock) {
                runCatching {
                    track?.pause()
                    track?.flush()
                    if (running && !isSystemMuted) track?.play()
                }
            }
        }

        override fun stop() {
            stopFeeder()
            synchronized(trackLock) {
                buffer.flush()
                releaseTrackLocked()
                currentFormat = null
            }
            onPlaybackStopped()
        }

        override fun setVolume(gain: Float) {
            this.gain = gain.coerceIn(0f, 1f)
            applyVolume()
        }

        fun muteForSystem(muted: Boolean) {
            isSystemMuted = muted
            synchronized(trackLock) {
                if (muted) {
                    runCatching {
                        track?.setVolume(0f)
                        track?.pause()
                        track?.flush()
                    }
                } else {
                    if (track == null && running) {
                        currentFormat?.let { createTrackLocked(it) }
                    }
                    runCatching {
                        track?.setVolume(gain)
                        if (running) track?.play()
                    }
                }
            }
        }

        private fun applyVolume() {
            synchronized(trackLock) {
                runCatching { track?.setVolume(if (isSystemMuted) 0f else gain) }
            }
        }

        private fun stopFeeder() {
            running = false
            feederThread?.interrupt()
            runCatching { feederThread?.join(300) }
            feederThread = null
        }

        private fun releaseTrackLocked() {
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
