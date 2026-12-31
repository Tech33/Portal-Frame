package com.portalhacks.frame

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.portalhacks.frame.airplay.AirPlayController
import com.portalhacks.frame.airplay.AirPlayListener
import com.portalhacks.frame.airplay.AirPlayService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Coordinates the built-in audio-only [AirPlayService] receiver and bridges its events
 * into [MediaMonitor], mirroring [SendspinManager] conventions.
 */
object AirPlayManager {
    private const val TAG = "AirPlayManager"
    const val RESTART_COOLDOWN_MS = 2_500L
    const val RESTART_SETTLE_DELAY_MS = 450L

    enum class RestartResult {
        STARTED,
        COALESCED_IN_FLIGHT,
        COOLDOWN,
        DISABLED,
        SKIPPED_NO_CONTEXT,
    }

    private val restartLock = Any()
    private val restartExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "airplay-restart").apply { isDaemon = true }
        }

    @Volatile
    var isRestarting: Boolean = false
        private set

    @Volatile
    private var lastRestartCompletedAtMs: Long = 0L

    @Volatile
    private var restartGeneration: Int = 0

    @Volatile
    internal var clockMsProviderForTest: (() -> Long)? = null

    @Volatile
    internal var restartSchedulerForTest: ((Runnable, Long) -> Unit)? = null

    @Volatile
    internal var restartTeardownHookForTest: ((Context) -> Unit)? = null

    @Volatile
    internal var restartStartHookForTest: ((Context) -> Unit)? = null

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var controller: AirPlayController? = null

    @Volatile
    private var bound: Boolean = false

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var isPlaying: Boolean = false
        private set

    @Volatile
    internal var autoOpenedForCurrentSession: Boolean = false

    @Volatile
    internal var audioModeProviderForTest: (() -> Int)? = null

    @Volatile
    internal var foregroundPackageProviderForTest: (() -> String?)? = null

    @Volatile
    var currentSenderName: String = ""
        private set

    @Volatile
    var currentTitle: String = ""
        private set

    @Volatile
    var currentArtist: String = ""
        private set

    @Volatile
    var currentAlbum: String = ""
        private set

    @Volatile
    var currentDurationMs: Long = 0L
        private set

    @Volatile
    var currentPositionMs: Long = 0L
        private set

    @Volatile
    var currentVolumePercent: Int = -1
        private set

    @Volatile
    private var currentArtwork: Bitmap? = null

    private var desiredDeviceName: String = ""

    internal val airPlayListener: AirPlayListener = object : AirPlayListener {
        override fun onConnectionState(connected: Boolean, senderName: String?) {
            isConnected = connected
            currentSenderName = if (connected) senderName?.trim().orEmpty() else ""
            if (!connected) {
                isPlaying = false
                autoOpenedForCurrentSession = false
                resetCachedTrackMetadata()
                clearAirPlayMediaIfActive()
                DiagLogger.log("AirPlay", "disconnected", "")
            } else {
                MediaDiagnostics.record("AirPlay", "connected", "sender='$currentSenderName'")
                DiagLogger.log("AirPlay", "connected", "sender='$currentSenderName'")
            }
        }

        override fun onPlaybackState(isPlaying: Boolean) {
            val wasPlaying = this@AirPlayManager.isPlaying
            this@AirPlayManager.isPlaying = isPlaying
            DiagLogger.log(
                "AirPlay",
                if (isPlaying) "playing" else "paused_or_stopped",
                "wasPlaying=$wasPlaying connected=$isConnected openedInSession=$autoOpenedForCurrentSession",
            )
            if (!isPlaying && !isConnected) {
                autoOpenedForCurrentSession = false
                clearAirPlayMediaIfActive()
                return
            }
            pushStateToMediaMonitor()
            if (shouldAutoOpenCoverArt(
                    wasPlaying = wasPlaying,
                    isPlaying = isPlaying,
                    alreadyOpenedInSession = autoOpenedForCurrentSession,
                    isCallActive = false,
                )
            ) {
                autoOpenedForCurrentSession = true
                maybeLaunchFullScreenCoverArt()
            }
        }

        override fun onMetadata(
            title: String?,
            artist: String?,
            album: String?,
            durationMs: Long,
            positionMs: Long,
        ) {
            currentTitle = title?.trim().orEmpty()
            currentArtist = artist?.trim().orEmpty()
            currentAlbum = album?.trim().orEmpty()
            currentDurationMs = durationMs.coerceAtLeast(0L)
            currentPositionMs = positionMs.coerceAtLeast(0L)
            pushStateToMediaMonitor()
        }

        override fun onArtwork(bytes: ByteArray?, mimeType: String?) {
            currentArtwork = if (bytes != null && bytes.isNotEmpty()) {
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
            } else {
                null
            }
            if (isConnected || currentTitle.isNotEmpty() || isPlaying) {
                pushStateToMediaMonitor()
            }
        }

        override fun onVolumeChanged(volume01: Float) {
            val pct = (volume01.coerceIn(0f, 1f) * 100f).toInt().coerceIn(0, 100)
            currentVolumePercent = pct
            if (isConnected || isPlaying || MediaMonitor.classifySource(
                    MediaMonitor.currentState.source,
                    MediaMonitor.currentState.packageName
                ) == MediaMonitor.PlaybackOrigin.AIRPLAY
            ) {
                pushStateToMediaMonitor()
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? AirPlayService.LocalBinder ?: return
            val svc = binder.service
            attachController(svc, startIfEnabled = true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            controller?.unregisterListener(airPlayListener)
            controller = null
            bound = false
        }
    }

    fun isEnabled(ctx: Context): Boolean {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, ConfigReceiver.DEFAULT_AIRPLAY_ENABLED)
    }

    fun statusSummary(ctx: Context): String {
        if (!isEnabled(ctx)) return "Disabled"
        if (isConnected) {
            val sender = currentSenderName.ifEmpty { "Apple device" }
            return "Streaming from $sender"
        }
        val name = ConfigReceiver.getAirPlayDeviceName(ctx)
        return "Advertising as $name"
    }

    fun startIfEnabled(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (!isEnabled(app)) {
            stop(app)
            return
        }
        desiredDeviceName = ConfigReceiver.getAirPlayDeviceName(app)
        registerMediaCallbacks()
        val intent = Intent(app, AirPlayService::class.java).apply {
            action = AirPlayService.ACTION_START
            putExtra(AirPlayService.EXTRA_DEVICE_NAME, desiredDeviceName)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(intent)
            } else {
                app.startService(intent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed starting AirPlayService: ${e.message}")
        }
        if (!bound) {
            try {
                bound = app.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
            } catch (e: Exception) {
                Log.w(TAG, "Failed binding AirPlayService: ${e.message}")
            }
        } else {
            controller?.startAdvertising(desiredDeviceName)
        }
    }

    fun ensureRunning(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (!isEnabled(app)) {
            if (controller != null || bound) {
                stop(app)
            }
            return
        }
        val targetName = ConfigReceiver.getAirPlayDeviceName(app)
        val ctrl = controller
        if (ctrl == null || !bound || !ctrl.isRunning || ctrl.deviceName != targetName) {
            startIfEnabled(app)
        }
    }

    fun restart(ctx: Context, reason: String = "legacy"): RestartResult =
        restartAirPlay(ctx, reason)

    /**
     * Serialized AirPlay receiver bounce shared by Settings, AlbumServer HTTP remote, and ADB.
     * Enforces an in-flight guard + short cooldown so rapid taps never overlap native
     * `stopContextLocked` and `nativeInit`, waits briefly for port 7000 / mDNS release,
     * and preserves active-call precedence.
     */
    fun restartAirPlay(
        ctx: Context? = appCtx,
        reason: String = "manual",
        onComplete: ((RestartResult) -> Unit)? = null,
    ): RestartResult {
        val app = ctx?.applicationContext ?: appCtx
        if (app == null) {
            onComplete?.invoke(RestartResult.SKIPPED_NO_CONTEXT)
            return RestartResult.SKIPPED_NO_CONTEXT
        }
        appCtx = app

        if (!isEnabled(app)) {
            stop(app)
            DiagLogger.log("AirPlay", "restart_skipped", "reason=$reason disabled=true")
            onComplete?.invoke(RestartResult.DISABLED)
            return RestartResult.DISABLED
        }

        val generation: Int
        val now = currentTimeMs()
        synchronized(restartLock) {
            if (isRestarting) {
                DiagLogger.log("AirPlay", "restart_coalesced", "reason=$reason")
                onComplete?.invoke(RestartResult.COALESCED_IN_FLIGHT)
                return RestartResult.COALESCED_IN_FLIGHT
            }
            val elapsed = now - lastRestartCompletedAtMs
            if (lastRestartCompletedAtMs > 0L && elapsed in 0 until RESTART_COOLDOWN_MS) {
                val remainingMs = RESTART_COOLDOWN_MS - elapsed
                DiagLogger.log("AirPlay", "restart_cooldown", "reason=$reason remainingMs=$remainingMs")
                onComplete?.invoke(RestartResult.COOLDOWN)
                return RestartResult.COOLDOWN
            }
            isRestarting = true
            generation = ++restartGeneration
        }

        val inCall = isDeviceInVoiceCall(app)
        DiagLogger.log("AirPlay", "restart_start", "reason=$reason inCall=$inCall gen=$generation")

        val teardown = Runnable {
            if (!isGenerationActive(generation)) {
                return@Runnable
            }
            try {
                val hook = restartTeardownHookForTest
                if (hook != null) {
                    hook(app)
                } else {
                    stopInternal(app)
                }
            } catch (e: Exception) {
                Log.w(TAG, "AirPlay teardown error during restart ($reason): ${e.message}")
            }

            val reinit = Runnable {
                val completedResult: RestartResult
                val stillActive = isGenerationActive(generation)
                if (!stillActive) {
                    return@Runnable
                }
                completedResult = try {
                    if (!isEnabled(app)) {
                        RestartResult.DISABLED
                    } else {
                        val startHook = restartStartHookForTest
                        if (startHook != null) {
                            startHook(app)
                        } else {
                            startIfEnabled(app)
                        }
                        RestartResult.STARTED
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "AirPlay re-init error during restart ($reason): ${e.message}")
                    RestartResult.STARTED
                } finally {
                    synchronized(restartLock) {
                        if (restartGeneration == generation) {
                            isRestarting = false
                            lastRestartCompletedAtMs = currentTimeMs()
                        }
                    }
                }
                DiagLogger.log(
                    "AirPlay",
                    "restart_complete",
                    "reason=$reason result=$completedResult inCall=${isDeviceInVoiceCall(app)}",
                )
                onComplete?.invoke(completedResult)
            }
            scheduleRestartTask(reinit, RESTART_SETTLE_DELAY_MS)
        }
        scheduleRestartTask(teardown, 0L)
        return RestartResult.STARTED
    }

    fun stop(ctx: Context) {
        synchronized(restartLock) {
            restartGeneration++
            isRestarting = false
        }
        stopInternal(ctx.applicationContext)
    }

    private fun stopInternal(app: Context) {
        unregisterMediaCallbacks()
        val ctrl = controller
        controller = null
        if (ctrl != null) {
            runCatching { ctrl.unregisterListener(airPlayListener) }
            runCatching { ctrl.stopAdvertising() }
        }
        if (bound) {
            runCatching { app.unbindService(serviceConnection) }
            bound = false
        }
        try {
            app.stopService(Intent(app, AirPlayService::class.java))
        } catch (_: Exception) {}
        isConnected = false
        isPlaying = false
        autoOpenedForCurrentSession = false
        currentSenderName = ""
        resetCachedTrackMetadata()
        clearAirPlayMediaIfActive()
    }

    private fun isGenerationActive(generation: Int): Boolean =
        synchronized(restartLock) { restartGeneration == generation }

    private fun currentTimeMs(): Long =
        clockMsProviderForTest?.invoke() ?: android.os.SystemClock.elapsedRealtime()

    private fun scheduleRestartTask(task: Runnable, delayMs: Long) {
        val testScheduler = restartSchedulerForTest
        if (testScheduler != null) {
            testScheduler(task, delayMs)
            return
        }
        if (delayMs <= 0L) {
            restartExecutor.execute(task)
        } else {
            restartExecutor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun isDeviceInVoiceCall(ctx: Context): Boolean {
        val mode = audioModeProviderForTest?.invoke()
            ?: runCatching {
                (ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
            }.getOrNull()
            ?: return false
        return AirPlayService.isVoiceCallAudioMode(mode)
    }

    internal fun attachController(ctrl: AirPlayController, startIfEnabled: Boolean = false) {
        val previous = controller
        if (previous !== ctrl) {
            previous?.unregisterListener(airPlayListener)
        }
        controller = ctrl
        ctrl.registerListener(airPlayListener)
        registerMediaCallbacks()
        if (startIfEnabled && desiredDeviceName.isNotEmpty()) {
            ctrl.startAdvertising(desiredDeviceName)
        }
    }

    internal fun clearAirPlayMediaIfActive() {
        val origin = MediaMonitor.classifySource(
            MediaMonitor.currentState.source,
            MediaMonitor.currentState.packageName
        )
        if (origin == MediaMonitor.PlaybackOrigin.AIRPLAY) {
            MediaMonitor.clear()
        }
    }

    internal fun registerMediaCallbacks() {
        MediaMonitor.airPlayActionCallback = { action ->
            val cmd = when (action) {
                "play_pause" -> AirPlayService.CMD_PLAY_PAUSE
                "next" -> AirPlayService.CMD_NEXT
                "prev" -> AirPlayService.CMD_PREV
                else -> action
            }
            controller?.sendCommand(cmd)
        }
        MediaMonitor.airPlayVolumeCallback = { volume01 ->
            val clamped = volume01.coerceIn(0f, 1f)
            currentVolumePercent = (clamped * 100f).toInt().coerceIn(0, 100)
            controller?.setVolume(clamped)
        }
    }

    internal fun unregisterMediaCallbacks() {
        MediaMonitor.airPlayActionCallback = null
        MediaMonitor.airPlayVolumeCallback = null
    }

    internal fun shouldAutoOpenCoverArt(
        wasPlaying: Boolean,
        isPlaying: Boolean,
        alreadyOpenedInSession: Boolean,
        isCallActive: Boolean,
    ): Boolean {
        if (!isPlaying) return false
        if (wasPlaying) return false
        if (alreadyOpenedInSession) return false
        if (isCallActive) return false
        return true
    }

    internal fun maybeLaunchFullScreenCoverArt(ctx: Context? = appCtx): Boolean {
        val targetCtx = ctx ?: return false
        val audioMode = audioModeProviderForTest?.invoke()
        val fgPkg = foregroundPackageProviderForTest?.invoke()
        return IdleReclaimCoordinator.launchFullNowPlaying(
            context = targetCtx,
            source = "AirPlay",
            audioModeOverride = audioMode,
            foregroundPackageOverride = fgPkg,
        )
    }

    internal fun shouldPublishToMediaMonitor(
        airPlayIsPlaying: Boolean,
        sendspinIsActivelyPlaying: Boolean,
        currentMediaOrigin: MediaMonitor.PlaybackOrigin,
    ): Boolean {
        if (airPlayIsPlaying) return true
        if (sendspinIsActivelyPlaying && currentMediaOrigin == MediaMonitor.PlaybackOrigin.SENDSPIN) return false
        return true
    }

    private fun pushStateToMediaMonitor() {
        val currentOrigin = MediaMonitor.classifySource(
            MediaMonitor.currentState.source,
            MediaMonitor.currentState.packageName,
        )
        if (!shouldPublishToMediaMonitor(
                airPlayIsPlaying = isPlaying,
                sendspinIsActivelyPlaying = SendspinManager.isActivelyPlaying,
                currentMediaOrigin = currentOrigin,
            )
        ) {
            return
        }
        val deviceLabel = appCtx?.let { ConfigReceiver.getAirPlayDeviceName(it) }
            ?: desiredDeviceName.ifEmpty { "Portal Go" }
        val effectiveTitle = currentTitle.ifEmpty {
            if (isPlaying || isConnected) "AirPlay Audio" else ""
        }
        val effectiveArtist = currentArtist.ifEmpty {
            if (currentSenderName.isNotEmpty()) currentSenderName else ""
        }
        MediaMonitor.update(
            isPlaying = isPlaying,
            title = effectiveTitle,
            artist = effectiveArtist,
            album = currentAlbum,
            art = currentArtwork,
            source = "AirPlay",
            deviceName = deviceLabel,
            volume = currentVolumePercent,
            positionMs = currentPositionMs,
            durationMs = currentDurationMs,
            subLabel = if (currentSenderName.isNotEmpty()) "AirPlay • $currentSenderName" else "AirPlay",
            canSeek = false,
        )
    }

    private fun resetCachedTrackMetadata() {
        currentTitle = ""
        currentArtist = ""
        currentAlbum = ""
        currentDurationMs = 0L
        currentPositionMs = 0L
        currentVolumePercent = -1
        currentArtwork = null
    }

    internal fun attachContextForTest(ctx: Context?) {
        appCtx = ctx
    }

    internal fun resetForTest() {
        synchronized(restartLock) {
            restartGeneration++
            isRestarting = false
            lastRestartCompletedAtMs = 0L
        }
        clockMsProviderForTest = null
        restartSchedulerForTest = null
        restartTeardownHookForTest = null
        restartStartHookForTest = null
        unregisterMediaCallbacks()
        controller?.unregisterListener(airPlayListener)
        controller = null
        bound = false
        appCtx = null
        desiredDeviceName = ""
        isConnected = false
        isPlaying = false
        autoOpenedForCurrentSession = false
        audioModeProviderForTest = null
        foregroundPackageProviderForTest = null
        currentSenderName = ""
        resetCachedTrackMetadata()
    }
}
