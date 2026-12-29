package com.portalhacks.frame.airplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Background foreground/bound service hosting the audio-only AirPlay receiver core.
 *
 * Owns the native JNI handle, [WifiManager.MulticastLock], [WifiManager.WifiLock],
 * [AudioFocusRequest] (`USAGE_MEDIA`, `AUDIOFOCUS_GAIN`), and an Android [AudioTrack]
 * (`44100 Hz`, stereo, 16-bit PCM, `MODE_STREAM`). Never launches an Activity.
 */
class AirPlayService : Service(), AirPlayController {

    companion object {
        private const val TAG = "AirPlayService"
        private const val CHANNEL_ID = "airplay_receiver"
        private const val NOTIFICATION_ID = 43

        const val ACTION_START = "com.portalhacks.frame.airplay.START"
        const val ACTION_STOP = "com.portalhacks.frame.airplay.STOP"
        const val EXTRA_DEVICE_NAME = "device_name"

        const val CMD_PLAY_PAUSE = "play_pause"
        const val CMD_NEXT = "next"
        const val CMD_PREV = "prev"

        const val CT_PCM = 0
        const val CT_AAC_LC = 4
        const val CT_AAC_ELD = 8

        private const val SAMPLE_RATE_HZ = 44100
        private const val MIN_TRACK_BUFFER_BYTES = 32 * 1024

        // AudioSpecificConfig for AAC-ELD, 44.1 kHz, stereo, 480 samples/frame (AirPlay mirroring audio).
        private val CSD_AAC_ELD_44100_STEREO_480 = byteArrayOf(
            0xF8.toByte(), 0xE8.toByte(), 0x50.toByte(), 0x00.toByte()
        )

        // AudioSpecificConfig for AAC-LC, 44.1 kHz, stereo.
        private val CSD_AAC_LC_44100_STEREO = byteArrayOf(
            0x12.toByte(), 0x10.toByte()
        )

        fun isVoiceCallAudioMode(mode: Int): Boolean =
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == AudioManager.MODE_RINGTONE

        fun mapCommandToDacpPath(command: String): String? = when (command.trim().lowercase()) {
            CMD_PLAY_PAUSE, "playpause" -> "playpause"
            CMD_NEXT, "nextitem" -> "nextitem"
            CMD_PREV, "previtem" -> "previtem"
            "play" -> "play"
            "pause" -> "pause"
            else -> null
        }
    }

    inner class LocalBinder : Binder() {
        val service: AirPlayService
            get() = this@AirPlayService
    }

    private val binder = LocalBinder()
    private val listeners = CopyOnWriteArrayList<AirPlayListener>()
    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "airplay-audio-out").apply { isDaemon = true }
    }
    private val dacpExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "airplay-dacp").apply { isDaemon = true }
    }

    private var nativeHandle: Long = 0L
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var audioManager: AudioManager? = null
    private var nsdManager: NsdManager? = null
    private var dacpDiscoveryListener: NsdManager.DiscoveryListener? = null
    @Volatile private var dacpId: String = ""
    @Volatile private var dacpActiveRemote: String = ""
    @Volatile private var dacpHost: String = ""
    @Volatile private var dacpPort: Int = 0
    private var focusRequest: AudioFocusRequest? = null
    private var legacyFocusRegistered: Boolean = false

    // Confined to audioExecutor
    private var audioTrack: AudioTrack? = null
    private var aacDecoder: MediaCodec? = null
    private var aacDecoderCt: Int = -1
    private val codecBufferInfo = MediaCodec.BufferInfo()

    @Volatile
    override var isRunning: Boolean = false
        private set

    @Volatile
    override var deviceName: String = "Portal Go"
        private set

    @Volatile
    override var isConnected: Boolean = false
        private set

    @Volatile
    override var senderName: String? = null
        private set

    @Volatile
    private var pausedForFocusOrCall: Boolean = false

    @Volatile
    private var lastReportedVolume01: Float = 1f

    private val nativeListener = object : AirPlayListener {
        override fun onConnectionState(connected: Boolean, senderName: String?) {
            this@AirPlayService.isConnected = connected
            this@AirPlayService.senderName = if (connected) senderName else null
            if (connected) {
                requestAudioFocusIfNeeded()
            } else {
                pausedForFocusOrCall = false
                clearDacpState()
                audioExecutor.execute { releaseAudioPipeline() }
                abandonAudioFocus()
            }
            for (l in listeners) {
                runCatching { l.onConnectionState(connected, senderName) }
            }
        }

        override fun onPlaybackState(isPlaying: Boolean) {
            if (isPlaying) {
                if (isDeviceInVoiceCall()) {
                    Log.i(TAG, "Voice call active during AirPlay playback; yielding")
                    pausedForFocusOrCall = true
                    audioExecutor.execute { pauseAndFlushAudioTrack() }
                    sendCommand(CMD_PLAY_PAUSE)
                    return
                }
                requestAudioFocusIfNeeded()
                audioExecutor.execute { ensureAudioTrackPlaying() }
            } else {
                audioExecutor.execute { pauseAndFlushAudioTrack() }
            }
            for (l in listeners) {
                runCatching { l.onPlaybackState(isPlaying) }
            }
        }

        override fun onMetadata(
            title: String?,
            artist: String?,
            album: String?,
            durationMs: Long,
            positionMs: Long,
        ) {
            for (l in listeners) {
                runCatching { l.onMetadata(title, artist, album, durationMs, positionMs) }
            }
        }

        override fun onArtwork(bytes: ByteArray?, mimeType: String?) {
            for (l in listeners) {
                runCatching { l.onArtwork(bytes, mimeType) }
            }
        }

        override fun onVolumeChanged(volume01: Float) {
            val clamped = volume01.coerceIn(0f, 1f)
            lastReportedVolume01 = clamped
            audioExecutor.execute {
                if (!pausedForFocusOrCall) {
                    runCatching { audioTrack?.setVolume(clamped) }
                }
            }
            for (l in listeners) {
                runCatching { l.onVolumeChanged(clamped) }
            }
        }

        override fun onAudioFrame(data: ByteArray, codecType: Int) {
            if (data.isEmpty() || pausedForFocusOrCall || isDeviceInVoiceCall()) return
            audioExecutor.execute {
                handleAudioFrameOnWorker(data, codecType)
            }
        }

        override fun onAudioFlush() {
            audioExecutor.execute {
                runCatching { aacDecoder?.flush() }
                pauseAndFlushAudioTrack()
            }
        }

        override fun onDacpInfo(dacpId: String, activeRemote: String) {
            updateDacpInfo(dacpId, activeRemote)
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (pausedForFocusOrCall && !isDeviceInVoiceCall()) {
                    pausedForFocusOrCall = false
                    audioExecutor.execute {
                        ensureAudioTrackPlaying()
                        runCatching { audioTrack?.setVolume(lastReportedVolume01) }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                pausedForFocusOrCall = true
                audioExecutor.execute { pauseAndFlushAudioTrack() }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausedForFocusOrCall = true
                audioExecutor.execute { pauseAndFlushAudioTrack() }
                if (isConnected) {
                    sendCommand(CMD_PLAY_PAUSE)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
        startForeground(NOTIFICATION_ID, buildNotification(deviceName))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAdvertising()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val requestedName = intent.getStringExtra(EXTRA_DEVICE_NAME)?.trim().orEmpty()
                    .ifEmpty { deviceName }
                startAdvertising(requestedName)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopAdvertising()
        listeners.clear()
        audioExecutor.shutdown()
        dacpExecutor.shutdown()
        super.onDestroy()
    }

    override fun registerListener(listener: AirPlayListener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    override fun unregisterListener(listener: AirPlayListener) {
        listeners.remove(listener)
    }

    override fun startAdvertising(deviceName: String): Boolean {
        val cleanName = deviceName.trim().ifEmpty { "Portal Go" }
        if (isRunning && this.deviceName == cleanName) {
            return true
        }
        if (isRunning || nativeHandle != 0L) {
            stopAdvertising()
        }
        this.deviceName = cleanName
        acquireNetworkLocks()
        updateForegroundNotification(cleanName)

        if (!AirPlayNative.isLibraryLoaded) {
            Log.w(TAG, "Starting AirPlayService without native library")
            isRunning = false
            releaseNetworkLocks()
            return false
        }

        val handle = AirPlayNative.nativeInit(cleanName, nativeListener)
        nativeHandle = handle
        val started = handle != 0L && AirPlayNative.nativeStart(handle)
        isRunning = started
        if (!started) {
            Log.e(TAG, "AirPlay nativeStart failed for '$cleanName'")
            releaseNativeHandle()
            releaseNetworkLocks()
        }
        return started
    }

    override fun stopAdvertising() {
        val wasConnected = isConnected
        isRunning = false
        isConnected = false
        senderName = null
        pausedForFocusOrCall = false
        clearDacpState()
        releaseNativeHandle()
        audioExecutor.execute { releaseAudioPipeline() }
        abandonAudioFocus()
        releaseNetworkLocks()
        if (wasConnected) {
            for (l in listeners) {
                runCatching { l.onConnectionState(false, null) }
            }
        }
    }

    override fun sendCommand(command: String) {
        if (command.isBlank()) return
        val handle = nativeHandle
        if (handle != 0L && AirPlayNative.isLibraryLoaded) {
            AirPlayNative.nativeSendCommand(handle, command)
        } else {
            Log.d(TAG, "sendCommand('$command') skipped (native core not active)")
        }
        sendDacpCommandAsync(command)
    }

    private fun updateDacpInfo(id: String, activeRemote: String) {
        val cleanId = id.trim()
        val cleanActive = activeRemote.trim()
        if (cleanId.isEmpty() || cleanActive.isEmpty()) return
        val idChanged = !cleanId.equals(dacpId, ignoreCase = true)
        dacpId = cleanId
        dacpActiveRemote = cleanActive
        if (idChanged) {
            dacpHost = ""
            dacpPort = 0
            startDacpDiscovery(cleanId)
        }
    }

    private fun clearDacpState() {
        stopDacpDiscovery()
        dacpId = ""
        dacpActiveRemote = ""
        dacpHost = ""
        dacpPort = 0
    }

    private fun stopDacpDiscovery() {
        val listener = dacpDiscoveryListener ?: return
        dacpDiscoveryListener = null
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
    }

    private fun startDacpDiscovery(targetDacpId: String) {
        val nsd = nsdManager ?: return
        stopDacpDiscovery()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.w(TAG, "DACP discovery start failed: $errorCode")
            }
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                val info = serviceInfo ?: return
                val name = info.serviceName ?: return
                if (!name.contains(targetDacpId, ignoreCase = true)) return
                runCatching {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo?, errorCode: Int) {
                            Log.w(TAG, "DACP resolve failed ($name): $errorCode")
                        }
                        override fun onServiceResolved(resolved: NsdServiceInfo?) {
                            val host = resolved?.host?.hostAddress ?: return
                            val port = resolved.port
                            if (port > 0) {
                                dacpHost = host
                                dacpPort = port
                                Log.i(TAG, "DACP resolved $name -> $host:$port")
                            }
                        }
                    })
                }
            }
        }
        dacpDiscoveryListener = listener
        runCatching {
            nsd.discoverServices("_dacp._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "Failed starting _dacp._tcp. discovery: ${it.message}")
            dacpDiscoveryListener = null
        }
    }

    private fun sendDacpCommandAsync(command: String) {
        val dacpPath = mapCommandToDacpPath(command) ?: return
        val host = dacpHost
        val port = dacpPort
        val active = dacpActiveRemote
        if (host.isEmpty() || port <= 0 || active.isEmpty()) {
            Log.d(TAG, "DACP '$dacpPath' pending (host='$host', port=$port, hasActive=${active.isNotEmpty()})")
            return
        }
        val formattedHost = if (host.contains(':')) "[$host]" else host
        val urlStr = "http://$formattedHost:$port/ctrl-int/1/$dacpPath"
        dacpExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2000
                    readTimeout = 2000
                    setRequestProperty("Active-Remote", active)
                }
                val code = conn.responseCode
                Log.i(TAG, "DACP $dacpPath -> HTTP $code ($urlStr)")
            } catch (e: Exception) {
                Log.w(TAG, "DACP $dacpPath failed ($urlStr): ${e.message}")
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
    }

    override fun setVolume(volume01: Float) {
        val clamped = volume01.coerceIn(0f, 1f)
        lastReportedVolume01 = clamped
        audioExecutor.execute {
            if (!pausedForFocusOrCall) {
                runCatching { audioTrack?.setVolume(clamped) }
            }
        }
        sendNativeVolume(clamped)
    }

    private fun handleAudioFrameOnWorker(data: ByteArray, codecType: Int) {
        if (pausedForFocusOrCall || isDeviceInVoiceCall()) return
        ensureAudioTrackPlaying()
        val track = audioTrack ?: return
        when (codecType) {
            CT_PCM -> {
                writePcm(track, data, data.size)
            }
            CT_AAC_ELD, CT_AAC_LC -> {
                decodeAacAndWrite(track, data, codecType)
            }
            else -> {
                Log.w(TAG, "Unsupported AirPlay audio codecType=$codecType")
            }
        }
    }

    private fun ensureAudioTrackPlaying() {
        if (audioTrack == null) {
            audioTrack = createAudioTrack()
        }
        val track = audioTrack ?: return
        runCatching { track.setVolume(lastReportedVolume01) }
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            runCatching { track.play() }
        }
    }

    private fun createAudioTrack(): AudioTrack? {
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(MIN_TRACK_BUFFER_BYTES)
            val bufferSize = maxOf(minBuf * 2, MIN_TRACK_BUFFER_BYTES)
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "Failed creating AudioTrack: ${e.message}", e)
            null
        }
    }

    private fun writePcm(track: AudioTrack, data: ByteArray, length: Int) {
        if (length <= 0) return
        try {
            var offset = 0
            while (offset < length && !pausedForFocusOrCall) {
                val written = track.write(data, offset, length - offset)
                if (written <= 0) break
                offset += written
            }
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack write error: ${e.message}")
        }
    }

    private fun ensureAacDecoder(codecType: Int): MediaCodec? {
        if (aacDecoder != null && aacDecoderCt == codecType) return aacDecoder
        releaseAacDecoder()
        return try {
            val profile = if (codecType == CT_AAC_ELD) {
                MediaCodecInfo.CodecProfileLevel.AACObjectELD
            } else {
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            }
            val csd = if (codecType == CT_AAC_ELD) {
                CSD_AAC_ELD_44100_STEREO_480
            } else {
                CSD_AAC_LC_44100_STEREO
            }
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE_HZ, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, profile)
                setInteger(MediaFormat.KEY_IS_ADTS, 0)
                setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            }
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { codec ->
                codec.configure(format, null, null, 0)
                codec.start()
                aacDecoder = codec
                aacDecoderCt = codecType
                Log.i(TAG, "Started AAC decoder (${codec.name}, ct=$codecType)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed starting AAC decoder (ct=$codecType): ${e.message}", e)
            null
        }
    }

    private fun decodeAacAndWrite(track: AudioTrack, data: ByteArray, codecType: Int) {
        val codec = ensureAacDecoder(codecType) ?: return
        try {
            val inIdx = codec.dequeueInputBuffer(5_000L)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    inBuf.put(data, 0, minOf(data.size, inBuf.remaining()))
                    codec.queueInputBuffer(inIdx, 0, data.size, 0L, 0)
                }
            }
            var outIdx = codec.dequeueOutputBuffer(codecBufferInfo, 0L)
            while (outIdx >= 0) {
                val outBuf = codec.getOutputBuffer(outIdx)
                if (outBuf != null && codecBufferInfo.size > 0) {
                    val pcm = ByteArray(codecBufferInfo.size)
                    outBuf.position(codecBufferInfo.offset)
                    outBuf.limit(codecBufferInfo.offset + codecBufferInfo.size)
                    outBuf.get(pcm)
                    writePcm(track, pcm, pcm.size)
                }
                codec.releaseOutputBuffer(outIdx, false)
                outIdx = codec.dequeueOutputBuffer(codecBufferInfo, 0L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "AAC decode error (ct=$codecType): ${e.message}")
            releaseAacDecoder()
        }
    }

    private fun pauseAndFlushAudioTrack() {
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
        }
    }

    private fun releaseAacDecoder() {
        runCatching {
            aacDecoder?.stop()
            aacDecoder?.release()
        }
        aacDecoder = null
        aacDecoderCt = -1
    }

    private fun releaseAudioPipeline() {
        releaseAacDecoder()
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null
    }

    private fun sendNativeVolume(volume01: Float) {
        val handle = nativeHandle
        if (handle != 0L && AirPlayNative.isLibraryLoaded) {
            AirPlayNative.nativeSetVolume(handle, volume01.coerceIn(0f, 1f))
        }
    }

    private fun releaseNativeHandle() {
        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L && AirPlayNative.isLibraryLoaded) {
            AirPlayNative.nativeStop(handle)
            AirPlayNative.nativeRelease(handle)
        }
    }

    private fun isDeviceInVoiceCall(): Boolean {
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        return isVoiceCallAudioMode(mode)
    }

    private fun requestAudioFocusIfNeeded() {
        val am = audioManager ?: return
        if (isDeviceInVoiceCall()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val existing = focusRequest
            val req = existing ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
                .also { focusRequest = it }
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            val result = am.requestAudioFocus(
                focusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
            legacyFocusRegistered = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else if (legacyFocusRegistered) {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(focusChangeListener)
            legacyFocusRegistered = false
        }
    }

    private fun acquireNetworkLocks() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("PortalFrame:AirPlayMdns").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PortalFrame:AirPlayWifi").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed acquiring Wi-Fi/multicast locks: ${e.message}")
        }
    }

    private fun releaseNetworkLocks() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Failed releasing Wi-Fi/multicast locks: ${e.message}")
        }
    }

    private fun updateForegroundNotification(name: String) {
        try {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            mgr.notify(NOTIFICATION_ID, buildNotification(name))
        } catch (_: Exception) {}
    }

    private fun buildNotification(name: String): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr != null && mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "AirPlay Receiver",
                        NotificationManager.IMPORTANCE_MIN,
                    ).apply {
                        description = "Keeps the built-in audio-only AirPlay receiver ready."
                    }
                )
            }
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("AirPlay Receiver")
            .setContentText("Advertising as $name")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }
}
