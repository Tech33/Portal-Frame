package com.portalhacks.frame

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Calendar
import java.util.Locale

/**
 * The live slideshow screensaver, hosted in Jetpack Compose.
 *
 * The slideshow's rendering is a deeply imperative, custom-animated View stack —
 * crossfading [android.widget.ImageView]s, a [android.animation.ValueAnimator]
 * Ken Burns engine, a `Canvas` shimmer, an `ImageSpan` weather glyph, distance-based
 * touch gestures — exactly the case Compose's `AndroidView` interop exists for. So we
 * keep the battle-tested [SlideshowController] and bridge it into `setContent`, rather
 * than re-deriving the animation engine in Compose (which would risk regressing the
 * marquee features for no user-facing gain). The album fetch/cache/refresh and
 * night-dimming logic live here in Kotlin.
 *
 * This is the screensaver target ([FrameDreamService] launches it).
 */
sealed interface PortalScreenMode {
    data object Slideshow : PortalScreenMode
    data class NativeClock(val fromNightSchedule: Boolean) : PortalScreenMode
    data object WebViewFlipClock : PortalScreenMode
    data object HaDashboard : PortalScreenMode
}

class SlideshowComposeActivity : ComponentActivity() {

    private lateinit var loader: ImageLoader
    private lateinit var controller: SlideshowController
    private var flipWebView: WebView? = null
    private var nativeClockHost: NativeClockHostView? = null
    internal var currentScreenMode: PortalScreenMode = PortalScreenMode.Slideshow
    internal var showSpeakerPicker by mutableStateOf(false)
    internal var showMusicLibrary by mutableStateOf(false)
    internal var pendingUpdateDialog by mutableStateOf<UpdatePromptState?>(null)
    internal val isCheckingForUpdate = java.util.concurrent.atomic.AtomicBoolean(false)
    internal var pendingGroupMemberIds by mutableStateOf<Set<String>>(emptySet())
    private var speakerOptions by mutableStateOf<List<SpeakerOption>>(emptyList())
    private var speakerPickerIncludeSendspin by mutableStateOf(true)
    private var selectedSonosIp by mutableStateOf<String?>(null)
    private var selectedSonosName by mutableStateOf("")
    private var lastObservedSonosActiveIp: String? = null
    private var isSendspinSelected by mutableStateOf(false)
    private var slideshowContainer: FrameLayout? = null
    private val handler = Handler(Looper.getMainLooper())
    private val musicLibraryIdleRunnable = Runnable { dismissOverlays() }
    private val sonosStateListener: () -> Unit = {
        val currentActiveIp = SonosMonitor.activeSpeakerIp
        if (!isSendspinSelected && currentActiveIp != null && currentActiveIp != lastObservedSonosActiveIp) {
            lastObservedSonosActiveIp = currentActiveIp
            selectedSonosIp = currentActiveIp
            val snap = SonosMonitor.getSpeakersSnapshot()
            val room = snap.firstOrNull { it.ip == currentActiveIp }?.roomName
            if (!room.isNullOrBlank()) {
                selectedSonosName = room
            }
        } else if (currentActiveIp == null) {
            lastObservedSonosActiveIp = null
        }
        if (showSpeakerPicker) {
            speakerOptions = buildSpeakerOptions(speakerPickerIncludeSendspin)
        }
        if (showMusicLibrary) {
            val snap = SonosMonitor.getSpeakersSnapshot()
            val curIp = selectedSonosIp ?: SonosMonitor.activeSpeakerIp
            val room = snap.firstOrNull { it.ip == curIp }?.roomName
            if (!room.isNullOrBlank()) {
                selectedSonosName = room
            }
        }
        if (::controller.isInitialized && controller.isMediaStageOpen() && !isSendspinSelected && SonosMonitor.activeSpeakerIp != null) {
            val mini = SonosMonitor.getSpeakerMiniState(selectedSonosIp ?: SonosMonitor.activeSpeakerIp)
            if (mini != null) {
                controller.syncNowPlayingGroupLabelAndVolume(
                    roomName = mini.roomName,
                    volume = mini.volume,
                )
            }
        }
    }

    private var currentAlbums: List<String> = emptyList()
    private var currentIds: List<String> = ArrayList()
    private var chromecastFallbackActive = false
    private var chromecastFallbackFailed = false
    private var sourceGeneration = 0L
    internal var manualClockOnly = false
    private var lowLightClockOnly = false
    private var scheduledClockOnly = false
    private var noPresenceClockOnly = false
    private var presenceDetector: PresenceDetector? = null
    private var useFlipClock = false
    private val prefs by lazy { getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE) }

    private val sensorManager by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
    private val lightSensor: Sensor? by lazy { sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT) }

    // Low-light "clock only" mode (mirrors the Portal night-mode option). When enabled and the
    // room is dark, drop to a clock-only screen; restore the photos when the light returns.
    private val lightListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val lux = e.values.firstOrNull() ?: return
            when {
                lux <= LOW_LUX -> {
                    if (ConfigReceiver.isNightClockSuppressed(prefs)) {
                        lowLightClockOnly = false
                        return
                    }
                    lowLightClockOnly = true
                    applyClockOnlyMode()
                }
                lux >= HIGH_LUX -> {
                    lowLightClockOnly = false
                    applyClockOnlyMode()
                }
            }
        }
        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
    }

    internal val suppressionAutoReturnDelayMs = 3_000L

    private val autoReturnToSlideshowAfterSuppression = Runnable {
        if (ConfigReceiver.isNightClockSuppressed(this)) {
            manualClockOnly = false
            lowLightClockOnly = false
            noPresenceClockOnly = false
            scheduledClockOnly = false
            applyScreenMode(PortalScreenMode.Slideshow)
        }
    }

    private val scheduleTick = object : Runnable {
        override fun run() {
            updateScheduledClockOnly()
            applyClockOnlyMode()
            handler.postDelayed(this, 60000 - System.currentTimeMillis() % 60000)
        }
    }

    private var haWebView: WebView? = null
    private var haContainer: FrameLayout? = null
    private var activeOverlayUrl: String = ""
    private var activeOverlayTitle: String = "Home Assistant"
    private val haIdleHandler = Handler(Looper.getMainLooper())
    val webOverlayKeepOpenTimer = NowPlayingStageController.KeepOpenTimerState()

    fun canAutoCloseWebOverlay(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (webOverlayKeepOpenTimer.mode == NowPlayingStageController.KeepOpenMode.PIN) return false
        return webOverlayKeepOpenTimer.shouldAutoClose(nowMs) ||
            webOverlayKeepOpenTimer.mode == NowPlayingStageController.KeepOpenMode.AUTO
    }

    private val haIdleRunnable: Runnable = Runnable {
        if (!canAutoCloseWebOverlay()) {
            haIdleHandler.postDelayed(haIdleRunnable, 15_000L)
            return@Runnable
        }
        hideHomeAssistant()
    }

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ConfigReceiver.ACTION_SHOW_DASHBOARD -> showHomeAssistant()
                ConfigReceiver.ACTION_SHOW_MUSIC_ASSISTANT -> showMusicAssistant()
                ConfigReceiver.ACTION_SHOW_SONOS -> showSonosWeb()
                ConfigReceiver.ACTION_SHOW_SLIDESHOW -> {
                    dismissOverlays()
                    hideHomeAssistant()
                }
                ConfigReceiver.ACTION_NEXT_PHOTO -> {
                    if (!isClockModeActive()) controller.next()
                }
                ConfigReceiver.ACTION_PREV_PHOTO -> {
                    if (!isClockModeActive()) controller.prev()
                }
                ConfigReceiver.ACTION_SET_MESSAGE -> {
                    val msg = intent?.getStringExtra("message")
                        ?: prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "") ?: ""
                    val fromPoller = intent?.getBooleanExtra("from_poller", false) ?: false
                    handleIncomingBroadcastMessage(msg, fromPoller)
                }
                ConfigReceiver.ACTION_REFRESH_ALBUMS -> {
                    if (Albums.enabled(prefs).isEmpty()) {
                        syncActivePhotoSource(forceReapply = true)
                    } else {
                        currentAlbums = Albums.enabled(prefs)
                        rebuildFromCaches(showHint = false, forceReapply = true)
                        fetchAllAndApply(showHint = false)
                    }
                    controller.showTemporaryBanner("🖼️ Albums synced ✓")
                }
                ConfigReceiver.ACTION_PAUSE_TOGGLE -> {
                    controller.togglePause()
                }
                ConfigReceiver.ACTION_SNOOZE_CURRENT -> {
                    val snoozedId = controller.hideCurrentPhoto()
                    if (snoozedId != null) {
                        PortalLogBuffer.append("Snoozed photo via Remote Overview: $snoozedId")
                    }
                }
                ConfigReceiver.ACTION_SET_BRIGHTNESS -> {
                    val pct = intent?.getIntExtra("value", -1) ?: -1
                    if (pct in 0..100) {
                        lastConfiguredBrightnessPct = if (pct > 0) pct else null
                        applyScopedWindowBrightness(isNightClockMode = isClockModeActive())
                        PortalLogBuffer.append("Brightness set via Remote Overview: $pct%")
                    }
                }
                ConfigReceiver.ACTION_ENABLE_ALL_ALBUMS -> handleEnableAllAlbums()
                ConfigReceiver.ACTION_CLEAR_MESSAGE -> handleClearBroadcastMessage()
                ConfigReceiver.ACTION_SLEEP -> sleepScreen(lockHardware = true)
                Intent.ACTION_SCREEN_OFF -> sleepScreen(lockHardware = false)
                ConfigReceiver.ACTION_WAKE,
                Intent.ACTION_SCREEN_ON -> wakeScreen()
                ConfigReceiver.ACTION_SET_SHOWCASE -> {
                    val mode = intent?.getStringExtra("mode")
                    val loc = intent?.getStringExtra("location")
                    applyShowcase(mode, loc)
                }
                ConfigReceiver.ACTION_SET_TRANSITION -> {
                    val mode = intent?.getStringExtra(ConfigReceiver.KEY_TRANSITION)
                        ?: intent?.getStringExtra("transition")
                        ?: prefs.getString(ConfigReceiver.KEY_TRANSITION, ConfigReceiver.DEFAULT_TRANSITION)
                    controller.updateTransitionMode(mode, triggerImmediate = true)
                }
                ConfigReceiver.ACTION_SET_PRESENCE -> {
                    val present = intent?.getBooleanExtra("present", true) ?: true
                    presenceDetector?.setPresenceState(present)
                }
                ConfigReceiver.ACTION_MEDIA_PLAY_PAUSE -> MediaMonitor.playPause()
                ConfigReceiver.ACTION_MEDIA_NEXT -> MediaMonitor.next()
                ConfigReceiver.ACTION_MEDIA_PREV -> MediaMonitor.prev()
                ConfigReceiver.ACTION_RELOAD_SETTINGS -> {
                    controller.reloadSettings()
                    syncActivePhotoSource(forceReapply = false)
                    nativeClockHost?.updateDisableNightState()
                    nativeClockHost?.refreshNightAppearance()
                    updateScheduledClockOnly()
                    applyClockOnlyMode()
                }
            }
        }
    }

    private val clockMediaListener = object : MediaMonitor.Listener {
        override fun onMediaStateChanged(state: MediaMonitor.State) {
            nativeClockHost?.updateMedia(state)
        }
    }

    private fun isClockModeActive(): Boolean =
        (currentScreenMode is PortalScreenMode.NativeClock) ||
            (currentScreenMode is PortalScreenMode.WebViewFlipClock) ||
            manualClockOnly ||
            lowLightClockOnly ||
            scheduledClockOnly ||
            noPresenceClockOnly

    internal fun handleIncomingBroadcastMessage(msg: String, fromPoller: Boolean = false) {
        val trimmed = msg.trim()
        if (trimmed.isEmpty()) return

        // 0. Remote Update Command: #update, #ota, or #update:<targetId>
        if (trimmed.equals("#update", ignoreCase = true) || trimmed.equals("#ota", ignoreCase = true) ||
            trimmed.startsWith("#update:", ignoreCase = true) || trimmed.startsWith("#ota:", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 2) parts[1].trim() else "all"
            if (CloudRelayPoller.matchesDevice(this, targetId)) {
                controller.showTemporaryBanner("⬇️ Checking and downloading update in background...")
                if (!fromPoller) {
                    AutoUpdateWorker.triggerNow(this) { status ->
                        controller.showTemporaryBanner(status)
                    }
                }
            }
            return
        }

        // 0.1 Remote Album Refresh Command: #refresh or #sync
        if (trimmed.equals("#refresh", ignoreCase = true) || trimmed.equals("#sync", ignoreCase = true) ||
            trimmed.startsWith("#refresh:", ignoreCase = true) || trimmed.startsWith("#sync:", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 2) parts[1].trim() else "all"
            if (CloudRelayPoller.matchesDevice(this, targetId)) {
                controller.showTemporaryBanner("🔄 Syncing latest album photos…")
                fetchAllAndApply(showHint = false, forceReapply = true)
            }
            return
        }

        // 0.15 Remote Multi-Portal Photo Sync Toggle: #syncphotos:on / #syncphotos:off
        if (trimmed.startsWith("#syncphotos", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val enable = parts.getOrNull(1)?.trim()?.lowercase(Locale.US)?.let {
                it == "on" || it == "true" || it == "1"
            } ?: true
            prefs.edit().putBoolean(ConfigReceiver.KEY_SYNC_PORTALS, enable).apply()
            controller.reloadSettings()
            controller.showTemporaryBanner(if (enable) "🔄 Synced slideshow enabled across Portals" else "Synced slideshow turned off")
            return
        }

        // 0.2 Remote Companion App Install Command: #install:spotify, #install:sonos[:targetId], #install:apk:targetId|url
        CloudRelayPoller.parseCompanionInstallCommand(trimmed)?.let { req ->
            if (CloudRelayPoller.matchesDevice(this, req.targetId)) {
                val label = when (req.appSlug) {
                    "spotify" -> "Spotify"
                    "sonos" -> "Sonos"
                    else -> "App"
                }
                controller.showTemporaryBanner("⬇️ Downloading & installing $label in background…")
                if (!fromPoller) {
                    when (req.appSlug) {
                        "spotify" -> CompanionAppInstaller.installSpotify(this, req.customUrl) { status ->
                            controller.showTemporaryBanner(status)
                        }
                        "sonos" -> CompanionAppInstaller.installSonos(this, req.customUrl) { status ->
                            controller.showTemporaryBanner(status)
                        }
                        else -> req.customUrl?.let { url ->
                            CompanionAppInstaller.installFromUrl(this, url) { status ->
                                controller.showTemporaryBanner(status)
                            }
                        }
                    }
                }
            }
            return
        }

        // 0.3 Remote Sendspin Reconnect Command: #reconnect:sendspin or #sendspin
        if (trimmed.contains("#reconnect:sendspin", ignoreCase = true) ||
            trimmed.equals("#sendspin", ignoreCase = true) ||
            trimmed.startsWith("#sendspin:", ignoreCase = true)
        ) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 3) parts[2].trim()
            else if (parts.size == 2 && !parts[1].equals("sendspin", true)) parts[1].trim()
            else "all"
            if (CloudRelayPoller.matchesDevice(this, targetId)) {
                controller.showTemporaryBanner("🔊 Reconnecting Sendspin (Music Assistant)…")
                if (!fromPoller) {
                    SendspinManager.restart(this)
                }
            }
            return
        }

        // 0.5 Remote Channel Switch Command: #channel:<name>, #setchannel:<name>, or #family:<name>
        val channelMatch = Regex("""#(?:channel|setchannel|family):([A-Za-z0-9_.-]+)""", RegexOption.IGNORE_CASE).find(trimmed)
        if (channelMatch != null) {
            val rawName = channelMatch.groupValues[1].trim()
            val clean = rawName.lowercase(Locale.US).replace(" ", "_")
            val finalChannel = if (clean.isEmpty()) ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL else clean
            if (!fromPoller) {
                prefs.edit().putString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, finalChannel).apply()
            }
            controller.showTemporaryBanner("👨‍👩‍👧‍👦 Family Network updated: $finalChannel")
            return
        }

        // 0.8 Remote Rename Command: #rename:<id>:<name> or #setname:<id>:<name> or #rename:<name>
        val renameMatch = Regex("""#(?:rename|setname):([A-Za-z0-9_.-]+):([^\n\r]+)""", RegexOption.IGNORE_CASE).find(trimmed)
            ?: Regex("""#(?:rename|setname):([^\n\r:]+)""", RegexOption.IGNORE_CASE).find(trimmed)
        if (renameMatch != null) {
            val hasTarget = renameMatch.groupValues.size > 2
            val targetId = if (hasTarget) renameMatch.groupValues[1].trim() else "all"
            val newName = if (hasTarget) renameMatch.groupValues[2].trim() else renameMatch.groupValues[1].trim()
            if (CloudRelayPoller.matchesDevice(this, targetId) && newName.isNotEmpty()) {
                if (!fromPoller) {
                    prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_NICKNAME, newName).apply()
                    sendBroadcast(Intent(ConfigReceiver.ACTION_SET_NICKNAME).putExtra("nickname", newName))
                }
                controller.showTemporaryBanner("✏️ Portal renamed to: $newName")
            }
            return
        }

        // 0.9 Remote Enable All Albums: #enableallalbums, #enableall, #enablealbums
        if (trimmed.equals("#enableallalbums", ignoreCase = true) ||
            trimmed.equals("#enableall", ignoreCase = true) ||
            trimmed.equals("#enablealbums", ignoreCase = true) ||
            trimmed.contains("#enableallalbums") ||
            trimmed.contains("#enableall")) {
            handleEnableAllAlbums()
            return
        }

        var displayMsg = trimmed

        // 1. Album Sync: #setalbum:<url>, #replacealbum:<url>, #addalbum:<url>, #album:<url>, or raw Google/iCloud Photos URL
        val albumUrlRegex = Regex("""https?://(?:photos\.app\.goo\.gl/[^\s,"';|]+|photos\.google\.com/[^\s,"';|]+|share\.icloud\.com/photos/[^\s,"';|]+)""")
        val setAlbumMatch = Regex("""#(?:setalbum|replacealbum|setalbums):([^\r\n]+)""", RegexOption.IGNORE_CASE).find(trimmed)
        val addAlbumMatch = Regex("""#(?:addalbum|addalbums|album):([^\r\n]+)""", RegexOption.IGNORE_CASE).find(trimmed)
        val rawUrlMatch = albumUrlRegex.find(trimmed)

        if (setAlbumMatch != null || addAlbumMatch != null || (rawUrlMatch != null && !trimmed.contains("#showcase:"))) {
            val replace = setAlbumMatch != null || currentAlbums.isEmpty()
            val targetText = setAlbumMatch?.groupValues?.get(1)
                ?: addAlbumMatch?.groupValues?.get(1)
                ?: if (!trimmed.contains("#showcase:")) trimmed else ""

            val extractedUrls = albumUrlRegex.findAll(targetText).map { it.value.trim() }.distinct().toList()

            if (extractedUrls.isNotEmpty()) {
                if (!fromPoller) {
                    if (replace) {
                        Albums.setExclusive(prefs, extractedUrls)
                    } else {
                        for (u in extractedUrls) {
                            Albums.add(prefs, u)
                            Albums.setEnabled(prefs, u, true)
                        }
                    }
                }
                currentAlbums = Albums.enabled(prefs)
                val countMsg = if (extractedUrls.size > 1) "${extractedUrls.size} family albums" else "family album"
                controller.showTemporaryBanner("🖼️ Syncing $countMsg...")
                val anyMissingCache = currentAlbums.any { AlbumCache.read(prefs, it).isNullOrEmpty() }
                if (!fromPoller || anyMissingCache) {
                    controller.setStatusHint("Loading new album photos…")
                    fetchAllAndApply(showHint = true, forceReapply = true)
                } else {
                    rebuildFromCaches(showHint = false, forceReapply = true)
                }

                // If broadcast also included a note message, apply the note instead of dropping it
                var remainingText = trimmed
                if (setAlbumMatch != null) remainingText = remainingText.replace(setAlbumMatch.value, "")
                if (addAlbumMatch != null) remainingText = remainingText.replace(addAlbumMatch.value, "")
                for (u in extractedUrls) remainingText = remainingText.replace(u, "")
                remainingText = remainingText.replace("#setalbum:", "").replace("#addalbum:", "").trim()

                if (remainingText.isNotEmpty()) {
                    displayMsg = remainingText
                } else {
                    return
                }
            }
        }

        if (CloudRelayPoller.isControlCommandMessage(trimmed)) {
            Log.d(TAG, "Ignoring non-display control command in handleIncomingBroadcastMessage: '$trimmed'")
            return
        }

        // 2. Parse announcement note + #showcase / #date / location tags via shared parser
        val parsed = ShowcaseCommandParser.parse(displayMsg)
        displayMsg = parsed.displayMessage
        val targetMode = parsed.mode
        val targetLoc = parsed.location

        if (!fromPoller) {
            if (displayMsg.isNotBlank()) {
                prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, displayMsg).apply()
            } else {
                prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
            }
        }
        controller.checkCustomMessage()

        if (targetMode != null) {
            Log.i(TAG, "Applying showcase from broadcast: mode=$targetMode, location=$targetLoc")
            applyShowcase(mode = targetMode, location = targetLoc)
        }

        // Immediately trigger a background refresh of albums so newly uploaded photos land without waiting
        fetchAllAndApply(showHint = false, forceReapply = true)
    }

    private fun handleClearBroadcastMessage() {
        prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
        controller.checkCustomMessage()
    }

    private fun handleEnableAllAlbums() {
        Log.i(TAG, "Re-enabling all configured family albums")
        Albums.enableAll(prefs)
        val count = Albums.enabled(prefs).size
        val countMsg = if (count == 1) "1 family album enabled" else "$count family albums enabled"
        controller.showTemporaryBanner("🖼️ Enabled all $countMsg ✓")
        syncActivePhotoSource(forceReapply = true)
    }

    private var isScreenAsleep = false
    private var sleepCover: SleepCover? = null
    private var lastConfiguredBrightnessPct: Int? = null

    private fun sleepScreen(lockHardware: Boolean = false) {
        dismissOverlays()
        window.clearFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        if (isScreenAsleep) return
        isScreenAsleep = true
        ScreenControl.markAsleep(explicit = lockHardware)
        sleepCover?.show()
        controller.stop()
        controller.blank()
        if (lockHardware) {
            ScreenControl.sleep(this)
        }
    }

    private fun wakeScreen() {
        isScreenAsleep = false
        ScreenControl.markAwake()
        sleepCover?.hide()
        updateScheduledClockOnly()
        val audioMode = try {
            (getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.mode
                ?: android.media.AudioManager.MODE_NORMAL
        } catch (_: Exception) {
            android.media.AudioManager.MODE_NORMAL
        }
        if (!IdleReclaimCoordinator.isCallActive(audioMode, null)) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
                val km = getSystemService(android.app.KeyguardManager::class.java)
                km?.requestDismissKeyguard(this, null)
            }
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        val lp = window.attributes
        lp.screenBrightness = ScreenControl.resolveWindowBrightness(lastConfiguredBrightnessPct)
        window.attributes = lp
        if (!isClockModeActive()) {
            if (!controller.running) {
                controller.start()
            } else if (!controller.isOverlayPauseActive()) {
                controller.next()
            }
            surfacePendingUpdateIfAny()
        } else {
            controller.stop()
            applyClockOnlyMode()
        }
        sleepCover?.hide()
    }

    internal fun surfacePendingUpdateIfAny(nowMs: Long = System.currentTimeMillis()) {
        val pending = AutoUpdateWorker.loadPendingUpdate(this) ?: return
        val curName = UpdateChecker.currentVersionName(this)
        if (pending.version.isBlank() || pending.version == curName) {
            AutoUpdateWorker.clearPendingUpdate(this)
            pendingUpdateDialog = null
            return
        }
        val shouldShow = AutoUpdateWorker.shouldShowUpdatePopup(
            isInteractive = ScreenControl.isInteractive(this),
            isNightClockActive = isClockModeActive(),
            isSnoozed = AutoUpdateWorker.isUpdateSnoozed(this, pending.version, nowMs),
            isNewerVersion = true,
        )
        if (shouldShow) {
            pendingUpdateDialog = UpdatePromptState(
                versionName = pending.version,
                currentVersionName = curName,
                releaseNotes = pending.notes,
            )
        }
    }

    internal fun maybeAutoCheckForUpdates(nowMs: Long = System.currentTimeMillis()) {
        val p = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (!p.getBoolean(ConfigReceiver.KEY_UPDATE_AUTO_CHECK, ConfigReceiver.DEFAULT_UPDATE_AUTO_CHECK)) {
            return
        }
        val last = p.getLong(ConfigReceiver.KEY_LAST_UPDATE_CHECK_MS, 0L)
        if (nowMs - last < AutoUpdateWorker.UPDATE_CHECK_INTERVAL_MS) {
            return
        }
        if (!isCheckingForUpdate.compareAndSet(false, true)) {
            return
        }
        loader.executor().execute {
            try {
                val manifest = UpdateChecker.fetchManifest()
                p.edit().putLong(ConfigReceiver.KEY_LAST_UPDATE_CHECK_MS, System.currentTimeMillis()).apply()
                if (manifest != null && UpdateChecker.isUpdateAvailable(this, manifest)) {
                    AutoUpdateWorker.persistPendingUpdate(
                        context = this,
                        version = manifest.versionName,
                        url = manifest.apkUrl,
                        notes = manifest.releaseNotes.orEmpty(),
                    )
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            surfacePendingUpdateIfAny()
                        }
                    }
                }
            } finally {
                isCheckingForUpdate.set(false)
            }
        }
    }

    private fun applyShowcase(mode: String?, location: String?) {
        val p = prefs
        val editor = p.edit()
        if (!mode.isNullOrEmpty()) editor.putString(ConfigReceiver.KEY_SHOWCASE_MODE, mode)
        if (location != null) editor.putString(ConfigReceiver.KEY_SHOWCASE_LOCATION, location)
        editor.apply()
        val albums = if (currentAlbums.isNotEmpty()) currentAlbums else Albums.enabled(p)
        val effectiveMode = mode ?: p.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ConfigReceiver.DEFAULT_SHOWCASE_MODE)
        controller.setShowcaseOrder(effectiveMode, applyNow = false)
        val updated = mergedSlides(p, albums)
        if (updated.isNotEmpty()) {
            currentIds = idsOf(updated)
            controller.setItems(updated)
            val effectiveLoc = location ?: p.getString(ConfigReceiver.KEY_SHOWCASE_LOCATION, ConfigReceiver.DEFAULT_SHOWCASE_LOCATION) ?: ""
            val hasCustomMsg = !p.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "").isNullOrBlank()
            if (!hasCustomMsg) {
                val msg = when {
                    effectiveMode == "date_range" || DateRangeParser.parse(effectiveLoc) != null -> {
                        val parsed = DateRangeParser.parse(effectiveLoc)
                        val label = parsed?.label ?: effectiveLoc
                        "🗓️ $label Showcase (${updated.size} photos)"
                    }
                    effectiveMode == "location" -> "📍 $effectiveLoc Showcase (${updated.size} photos)"
                    effectiveMode == "date_descending" -> "📍 Recent Photos Showcase (${updated.size} photos)"
                    effectiveMode == "recently_added" -> "🆕 Recently Added Showcase (${updated.size} photos)"
                    effectiveMode == "fresh_mix" -> "✨ Fresh Mix (${updated.size} photos)"
                    effectiveMode == "recent_trip" -> "📍 Recent Visit Showcase (${updated.size} photos)"
                    effectiveMode == "last_7_days" -> "📍 Last 7 Days Showcase (${updated.size} photos)"
                    effectiveMode == "last_30_days" -> "📍 Last 30 Days Showcase (${updated.size} photos)"
                    else -> "Showing All Photos (${updated.size} photos)"
                }
                controller.showTemporaryBanner(msg)
            }
        } else {
            // Revert showcase mode so subsequent cycles don't remain filtered out
            controller.setShowcaseOrder("all", applyNow = false)
            editor.putString(ConfigReceiver.KEY_SHOWCASE_MODE, "all")
                .putString(ConfigReceiver.KEY_SHOWCASE_LOCATION, "")
                .apply()
            val fallback = mergedSlides(p, albums)
            if (fallback.isNotEmpty()) {
                currentIds = idsOf(fallback)
                controller.setItems(fallback)
            }
            val effectiveLoc = location ?: p.getString(ConfigReceiver.KEY_SHOWCASE_LOCATION, "") ?: ""
            controller.showTemporaryBanner("⚠️ No photos found for '$effectiveLoc' in album")
        }
    }

    private var pendingOpenFullNowPlaying: Boolean = false

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (IdleReclaimCoordinator.isCallActive(currentAudioMode(), currentForegroundPackage())) {
            yieldForActiveCall()
            return
        }
        if (intent.getStringExtra("action") == "wake" || intent.action == ConfigReceiver.ACTION_WAKE) {
            wakeScreen()
        }
        if (intent.getBooleanExtra(ConfigReceiver.EXTRA_OPEN_FULL_NOW_PLAYING, false)) {
            pendingOpenFullNowPlaying = true
            if (::controller.isInitialized) {
                pendingOpenFullNowPlaying = false
                controller.openNowPlayingStage(SlideshowController.MediaStageMode.FULL, animate = true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(ConfigReceiver.EXTRA_OPEN_FULL_NOW_PLAYING, false) == true) {
            pendingOpenFullNowPlaying = true
        }
        AlbumCache.setContext(this)
        AutoUpdateWorker.reportSuccessIfUpgraded(this)
        AutoUpdateWorker.postHeartbeat(this)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(android.app.KeyguardManager::class.java)
            km?.requestDismissKeyguard(this, null)
        }
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        )
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        sleepCover = SleepCover(this)

        // Ensure Protected Mode accessibility and media notification listener are enabled
        ScreenControl.enableAccessibility(this)
        ScreenControl.enableNotificationListener(this)
        SonosMonitor.start(this)
        SendspinManager.startIfEnabled(this)

        loader = ImageLoader(this)
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. Build the slideshow's View hierarchy.
        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        slideshowContainer = container
        controller = SlideshowController(this, container, loader).apply {
            setOnDismiss {
                exitToHome()
            }
            setOnSettings {
                startActivity(Intent(this@SlideshowComposeActivity, SettingsActivity::class.java))
            }
            setOnOpenHomeAssistant {
                showHomeAssistant()
            }
            onLaunchMusicAssistant = {
                showMusicAssistant()
            }
            onLaunchSonos = {
                showSonosWeb()
            }
            onOpenSpeakerPicker = {
                openSpeakerPickerOverlay(includeSendspin = !controller.isSonosActiveContext())
            }
            onOpenMusicLibrary = {
                openMusicLibraryOverlay()
            }
            onDismissOverlaysRequested = {
                dismissOverlays()
            }
            onRequestManualClockOnly = {
                enterManualClockOnlyFromPrivacy()
            }
            onWeatherUpdated = { weather ->
                nativeClockHost?.updateWeather(weather)
            }
        }
        SonosMonitor.addStateListener(sonosStateListener)
        MediaMonitor.addListener(clockMediaListener)
        root.addView(slideshowContainer)

        val clockHost = NativeClockHostView(this).apply {
            onExitClicked = { fromNightSchedule ->
                handler.removeCallbacks(autoReturnToSlideshowAfterSuppression)
                manualClockOnly = false
                lowLightClockOnly = false
                noPresenceClockOnly = false
                if (fromNightSchedule) {
                    val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
                    val start = prefs.getInt(
                        ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN,
                        ConfigReceiver.DEFAULT_NIGHT_CLOCK_START_MIN,
                    )
                    val end = prefs.getInt(
                        ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN,
                        ConfigReceiver.DEFAULT_NIGHT_CLOCK_END_MIN,
                    )
                    NightClockDismissal.dismissForCurrentWindow(prefs, Calendar.getInstance(), start, end)
                    scheduledClockOnly = false
                }
                applyScreenMode(PortalScreenMode.Slideshow)
            }
            onDisableNightClicked = {
                disableNightClockFromOverlay()
            }
        }
        nativeClockHost = clockHost
        root.addView(clockHost)

        // 2. Build the WebView for the Immortal Flip clock style (hidden by default)
        val webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                displayZoomControls = false
                builtInZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    return false
                }
            }
            loadUrl("file:///android_asset/immortal_clock/index.html")
            visibility = View.GONE
        }
        flipWebView = webView
        root.addView(webView)

        // 3. Build Embedded Home Assistant Dashboard Container & WebView
        buildHomeAssistantView(root)

        // Register Command Receiver
        val cmdFilter = IntentFilter().apply {
            addAction(ConfigReceiver.ACTION_SHOW_DASHBOARD)
            addAction(ConfigReceiver.ACTION_SHOW_MUSIC_ASSISTANT)
            addAction(ConfigReceiver.ACTION_SHOW_SONOS)
            addAction(ConfigReceiver.ACTION_SHOW_SLIDESHOW)
            addAction(ConfigReceiver.ACTION_NEXT_PHOTO)
            addAction(ConfigReceiver.ACTION_PREV_PHOTO)
            addAction(ConfigReceiver.ACTION_SET_MESSAGE)
            addAction(ConfigReceiver.ACTION_CLEAR_MESSAGE)
            addAction(ConfigReceiver.ACTION_WAKE)
            addAction(ConfigReceiver.ACTION_SLEEP)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(ConfigReceiver.ACTION_SET_SHOWCASE)
            addAction(ConfigReceiver.ACTION_SET_TRANSITION)
            addAction(ConfigReceiver.ACTION_SET_PRESENCE)
            addAction(ConfigReceiver.ACTION_MEDIA_PLAY_PAUSE)
            addAction(ConfigReceiver.ACTION_MEDIA_NEXT)
            addAction(ConfigReceiver.ACTION_MEDIA_PREV)
            addAction(ConfigReceiver.ACTION_ENABLE_ALL_ALBUMS)
            addAction(ConfigReceiver.ACTION_RELOAD_SETTINGS)
            addAction(ConfigReceiver.ACTION_REFRESH_ALBUMS)
            addAction(ConfigReceiver.ACTION_PAUSE_TOGGLE)
            addAction(ConfigReceiver.ACTION_SNOOZE_CURRENT)
            addAction(ConfigReceiver.ACTION_SET_BRIGHTNESS)
        }
        registerReceiver(commandReceiver, cmdFilter)

        // Start MQTT if enabled
        MqttManager.startIfEnabled(this)

        // Ensure persistent 24/7 background guard service is active
        ScreensaverGuardService.startIfEnabled(this)

        // Start Presence Detector (Aloha CV heartbeats)
        presenceDetector = PresenceDetector(this) { isPresent ->
            val wasClockOnly = noPresenceClockOnly
            noPresenceClockOnly = !isPresent && !ConfigReceiver.isNightClockSuppressed(prefs)
            if (wasClockOnly != noPresenceClockOnly) {
                applyClockOnlyMode()
            }
        }.also { it.start() }

        // GestureDetector to dismiss/exit screensaver or open settings from the WebView flip clock
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                exitToHome()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                startActivity(Intent(this@SlideshowComposeActivity, SettingsActivity::class.java))
            }
        })

        webView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            true
        }

        setContent {
            Box(modifier = Modifier.fillMaxSize()) {
                AndroidView(factory = { root }, modifier = Modifier.fillMaxSize())
                if (showMusicLibrary) {
                    val isMaConfigured = remember {
                        getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
                            .getString(ConfigReceiver.KEY_MA_URL, "")
                            ?.trim()
                            ?.startsWith("http", ignoreCase = true) == true
                    }
                    DisposableEffect(Unit) {
                        if (::controller.isInitialized) {
                            controller.setMusicLibraryOverlayVisible(true)
                        }
                        resetMusicLibraryIdleTimer()
                        onDispose {
                            musicLibraryIdlePaused = false
                            handler.removeCallbacks(musicLibraryIdleRunnable)
                            if (::controller.isInitialized) {
                                controller.setMusicLibraryOverlayVisible(false)
                            }
                        }
                    }
                    SonosMusicLibraryOverlay(
                        selectedSpeakerIp = selectedSonosIp ?: SonosMonitor.activeSpeakerIp,
                        selectedSpeakerName = selectedSonosName.ifBlank {
                            SonosMonitor.getSpeakersSnapshot().firstOrNull {
                                it.ip == (selectedSonosIp ?: SonosMonitor.activeSpeakerIp)
                            }?.roomName ?: SonosMonitor.getSpeakersSnapshot().firstOrNull()?.roomName.orEmpty()
                        },
                        isMusicAssistantConfigured = isMaConfigured,
                        isSpeakerPickerOpen = showSpeakerPicker,
                        onOpenSpeakerPicker = { openSpeakerPickerOverlay(includeSendspin = false) },
                        onOpenNowPlaying = {
                            dismissOverlays()
                            val ip = selectedSonosIp ?: SonosMonitor.activeSpeakerIp
                            val mini = SonosMonitor.getSpeakerMiniState(ip)
                            controller.openFullScreenNowPlaying(
                                isSendspin = false,
                                roomName = mini?.roomName ?: selectedSonosName,
                                volume = mini?.volume,
                            )
                        },
                        onUserInteraction = { resetMusicLibraryIdleTimer() },
                        onPauseStateChanged = { paused ->
                            musicLibraryIdlePaused = paused
                            if (paused) {
                                handler.removeCallbacks(musicLibraryIdleRunnable)
                            } else if (showMusicLibrary) {
                                resetMusicLibraryIdleTimer()
                            }
                        },
                        onClose = {
                            musicLibraryIdlePaused = false
                            handler.removeCallbacks(musicLibraryIdleRunnable)
                            showMusicLibrary = false
                        },
                    )
                }
                if (showSpeakerPicker) {
                    SpeakerPickerOverlay(
                        speakers = speakerOptions,
                        pendingGroupMemberIds = pendingGroupMemberIds,
                        onSelectSpeaker = { option ->
                            handleSpeakerSelected(option)
                        },
                        onToggleGroupMember = { member, join ->
                            handleToggleGroupMember(member, join)
                        },
                        onVolumeChange = { speaker, pct ->
                            handleSpeakerVolumeChange(speaker, pct)
                        },
                        onDismiss = { showSpeakerPicker = false },
                    )
                }
                pendingUpdateDialog?.let { updateState ->
                    if (!isClockModeActive()) {
                        UpdateAvailableDialog(
                            state = updateState,
                            onUpdateNow = {
                                pendingUpdateDialog = null
                                AutoUpdateWorker.clearSnooze(this@SlideshowComposeActivity)
                                AutoUpdateWorker.clearPendingUpdate(this@SlideshowComposeActivity)
                                controller.showTemporaryBanner("⬇️ Downloading update v${updateState.versionName}…")
                                AutoUpdateWorker.triggerNow(this@SlideshowComposeActivity) { status ->
                                    controller.showTemporaryBanner(status)
                                }
                            },
                            onLater = {
                                AutoUpdateWorker.snoozeUpdate(this@SlideshowComposeActivity, updateState.versionName)
                                pendingUpdateDialog = null
                            },
                        )
                    }
                }
            }
        }
    }

    internal var musicLibraryIdlePaused: Boolean = false

    internal fun dismissOverlays() {
        musicLibraryIdlePaused = false
        handler.removeCallbacks(musicLibraryIdleRunnable)
        showSpeakerPicker = false
        showMusicLibrary = false
        pendingUpdateDialog = null
        pendingGroupMemberIds = emptySet()
    }

    internal fun resetMusicLibraryIdleTimer() {
        handler.removeCallbacks(musicLibraryIdleRunnable)
        if (showMusicLibrary && !musicLibraryIdlePaused && !showSpeakerPicker) {
            handler.postDelayed(musicLibraryIdleRunnable, MusicLibraryLogic.IDLE_TIMEOUT_MS)
        }
        if (::controller.isInitialized) {
            controller.notifyOverlayInteraction()
        }
    }

    private fun isSonosPlaybackContext(): Boolean {
        if (showMusicLibrary) return true
        if (::controller.isInitialized && controller.isSonosActiveContext()) return true
        val origin = MediaMonitor.classifySource(MediaMonitor.currentState.source, MediaMonitor.currentState.packageName)
        return origin == MediaMonitor.PlaybackOrigin.SONOS
    }

    internal fun openSpeakerPickerOverlay(includeSendspin: Boolean = true) {
        val effectiveIncludeSendspin = includeSendspin && !isSonosPlaybackContext()
        speakerPickerIncludeSendspin = effectiveIncludeSendspin
        speakerOptions = buildSpeakerOptions(effectiveIncludeSendspin)
        showSpeakerPicker = true
        SonosMonitor.refreshSpeakersAndVolumes {
            if (showSpeakerPicker) {
                speakerOptions = buildSpeakerOptions(speakerPickerIncludeSendspin)
            }
        }
    }

    internal fun handleToggleGroupMember(member: SpeakerOption, join: Boolean) {
        val memberIp = member.ip ?: return
        val memberKey = member.uuid.ifEmpty { member.id }
        if (memberKey in pendingGroupMemberIds) return
        val activeOpt = speakerOptions.firstOrNull { it.isActive && !it.isSendspin } ?: return
        val coordUuid = activeOpt.coordinatorUuid.ifEmpty { activeOpt.uuid }
        if (coordUuid.isEmpty()) return
        val groupMembers = speakerOptions.filter { !it.isSendspin && it.isJoinedToActive }
        val isCoordinatorMember = (member.uuid.isNotEmpty() && member.uuid == coordUuid) ||
            (member.ip == activeOpt.ip && activeOpt.uuid == coordUuid)
        if (!join && isCoordinatorMember && groupMembers.size <= 1) {
            return
        }
        pendingGroupMemberIds = pendingGroupMemberIds + memberKey
        val onComplete: (Boolean) -> Unit = { ok ->
            pendingGroupMemberIds = pendingGroupMemberIds - memberKey
            if (!ok) {
                android.widget.Toast.makeText(this, "Could not update Sonos group", android.widget.Toast.LENGTH_SHORT).show()
            }
            val updatedActiveIp = SonosMonitor.activeSpeakerIp
            if (!isSendspinSelected && updatedActiveIp != null) {
                selectedSonosIp = updatedActiveIp
                lastObservedSonosActiveIp = updatedActiveIp
                val room = SonosMonitor.getSpeakersSnapshot().firstOrNull { it.ip == updatedActiveIp }?.roomName
                if (!room.isNullOrBlank()) selectedSonosName = room
            }
            if (showSpeakerPicker) {
                speakerOptions = buildSpeakerOptions(speakerPickerIncludeSendspin)
            }
        }
        if (join) {
            SonosMonitor.joinSpeakerToGroup(memberIp, coordUuid, onComplete)
        } else if (isCoordinatorMember) {
            SonosMonitor.ungroupCoordinator(memberIp, onComplete)
            val newIp = SonosMonitor.activeSpeakerIp
            if (newIp != null) {
                selectedSonosIp = newIp
                lastObservedSonosActiveIp = newIp
                val room = SonosMonitor.getSpeakersSnapshot().firstOrNull { it.ip == newIp }?.roomName
                if (!room.isNullOrBlank()) selectedSonosName = room
            }
        } else {
            SonosMonitor.ungroupSpeaker(memberIp, onComplete)
        }
        if (showSpeakerPicker) {
            speakerOptions = buildSpeakerOptions(speakerPickerIncludeSendspin)
        }
    }

    internal fun handleSpeakerVolumeChange(speaker: SpeakerOption, volumePct: Int) {
        if (speaker.isSendspin) {
            MediaMonitor.setVolume(volumePct, this)
            controller.refreshNowPlayingStageForSelectedSpeaker(
                isSendspin = true,
                roomName = "Sendspin",
                volume = volumePct,
            )
            return
        }
        val ip = speaker.ip ?: return
        SonosMonitor.setGroupVolume(ip, volumePct) {
            if (showSpeakerPicker) {
                speakerOptions = buildSpeakerOptions(speakerPickerIncludeSendspin)
            }
        }
        controller.refreshNowPlayingStageForSelectedSpeaker(
            isSendspin = false,
            roomName = speaker.name,
            volume = volumePct,
        )
    }

    internal fun openMusicLibraryOverlay() {
        val snap = SonosMonitor.getSpeakersSnapshot()
        val currentIp = selectedSonosIp ?: SonosMonitor.activeSpeakerIp ?: snap.firstOrNull()?.ip
        if (currentIp != null) {
            selectedSonosIp = currentIp
            selectedSonosName = snap.firstOrNull { it.ip == currentIp }?.roomName ?: selectedSonosName
        }
        showMusicLibrary = true
        resetMusicLibraryIdleTimer()
    }

    internal fun handleSpeakerSelected(option: SpeakerOption) {
        if (option.isSendspin) {
            isSendspinSelected = true
            SonosMonitor.clearActiveSpeaker()
            controller.refreshNowPlayingStageForSelectedSpeaker(
                isSendspin = true,
                roomName = "Sendspin",
                volume = null,
            )
        } else if (option.ip != null) {
            isSendspinSelected = false
            selectedSonosIp = option.ip
            selectedSonosName = option.name
            SonosMonitor.setActiveSpeaker(option.ip) {
                controller.refreshNowPlayingStageForSelectedSpeaker(
                    isSendspin = false,
                    roomName = option.name,
                    volume = option.volumePercent,
                )
            }
            controller.refreshNowPlayingStageForSelectedSpeaker(
                isSendspin = false,
                roomName = option.name,
                volume = option.volumePercent,
            )
        }
        showSpeakerPicker = false
    }

    private fun buildSpeakerOptions(includeSendspin: Boolean = true): List<SpeakerOption> {
        val sonosList = SonosMonitor.deduplicateSpeakers(SonosMonitor.getSpeakersSnapshot())
        val activeIp = selectedSonosIp ?: SonosMonitor.activeSpeakerIp
        val isSonosContext = !includeSendspin || isSonosPlaybackContext()
        val sendspinActive = includeSendspin && !isSonosContext && (SendspinManager.isConnected ||
            MediaMonitor.classifySource(MediaMonitor.currentState.source, MediaMonitor.currentState.packageName) == MediaMonitor.PlaybackOrigin.SENDSPIN)
        val sendspinIsTarget = includeSendspin && !isSonosContext &&
            (isSendspinSelected || (activeIp == null && sendspinActive && !sonosList.any { it.isPlaying }))
        return buildSpeakerOptionsList(
            sonosSpeakers = sonosList,
            activeSonosIp = activeIp,
            sendspinActive = sendspinActive,
            sendspinSelected = sendspinIsTarget,
            sendspinServerName = SendspinManager.statusSummary(this),
            isSonosContext = isSonosContext,
        )
    }

    private var haLoadingView: ProgressBar? = null
    private var haErrorView: TextView? = null

    private fun buildHomeAssistantView(root: FrameLayout) {
        val container = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
            alpha = 0f
            setBackgroundColor(Color.BLACK)
        }

        val webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                displayZoomControls = false
                builtInZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
            }
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, true)
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (newProgress >= 80) {
                        haLoadingView?.visibility = View.GONE
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    Log.w("HAWebView", "SSL error encountered, proceeding: $error")
                    handler?.proceed()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (url == "about:blank") {
                        haLoadingView?.visibility = View.GONE
                        return
                    }
                    haIdleHandler.removeCallbacks(loadingSettleRunnable)
                    haIdleHandler.postDelayed(loadingSettleRunnable, 500L)
                }

                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    Log.e("HAWebView", "Error $errorCode: $description on $failingUrl")
                    haLoadingView?.visibility = View.GONE
                    haErrorView?.text = "Unable to connect to $activeOverlayTitle:\n$description\n\nTap to retry or check URL in Settings."
                    haErrorView?.visibility = View.VISIBLE
                }

                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = false
            }
        }

        // Loading spinner
        val loading = ProgressBar(this).apply {
            val lp = FrameLayout.LayoutParams(Ui.dp(this@SlideshowComposeActivity, 48f), Ui.dp(this@SlideshowComposeActivity, 48f)).apply {
                gravity = Gravity.CENTER
            }
            layoutParams = lp
            visibility = View.GONE
        }
        haLoadingView = loading

        // Error message view if HA is unreachable
        val errorText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(Ui.dp(this@SlideshowComposeActivity, 32f), 0, Ui.dp(this@SlideshowComposeActivity, 32f), 0)
            val lp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            }
            layoutParams = lp
            visibility = View.GONE
            setOnClickListener {
                if (activeOverlayUrl.isNotEmpty()) {
                    visibility = View.GONE
                    haLoadingView?.visibility = View.VISIBLE
                    webView.loadUrl(activeOverlayUrl)
                }
            }
        }
        haErrorView = errorText

        // Floating pill-shaped "✕ Photos" button to return to slideshow
        val closeBtn = TextView(this).apply {
            text = "✕ Photos"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Ui.bold(this@SlideshowComposeActivity)
            background = Ui.roundRect(0xEE1C1C1E.toInt(), Ui.dp(this@SlideshowComposeActivity, 24f)).apply {
                setStroke(Ui.dp(this@SlideshowComposeActivity, 1.5f), 0x55FFFFFF)
            }
            setPadding(
                Ui.dp(this@SlideshowComposeActivity, 22f),
                Ui.dp(this@SlideshowComposeActivity, 12f),
                Ui.dp(this@SlideshowComposeActivity, 22f),
                Ui.dp(this@SlideshowComposeActivity, 12f)
            )
            val lp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                bottomMargin = Ui.dp(this@SlideshowComposeActivity, 24f)
                rightMargin = Ui.dp(this@SlideshowComposeActivity, 24f)
            }
            layoutParams = lp
            elevation = Ui.dp(this@SlideshowComposeActivity, 6f).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener { hideHomeAssistant() }
        }

        container.addView(webView)
        container.addView(loading)
        container.addView(errorText)
        container.addView(closeBtn)
        root.addView(container)

        haContainer = container
        haWebView = webView

        // Touch resets HA idle watchdog
        webView.setOnTouchListener { _, _ ->
            resetHaIdleTimer()
            false
        }

        // Preload Home Assistant in background on startup if enabled for instant 0ms access
        preloadHomeAssistant()
    }

    private fun preloadHomeAssistant() {
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val haEnabled = prefs.getBoolean(ConfigReceiver.KEY_HA_EMBEDDED, ConfigReceiver.DEFAULT_HA_EMBEDDED)
        val rawUrl = prefs.getString(ConfigReceiver.KEY_HA_URL, ConfigReceiver.DEFAULT_HA_URL)?.trim() ?: ""
        val preloadTarget = if (haEnabled && rawUrl.isNotEmpty()) {
            if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "http://$rawUrl"
        } else {
            val maShortcut = prefs.getBoolean(ConfigReceiver.KEY_MA_SHORTCUT, ConfigReceiver.DEFAULT_MA_SHORTCUT)
            val sendspinEnabled = prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, ConfigReceiver.DEFAULT_SENDSPIN_ENABLED)
            if (!maShortcut && !sendspinEnabled) return
            SendspinManager.resolveMusicAssistantWebUrl(
                explicitMaUrl = prefs.getString(ConfigReceiver.KEY_MA_URL, ConfigReceiver.DEFAULT_MA_URL),
                sendspinHostOrUrl = SendspinManager.activeServerHost()
                    ?: prefs.getString(ConfigReceiver.KEY_SENDSPIN_HOST, ConfigReceiver.DEFAULT_SENDSPIN_HOST),
                haUrl = rawUrl,
            ) ?: return
        }
        val webView = haWebView ?: return
        if (!isSameWebAppOrigin(webView.url, preloadTarget)) {
            haLoadingView?.visibility = View.VISIBLE
            webView.loadUrl(preloadTarget)
        }
    }

    private fun showHomeAssistant() {
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val rawUrl = prefs.getString(ConfigReceiver.KEY_HA_URL, ConfigReceiver.DEFAULT_HA_URL)?.trim() ?: ""
        if (rawUrl.isEmpty()) {
            android.widget.Toast.makeText(this, "Set Home Assistant URL in Settings first", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val haUrl = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "http://$rawUrl"
        showWebOverlay(haUrl, "Home Assistant")
    }

    private fun showMusicAssistant() {
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val maUrl = SendspinManager.resolveMusicAssistantWebUrl(
            explicitMaUrl = prefs.getString(ConfigReceiver.KEY_MA_URL, ConfigReceiver.DEFAULT_MA_URL),
            sendspinHostOrUrl = SendspinManager.activeServerHost()
                ?: prefs.getString(ConfigReceiver.KEY_SENDSPIN_HOST, ConfigReceiver.DEFAULT_SENDSPIN_HOST),
            haUrl = prefs.getString(ConfigReceiver.KEY_HA_URL, ConfigReceiver.DEFAULT_HA_URL),
        )
        if (maUrl.isNullOrEmpty()) {
            android.widget.Toast.makeText(
                this,
                "Music Assistant server not discovered yet — set URL in Settings",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        showWebOverlay(maUrl, "Music Assistant")
    }

    private fun showSonosWeb() {
        showWebOverlay(ConfigReceiver.SONOS_WEB_URL, "Sonos")
    }

    private fun showWebOverlay(targetUrl: String, title: String) {
        val container = haContainer ?: return
        val webView = haWebView ?: return

        activeOverlayTitle = title
        activeOverlayUrl = targetUrl
        if (::controller.isInitialized) {
            controller.setWebOverlayPaused(true)
        }

        container.bringToFront()
        haErrorView?.visibility = View.GONE

        if (!isSameWebAppOrigin(webView.url, targetUrl)) {
            cancelLoadingHideCallbacks()
            haLoadingView?.animate()?.cancel()
            haLoadingView?.alpha = 1f
            haLoadingView?.visibility = View.VISIBLE
            haLoadingView?.bringToFront()
            haIdleHandler.postDelayed(loadingSafetyTimeoutRunnable, 8_000L)
            webView.loadUrl(targetUrl)
        } else {
            haLoadingView?.visibility = View.GONE
        }

        container.visibility = View.VISIBLE
        container.animate().alpha(1f).setDuration(300).start()
        resetHaIdleTimer()
    }

    private val loadingSettleRunnable = Runnable { fadeOutLoadingOverlay() }
    private val loadingSafetyTimeoutRunnable = Runnable { fadeOutLoadingOverlay() }

    private fun cancelLoadingHideCallbacks() {
        haIdleHandler.removeCallbacks(loadingSettleRunnable)
        haIdleHandler.removeCallbacks(loadingSafetyTimeoutRunnable)
    }

    private fun fadeOutLoadingOverlay() {
        cancelLoadingHideCallbacks()
        val loading = haLoadingView ?: return
        if (loading.visibility != View.VISIBLE) return
        loading.animate().alpha(0f).setDuration(200).withEndAction {
            loading.visibility = View.GONE
            loading.alpha = 1f
        }.start()
    }

    fun flushHeavyMemory() {
        cancelLoadingHideCallbacks()
        haIdleHandler.removeCallbacks(haIdleRunnable)
        haWebView?.let { wv ->
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                wv.destroy()
            } catch (_: Exception) {}
        }
        haWebView = null
        System.gc()
    }

    fun yieldToLauncher() {
        flushHeavyMemory()
        IdleReclaimCoordinator.setYieldWindow()
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(homeIntent)
    }

    private fun hideHomeAssistant() {
        cancelLoadingHideCallbacks()
        haIdleHandler.removeCallbacks(haIdleRunnable)
        haContainer?.animate()?.alpha(0f)?.setDuration(300)?.withEndAction {
            haContainer?.visibility = View.GONE
            if (::controller.isInitialized) {
                controller.setWebOverlayPaused(false)
                controller.replayCachedMediaState()
            }
        }?.start()
    }

    private fun resetHaIdleTimer() {
        haIdleHandler.removeCallbacks(haIdleRunnable)
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val timeoutSec = prefs.getInt(ConfigReceiver.KEY_HA_IDLE_TIMEOUT_SEC, ConfigReceiver.DEFAULT_HA_IDLE_TIMEOUT_SEC)
        if (timeoutSec > 0) {
            haIdleHandler.postDelayed(haIdleRunnable, timeoutSec * 1000L)
        }
    }

    private val callYieldCallback: () -> Unit = {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            yieldForActiveCall()
        } else {
            handler.post { yieldForActiveCall() }
        }
    }

    private fun currentAudioMode(): Int = try {
        (getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.mode
            ?: android.media.AudioManager.MODE_NORMAL
    } catch (_: Exception) {
        android.media.AudioManager.MODE_NORMAL
    }

    private fun currentForegroundPackage(): String? = try {
        PortalAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
    } catch (_: Exception) {
        null
    }

    internal fun applyScopedWindowBrightness(isNightClockMode: Boolean) {
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val nightPct = prefs.getInt(
            ConfigReceiver.KEY_NIGHT_CLOCK_BRIGHTNESS,
            ConfigReceiver.DEFAULT_NIGHT_CLOCK_BRIGHTNESS_PCT,
        )
        val target = ScreenControl.resolveScopedBrightness(
            isNightClockMode = isNightClockMode,
            normalConfiguredPct = lastConfiguredBrightnessPct,
            nightConfiguredPct = nightPct,
        )
        val lp = window.attributes
        if (lp.screenBrightness != target) {
            lp.screenBrightness = target
            window.attributes = lp
        }
    }

    internal fun yieldForActiveCall() {
        Log.i(TAG, "yieldForActiveCall: yielding immediately to active call/Self View")
        applyScopedWindowBrightness(isNightClockMode = false)
        if (IdleReclaimCoordinator.onCallYieldRequested === callYieldCallback) {
            IdleReclaimCoordinator.onCallYieldRequested = null
        }
        IdleReclaimCoordinator.onSlideshowPaused()
        if (::controller.isInitialized) {
            controller.stop()
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(false)
            setTurnScreenOn(false)
        }
        @Suppress("DEPRECATION")
        window.clearFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        moveTaskToBack(true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        } else if (IdleReclaimCoordinator.isCallActive(currentAudioMode(), currentForegroundPackage())) {
            yieldForActiveCall()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The manifest declares configChanges for orientation, so the Activity (and the hosted
        // SlideshowController) survive a rotation. Tell the controller to recompute its screen
        // dimensions / pairing axis so side-by-side ↔ top/bottom follows the new orientation.
        if (::controller.isInitialized) {
            controller.onScreenConfigChanged()
        }
    }

    override fun onResume() {
        super.onResume()
        if (IdleReclaimCoordinator.isCallActive(currentAudioMode(), currentForegroundPackage())) {
            yieldForActiveCall()
            return
        }
        IdleReclaimCoordinator.onSlideshowResumed()
        IdleReclaimCoordinator.onCallYieldRequested = callYieldCallback
        SendspinManager.ensureConnected(this)
        val interactive = ScreenControl.isInteractive(this)
        if (!interactive) {
            sleepScreen(lockHardware = false)
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        if (isScreenAsleep || ScreenControl.isAsleep) {
            wakeScreen()
        } else {
            window.attributes = window.attributes.apply {
                screenBrightness = ScreenControl.resolveResumeBrightness(
                    currentBrightness = screenBrightness,
                    context = this@SlideshowComposeActivity,
                    configuredPct = lastConfiguredBrightnessPct
                )
            }
            sleepCover?.hide()
        }
        if (flipWebView?.visibility == View.VISIBLE) {
            flipWebView?.onResume()
        }
        // Clear any photo retained from a previous run so re-entering the frame
        // doesn't flash the old image before the first new frame loads.
        controller.blank()
        // Reload all settings (transition mode, interval, clock transforms, etc.)
        controller.reloadSettings()
        preloadHomeAssistant()
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        // "Only show clock in low light": watch the ambient light sensor when enabled.
        sensorManager.unregisterListener(lightListener)
        lowLightClockOnly = false
        val low = lightSensor
        if (prefs.getBoolean(ConfigReceiver.KEY_CLOCK_LOW_LIGHT, ConfigReceiver.DEFAULT_CLOCK_LOW_LIGHT) &&
            low != null
        ) {
            sensorManager.registerListener(lightListener, low, SensorManager.SENSOR_DELAY_NORMAL)
        }
        updateScheduledClockOnly()
        handler.removeCallbacks(scheduleTick)
        if (prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, ConfigReceiver.DEFAULT_NIGHT_CLOCK)) {
            handler.postDelayed(scheduleTick, 60000 - System.currentTimeMillis() % 60000)
        }

        syncActivePhotoSource(forceReapply = true)

        // Continuous cloud broadcast listener: checks for new albums, notes, and showcase commands every 10s
        CloudRelayPoller.poll(this, force = true)
        handler.removeCallbacks(cloudPollRunnable)
        handler.post(cloudPollRunnable)

        // Apply clock only mode at the end to override slideshow if needed
        applyClockOnlyMode()
        if (!isClockModeActive()) {
            surfacePendingUpdateIfAny()
            maybeAutoCheckForUpdates()
        }
        if (pendingOpenFullNowPlaying && ::controller.isInitialized) {
            pendingOpenFullNowPlaying = false
            controller.openNowPlayingStage(SlideshowController.MediaStageMode.FULL, animate = true)
        }
    }

    private val cloudPollRunnable = object : Runnable {
        override fun run() {
            if (::controller.isInitialized) {
                controller.pollRemoteAnnouncement()
            }
            handler.postDelayed(this, 10_000L)
        }
    }

    override fun onPause() {
        super.onPause()
        applyScopedWindowBrightness(isNightClockMode = false)
        if (IdleReclaimCoordinator.onCallYieldRequested === callYieldCallback) {
            IdleReclaimCoordinator.onCallYieldRequested = null
        }
        IdleReclaimCoordinator.onSlideshowPaused()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(false)
            setTurnScreenOn(false)
        }
        @Suppress("DEPRECATION")
        window.clearFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        flipWebView?.onPause()
        haWebView?.onPause()
        sensorManager.unregisterListener(lightListener)
        handler.removeCallbacks(refreshTick)
        handler.removeCallbacks(scheduleTick)
        handler.removeCallbacks(cloudPollRunnable)
        controller.stop()
    }

    private var isExiting = false
    private var isCleanedUp = false

    private fun cleanupActivityResources() {
        if (isCleanedUp) return
        isCleanedUp = true
        if (IdleReclaimCoordinator.onCallYieldRequested === callYieldCallback) {
            IdleReclaimCoordinator.onCallYieldRequested = null
        }

        SonosMonitor.removeStateListener(sonosStateListener)
        MediaMonitor.removeListener(clockMediaListener)
        if (::controller.isInitialized) {
            controller.release()
        }
        presenceDetector?.stop()
        presenceDetector = null
        sensorManager.unregisterListener(lightListener)
        try { unregisterReceiver(commandReceiver) } catch (_: Exception) {}
        haIdleHandler.removeCallbacksAndMessages(null)
        handler.removeCallbacksAndMessages(null)

        // Fast non-blocking WebView teardown (detach and destroy directly without loadUrl)
        haWebView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.destroy()
        }
        haWebView = null
        flipWebView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.destroy()
        }
        flipWebView = null
    }

    fun exitToHome() {
        if (isExiting) return
        isExiting = true

        // 1. Instant zero-latency visual response
        try {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.decorView.visibility = View.INVISIBLE
        } catch (_: Exception) {}

        // 2. Release controller, listeners, WebViews, and cancel all timers
        cleanupActivityResources()
        if (::loader.isInitialized) {
            loader.clearMemory()
        }
        AlbumCache.clearMemCache()
        SonosMonitor.stop()

        // 3. Instant task handoff to Portal Home
        try {
            moveTaskToBack(true)
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION
            }
            startActivity(homeIntent)
            finishAndRemoveTask()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        } catch (e: Exception) {
            Log.e(TAG, "Error transitioning home", e)
            finish()
        }

        // 4. Asynchronously return memory to Portal OS
        System.gc()
        Runtime.getRuntime().runFinalization()
    }

    @Deprecated("Deprecated in Java")
    @android.annotation.SuppressLint("MissingSuperCall") // Intentionally routes back to overlay dismissal / exitToHome()
    override fun onBackPressed() {
        if (haContainer?.visibility == View.VISIBLE) {
            hideHomeAssistant()
            return
        }
        if (::controller.isInitialized && controller.isMediaStageOpen()) {
            if (!controller.closeFullStageSheetsIfOpen()) {
                controller.dismissMediaStage()
            }
            return
        }
        exitToHome()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::loader.isInitialized) {
            loader.trimMemory(level)
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            AlbumCache.clearMemCache()
        }
        System.gc()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::loader.isInitialized) {
            loader.clearMemory()
        }
        AlbumCache.clearMemCache()
        System.gc()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(autoReturnToSlideshowAfterSuppression)
        if (::controller.isInitialized) {
            controller.resetFullStageTransientUi()
        }
        dismissOverlays()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Never call exitToHome() from onDestroy(): when an old instance is destroyed due to
        // FLAG_ACTIVITY_CLEAR_TOP, recreation, or system teardown, calling moveTaskToBack /
        // startActivity(CATEGORY_HOME) / finishAndRemoveTask() nukes the newly launched instance
        // and bounces the Portal back to alohaapps.launcher in a flicker loop.
        cleanupActivityResources()
    }

    internal fun enterManualClockOnlyFromPrivacy() {
        handler.removeCallbacks(autoReturnToSlideshowAfterSuppression)
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putLong(ConfigReceiver.KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L).commit()
        nativeClockHost?.updateDisableNightState()
        manualClockOnly = true
        applyScreenMode(PortalScreenMode.NativeClock(fromNightSchedule = false))
    }

    internal fun disableNightClockFromOverlay(nowMs: Long = System.currentTimeMillis()) {
        val suppressedUntilMs = ConfigReceiver.cycleNightClockSuppression(this, nowMs)
        handler.removeCallbacks(autoReturnToSlideshowAfterSuppression)
        if (suppressedUntilMs > nowMs) {
            lowLightClockOnly = false
            noPresenceClockOnly = false
            scheduledClockOnly = false
            manualClockOnly = true
            nativeClockHost?.updateDisableNightState(nowMs)
            if (prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, ConfigReceiver.DEFAULT_NIGHT_CLOCK)) {
                handler.removeCallbacks(scheduleTick)
                handler.postDelayed(scheduleTick, 60000 - System.currentTimeMillis() % 60000)
            }
            handler.postDelayed(autoReturnToSlideshowAfterSuppression, suppressionAutoReturnDelayMs)
            val remaining = ConfigReceiver.formatNightClockSuppressionRemaining(suppressedUntilMs, nowMs) ?: "1h left"
            Toast.makeText(this, "Night Clock off · $remaining", Toast.LENGTH_SHORT).show()
        } else {
            nativeClockHost?.updateDisableNightState(nowMs)
            updateScheduledClockOnly(nowMs)
            if (prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, ConfigReceiver.DEFAULT_NIGHT_CLOCK)) {
                handler.removeCallbacks(scheduleTick)
                handler.postDelayed(scheduleTick, 60000 - System.currentTimeMillis() % 60000)
            }
            applyClockOnlyMode()
            Toast.makeText(this, "Night Clock re-enabled", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyClockOnlyMode() {
        if (currentScreenMode is PortalScreenMode.HaDashboard || haContainer?.visibility == View.VISIBLE) {
            return
        }
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (ConfigReceiver.isNightClockSuppressed(prefs)) {
            lowLightClockOnly = false
            noPresenceClockOnly = false
            scheduledClockOnly = false
        }
        val clockOnlyActive = manualClockOnly || lowLightClockOnly || scheduledClockOnly || noPresenceClockOnly
        val useFlipForNight = prefs.getBoolean(ConfigReceiver.KEY_CLOCK_FLIP, ConfigReceiver.DEFAULT_CLOCK_FLIP)

        if (clockOnlyActive) {
            val targetMode = if (useFlipForNight) {
                PortalScreenMode.WebViewFlipClock
            } else {
                PortalScreenMode.NativeClock(fromNightSchedule = scheduledClockOnly)
            }
            applyScreenMode(targetMode)
        } else {
            applyScreenMode(PortalScreenMode.Slideshow)
        }
    }

    internal fun applyScreenMode(mode: PortalScreenMode) {
        currentScreenMode = mode
        if (mode !is PortalScreenMode.Slideshow) {
            dismissOverlays()
            if (::controller.isInitialized) {
                controller.stop()
                controller.blank()
            }
            if (::loader.isInitialized) {
                loader.clearMemory()
            }
            AlbumCache.clearMemCache()
            System.gc()
        }

        when (mode) {
            PortalScreenMode.Slideshow -> {
                nativeClockHost?.hide()
                flipWebView?.visibility = View.GONE
                flipWebView?.onPause()
                haContainer?.visibility = View.GONE
                slideshowContainer?.visibility = View.VISIBLE
                applyScopedWindowBrightness(isNightClockMode = false)
                if (::controller.isInitialized && !controller.running) {
                    controller.start()
                }
            }
            is PortalScreenMode.NativeClock -> {
                slideshowContainer?.visibility = View.GONE
                flipWebView?.visibility = View.GONE
                flipWebView?.onPause()
                haContainer?.visibility = View.GONE
                val weather = if (::controller.isInitialized) controller.currentWeather() else null
                nativeClockHost?.show(
                    fromNightSchedule = mode.fromNightSchedule,
                    weather = weather,
                    mediaState = MediaMonitor.currentState,
                )
                applyScopedWindowBrightness(isNightClockMode = true)
            }
            PortalScreenMode.WebViewFlipClock -> {
                slideshowContainer?.visibility = View.GONE
                nativeClockHost?.hide()
                haContainer?.visibility = View.GONE
                flipWebView?.visibility = View.VISIBLE
                flipWebView?.onResume()
                applyScopedWindowBrightness(isNightClockMode = true)
            }
            PortalScreenMode.HaDashboard -> {
                slideshowContainer?.visibility = View.GONE
                nativeClockHost?.hide()
                flipWebView?.visibility = View.GONE
                flipWebView?.onPause()
                haContainer?.visibility = View.VISIBLE
                applyScopedWindowBrightness(isNightClockMode = false)
            }
        }
    }

    internal fun updateScheduledClockOnly(nowMs: Long = System.currentTimeMillis()) {
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val wasNight = scheduledClockOnly
        if (ConfigReceiver.isNightClockSuppressed(prefs, nowMs)) {
            scheduledClockOnly = false
            if (wasNight && ScreenControl.isInteractive(this)) {
                surfacePendingUpdateIfAny()
            }
            return
        }
        if (!prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, ConfigReceiver.DEFAULT_NIGHT_CLOCK)) {
            scheduledClockOnly = false
            return
        }
        val start = prefs.getInt(
            ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN,
            ConfigReceiver.DEFAULT_NIGHT_CLOCK_START_MIN,
        )
        val end = prefs.getInt(
            ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN,
            ConfigReceiver.DEFAULT_NIGHT_CLOCK_END_MIN,
        )
        val now = Calendar.getInstance().apply { timeInMillis = nowMs }
        val minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val inRange = isMinuteInRange(minute, start, end)
        scheduledClockOnly = inRange && !NightClockDismissal.isDismissedForCurrentWindow(prefs, now, start, end)
        if (wasNight && !scheduledClockOnly && ScreenControl.isInteractive(this)) {
            surfacePendingUpdateIfAny()
        }
    }

    private var lastMaintenanceMs = 0L

    private val refreshTick = object : Runnable {
        override fun run() {
            // 24/7 continuous operation memory watchdog: check heap headroom
            val runtime = Runtime.getRuntime()
            val usedMem = runtime.totalMemory() - runtime.freeMemory()
            val maxMem = runtime.maxMemory()
            val nowMs = android.os.SystemClock.elapsedRealtime()

            // Routine 12-hour memory defragmentation & disk cache maintenance
            if (nowMs - lastMaintenanceMs > 12 * 3600 * 1000L) {
                lastMaintenanceMs = nowMs
                Log.i(TAG, "Executing scheduled 24/7 memory hygiene & cache compaction")
                if (::loader.isInitialized) {
                    loader.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                    loader.pruneDiskCacheIfNeeded()
                }
                ImageLoader.clearPool()
                AlbumCache.clearMemCache()
                System.gc()
            } else if (maxMem > 0 && usedMem.toFloat() / maxMem.toFloat() > 0.65f) {
                if (::loader.isInitialized) {
                    loader.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                }
                System.gc()
            }
            fetchAllAndApply(false)
            handler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    /**
     * Fetch every configured album in the background; cache each and re-apply the merged
     * photo set as each one lands (only when the set actually changed, to avoid flicker).
     * When [forceReapply] is true (e.g. after a showcase change or cache clear), the new
     * photos are applied immediately even if the id count or items match.
     */
    /**
     * Single entry point for switching between user albums and the Chromecast backdrop fallback
     * (with bundled slides only as an offline/error last resort). Safe to call from `onResume()`
     * and `ACTION_RELOAD_SETTINGS` without requiring an app restart.
     */
    internal fun syncActivePhotoSource(forceReapply: Boolean = false) {
        val enabled = Albums.enabled(prefs)
        val albumsChanged = enabled != currentAlbums
        if (!forceReapply && !albumsChanged) {
            if (enabled.isEmpty() && !chromecastFallbackActive) {
                // Fall through to trigger Chromecast fetch
            } else {
                return
            }
        }
        currentAlbums = enabled
        val gen = ++sourceGeneration

        if (enabled.isEmpty()) {
            val reason = if (Albums.list(prefs).isEmpty()) "no_albums_configured" else "all_albums_disabled"
            chromecastFallbackActive = true
            chromecastFallbackFailed = false
            currentIds = ArrayList()
            Log.i(TAG, "No active albums ($reason) — switching to Chromecast backdrop fallback")
            DiagLogger.log("Photos", "chromecast_fallback_start", "reason=$reason")
            controller.setStatusHint("Loading photos…")
            fetchChromecastAndApply(reason, gen)
            handler.removeCallbacks(refreshTick)
            handler.postDelayed(refreshTick, REFRESH_INTERVAL_MS)
            return
        }

        val wasFallback = chromecastFallbackActive
        chromecastFallbackActive = false
        chromecastFallbackFailed = false
        if (wasFallback) {
            Log.i(TAG, "Active albums restored (${enabled.size}) — leaving Chromecast backdrop fallback")
            DiagLogger.log("Photos", "chromecast_fallback_exit", "albums=${enabled.size}")
        }
        controller.setStatusHint("")

        // Sync playback ordering with active showcase mode (handles changes made in SettingsActivity)
        val activeShowcaseMode = prefs.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ConfigReceiver.DEFAULT_SHOWCASE_MODE)
        controller.setShowcaseOrder(activeShowcaseMode, applyNow = false)

        // Albums configured: start straight from their merged caches if we have them
        // (disk-cached images make the first photo appear near-instantly); otherwise
        // show a black "Loading…" screen — never the samples.
        val cached = mergedSlides(prefs, currentAlbums)
        if (cached.isNotEmpty()) {
            currentIds = idsOf(cached)
            controller.setItems(cached, isChromecastFallback = false, isRemote = true)
        } else {
            currentIds = ArrayList()
            controller.setStatusHint("Loading photos…")
        }

        // Refresh now, then keep checking periodically while we're on screen.
        fetchAllAndApply(cached.isEmpty(), forceReapply = forceReapply)
        handler.removeCallbacks(refreshTick)
        handler.postDelayed(refreshTick, REFRESH_INTERVAL_MS)
    }

    internal fun fetchChromecastAndApply(reason: String, gen: Long = sourceGeneration) {
        if (!::loader.isInitialized) return
        loader.executor().execute {
            val result = try {
                ChromecastBackdropSource.fetchWithStatus(this)
            } catch (e: Exception) {
                val err = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "Chromecast backdrop fetch threw: $err")
                ChromecastBackdropSource.Result(
                    slides = ChromecastBackdropSource.offlineFallbackSlides(),
                    isChromecast = false,
                    source = "bundled",
                    error = err,
                )
            }
            runOnUiThread {
                applyChromecastResult(result, reason, gen)
            }
        }
    }

    internal fun applyChromecastResult(
        result: ChromecastBackdropSource.Result,
        reason: String,
        gen: Long = sourceGeneration,
    ) {
        if (gen != sourceGeneration || Albums.enabled(prefs).isNotEmpty()) {
            Log.i(TAG, "Discarding stale Chromecast fallback result (gen=$gen current=$sourceGeneration)")
            return
        }
        val slides = result.slides.ifEmpty { ChromecastBackdropSource.offlineFallbackSlides() }
        val isChromecast = result.isChromecast && result.slides.isNotEmpty()
        currentIds = idsOf(slides)
        if (isChromecast) {
            chromecastFallbackActive = true
            chromecastFallbackFailed = false
            controller.setStatusHint("")
            controller.setItems(slides, isChromecastFallback = true, isRemote = true)
            Log.i(TAG, "Chromecast backdrop active: ${slides.size} photos (source=${result.source}, reason=$reason)")
            DiagLogger.log(
                "Photos",
                "chromecast_fallback_loaded",
                "count=${slides.size} source=${result.source} reason=$reason intervalMs=${controller.currentIntervalMs()}",
            )
        } else {
            chromecastFallbackActive = true
            chromecastFallbackFailed = true
            controller.setItems(slides, isChromecastFallback = false, isRemote = false)
            controller.setStatusHint("💡 Ready for your photos · Add in Settings or broadcast #album:<url>")
            Log.w(
                TAG,
                "Chromecast backdrop fetch failed; using ${slides.size} bundled slides (error=${result.error}, reason=$reason)",
            )
            DiagLogger.log(
                "Photos",
                "chromecast_fallback_failed",
                "fallback=${slides.size} error=${result.error ?: "empty"} reason=$reason",
            )
        }
        controller.checkCustomMessage()
        applyClockOnlyMode()
    }

    private fun fetchAllAndApply(showHint: Boolean, forceReapply: Boolean = false) {
        val albums = currentAlbums
        if (albums.isEmpty()) {
            if (chromecastFallbackFailed) {
                fetchChromecastAndApply("retry", sourceGeneration)
            }
            return
        }
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        for (url in albums) {
            loader.executor().execute {
                try {
                    val album = PhotoSources.fetch(url)
                    if (album.slides.isNotEmpty()) {
                        AlbumCache.write(prefs, url, album.slides, album.title)
                        ImageLoader.prefetchToDisk(this, album.slides.map { it.id }, maxCount = 12)
                    }
                    runOnUiThread { rebuildFromCaches(showHint, forceReapply) }
                } catch (e: Exception) {
                    Log.e(TAG, "album fetch failed: $url", e)
                    if (showHint) {
                        runOnUiThread { rebuildFromCaches(true, forceReapply) }
                    }
                }
            }
        }
    }

    /** Recompute the slideshow from all albums' caches and apply it if it changed. */
    private fun rebuildFromCaches(showHint: Boolean, forceReapply: Boolean = false) {
        val prefs = getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (currentAlbums != Albums.enabled(prefs)) {
            return // the playing album set changed while fetching
        }

        // Check for private broadcast message prefix in album titles
        var broadcastMsg = ""
        for (url in currentAlbums) {
            val title = AlbumCache.title(prefs, url)
            if (title != null && (title.startsWith("[Msg]", ignoreCase = true) || title.startsWith("[Msg] ", ignoreCase = true))) {
                val idx = title.indexOf(']')
                val msg = title.substring(idx + 1).trim()
                if (msg.isNotEmpty()) {
                    broadcastMsg = msg
                    break // use the first found message
                }
            }
        }
        controller.setBroadcastMessage(broadcastMsg)

        val merged = mergedSlides(prefs, currentAlbums)
        if (merged.isEmpty()) {
            if (showHint) controller.setStatusHint("Couldn't load photos — retrying later")
            return
        }
        val ids = idsOf(merged)
        if (forceReapply || ids != currentIds) {
            currentIds = ids
            controller.setItems(merged)
        }
    }

    private fun mergedSlides(
        prefs: android.content.SharedPreferences,
        albums: List<String>,
    ): List<Slide> {
        val buckets = ArrayList<List<Slide>>(albums.size)
        for (url in albums) {
            val albumTitle = AlbumCache.title(prefs, url)?.trim() ?: ""
            val rawSlides = AlbumCache.read(prefs, url) ?: emptyList()
            val tagged = if (albumTitle.isNotEmpty()) {
                rawSlides.map { s ->
                    if (s.location.isNullOrEmpty()) {
                        Slide(s.id, s.caption, s.timeMs, s.portrait, albumTitle)
                    } else {
                        s
                    }
                }
            } else {
                rawSlides
            }
            buckets.add(tagged)
        }
        val base = when (
            prefs.getString(
                ConfigReceiver.KEY_ALBUM_PLAYBACK,
                ConfigReceiver.DEFAULT_ALBUM_PLAYBACK,
            ) ?: ConfigReceiver.DEFAULT_ALBUM_PLAYBACK
        ) {
            "album_priority" -> buckets.flatten()
            else -> interleaveSlides(buckets)
        }
        val unsnoozed = SnoozedPhotosStore.filterUnsnoozed(this, base).ifEmpty { base }
        val mode = prefs.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ConfigReceiver.DEFAULT_SHOWCASE_MODE) ?: ConfigReceiver.DEFAULT_SHOWCASE_MODE
        val loc = prefs.getString(ConfigReceiver.KEY_SHOWCASE_LOCATION, ConfigReceiver.DEFAULT_SHOWCASE_LOCATION) ?: ConfigReceiver.DEFAULT_SHOWCASE_LOCATION
        return SlideshowController.filterForShowcase(unsnoozed, mode, loc)
    }

    companion object {
        private const val TAG = "PortalFrame"
        private const val REFRESH_INTERVAL_MS = 5 * 60 * 1000L // 5 min

        internal fun buildSpeakerOptionsList(
            sonosSpeakers: List<SonosMonitor.SpeakerSummary>,
            activeSonosIp: String?,
            sendspinActive: Boolean,
            sendspinSelected: Boolean,
            sendspinServerName: String = "",
            isSonosContext: Boolean = false,
        ): List<SpeakerOption> {
            val visibleSonos = sonosSpeakers.filter { !it.invisible }
            val effectiveSendspinActive = sendspinActive && !isSonosContext
            val effectiveSendspinSelected = sendspinSelected && !isSonosContext
            val out = ArrayList<SpeakerOption>(visibleSonos.size + 1)
            if (effectiveSendspinActive) {
                out.add(
                    SpeakerOption(
                        id = "sendspin",
                        name = "Portal Go (Sendspin)",
                        subtitle = sendspinServerName.ifBlank { "Music Assistant · This device" },
                        volumePercent = null,
                        isActive = effectiveSendspinSelected,
                        isPlaying = MediaMonitor.currentState.isPlaying &&
                            MediaMonitor.classifySource(MediaMonitor.currentState.source, MediaMonitor.currentState.packageName) == MediaMonitor.PlaybackOrigin.SENDSPIN,
                        isSendspin = true,
                        ip = null,
                    )
                )
            }
            val effectiveActiveIp = if (effectiveSendspinSelected) null else (activeSonosIp ?: visibleSonos.firstOrNull { it.isCoordinator }?.ip ?: visibleSonos.firstOrNull()?.ip)
            val activeSpk = visibleSonos.firstOrNull { it.ip == effectiveActiveIp }
            val activeCoordUuid = activeSpk?.let {
                it.coordinatorUuid.ifEmpty { it.uuid }
            }.orEmpty()
            for (spk in visibleSonos) {
                val spkCoord = spk.coordinatorUuid.ifEmpty { spk.uuid }
                val joined = activeCoordUuid.isNotEmpty() &&
                    (spkCoord == activeCoordUuid || spk.uuid == activeCoordUuid)
                val isActive = activeSpk != null && if (activeSpk.uuid.isNotEmpty() && spk.uuid.isNotEmpty()) {
                    spk.uuid == activeSpk.uuid
                } else {
                    spk.ip == activeSpk.ip
                }
                out.add(
                    SpeakerOption(
                        id = "sonos_${spk.ip}",
                        name = spk.roomName,
                        subtitle = spk.subtitle,
                        volumePercent = spk.volume,
                        isActive = isActive,
                        isPlaying = spk.isPlaying,
                        isSendspin = false,
                        ip = spk.ip,
                        uuid = spk.uuid,
                        coordinatorUuid = spkCoord,
                        isJoinedToActive = joined,
                    )
                )
            }
            return out
        }

        // Lux thresholds for clock-only mode, with hysteresis to avoid flicker near the edge.
        private const val LOW_LUX = 8f
        private const val HIGH_LUX = 25f

        private fun isMinuteInRange(minute: Int, start: Int, end: Int): Boolean {
            if (start == end) return true
            return if (start < end) minute in start until end else minute >= start || minute < end
        }

        private fun idsOf(slides: List<Slide>): List<String> {
            val ids = ArrayList<String>(slides.size)
            for (s in slides) {
                ids.add("${s.id}|${s.timeMs}|${s.addedMs}|${s.caption ?: ""}")
            }
            return ids
        }

        private fun interleaveSlides(groups: List<List<Slide>>): List<Slide> {
            val merged = ArrayList<Slide>(groups.sumOf { it.size })
            var added: Boolean
            var idx = 0
            do {
                added = false
                for (group in groups) {
                    if (idx < group.size) {
                        merged.add(group[idx])
                        added = true
                    }
                }
                idx++
            } while (added)
            return merged
        }

        /**
         * Compares scheme + lowercase host + effective port so reopening a loaded SPA
         * (Music Assistant, Home Assistant, Sonos Web) preserves its live DOM/route without reloading.
         */
        internal fun isSameWebAppOrigin(currentUrl: String?, targetUrl: String?): Boolean {
            val cur = currentUrl?.trim().orEmpty()
            val tgt = targetUrl?.trim().orEmpty()
            if (cur.isEmpty() || tgt.isEmpty()) return false
            if (cur == tgt) return true
            return runCatching {
                val u1 = java.net.URI(cur)
                val u2 = java.net.URI(tgt)
                val s1 = u1.scheme?.lowercase(Locale.US) ?: return@runCatching false
                val s2 = u2.scheme?.lowercase(Locale.US) ?: return@runCatching false
                val h1 = u1.host?.lowercase(Locale.US) ?: return@runCatching false
                val h2 = u2.host?.lowercase(Locale.US) ?: return@runCatching false
                val p1 = if (u1.port > 0) u1.port else if (s1 == "https") 443 else 80
                val p2 = if (u2.port > 0) u2.port else if (s2 == "https") 443 else 80
                s1 == s2 && h1 == h2 && p1 == p2
            }.getOrDefault(false)
        }
    }
}

internal object NightClockDismissal {
    const val KEY_DISMISSED_WINDOW = "night_clock_dismissed_window"

    fun currentWindowKey(now: Calendar, startMin: Int, endMin: Int): String {
        val cal = (now.clone() as Calendar)
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        if (startMin > endMin && minute < endMin) {
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        return String.format(
            Locale.US,
            "%04d-%02d-%02d_%d_%d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            startMin,
            endMin,
        )
    }

    fun isDismissedForCurrentWindow(
        prefs: android.content.SharedPreferences,
        now: Calendar,
        startMin: Int,
        endMin: Int,
    ): Boolean {
        val saved = prefs.getString(KEY_DISMISSED_WINDOW, null) ?: return false
        return saved == currentWindowKey(now, startMin, endMin)
    }

    fun dismissForCurrentWindow(
        prefs: android.content.SharedPreferences,
        now: Calendar,
        startMin: Int,
        endMin: Int,
    ) {
        prefs.edit().putString(KEY_DISMISSED_WINDOW, currentWindowKey(now, startMin, endMin)).apply()
    }
}
