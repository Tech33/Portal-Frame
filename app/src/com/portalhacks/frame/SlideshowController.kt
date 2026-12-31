package com.portalhacks.frame

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.os.BatteryManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewConfiguration
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ImageSpan
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.IOException
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.ArrayList
import java.util.Calendar
import java.util.Collections
import java.util.Date
import java.util.HashSet
import java.util.LinkedList
import java.util.Locale
import java.util.Random
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.net.NetworkInterface
import java.net.URLEncoder
import android.media.AudioTrack
import android.media.AudioFormat
import android.media.AudioAttributes
import android.media.AudioManager

/**
 * Crossfading slideshow. Items are image IDs — either bundled asset paths
 * ("slides/01.png") or remote URLs ("https://...") — loaded asynchronously via
 * [ImageLoader]. The source can be swapped at runtime with
 * [setItems] (used to switch from bundled samples to a Google Photos
 * shared album once it loads).
 *
 * Touch handling is distance-based (works for slow finger swipes):
 *   - drag left  -> next image
 *   - drag right -> previous image
 *   - tap        -> dismiss (runs onDismiss)
 */
class SlideshowController(
    private val context: Context,
    root: FrameLayout,
    private val loader: ImageLoader,
) {
    enum class MediaStageMode {
        PILL,
        HALF_SPLIT,
        FULL;

        companion object {
            fun fromPref(raw: String?): MediaStageMode = when (raw?.trim()?.uppercase(Locale.US)) {
                "PILL" -> PILL
                "FULL" -> FULL
                else -> HALF_SPLIT
            }
        }
    }

    private val stageRootContainer: FrameLayout = root
    private val slideshowViewport: FrameLayout = FrameLayout(context).apply {
        clipChildren = true
        clipToPadding = true
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.START or Gravity.TOP
        )
    }
    private var viewportWidthAnimator: ValueAnimator? = null

    private val prefs: SharedPreferences = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

    private val back: ImageView
    private val front: ImageView
    private val status: TextView
    private val info: TextView
    private val clock: TextView
    private val clockBox: LinearLayout
    var onRequestManualClockOnly: (() -> Unit)? = null
    internal var onWeatherUpdated: ((Weather.Now?) -> Unit)? = null
    internal fun currentWeather(): Weather.Now? = weather
    private val broadcastBanner: TextView
    private val dateLine: TextView
    private val clockEditHint: TextView // "drag/pinch/tap" hint shown while editing the clock
    private lateinit var nowPlayingCard: PinchableMediaCard
    private var mediaWidgetScale: Float = ConfigReceiver.DEFAULT_MEDIA_WIDGET_SCALE
    private var lastMediaState: MediaMonitor.State? = null

    // Floating Capsule pill views
    private lateinit var mediaPillRow: LinearLayout
    private lateinit var pillArtImageView: ImageView
    private lateinit var pillTitleView: ContinuousMarqueeTextView
    private lateinit var pillArtistView: ContinuousMarqueeTextView
    private lateinit var pillVolumeBtn: ImageView
    private lateinit var pillPlayBtn: ImageView
    private lateinit var pillVisualizer: AudioVisualizerView

    // Same-width slim glass volume drawer above mediaPillRow
    private lateinit var volumePillRow: LinearLayout
    private lateinit var volumeDrawerMuteBtn: ImageView
    private lateinit var volumeDrawerSeekBar: WaveVolumeBarView
    private lateinit var volumeDrawerPctText: TextView

    // Full Now Playing Album Art Glass Stage Overlay (single-tap on pill)
    private lateinit var nowPlayingStageBackdrop: FrameLayout
    private lateinit var nowPlayingStageGlow: View
    private lateinit var nowPlayingStageCard: LinearLayout
    private lateinit var stageArtContainer: FrameLayout
    private lateinit var stageArtImageView: ImageView
    private lateinit var stageVisualizer: AudioVisualizerView
    private lateinit var stageSourceDot: View
    private lateinit var stageSourceText: TextView
    private lateinit var stageTitleView: TextView
    private lateinit var stageArtistView: TextView
    private lateinit var stagePlayBtn: ImageView
    private lateinit var stageOpenAppBtn: TextView
    private lateinit var stageMuteBtn: ImageView
    private lateinit var stageVolumeSeekBar: WaveVolumeBarView
    private lateinit var stageVolumePctText: TextView

    // Full-screen Sonos / HOMEii Flow-style Now Playing Stage
    private lateinit var fullStageRoot: FrameLayout
    private lateinit var fullStageBackdropImageView: ImageView
    private lateinit var fullStagePrimaryGlow: View
    private lateinit var fullStageSecondaryGlow: View
    private lateinit var fullStagePrevPeek1: CoverFlowArtView
    private lateinit var fullStagePrevPeek2: CoverFlowArtView
    private lateinit var fullStagePrevPeek3: CoverFlowArtView
    private lateinit var fullStageNextPeek1: CoverFlowArtView
    private lateinit var fullStageNextPeek2: CoverFlowArtView
    private lateinit var fullStageNextPeek3: CoverFlowArtView
    private lateinit var fullArtStack: FrameLayout
    private lateinit var fullArtContainer: FrameLayout
    private lateinit var fullStageArtImageView: CoverFlowArtView
    private var lastStageGlowColor: Int = 0
    private var lastStageAccentColor: Int = 0
    private lateinit var fullStageVisualizer: AudioVisualizerView
    private lateinit var fullStageSourcePill: LinearLayout
    private lateinit var fullStageSourceDot: View
    private lateinit var fullStageSourceText: TextView
    private lateinit var fullStageTitleView: TextView
    private lateinit var fullStageArtistView: TextView
    private lateinit var fullStageQualityBadge: TextView
    private lateinit var fullStageOpenAppBtn: TextView
    private lateinit var fullStageScrubberRow: LinearLayout
    private lateinit var fullStageElapsedText: TextView
    private lateinit var fullStageWaveSeekBar: SquigglySeekBarView
    private lateinit var fullStageDurationText: TextView
    private lateinit var fullStagePlayBtn: ImageView
    private lateinit var fullStageVolumePctText: TextView
    private lateinit var fullStageVolumeDialPill: LinearLayout
    private lateinit var fullStageVolumeDialIcon: ImageView
    private lateinit var fullStageKnobOverlay: FrameLayout
    private lateinit var sonosTwistRingView: SonosTwistRingView
    private lateinit var fullStageKnobPanel: LinearLayout
    private lateinit var fullStageKnobRoomTitle: TextView
    private lateinit var fullStageKnobDialView: RotaryVolumeDialView
    private lateinit var fullStageKnobMuteBtn: LinearLayout
    private lateinit var fullStageKnobMuteIcon: ImageView
    private lateinit var fullStageKnobMuteLabel: TextView
    private lateinit var fullStageKnobRoomList: LinearLayout
    private var fullStageKnobNormalizeBtn: TextView? = null
    private val fullStageKnobRoomRows = ArrayList<Triple<String, WaveVolumeBarView, TextView>>()
    private lateinit var fullStageClockTimeView: TextView
    private lateinit var fullStageClockDateView: TextView
    private lateinit var fullStageDrawerScrim: View
    private lateinit var fullStageLeftSheet: LinearLayout
    private lateinit var fullStageSpeakerList: LinearLayout
    private var fullStageBackdropSourceArt: Bitmap? = null
    private var currentFullStageBlurredBitmap: Bitmap? = null
    private var fullStageDisplayedElapsedSec: Int = 0
    private var fullStageCurrentDurationSec: Int = 0
    private var fullStageDisplayedPositionMs: Long = 0L
    private var fullStageCurrentDurationMs: Long = 0L
    private var fullStageCanSeek: Boolean = true
    private var isDraggingSeekBar: Boolean = false
    private var lastUserSeekMs: Long = 0L
    private val coverFlowCoordinator = CoverFlowQueueCoordinator()
    private var knobTwistActive: Boolean = false
    private var knobTwistLastAngleDeg: Float = 0f
    private var knobTwistFloatVol: Float = 0f
    private var knobTwistPivotX: Float = 0f
    private var knobTwistPivotY: Float = 0f
    private var knobTwistActivePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var knobTwistStartSpan: Float = 0f
    private var knobTwistAccumDeg: Float = 0f
    private var knobTwistStartedOnCard: Boolean = false
    private val twistRingHoldMs = 1_200L
    private val twistRingFadeMs = 250L
    private val knobOverlayIdleMs = 3_500L
    private val knobOverlayFadeMs = 250L
    private val twistRingAutoFadeRunnable = Runnable { fadeOutSonosTwistRing() }
    private val fullStageKnobAutoFadeRunnable = Runnable { fadeOutFullStageKnobOverlay() }

    internal enum class FullStagePanelMode { NONE, LYRICS, QUEUE }
    private var fullStagePanelMode: FullStagePanelMode = FullStagePanelMode.NONE
    private lateinit var fullStageCenterStageCol: LinearLayout
    private lateinit var fullStageHeroRow: LinearLayout
    private lateinit var fullStageSplitRow: LinearLayout
    private lateinit var fullStageLeftCol: LinearLayout
    private lateinit var fullStageMetaCol: LinearLayout
    private lateinit var fullStageSplitTitleView: TextView
    private lateinit var fullStageSplitArtistView: TextView
    private lateinit var fullStageRightPanel: FrameLayout
    private lateinit var fullStageSquareArtCard: FrameLayout
    private lateinit var fullStageSquareArtImage: ImageView
    private lateinit var fullStageLyricsScroll: android.widget.ScrollView
    private lateinit var fullStageLyricsContainer: LinearLayout
    private lateinit var fullStageLyricsStatus: TextView
    private lateinit var fullStageQueueScroll: android.widget.ScrollView
    private lateinit var fullStageQueueContainer: LinearLayout
    private lateinit var fullStageFavBtn: ImageView
    private lateinit var fullStageShuffleBtn: ImageView
    private lateinit var fullStagePrevBtn: ImageView
    private lateinit var fullStageNextBtn: ImageView
    private lateinit var fullStageRepeatBtn: ImageView
    private lateinit var fullStageLyricsBtn: ImageView
    private lateinit var fullStageQueueBtn: ImageView
    private lateinit var fullStageSplitBtn: TextView

    // Half-Screen Split Stage views (right 50% of screen while left 50% runs live photo slideshow)
    private lateinit var halfStageRoot: FrameLayout
    private lateinit var halfStageBackdropImageView: ImageView
    private lateinit var halfStagePrimaryGlow: View
    private lateinit var halfStageSecondaryGlow: View
    private lateinit var halfStageSourcePill: LinearLayout
    private lateinit var halfStageSourceDot: View
    private lateinit var halfStageSourceText: TextView
    private lateinit var halfStageExpandBtn: TextView
    private lateinit var halfStageMinimizeBtn: TextView
    private lateinit var halfArtStack: FrameLayout
    private lateinit var halfArtContainer: FrameLayout
    private lateinit var halfStagePrevPeek1: CoverFlowArtView
    private lateinit var halfStagePrevPeek2: CoverFlowArtView
    private lateinit var halfStageNextPeek1: CoverFlowArtView
    private lateinit var halfStageNextPeek2: CoverFlowArtView
    private lateinit var halfStageArtImageView: CoverFlowArtView
    private lateinit var halfStageVisualizer: AudioVisualizerView
    private lateinit var halfStageTitleView: TextView
    private lateinit var halfStageArtistView: TextView
    private lateinit var halfStageQualityBadge: TextView
    private lateinit var halfStageScrubberRow: LinearLayout
    private lateinit var halfStageElapsedText: TextView
    private lateinit var halfStageWaveSeekBar: SquigglySeekBarView
    private lateinit var halfStageDurationText: TextView
    private lateinit var halfStageFavBtn: ImageView
    private lateinit var halfStageShuffleBtn: ImageView
    private lateinit var halfStagePrevBtn: ImageView
    private lateinit var halfStagePlayBtn: ImageView
    private lateinit var halfStageNextBtn: ImageView
    private lateinit var halfStageRepeatBtn: ImageView
    private lateinit var halfStageVolumePill: LinearLayout
    private lateinit var halfStageVolumeMinusBtn: TextView
    private lateinit var halfStageVolumePctText: TextView
    private lateinit var halfStageVolumePlusBtn: TextView
    private var currentLyricsTrackKey: String = ""
    private var currentLyricsResult: LyricsClient.LyricsResult? = null
    private var currentLyricsLineViews: List<TextView> = emptyList()
    private var lastActiveLyricIndex: Int = -2
    private var lyricsFetchGen: Int = 0
    private var queueFetchGen: Int = 0
    private var lastQueueSyncedTitle: String = ""
    private val favoritePrefKey = "now_playing_favorites"
    private val localFavorites: MutableSet<String> by lazy {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        HashSet(prefs.getStringSet(favoritePrefKey, emptySet()) ?: emptySet())
    }

    private lateinit var pillExpandBtn: ImageView

    private var volumeDrawerOpen: Boolean = false
    private var mediaStageOpen: Boolean = false
    private var mediaStageFullScreen: Boolean = false
    private var mediaStageMode: MediaStageMode = MediaStageMode.PILL
    private var defaultMediaStageMode: MediaStageMode = MediaStageMode.HALF_SPLIT
    private var stageLaunchedAsSonosHub: Boolean = false
    private var wasPausedBeforeMediaStage: Boolean = false
    private var webOverlayOpen: Boolean = false
    private var wasPausedBeforeWebOverlay: Boolean = false
    private var pendingDeferredSlideSync: Boolean = false
    private var pendingHideNowPlayingCard: Boolean = false
    var onLaunchMusicAssistant: (() -> Unit)? = null
    var onLaunchSonos: (() -> Unit)? = null
    var onOpenSpeakerPicker: (() -> Unit)? = null
    var onOpenMusicLibrary: (() -> Unit)? = null
    var onDismissOverlaysRequested: (() -> Unit)? = null
    private var currentVolumePercent: Int = 50
    private var lastNonZeroVolume: Int = 50
    private var isVolumeMuted: Boolean = false
    private var isDraggingVolume: Boolean = false
    private var lastUserVolumeChangeMs: Long = 0L
    private var lastSentVolumeMs: Long = 0L
    private var lastAccentColor: Int = 0xFF1DB954.toInt()
    private var lastLaunchedMusicId: String = ""
    private var lastLaunchedMusicAtMs: Long = 0L
    private val volumeDrawerAutoCollapseRunnable = Runnable { setVolumeDrawerExpanded(false) }
    private lateinit var pauseHaIconBtn: ImageView
    private lateinit var pauseRemoteQrOverlay: FrameLayout
    private lateinit var pauseRemoteQrScreen: FullscreenQrScreen.Handle
    private lateinit var pauseRemoteQrImage: ImageView
    private lateinit var pauseRemoteQrSubtitle: TextView
    private lateinit var musicShortcutButton: LinearLayout
    private lateinit var musicShortcutsContainer: LinearLayout
    private lateinit var musicPickerOverlay: FrameLayout
    private lateinit var musicPickerList: LinearLayout
    private var musicPickerOpen: Boolean = false
    private val musicPickerAutoDismissRunnable = Runnable { dismissMusicPicker() }
    private val sendspinShortcutListener = object : SendspinManager.StateListener {
        override fun onSendspinStateChanged(connected: Boolean, state: com.sendspin.protocol.ClientState, serverName: String) {
            handler.post { updateOverlayShortcuts() }
        }
    }
    private lateinit var actionMenuExit: TextView
    private val nowPlayingHideRunnable = Runnable { hideNowPlaying() }
    private val stageProgressTick: Runnable = object : Runnable {
        override fun run() {
            val state = MediaMonitor.stateFlow.value.takeIf { it.title.isNotEmpty() || it.isPlaying } ?: lastMediaState ?: return
            if (!mediaStageOpen || (mediaStageMode != MediaStageMode.FULL && mediaStageMode != MediaStageMode.HALF_SPLIT)) return
            if (!MediaMonitor.shouldAdvanceProgressTicker(state.isPlaying, fullStageDisplayedPositionMs, fullStageCurrentDurationMs)) {
                syncStageScrubberUi()
                return
            }
            if (!isDraggingSeekBar && SystemClock.uptimeMillis() - lastUserSeekMs > 1800L) {
                fullStageDisplayedPositionMs = MediaMonitor.computeInterpolatedPositionMs(
                    isPlaying = state.isPlaying,
                    positionMs = state.positionMs,
                    durationMs = state.durationMs,
                    stateUpdatedAtMs = state.stateUpdatedAtMs,
                )
                fullStageDisplayedElapsedSec = (fullStageDisplayedPositionMs / 1000L).toInt()
                syncStageScrubberUi()
                if (fullStagePanelMode == FullStagePanelMode.LYRICS) {
                    updateActiveLyricHighlight(fullStageDisplayedPositionMs)
                }
            }
            if (MediaMonitor.shouldAdvanceProgressTicker(state.isPlaying, fullStageDisplayedPositionMs, fullStageCurrentDurationMs)) {
                val intervalMs = if (fullStagePanelMode == FullStagePanelMode.LYRICS) 300L else 1000L
                handler.postDelayed(this, intervalMs)
            }
        }
    }
    private val autoResumeRunnable: Runnable = object : Runnable {
        override fun run() {
            if (isOverlayPauseActive()) {
                handler.postDelayed(this, PAUSE_AUTO_RESUME_TIMEOUT_MS)
                return
            }
            Log.i(TAG, "Auto-resume safeguard triggered after 5min inactivity while paused")
            resumeSlideshow()
        }
    }
    private var isMediaIdleDismissScheduled = false
    private var isFullStageIdleDismissScheduled = false
    private val mediaIdleDismissRunnable = Runnable {
        isMediaIdleDismissScheduled = false
        if (lastMediaState?.isPlaying == true) return@Runnable
        if (mediaStageOpen) {
            // Defer pill dismissal until Full-Screen closes (or Full-Screen idle timer dismisses it)
            pendingHideNowPlayingCard = true
            return@Runnable
        }
        if (::nowPlayingCard.isInitialized && nowPlayingCard.visibility == View.VISIBLE) {
            MediaDiagnostics.record("MediaIdle", "pill_idle_dismiss", "src=${lastMediaState?.source}")
            clearStoppedMediaAndHidePill()
        }
    }
    private var musicLibraryOverlayVisible: Boolean = false
    var onMusicLibraryForceDismiss: (() -> Unit)? = null

    private val fullStageIdleDismissRunnable = Runnable {
        isFullStageIdleDismissScheduled = false
        if (musicLibraryOverlayVisible) return@Runnable
        if (mediaStageOpen && lastMediaState?.isPlaying != true) {
            MediaDiagnostics.record("MediaIdle", "full_stage_idle_dismiss", "sonosHub=$stageLaunchedAsSonosHub")
            clearStoppedMediaAndHidePill(dismissFullStage = true)
        }
    }

    private val keepOpenTimerState = NowPlayingStageController.KeepOpenTimerState()

    private fun isHoldTimerActive(): Boolean =
        keepOpenTimerState.mode == NowPlayingStageController.KeepOpenMode.PIN ||
            (keepOpenTimerState.mode != NowPlayingStageController.KeepOpenMode.AUTO && !keepOpenTimerState.shouldAutoClose())

    private fun clearStoppedMediaAndHidePill(dismissFullStage: Boolean = false) {
        if (dismissFullStage && isHoldTimerActive()) return
        val src = lastMediaState?.source ?: ""
        val pkg = lastMediaState?.packageName ?: ""
        hideNowPlaying(forceDismissStage = dismissFullStage)
        val origin = MediaMonitor.classifySource(src, pkg)
        if (origin == MediaMonitor.PlaybackOrigin.SONOS) {
            SonosMonitor.clearActiveSpeaker()
        } else if (origin == MediaMonitor.PlaybackOrigin.SPOTIFY) {
            CompanionAppInstaller.killSpotify(context)
        }
        MediaMonitor.clear()
    }

    private fun scheduleFullStageIdleDismissIfPaused(forceReset: Boolean = false) {
        if (musicLibraryOverlayVisible || !mediaStageOpen || lastMediaState?.isPlaying == true) {
            isFullStageIdleDismissScheduled = false
            handler.removeCallbacks(fullStageIdleDismissRunnable)
            return
        }
        if (isFullStageIdleDismissScheduled && !forceReset) return
        handler.removeCallbacks(fullStageIdleDismissRunnable)
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val idleTimeoutMs = prefs.getLong(
            ConfigReceiver.KEY_MEDIA_WIDGET_IDLE_TIMEOUT,
            ConfigReceiver.DEFAULT_MEDIA_WIDGET_IDLE_TIMEOUT
        )
        val fullStageTimeoutMs = computeFullStageIdleTimeoutMs(idleTimeoutMs, stageLaunchedAsSonosHub)
        if (fullStageTimeoutMs <= 0L) {
            isFullStageIdleDismissScheduled = false
            return
        }
        isFullStageIdleDismissScheduled = true
        handler.postDelayed(fullStageIdleDismissRunnable, fullStageTimeoutMs)
    }
    private var pixelShiftIndex = 0
    private val pixelShiftOffsets = arrayOf(
        Pair(0, 0),
        Pair(2, -2),
        Pair(-2, 2),
        Pair(3, 1),
        Pair(-1, -3),
        Pair(2, 3),
        Pair(-3, -1)
    )
    private val pixelShiftRunnable = object : Runnable {
        override fun run() {
            pixelShiftIndex = (pixelShiftIndex + 1) % pixelShiftOffsets.size
            val (dx, dy) = pixelShiftOffsets[pixelShiftIndex]
            val shiftX = Ui.dp(context, dx.toFloat()).toFloat()
            val shiftY = Ui.dp(context, dy.toFloat()).toFloat()

            // Shift media widget if active
            if (::nowPlayingCard.isInitialized && nowPlayingCard.visibility == View.VISIBLE) {
                nowPlayingCard.translationX = shiftX
                nowPlayingCard.translationY = shiftY
            }
            // Shift clock overlays to protect LCD panel from burn-in/ghosting during 200+ day continuous display
            if (clockBox.visibility == View.VISIBLE) {
                clockBox.translationX = clockDx * reqW + shiftX
                clockBox.translationY = clockDy * reqH + shiftY
            }
            handler.postDelayed(this, 900_000L) // every 15 minutes
        }
    }

    private fun resetAutoResumeTimer() {
        if (slideshowPaused) {
            handler.removeCallbacks(autoResumeRunnable)
            handler.postDelayed(autoResumeRunnable, PAUSE_AUTO_RESUME_TIMEOUT_MS)
        }
    }

    private fun animatePillNudge(dx: Float) {
        if (!::mediaPillRow.isInitialized) return
        mediaPillRow.animate().translationX(dx).setDuration(120).withEndAction {
            mediaPillRow.animate().translationX(0f).setDuration(120).start()
        }.start()
    }

    private fun animatePillPulse() {
        if (!::mediaPillRow.isInitialized) return
        mediaPillRow.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).withEndAction {
            mediaPillRow.animate().scaleX(1.0f).scaleY(1.0f).setDuration(160)
                .setInterpolator(OvershootInterpolator(1.2f)).start()
        }.start()
    }

    private fun updateMediaPaletteGlow(art: Bitmap?) {
        if (art == null) {
            if (::mediaPillRow.isInitialized) {
                (mediaPillRow.background as? GradientDrawable)?.setStroke(
                    Ui.dp(context, 1.4f),
                    0x3DFFFFFF
                )
            }
            if (::nowPlayingStageCard.isInitialized) {
                (nowPlayingStageCard.background as? GradientDrawable)?.setStroke(
                    Ui.dp(context, 1.4f),
                    0x3DFFFFFF
                )
            }
            return
        }
        loader.executor().execute {
            val extracted = AmbientColor.extract(art)
            val strokeColor = if (extracted != null) {
                (extracted and 0x00FFFFFF) or 0x8C000000.toInt()
            } else {
                0x3DFFFFFF
            }
            handler.post {
                if (::mediaPillRow.isInitialized) {
                    (mediaPillRow.background as? GradientDrawable)?.setStroke(
                        Ui.dp(context, 1.4f),
                        strokeColor
                    )
                }
                if (::nowPlayingStageCard.isInitialized) {
                    (nowPlayingStageCard.background as? GradientDrawable)?.setStroke(
                        Ui.dp(context, 1.4f),
                        strokeColor
                    )
                }
            }
        }
    }

    private val mediaListener = object : MediaMonitor.Listener {
        override fun onMediaStateChanged(state: MediaMonitor.State) {
            updateNowPlaying(state)
        }
    }
    private val shimmer: ShimmerView
    private val timeFmt: DateFormat
    private val bigTimeFmt: DateFormat
    private val dateFmt = SimpleDateFormat("EEE, MMM d", Locale.getDefault())
    private val bigDateFmt = SimpleDateFormat("EEE, d MMM", Locale.getDefault())
    private val monthYearFmt = SimpleDateFormat("MMM yyyy", Locale.getDefault())
    private var fahrenheit: Boolean = ConfigReceiver.DEFAULT_WEATHER_FAHRENHEIT
    private val nightTint: View // warm overlay that fades in at night (Ambient-EQ-lite)
    private val ambientGlow: View // edge vignette tinted to the photo's mood color
    private var weather: Weather.Now? = null // current reading; null until loaded
    private val moonDrawable: Drawable // blue crescent, clear nights
    private val handler = Handler(Looper.getMainLooper())
    private var reqW: Int
    private var reqH: Int
    private var screenPortrait: Boolean // screen taller than wide → pair/stack opposite axis

    // Smart-shuffle memory: ids shown recently (most-recent first) so a reshuffle
    // doesn't immediately replay them, and the last id to avoid a back-to-back repeat.
    private val recentIds = LinkedList<String>()
    private var lastShownId: String? = null
    private var shimmerHidden = false

    // History-aware navigation stack for deterministic back/forward browsing
    private val slideHistory = ArrayDeque<Int>(64)
    private val forwardHistory = ArrayDeque<Int>(64)
    private var isNavigatingHistory = false
    private var transitionDirection = 0 // -1: prev, 1: next, 0: default
    private lateinit var bottomControlDock: LinearLayout

    // User-tunable settings (read from prefs in the constructor; dynamically reloaded).
    private var intervalMs: Long = ConfigReceiver.DEFAULT_DELAY_MS // time each slide is held
    private var transitionDurationMs: Long = ConfigReceiver.DEFAULT_FADE_MS // transition animation duration
    private var transitionMode: String = ConfigReceiver.DEFAULT_TRANSITION // single selected slideshow transition mode
    private var use24Hour: Boolean = ConfigReceiver.DEFAULT_CLOCK_24H
    private var shuffle: Boolean = false // play photos in random order
    private var syncPortals: Boolean = ConfigReceiver.DEFAULT_SYNC_PORTALS // wall-clock sync across all Portals
    private var lastSyncEpochDay: Long = -1L
    private var recentFirst: Boolean = ConfigReceiver.DEFAULT_RECENT_FIRST // sort newest photos first
    private var forceDescending: Boolean = false // override shuffle to enforce strict reverse-chronological playback
    private var forceAddedOrder: Boolean = false // override shuffle to play newest-added slides first
    private var forceFreshMix: Boolean = false // preserve Fresh Mix interleaved deck order
    private var pairs: Boolean = ConfigReceiver.DEFAULT_PAIRS // pair two photos to fill the screen (side-by-side or stacked)
    private var kenBurns: Boolean = ConfigReceiver.DEFAULT_KEN_BURNS // cinematic slow pan + zoom while held
    private var showClock: Boolean = ConfigReceiver.DEFAULT_CLOCK // clock + weather overlay
    private var nightMode: Boolean = ConfigReceiver.DEFAULT_NIGHT // warm night dimming
    private var onThisDay: Boolean = ConfigReceiver.DEFAULT_ON_THIS_DAY // surface "N years ago today" memories
    private var captions: Boolean = ConfigReceiver.DEFAULT_CAPTIONS // photo date captions (lower-right)
    private var faceFraming: Boolean = ConfigReceiver.DEFAULT_FACE // bias Ken Burns toward detected faces
    private var ambientColor: Boolean = ConfigReceiver.DEFAULT_AMBIENT // tint chrome to each photo's palette
    private var enhance: Boolean = ConfigReceiver.DEFAULT_ENHANCE // on-device auto-levels + vibrance
    private var zoomFill: Boolean = ConfigReceiver.DEFAULT_ZOOM_FILL // single photos: crop to fill (vs whole photo + blurred fill).
                                  // Pairs always fill their half regardless.

    // Ken Burns animation state.
    private val rnd = Random()
    private var kbAnim: ValueAnimator? = null
    private var kbPath: KenBurns? = null
    private var enhanceFilter: ColorMatrixColorFilter? = null // per-slide, or null

    private var items: MutableList<Slide> = ArrayList()
    private var remote = false
    private var chromecastFallback = false
    private var index = 0
    private var curIsPair = false // current frame shows a paired (two-photo) composite
    private var consecutiveLoadFailures = 0
    private var pendingSkipRetry: Runnable? = null
    private val MAX_CONSECUTIVE_LOAD_FAILURES = 8
    private val FAST_SKIP_DELAY_MS = 150L

    internal var running = false
    private var slideshowPaused = false
    private var animGen = 0L
    private var onDismiss: Runnable? = null
    private var onSettings: Runnable? = null
    private var onOpenHomeAssistant: Runnable? = null
    private var clockOnly = false // low-light mode: black screen, clock only
    private var lastChimedHour = -1

    // Clock widget transform (long-press the clock to edit; drag to move, pinch to resize). dx/dy
    // are translation as a fraction of screen W/H; scale is a size multiplier. Persisted to prefs.
    private var editingClock = false
    private var clockDx = 0f
    private var clockDy = 0f
    private var clockScale = ConfigReceiver.DEFAULT_CLOCK_SCALE
    private var editingDate = false  // editing date/weather overlay
    private var dateDx = 0f
    private var dateDy = 0f
    private var dateScale = 1f
    private var clockOnlyDx = 0f
    private var clockOnlyDy = 0f
    private var clockOnlyScale = 1f
    private val actionMenuBackdrop: View

    // Battery status state.
    private var batteryLevel = -1
    private var batteryIsCharging = false
    private var batteryReceiverRegistered = false
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            batteryLevel = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            batteryIsCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                                status == BatteryManager.BATTERY_STATUS_FULL ||
                                plugged > 0
            updateClock()
        }
    }

    // Play/Pause Overlay View
    private lateinit var playButtonOverlay: FrameLayout
    private val actionMenuCard: LinearLayout
    private val actionMenuTitle: TextView
    private val actionMenuPauseResume: TextView
    private val actionMenuSettings: TextView
    private val actionMenuClose: TextView

    init {
        val dm = context.resources.displayMetrics
        reqW = if (dm.widthPixels > 0) dm.widthPixels else 1280
        reqH = if (dm.heightPixels > 0) dm.heightPixels else 800
        screenPortrait = reqH > reqW

        loadSettingsFromPrefs()
        val fontScale = Ui.fontScale(context)
        monthYearFmt.timeZone = TimeZone.getTimeZone("UTC")

        root.setBackgroundColor(Color.BLACK)
        // Pinch-resize and per-line transforms draw outside layout bounds; don't clip the overlay.
        root.clipChildren = false
        root.clipToPadding = false
        back = newImageView()
        front = newImageView()
        front.alpha = 0f

        val margin = Ui.dp(context, 28f)
        // Height the clock box (and, matching it, the photo-date caption) sit off the
        // bottom — so "2 months ago" lines up with the clock's "Sun, Jun 14" date line.
        val clockBottom = Ui.dp(context, 95f)

        // Gradient scrims so the white system-overlay pills (top) and our caption
        // text (bottom) stay legible over bright photos — per the Portal design rules.
        val topScrim = View(context)
        topScrim.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x99000000.toInt(), 0x00000000),
        )
        val tsp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, Ui.dp(context, 96f),
        )
        tsp.gravity = Gravity.TOP
        topScrim.layoutParams = tsp

        val bottomScrim = View(context)
        bottomScrim.background = GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(0xB3000000.toInt(), 0x00000000),
        )
        val bsp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, Ui.dp(context, 150f),
        )
        bsp.gravity = Gravity.BOTTOM
        bottomScrim.layoutParams = bsp

        // Loading / error hint / pause badge — high-contrast senior-friendly capsule at top center.
        status = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setShadowLayer(10f, 0f, 2f, Color.BLACK)
            gravity = Gravity.CENTER
            background = Ui.roundRect(0xDD1A1D24.toInt(), Ui.dp(context, 26f)).apply {
                setStroke(Ui.dp(context, 1.5f), 0x55FFFFFF)
            }
            val padH = Ui.dp(context, 28f)
            val padV = Ui.dp(context, 14f)
            setPadding(padH, padV, padH, padV)
            elevation = Ui.dp(context, 16f).toFloat()
            visibility = View.GONE
        }
        val sp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = Ui.dp(context, 28f)
        }
        status.layoutParams = sp

        // Lower-right: photo date / memories / location caption — floating directly over the photo like the clock widget.
        info = TextView(context).apply {
            setTextColor(0xFFF0F0F0.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setShadowLayer(8f, 0f, 1f, Color.BLACK)
        }
        val ip = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        )
        ip.gravity = Gravity.BOTTOM or Gravity.END
        ip.rightMargin = margin
        ip.bottomMargin = clockBottom // align with the clock's date line, not the screen edge
        info.layoutParams = ip

        // Bottom-left: a large clock with a "day, date · weather" line beneath it
        // (Nest/Portal photo-frame style). Time uses a clean, AM/PM-free format.
        timeFmt = SimpleDateFormat(
            if (use24Hour) "H:mm" else "h:mm",
            Locale.getDefault(),
        )
        bigTimeFmt = SimpleDateFormat(if (use24Hour) "HH:mm" else "h:mm a", Locale.getDefault())
        clock = TextView(context)
        clock.setTextColor(Color.WHITE)
        clock.typeface = Ui.clockFace(context) // match the Portal native clock
        clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 80f)
        clock.setShadowLayer(12f, 0f, 2f, Color.BLACK)
        clock.includeFontPadding = false
        val moonPx = Ui.dp(context, 22f)
        val md = BitmapDrawable(context.resources, Ui.crescent(moonPx, 0xFF5FA8FF.toInt()))
        md.setBounds(0, 0, moonPx, moonPx)
        moonDrawable = md
        dateLine = TextView(context)
        dateLine.setTextColor(0xFFF0F0F0.toInt())
        dateLine.typeface = Ui.medium(context)
        dateLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        dateLine.setShadowLayer(8f, 0f, 1f, Color.BLACK)
        clockBox = LinearLayout(context)
        clockBox.orientation = LinearLayout.VERTICAL
        clockBox.clipChildren = false
        clockBox.clipToPadding = false
        clockBox.addView(clock)
        clockBox.addView(dateLine)
        val cbp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        )
        cbp.gravity = Gravity.BOTTOM or Gravity.START
        cbp.leftMargin = margin
        cbp.bottomMargin = clockBottom // match the Portal home clock's height off the bottom
        clockBox.layoutParams = cbp

        // Instruction shown only while the clock is being moved/resized (long-press to enter).
        clockEditHint = TextView(context)
        clockEditHint.text = "Drag to move · pinch to resize · tap to finish"
        clockEditHint.setTextColor(0xFFF0F0F0.toInt())
        clockEditHint.typeface = Ui.medium(context)
        clockEditHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        clockEditHint.gravity = Gravity.CENTER_HORIZONTAL
        clockEditHint.setShadowLayer(8f, 0f, 1f, Color.BLACK)
        clockEditHint.visibility = View.GONE
        val cehp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
        )
        cehp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        cehp.topMargin = Ui.dp(context, 40f)
        clockEditHint.layoutParams = cehp

        // Warm overlay over the photo that fades in at night (Ambient-EQ-lite): the
        // image is dimmed by the window brightness and tinted cozy-warm here.
        nightTint = View(context)
        nightTint.setBackgroundColor(0xFFFF8A2A.toInt())
        nightTint.alpha = 0f
        nightTint.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )

        // Edge vignette tinted to each photo's mood color (Ambilight-for-photos).
        ambientGlow = View(context)
        ambientGlow.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        if (!ambientColor) {
            ambientGlow.visibility = View.GONE
        }

        // Shimmer over the dark first frame so it never looks "stuck" while loading.
        shimmer = ShimmerView(context)
        shimmer.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )

        broadcastBanner = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setShadowLayer(10f, 0f, 2f, Color.BLACK)
            gravity = Gravity.CENTER
            background = Ui.roundRect(0xA8000000.toInt(), Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 2f), 0xFFD4AF37.toInt())
            }
            setPadding(Ui.dp(context, 28f), Ui.dp(context, 14f), Ui.dp(context, 28f), Ui.dp(context, 14f))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
                val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
                prefs.edit().putBoolean("broadcast_dismissed_$todayStr", true)
                    .remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
                animate().alpha(0f).setDuration(400).withEndAction {
                    visibility = View.GONE
                    alpha = 1f
                }
            }
        }
        val bblp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        )
        bblp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        bblp.topMargin = Ui.dp(context, 28f)
        broadcastBanner.layoutParams = bblp

        if (!showClock) {
            clockBox.visibility = View.GONE
        }
        if (!captions) {
            info.visibility = View.GONE
        }

        actionMenuBackdrop = View(context).apply {
            setBackgroundColor(0xA0000000.toInt())
            visibility = View.GONE
            isClickable = true
            setOnClickListener { hideActionMenu() }
        }
        actionMenuCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 24f), Ui.dp(context, 22f), Ui.dp(context, 24f), Ui.dp(context, 22f))
            background = Ui.roundRect(0xFF12161E.toInt(), Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 1f), 0x2FFFFFFF)
            }
            visibility = View.GONE
        }
        actionMenuTitle = TextView(context).apply {
            text = "Slideshow menu"
            setTextColor(0xFFF0F0F0.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        actionMenuPauseResume = menuActionButton()
        actionMenuSettings = menuActionButton()
        actionMenuExit = menuActionButton().apply {
            text = "Exit Slideshow"
            setTextColor(0xFFFF453A.toInt())
            setOnClickListener {
                hideActionMenu()
                onDismiss?.run()
            }
        }
        actionMenuClose = menuActionButton()
        actionMenuPauseResume.setOnClickListener {
            if (slideshowPaused) resumeSlideshow() else pauseSlideshow()
            hideActionMenu()
        }
        actionMenuSettings.setOnClickListener {
            hideActionMenu()
            onSettings?.run()
        }
        actionMenuClose.setOnClickListener { hideActionMenu() }
        refreshActionMenuLabels()
        actionMenuCard.addView(actionMenuTitle)
        actionMenuCard.addView(menuSpacer(12))
        actionMenuCard.addView(actionMenuPauseResume)
        actionMenuCard.addView(menuSpacer(8))
        actionMenuCard.addView(actionMenuSettings)
        actionMenuCard.addView(menuSpacer(8))
        val actionMenuPrivacy = menuActionButton().apply {
            text = "🙈 Privacy"
            setOnClickListener {
                hideActionMenu()
                onRequestManualClockOnly?.invoke()
            }
        }
        actionMenuCard.addView(actionMenuPrivacy)
        actionMenuCard.addView(actionMenuExit)
        actionMenuCard.addView(menuSpacer(8))
        actionMenuCard.addView(actionMenuClose)
        val menuLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.CENTER
        }
        actionMenuCard.layoutParams = menuLp

        slideshowViewport.addView(back)
        slideshowViewport.addView(front)
        slideshowViewport.addView(ambientGlow)
        slideshowViewport.addView(nightTint)
        slideshowViewport.addView(shimmer)
        slideshowViewport.addView(topScrim)
        slideshowViewport.addView(bottomScrim)
        slideshowViewport.addView(status)
        slideshowViewport.addView(info)
        slideshowViewport.addView(broadcastBanner)
        slideshowViewport.addView(clockBox)
        val twistHost = object : FrameLayout(context) {
            private fun pointerAngleDeg(ev: MotionEvent): Float {
                val dx = ev.getX(1) - ev.getX(0)
                val dy = ev.getY(1) - ev.getY(0)
                return (kotlin.math.atan2(dy.toDouble(), dx.toDouble()) * 180.0 / kotlin.math.PI).toFloat()
            }

            private fun singlePointerAngleDeg(ev: MotionEvent, idx: Int): Float {
                val dx = ev.getX(idx) - knobTwistPivotX
                val dy = ev.getY(idx) - knobTwistPivotY
                return (kotlin.math.atan2(dy.toDouble(), dx.toDouble()) * 180.0 / kotlin.math.PI).toFloat()
            }

            private fun pointerSpan(ev: MotionEvent): Float {
                val dx = ev.getX(1) - ev.getX(0)
                val dy = ev.getY(1) - ev.getY(0)
                return kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            }

            private fun wrapAngleDelta(raw: Float): Float {
                var delta = raw
                if (delta > 180f) delta -= 360f
                if (delta < -180f) delta += 360f
                return delta
            }

            private fun isPointInView(view: View, x: Float, y: Float): Boolean {
                val loc = IntArray(2)
                view.getLocationOnScreen(loc)
                val rootLoc = IntArray(2)
                getLocationOnScreen(rootLoc)
                val left = (loc[0] - rootLoc[0]).toFloat()
                val top = (loc[1] - rootLoc[1]).toFloat()
                return x >= left && x <= left + view.width && y >= top && y <= top + view.height
            }

            private fun canStartVolumeTwist(): Boolean {
                if (editingClock || editingDate) return false
                return lastMediaState != null || SonosMonitor.hasDiscoveredSpeakers() || SendspinManager.isConnected
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (knobTwistActive) return true
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    knobTwistAccumDeg = 0f
                    knobTwistStartedOnCard = false
                    knobTwistActivePointerId = MotionEvent.INVALID_POINTER_ID
                } else if (ev.pointerCount == 2) {
                    if (!canStartVolumeTwist()) {
                        return super.onInterceptTouchEvent(ev)
                    }
                    val ang = pointerAngleDeg(ev)
                    val span = pointerSpan(ev)
                    if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                        knobTwistLastAngleDeg = ang
                        knobTwistAccumDeg = 0f
                        knobTwistStartSpan = span
                        knobTwistPivotX = (ev.getX(0) + ev.getX(1)) * 0.5f
                        knobTwistPivotY = (ev.getY(0) + ev.getY(1)) * 0.5f
                        knobTwistFloatVol = (if (isVolumeMuted) 0 else currentVolumePercent).toFloat()
                        knobTwistStartedOnCard = ::nowPlayingCard.isInitialized &&
                            nowPlayingCard.visibility == View.VISIBLE &&
                            !nowPlayingCard.lockPositionAndScale &&
                            isPointInView(nowPlayingCard, knobTwistPivotX, knobTwistPivotY)
                    } else if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                        val delta = wrapAngleDelta(ang - knobTwistLastAngleDeg)
                        knobTwistLastAngleDeg = ang
                        knobTwistAccumDeg += kotlin.math.abs(delta)
                        knobTwistPivotX = (ev.getX(0) + ev.getX(1)) * 0.5f
                        knobTwistPivotY = (ev.getY(0) + ev.getY(1)) * 0.5f
                        val shouldEngage = if (knobTwistStartedOnCard) {
                            val radialDelta = kotlin.math.abs(span - knobTwistStartSpan)
                            val avgRadius = maxOf(span * 0.5f, 1f)
                            val tangentialDelta = (knobTwistAccumDeg * kotlin.math.PI / 180.0).toFloat() * avgRadius
                            knobTwistAccumDeg > 10f && tangentialDelta > radialDelta * 1.5f
                        } else {
                            knobTwistAccumDeg > 10f
                        }
                        if (shouldEngage) {
                            knobTwistActive = true
                            knobTwistActivePointerId = MotionEvent.INVALID_POINTER_ID
                            showSonosTwistRing(knobTwistPivotX, knobTwistPivotY, span, ang)
                            return true
                        }
                    }
                } else if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    knobTwistActive = false
                    knobTwistAccumDeg = 0f
                    knobTwistStartedOnCard = false
                    knobTwistActivePointerId = MotionEvent.INVALID_POINTER_ID
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                if (knobTwistActive) {
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_MOVE -> {
                            if (ev.pointerCount >= 2) {
                                val ang = pointerAngleDeg(ev)
                                val delta = wrapAngleDelta(ang - knobTwistLastAngleDeg)
                                knobTwistLastAngleDeg = ang
                                knobTwistPivotX = (ev.getX(0) + ev.getX(1)) * 0.5f
                                knobTwistPivotY = (ev.getY(0) + ev.getY(1)) * 0.5f
                                knobTwistFloatVol = (knobTwistFloatVol + delta * 0.45f).coerceIn(0f, 100f)
                                onUserVolumeScrub(knobTwistFloatVol.toInt(), throttleMs = 120L)
                                updateSonosTwistRing(knobTwistPivotX, knobTwistPivotY, pointerSpan(ev), ang)
                                return true
                            } else if (ev.pointerCount == 1) {
                                val idx = if (knobTwistActivePointerId != MotionEvent.INVALID_POINTER_ID) {
                                    ev.findPointerIndex(knobTwistActivePointerId).takeIf { it >= 0 } ?: 0
                                } else {
                                    0
                                }
                                val ang = singlePointerAngleDeg(ev, idx)
                                val delta = wrapAngleDelta(ang - knobTwistLastAngleDeg)
                                knobTwistLastAngleDeg = ang
                                knobTwistFloatVol = (knobTwistFloatVol + delta * 0.45f).coerceIn(0f, 100f)
                                onUserVolumeScrub(knobTwistFloatVol.toInt(), throttleMs = 120L)
                                updateSonosTwistRing(knobTwistPivotX, knobTwistPivotY, knobTwistStartSpan, ang)
                                return true
                            }
                        }
                        MotionEvent.ACTION_POINTER_UP -> {
                            if (ev.pointerCount == 2) {
                                val remainIdx = if (ev.actionIndex == 0) 1 else 0
                                knobTwistActivePointerId = ev.getPointerId(remainIdx)
                                knobTwistLastAngleDeg = singlePointerAngleDeg(ev, remainIdx)
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            knobTwistActive = false
                            knobTwistAccumDeg = 0f
                            knobTwistStartedOnCard = false
                            knobTwistActivePointerId = MotionEvent.INVALID_POINTER_ID
                            commitUserVolume(knobTwistFloatVol.toInt())
                            scheduleSonosTwistRingFadeOut()
                            return true
                        }
                    }
                    return true
                }
                return super.onTouchEvent(ev)
            }
        }.apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(twistHost)

        twistHost.addView(slideshowViewport)

        twistHost.addView(clockEditHint)
        twistHost.addView(buildTouchOverlay())
        initPlayButton()
        initMusicShortcutsContainer()
        initMusicPickerOverlay()
        initNowPlaying()
        initNowPlayingStage()

        twistHost.addView(musicShortcutsContainer)
        twistHost.addView(nowPlayingCard)
        twistHost.addView(playButtonOverlay)
        twistHost.addView(actionMenuBackdrop)
        twistHost.addView(actionMenuCard)
        twistHost.addView(musicPickerOverlay)
        twistHost.addView(nowPlayingStageBackdrop)
        if (::fullStageKnobOverlay.isInitialized) {
            twistHost.addView(fullStageKnobOverlay)
        }
        sonosTwistRingView = SonosTwistRingView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        twistHost.addView(sonosTwistRingView)
        SendspinManager.addStateListener(sendspinShortcutListener)
        SonosMonitor.onSpeakersDiscovered = { handler.post { updateOverlayShortcuts() } }
        clockBox.post { applyClockTransformNow() } // apply saved position/size once laid out
        dateLine.post { applyDateTransformNow() } // apply saved date position/size once laid out

        // Run clock/night + weather + shimmer from the start so they're alive even
        // during the initial "Loading…" wait before the first photo arrives.
        startClock()
        startWeather()
        shimmer.startSweep()
        checkCustomMessage()
    }

    private fun createMusicShortcutButton(
        iconRes: Int,
        labelText: String,
        onClickAction: () -> Unit
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = Ui.roundRect(0x99121418.toInt(), Ui.dp(context, 23f)).apply {
            setStroke(Ui.dp(context, 1.2f), 0x4DFFFFFF)
        }
        alpha = 0.90f
        val padH = Ui.dp(context, 18f)
        val padV = Ui.dp(context, 11f)
        setPadding(padH, padV, padH, padV)
        minimumHeight = Ui.dp(context, 46f)
        elevation = Ui.dp(context, 6f).toFloat()
        clipToOutline = true
        isClickable = true
        isFocusable = true
        visibility = View.GONE

        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            val s = Ui.dp(context, 22f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                rightMargin = Ui.dp(context, 8f)
            }
        }

        val label = TextView(context).apply {
            text = labelText
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        }

        addView(icon)
        addView(label)

        setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> v.alpha = 1.0f
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.alpha = 0.90f
            }
            false
        }
        setOnClickListener { onClickAction() }
    }

    private fun createAccentShortcutPill(
        iconRes: Int,
        labelText: String,
        strokeColor: Int,
        iconTint: Int,
        onClickAction: () -> Unit,
    ): LinearLayout = createMusicShortcutButton(iconRes, labelText, onClickAction).apply {
        background = Ui.roundRect(0xB314171E.toInt(), Ui.dp(context, 23f)).apply {
            setStroke(Ui.dp(context, 1.3f), strokeColor)
        }
        (getChildAt(0) as? ImageView)?.setColorFilter(iconTint)
    }

    private fun dispatchWebShortcut(callback: (() -> Unit)?, fallbackAction: String) {
        if (callback != null) {
            callback()
        } else {
            context.sendBroadcast(Intent(fallbackAction).setPackage(context.packageName))
        }
    }

    private fun launchMusicAssistantUi() {
        lastLaunchedMusicId = "ma"
        lastLaunchedMusicAtMs = System.currentTimeMillis()
        val maItem = MediaReceivers.ALL_RECEIVERS.firstOrNull { it.id == "music_assistant_app" }
        if (maItem != null && MediaReceivers.isInstalled(context, maItem) && MediaReceivers.launch(context, maItem)) {
            IdleReclaimCoordinator.setYieldWindow()
            return
        }
        dispatchWebShortcut(onLaunchMusicAssistant, ConfigReceiver.ACTION_SHOW_MUSIC_ASSISTANT)
    }

    private fun launchSonosUi() {
        lastLaunchedMusicId = "sonos"
        lastLaunchedMusicAtMs = System.currentTimeMillis()
        if (SonosMonitor.hasDiscoveredSpeakers()) {
            openSonosQuickLauncher()
        } else {
            dispatchWebShortcut(onLaunchSonos, ConfigReceiver.ACTION_SHOW_SONOS)
        }
    }

    private fun openSonosQuickLauncher() {
        if (!::nowPlayingStageBackdrop.isInitialized || clockOnly) return
        MediaDiagnostics.record("SonosLauncher", "open_native_hub", "favs=${SonosMonitor.getCachedFavorites().size} q=${SonosMonitor.getCachedQueue().size}")
        stageLaunchedAsSonosHub = true
        if (!mediaStageOpen) {
            openNowPlayingStage(fullScreen = true)
        } else {
            switchMediaStageMode(fullScreen = true)
        }
        updateMediaStageFromState(lastMediaState ?: MediaMonitor.currentState)
    }

    private fun initMusicShortcutsContainer() {
        musicShortcutButton = createAccentShortcutPill(
            iconRes = R.drawable.ic_music,
            labelText = "Music",
            strokeColor = 0x52FFFFFF,
            iconTint = Color.WHITE,
        ) {
            openMusicPickerPopup()
        }
        musicShortcutsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            val scLp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                bottomMargin = Ui.dp(context, 24f)
                marginEnd = Ui.dp(context, 24f)
                rightMargin = Ui.dp(context, 24f)
            }
            layoutParams = scLp
            addView(musicShortcutButton)
        }
    }

    private fun initMusicPickerOverlay() {
        musicPickerOverlay = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0x99000000.toInt())
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { dismissMusicPicker() }
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val w = min((reqW * 0.78f).toInt().coerceAtLeast(Ui.dp(context, 320f)), Ui.dp(context, 440f))
            layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            background = Ui.roundRect(0xEE161922.toInt(), Ui.dp(context, 26f)).apply {
                setStroke(Ui.dp(context, 1.2f), 0x33FFFFFF)
            }
            setPadding(Ui.dp(context, 20f), Ui.dp(context, 18f), Ui.dp(context, 20f), Ui.dp(context, 20f))
            elevation = Ui.dp(context, 18f).toFloat()
            isClickable = true
        }
        val hdr = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Ui.dp(context, 14f)
            }
            addView(TextView(context).apply {
                text = "Play Music With"
                setTextColor(Color.WHITE)
                typeface = Ui.bold(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(context).apply {
                text = "✕"
                setTextColor(0xCCFFFFFF.toInt())
                typeface = Ui.bold(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER
                background = Ui.roundRect(0x26FFFFFF, Ui.dp(context, 16f))
                layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 32f), Ui.dp(context, 32f))
                isClickable = true
                setOnClickListener { dismissMusicPicker() }
            })
        }
        musicPickerList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        card.addView(hdr)
        card.addView(musicPickerList)
        musicPickerOverlay.addView(card)
    }

    private fun currentMusicSources(): List<MusicSourceOption> {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val hasExplicitMaUrl = !(prefs.getString(ConfigReceiver.KEY_MA_URL, ConfigReceiver.DEFAULT_MA_URL).isNullOrBlank())
        val sendspinHost = SendspinManager.activeServerHost()
            ?: prefs.getString(ConfigReceiver.KEY_SENDSPIN_HOST, ConfigReceiver.DEFAULT_SENDSPIN_HOST)
        val haUrl = prefs.getString(ConfigReceiver.KEY_HA_URL, ConfigReceiver.DEFAULT_HA_URL)
        val maEndpointResolved = SendspinManager.resolveMusicAssistantWebUrl(
            explicitMaUrl = prefs.getString(ConfigReceiver.KEY_MA_URL, ConfigReceiver.DEFAULT_MA_URL),
            sendspinHostOrUrl = sendspinHost,
            haUrl = haUrl
        )
        return resolveAvailableMusicSources(
            sonosEnabled = prefs.getBoolean(ConfigReceiver.KEY_SONOS_SHORTCUT, ConfigReceiver.DEFAULT_SONOS_SHORTCUT),
            sonosSpeakerCount = SonosMonitor.getSpeakersSnapshot().size,
            sonosGroupLabel = SonosMonitor.getActiveGroupLabel(),
            maEnabled = prefs.getBoolean(ConfigReceiver.KEY_MA_SHORTCUT, ConfigReceiver.DEFAULT_MA_SHORTCUT),
            sendspinConnected = SendspinManager.isConnected,
            sendspinServerName = SendspinManager.connectedServerName,
            hasMaEndpoint = hasExplicitMaUrl || !maEndpointResolved.isNullOrBlank(),
            spotifyEnabled = prefs.getBoolean(ConfigReceiver.KEY_SPOTIFY_SHORTCUT, ConfigReceiver.DEFAULT_SPOTIFY_SHORTCUT),
            spotifyInstalled = CompanionAppInstaller.isSpotifyInstalled(context),
        )
    }

    private fun openMusicPickerPopup() {
        if (!::musicPickerOverlay.isInitialized || clockOnly) return
        val sources = currentMusicSources()
        if (sources.isEmpty()) {
            updateOverlayShortcuts()
            return
        }
        musicPickerList.removeAllViews()
        sources.forEachIndexed { idx, opt ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = Ui.roundRect(0x1EFFFFFF, Ui.dp(context, 16f)).apply {
                    setStroke(Ui.dp(context, 1f), (opt.accentColor and 0x00FFFFFF) or 0x55000000)
                }
                setPadding(Ui.dp(context, 14f), Ui.dp(context, 12f), Ui.dp(context, 16f), Ui.dp(context, 12f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx < sources.lastIndex) bottomMargin = Ui.dp(context, 10f)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dismissMusicPicker()
                    lastLaunchedMusicId = opt.id
                    lastLaunchedMusicAtMs = System.currentTimeMillis()
                    when (opt.id) {
                        "sonos" -> launchSonosUi()
                        "ma" -> launchMusicAssistantUi()
                        "spotify" -> if (!CompanionAppInstaller.launchSpotify(context)) {
                            MediaMonitor.launchApp(context)
                        }
                    }
                }
            }
            val iconBox = FrameLayout(context).apply {
                val boxSize = Ui.dp(context, 42f)
                layoutParams = LinearLayout.LayoutParams(boxSize, boxSize).apply {
                    marginEnd = Ui.dp(context, 14f)
                    rightMargin = Ui.dp(context, 14f)
                }
                background = Ui.roundRect((opt.accentColor and 0x00FFFFFF) or 0x29000000, Ui.dp(context, 12f))
                addView(ImageView(context).apply {
                    setImageResource(opt.iconRes)
                    setColorFilter(opt.accentColor)
                    layoutParams = FrameLayout.LayoutParams(Ui.dp(context, 22f), Ui.dp(context, 22f), Gravity.CENTER)
                })
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(context).apply {
                    text = opt.title
                    setTextColor(Color.WHITE)
                    typeface = Ui.bold(context)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
                })
                addView(TextView(context).apply {
                    text = opt.subtitle
                    setTextColor(0xB8FFFFFF.toInt())
                    typeface = Ui.medium(context)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            val chevron = TextView(context).apply {
                text = "›"
                setTextColor(0x88FFFFFF.toInt())
                typeface = Ui.bold(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            }
            row.addView(iconBox)
            row.addView(textCol)
            row.addView(chevron)
            applySpringTouch(row)
            musicPickerList.addView(row)
        }
        musicPickerOpen = true
        musicPickerOverlay.bringToFront()
        musicPickerOverlay.alpha = 0f
        musicPickerOverlay.visibility = View.VISIBLE
        musicPickerOverlay.animate().alpha(1f).setDuration(180).start()
        handler.removeCallbacks(musicPickerAutoDismissRunnable)
        handler.postDelayed(musicPickerAutoDismissRunnable, 20_000L)
    }

    private fun dismissMusicPicker() {
        handler.removeCallbacks(musicPickerAutoDismissRunnable)
        musicPickerOpen = false
        if (::musicPickerOverlay.isInitialized && musicPickerOverlay.visibility == View.VISIBLE) {
            musicPickerOverlay.animate().alpha(0f).setDuration(150).withEndAction {
                musicPickerOverlay.visibility = View.GONE
                musicPickerOverlay.alpha = 1f
            }.start()
        }
    }

    /**
     * Updates visibility of the unified bottom-right "Music" pill:
     * visible whenever at least one music source is available on the network / device,
     * slideshow is not in clock-only mode, and no media pill is active.
     */
    fun updateOverlayShortcuts() {
        val isMediaActive = (lastMediaState?.isPlaying == true) ||
            (::nowPlayingCard.isInitialized && nowPlayingCard.visibility == View.VISIBLE)

        val shouldShowMusic = !clockOnly && !isMediaActive && !mediaStageOpen && currentMusicSources().isNotEmpty()
        if (::musicShortcutButton.isInitialized) {
            musicShortcutButton.visibility = if (shouldShowMusic) View.VISIBLE else View.GONE
            musicShortcutButton.alpha = 0.94f
        }
        if (::musicShortcutsContainer.isInitialized) {
            musicShortcutsContainer.visibility = if (shouldShowMusic) View.VISIBLE else View.GONE
            if (shouldShowMusic) {
                musicShortcutsContainer.bringToFront()
            }
        }
        if (!shouldShowMusic && musicPickerOpen) {
            dismissMusicPicker()
        }
    }

    /**
     * PinchableMediaCard intercepts 2-finger pinch gestures to scale the Media Widget
     * directly in real-time without interfering with button taps (play/pause, seek, art).
     */
    private fun createSleekSliderDrawable(context: Context, accentColor: Int, heightDp: Float = 5f): LayerDrawable {
        val h = Ui.dp(context, heightDp)
        val bg = GradientDrawable().apply {
            setColor(0x33FFFFFF)
            cornerRadius = h / 2f
            setSize(-1, h)
        }
        val prog = GradientDrawable().apply {
            setColor(accentColor)
            cornerRadius = h / 2f
            setSize(-1, h)
        }
        val clipProg = ClipDrawable(prog, Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(bg, clipProg)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    private fun createSleekThumb(context: Context, sizeDp: Float = 14f): GradientDrawable {
        val s = Ui.dp(context, sizeDp)
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
            setSize(s, s)
        }
    }

    private fun formatTime(ms: Long): String {
        val sec = (ms / 1000) % 60
        val min = (ms / 1000) / 60
        return String.format(Locale.getDefault(), "%d:%02d", min, sec)
    }

    /**
     * PinchableMediaCard intercepts 2-finger pinch gestures to scale the Media Widget
     * and 1-finger drag gestures for free-flowing positioning across the display.
     * Double-tap snaps back to default docked bottom-right corner.
     */
    private inner class PinchableMediaCard(c: Context) : LinearLayout(c) {
        var onScaleFactorChanged: ((factor: Float) -> Unit)? = null
        var onScaleEnd: (() -> Unit)? = null
        var onCardTapped: (() -> Unit)? = null

        fun resetPosition(animated: Boolean = true) {
            isDragging = false
            if (animated) {
                animate()
                    .translationX(0f)
                    .translationY(0f)
                    .setDuration(280)
                    .setInterpolator(OvershootInterpolator(1.1f))
                    .start()
            } else {
                translationX = 0f
                translationY = 0f
            }
        }

        var lockPositionAndScale: Boolean = false
        private var isPinching = false
        private var initialRawX = 0f
        private var initialRawY = 0f
        private var initialTranslationX = 0f
        private var initialTranslationY = 0f
        private var isDragging = false
        private var touchInVolumeDrawer = false
        private var lastTapUpTime = 0L
        private val touchSlop = ViewConfiguration.get(c).scaledTouchSlop.toFloat()

        private val scaleDetector = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isPinching = true
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (lockPositionAndScale) return true
                val factor = detector.scaleFactor
                if (factor > 0f && !factor.isNaN() && !factor.isInfinite()) {
                    onScaleFactorChanged?.invoke(factor)
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinching = false
                onScaleEnd?.invoke()
            }
        })

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.pointerCount >= 2) {
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            scaleDetector.onTouchEvent(ev)
            if (scaleDetector.isInProgress || isPinching) {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    return true
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (isPinching || scaleDetector.isInProgress) return true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialRawX = ev.rawX
                    initialRawY = ev.rawY
                    initialTranslationX = translationX
                    initialTranslationY = translationY
                    isDragging = false
                    touchInVolumeDrawer = false
                    if (::volumePillRow.isInitialized && volumePillRow.visibility == View.VISIBLE) {
                        val r = Rect()
                        volumePillRow.getHitRect(r)
                        if (r.contains(ev.x.toInt(), ev.y.toInt())) {
                            touchInVolumeDrawer = true
                            resetVolumeDrawerAutoCollapse()
                            return false
                        }
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (touchInVolumeDrawer) return false
                    val dx = ev.rawX - initialRawX
                    val dy = ev.rawY - initialRawY
                    val absDx = Math.abs(dx)
                    val absDy = Math.abs(dy)
                    // Vertical movement (pulling up onto the screen) intercepts for dragging!
                    // Horizontal movement lets mediaPillRow handle swipe-to-skip.
                    if (absDy > touchSlop && absDy > absDx * 1.15f) {
                        isDragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touchInVolumeDrawer = false
                }
            }
            return isDragging
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (isPinching || scaleDetector.isInProgress) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialRawX = event.rawX
                    initialRawY = event.rawY
                    initialTranslationX = translationX
                    initialTranslationY = translationY
                    isDragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialRawX
                    val dy = event.rawY - initialRawY
                    if (!isDragging) {
                        if (Math.abs(dy) > touchSlop && Math.abs(dy) > Math.abs(dx) * 1.15f) {
                            isDragging = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    if (isDragging) {
                        var targetTx = initialTranslationX + dx
                        var targetTy = initialTranslationY + dy
                        val pView = parent as? View
                        if (pView != null && pView.width > 0 && pView.height > 0) {
                            val margin = Ui.dp(context, 24f).toFloat()
                            val cardScaledW = width * scaleX
                            val cardScaledH = height * scaleY
                            val maxDragLeft = -(pView.width.toFloat() - cardScaledW - margin * 2f)
                            val maxDragUp = -(pView.height.toFloat() - cardScaledH - margin * 2f)
                            targetTx = targetTx.coerceIn(maxDragLeft.coerceAtMost(0f), margin * 0.5f)
                            targetTy = targetTy.coerceIn(maxDragUp.coerceAtMost(0f), margin * 0.5f)
                        }
                        translationX = targetTx
                        translationY = targetTy
                        return true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        isDragging = false
                        return true
                    }
                    val now = SystemClock.uptimeMillis()
                    if (now - lastTapUpTime < 350) {
                        animate().translationX(0f).translationY(0f).setDuration(280)
                            .setInterpolator(OvershootInterpolator(1.1f)).start()
                        lastTapUpTime = 0L
                        return true
                    }
                    lastTapUpTime = now
                    val dx = Math.abs(event.rawX - initialRawX)
                    val dy = Math.abs(event.rawY - initialRawY)
                    if (dx < touchSlop && dy < touchSlop) {
                        onCardTapped?.invoke()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                }
            }
            return true
        }
    }

    private fun isPackageInstalled(pkg: String): Boolean = try {
        context.packageManager.getLaunchIntentForPackage(pkg) != null
    } catch (_: Exception) {
        false
    }

    private fun currentExternalPlayerTarget(state: MediaMonitor.State? = lastMediaState): ExternalPlayerTarget? {
        val src = state?.source ?: ""
        val pkg = state?.packageName ?: ""
        val sub = state?.subLabel ?: ""
        val origin = MediaMonitor.classifySource(src, pkg)
        val launcherValid = lastLaunchedMusicId.isNotEmpty() &&
            (System.currentTimeMillis() - lastLaunchedMusicAtMs) <= LAUNCHER_CONTEXT_TTL_MS
        val recentLauncher = if (launcherValid) lastLaunchedMusicId else ""
        return resolveExternalPlayerTarget(
            origin = origin,
            subLabel = sub,
            lastLaunchedMusicId = recentLauncher,
            sonosAppInstalled = isPackageInstalled("com.sonos.acr2") || isPackageInstalled("com.sonos.acr"),
            spotifyInstalled = CompanionAppInstaller.isSpotifyInstalled(context),
        )
    }

    private fun externalAppLabelForSource(state: MediaMonitor.State?): String? =
        currentExternalPlayerTarget(state)?.label

    private fun launchExternalPlayerForSource() {
        if (stageLaunchedAsSonosHub) {
            if (onOpenMusicLibrary != null && SonosMonitor.hasDiscoveredSpeakers()) {
                scheduleFullStageIdleDismissIfPaused(forceReset = true)
                onOpenMusicLibrary?.invoke()
                return
            }
            dismissMediaStage(immediate = true)
            if (isPackageInstalled("com.sonos.acr2") || isPackageInstalled("com.sonos.acr")) {
                MediaMonitor.launchApp(context)
            } else {
                dispatchWebShortcut(onLaunchSonos, ConfigReceiver.ACTION_SHOW_SONOS)
            }
            return
        }
        val target = currentExternalPlayerTarget(lastMediaState)
        if (target?.id == "sonos" && onOpenMusicLibrary != null && SonosMonitor.hasDiscoveredSpeakers()) {
            scheduleFullStageIdleDismissIfPaused(forceReset = true)
            onOpenMusicLibrary?.invoke()
            return
        }
        dismissMediaStage(immediate = true)
        when (target?.id) {
            "ma" -> launchMusicAssistantUi()
            "sonos" -> if (isPackageInstalled("com.sonos.acr2") || isPackageInstalled("com.sonos.acr")) {
                MediaMonitor.launchApp(context)
            } else {
                dispatchWebShortcut(onLaunchSonos, ConfigReceiver.ACTION_SHOW_SONOS)
            }
            "spotify" -> if (!CompanionAppInstaller.launchSpotify(context)) {
                MediaMonitor.launchApp(context)
            }
            else -> MediaMonitor.launchApp(context)
        }
    }

    fun openFullScreenNowPlaying(isSendspin: Boolean, roomName: String, volume: Int?) {
        if (!::fullStageRoot.isInitialized) return
        if (!isSendspin && lastMediaState?.isPlaying != true) {
            stageLaunchedAsSonosHub = true
        }
        refreshNowPlayingStageForSelectedSpeaker(
            isSendspin = isSendspin,
            roomName = roomName,
            volume = volume,
        )
        if (!mediaStageOpen) {
            openNowPlayingStage(fullScreen = true)
        } else if (!mediaStageFullScreen) {
            switchMediaStageMode(true)
        }
    }

    private fun resolveSonosRoomPillLabel(fallbackRoomName: String = ""): String {
        val groupLabel = SonosMonitor.getActiveGroupLabel().takeIf { it.isNotBlank() && !it.equals("Sonos", ignoreCase = true) }
        if (groupLabel != null) return groupLabel
        val fallback = fallbackRoomName.trim().takeIf { it.isNotBlank() && !it.equals("Sonos", ignoreCase = true) }
        if (fallback != null) return fallback
        val firstSpk = SonosMonitor.getSpeakersSnapshot().firstOrNull { !it.invisible }
        return firstSpk?.roomName?.takeIf { it.isNotBlank() } ?: "Sonos"
    }

    private fun formatSonosHeaderPill(roomLabel: String, subQuality: String = "Sonos"): String {
        val cleanRoom = roomLabel.trim().ifEmpty { "Sonos" }
        val cleanSub = subQuality.trim()
        return if (cleanSub.isNotEmpty() && !cleanRoom.equals(cleanSub, ignoreCase = true) && !cleanRoom.contains(cleanSub, ignoreCase = true)) {
            "$cleanRoom · $cleanSub ▾"
        } else {
            "$cleanRoom ▾"
        }
    }

    private fun resolveCurrentSonosSubLabel(state: MediaMonitor.State?): String {
        if (state == null) return "Sonos"
        val sub = state.subLabel.trim()
        if (sub.isNotEmpty()) return sub
        if (isMusicAssistantPlayback(state, lastLaunchedMusicId)) return "Music Assistant"
        return ""
    }

    fun refreshNowPlayingStageForSelectedSpeaker(isSendspin: Boolean, roomName: String, volume: Int?) {
        if (!::fullStageRoot.isInitialized) return
        val pillLabel = if (isSendspin) {
            "Sendspin · Music Assistant ▾"
        } else {
            val label = resolveSonosRoomPillLabel(roomName)
            val sub = resolveCurrentSonosSubLabel(MediaMonitor.currentState.takeIf { it.title.isNotEmpty() || it.isPlaying } ?: lastMediaState)
            formatSonosHeaderPill(label, sub)
        }
        fullStageSourceText.text = pillLabel
        if (::halfStageSourceText.isInitialized) {
            halfStageSourceText.text = pillLabel
        }
        if (volume != null && volume >= 0) {
            currentVolumePercent = volume.coerceIn(0, 100)
            syncVolumeUi()
        }
        scheduleFullStageIdleDismissIfPaused(forceReset = true)
        updateMediaStageFromState(MediaMonitor.currentState)
    }

    fun isSonosActiveContext(): Boolean {
        if (stageLaunchedAsSonosHub) return true
        val state = lastMediaState ?: MediaMonitor.currentState
        return MediaMonitor.classifySource(state.source, state.packageName) == MediaMonitor.PlaybackOrigin.SONOS
    }

    fun setMusicLibraryOverlayVisible(visible: Boolean) {
        musicLibraryOverlayVisible = visible
        if (visible) {
            isFullStageIdleDismissScheduled = false
            handler.removeCallbacks(fullStageIdleDismissRunnable)
        } else {
            scheduleFullStageIdleDismissIfPaused(forceReset = true)
        }
    }

    fun isMusicLibraryOverlayVisible(): Boolean = musicLibraryOverlayVisible

    fun notifyOverlayInteraction() {
        scheduleFullStageIdleDismissIfPaused(forceReset = true)
    }

    fun syncNowPlayingGroupLabelAndVolume(roomName: String, volume: Int?) {
        if (!::fullStageRoot.isInitialized) return
        val label = resolveSonosRoomPillLabel(roomName)
        if (label.isNotBlank()) {
            val sub = resolveCurrentSonosSubLabel(lastMediaState ?: MediaMonitor.currentState)
            val pillLabel = formatSonosHeaderPill(label, sub)
            fullStageSourceText.text = pillLabel
            if (::halfStageSourceText.isInitialized) {
                halfStageSourceText.text = pillLabel
            }
        }
        if (volume != null && volume >= 0) {
            currentVolumePercent = volume.coerceIn(0, 100)
            syncVolumeUi()
        }
    }

    fun isOverlayPauseActive(): Boolean = (mediaStageOpen && mediaStageMode == MediaStageMode.FULL) || webOverlayOpen

    private fun suspendSlideshowForOverlay() {
        ++animGen // cancel any in-flight bitmap load before it can transition or restart Ken Burns
        front.animate().cancel()
        back.animate().cancel()
        front.alpha = 0f
        cancelPendingSkipRetry()
        handler.removeCallbacks(autoTick)
        if (kbAnim?.isRunning == true) {
            kbAnim?.pause()
        }
    }

    private fun maybeResumeSlideshowFromOverlay() {
        if (isOverlayPauseActive() || !running || slideshowPaused || clockOnly) return
        if (pendingDeferredSlideSync) {
            pendingDeferredSlideSync = false
            if (items.isNotEmpty()) {
                showImmediate(index.coerceIn(0, items.lastIndex))
            }
            return
        }
        if (kbAnim?.isPaused == true) {
            kbAnim?.resume()
        }
        scheduleAuto()
    }

    fun setWebOverlayPaused(open: Boolean) {
        if (webOverlayOpen == open) return
        webOverlayOpen = open
        if (open) {
            wasPausedBeforeWebOverlay = slideshowPaused
            suspendSlideshowForOverlay()
        } else if (!wasPausedBeforeWebOverlay) {
            maybeResumeSlideshowFromOverlay()
        }
    }

    private fun initNowPlaying() {
        nowPlayingCard = PinchableMediaCard(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            visibility = View.GONE
            clipToOutline = false
            clipChildren = false
            isClickable = true
            onScaleFactorChanged = { factor ->
                mediaWidgetScale = (mediaWidgetScale * factor).coerceIn(
                    ConfigReceiver.MIN_MEDIA_WIDGET_SCALE,
                    ConfigReceiver.MAX_MEDIA_WIDGET_SCALE
                )
                applyMediaWidgetScale()
            }
            onScaleEnd = {
                persistMediaWidgetScale()
            }
            onCardTapped = {
                openDefaultMediaStage()
            }
        }

        val pillGestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                openDefaultMediaStage()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                MediaMonitor.playPause(context)
                animatePillPulse()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null) return false
                val diffX = e2.x - e1.x
                val diffY = e2.y - e1.y
                if (Math.abs(diffX) > Math.abs(diffY) && Math.abs(diffX) > Ui.dp(context, 26f) && Math.abs(velocityX) > 150) {
                    if (diffX < 0) {
                        MediaMonitor.next(context)
                        animatePillNudge(-Ui.dp(context, 10f).toFloat())
                    } else {
                        MediaMonitor.prev(context)
                        animatePillNudge(Ui.dp(context, 10f).toFloat())
                    }
                    return true
                }
                return false
            }
        })

        var pillDownX = 0f
        var pillDownY = 0f
        var pillSwiped = false

        mediaPillRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipToOutline = true
            isClickable = true
            isFocusable = true
            setOnTouchListener { _, event ->
                val rectPlay = Rect()
                if (::pillPlayBtn.isInitialized) pillPlayBtn.getHitRect(rectPlay)
                val rectExpand = Rect()
                if (::pillExpandBtn.isInitialized) pillExpandBtn.getHitRect(rectExpand)
                val rectVol = Rect()
                if (::pillVolumeBtn.isInitialized) pillVolumeBtn.getHitRect(rectVol)
                val rectArt = Rect()
                if (::pillArtImageView.isInitialized) pillArtImageView.getHitRect(rectArt)
                val x = event.x.toInt()
                val y = event.y.toInt()
                if (rectPlay.contains(x, y) || rectExpand.contains(x, y) || rectVol.contains(x, y) || rectArt.contains(x, y)) {
                    false
                } else {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            pillDownX = event.rawX
                            pillDownY = event.rawY
                            pillSwiped = false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = event.rawX - pillDownX
                            val dy = event.rawY - pillDownY
                            if (!pillSwiped && Math.abs(dx) > Ui.dp(context, 24f) && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                                pillSwiped = true
                                parent?.requestDisallowInterceptTouchEvent(true)
                                if (dx < 0) {
                                    MediaMonitor.next(context)
                                    animatePillNudge(-Ui.dp(context, 10f).toFloat())
                                } else {
                                    MediaMonitor.prev(context)
                                    animatePillNudge(Ui.dp(context, 10f).toFloat())
                                }
                            }
                        }
                    }
                    pillGestureDetector.onTouchEvent(event)
                    true
                }
            }
        }

        pillArtImageView = ImageView(context).apply {
            val s = Ui.dp(context, 40f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                marginEnd = Ui.dp(context, 10f)
                rightMargin = Ui.dp(context, 10f)
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.ic_music)
            background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, 20f))
            clipToOutline = true
            setOnClickListener {
                openDefaultMediaStage()
            }
        }

        val pillMetaBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(context, 132f),
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = Ui.dp(context, 8f)
                rightMargin = Ui.dp(context, 8f)
            }
        }

        pillTitleView = ContinuousMarqueeTextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            text = "Now Playing"
        }

        pillArtistView = ContinuousMarqueeTextView(context).apply {
            setTextColor(0xE6FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setShadowLayer(4f, 0f, 1f, 0x80000000.toInt())
            text = "Audio Playback"
        }

        pillMetaBox.addView(pillTitleView)
        pillMetaBox.addView(pillArtistView)

        pillVisualizer = AudioVisualizerView(context, barCount = 4).apply {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = Ui.dp(context, 8f)
                rightMargin = Ui.dp(context, 8f)
            }
            layoutParams = lp
        }

        pillVolumeBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_volume_up)
            setColorFilter(Color.WHITE)
            val s = Ui.dp(context, 32f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                marginEnd = Ui.dp(context, 6f)
                rightMargin = Ui.dp(context, 6f)
            }
            val p = Ui.dp(context, 7f)
            setPadding(p, p, p, p)
            background = Ui.roundRect(0x26FFFFFF, Ui.dp(context, 16f)).apply {
                setStroke(Ui.dp(context, 1f), 0x2BFFFFFF)
            }
            clipToOutline = true
            isClickable = true
            isFocusable = true
            setOnClickListener {
                setVolumeDrawerExpanded(!volumeDrawerOpen)
            }
        }

        pillExpandBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_fullscreen)
            setColorFilter(Color.WHITE)
            val s = Ui.dp(context, 32f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                marginEnd = Ui.dp(context, 8f)
                rightMargin = Ui.dp(context, 8f)
            }
            val p = Ui.dp(context, 7f)
            setPadding(p, p, p, p)
            background = Ui.roundRect(0x26FFFFFF, Ui.dp(context, 16f)).apply {
                setStroke(Ui.dp(context, 1f), 0x4DFF6B35.toInt())
            }
            clipToOutline = true
            isClickable = true
            isFocusable = true
            setOnClickListener {
                openDefaultMediaStage()
            }
        }

        pillPlayBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_play)
            setColorFilter(Color.BLACK)
            val s = Ui.dp(context, 36f)
            layoutParams = LinearLayout.LayoutParams(s, s)
            val p = Ui.dp(context, 8f)
            setPadding(p, p, p, p)
            background = Ui.roundRect(Color.WHITE, Ui.dp(context, 18f))
            clipToOutline = true
            elevation = Ui.dp(context, 4f).toFloat()
            setOnClickListener {
                MediaMonitor.playPause(context)
            }
        }

        mediaPillRow.addView(pillArtImageView)
        mediaPillRow.addView(pillMetaBox)
        mediaPillRow.addView(pillVisualizer)
        mediaPillRow.addView(pillVolumeBtn)
        mediaPillRow.addView(pillPlayBtn)

        // Slim same-width glass volume slider pill floating above mediaPillRow
        volumeDrawerMuteBtn = createMuteButton(sizeDp = 28f, padDp = 6f)
        volumeDrawerSeekBar = createWaveVolumeBar()
        volumeDrawerPctText = TextView(context).apply {
            setTextColor(0xF2FFFFFF.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 36f), LinearLayout.LayoutParams.WRAP_CONTENT)
            text = "50%"
        }
        volumePillRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipToOutline = true
            isClickable = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = Ui.dp(context, 8f)
            }
            addView(volumeDrawerMuteBtn)
            addView(volumeDrawerSeekBar)
            addView(volumeDrawerPctText)
        }

        // Keep slim glass volume bar matched to the exact rendered width of mediaPillRow
        mediaPillRow.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val targetW = right - left
            if (targetW > 0 && ::volumePillRow.isInitialized) {
                val vlp = volumePillRow.layoutParams
                if (vlp != null && vlp.width != targetW) {
                    vlp.width = targetW
                    volumePillRow.layoutParams = vlp
                }
            }
        }

        applyNowPlayingStyle()
        syncVolumeUi()
        nowPlayingCard.post { applyMediaWidgetScale() }

        MediaMonitor.addListener(mediaListener)
        MediaDiagnostics.coverFlowDiagnosticsProvider = { coverFlowCoordinator.toDiagnosticsJson() }
        handler.postDelayed(pixelShiftRunnable, 900_000L)
    }

    private fun createMuteButton(sizeDp: Float, padDp: Float): ImageView = ImageView(context).apply {
        setImageResource(R.drawable.ic_volume_up)
        setColorFilter(Color.WHITE)
        val s = Ui.dp(context, sizeDp)
        layoutParams = LinearLayout.LayoutParams(s, s).apply {
            marginEnd = Ui.dp(context, 6f)
            rightMargin = Ui.dp(context, 6f)
        }
        val p = Ui.dp(context, padDp)
        setPadding(p, p, p, p)
        background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, sizeDp / 2f))
        clipToOutline = true
        isClickable = true
        isFocusable = true
        setOnClickListener { toggleVolumeMute() }
    }

    private fun createWaveVolumeBar(): WaveVolumeBarView = WaveVolumeBarView(context).apply {
        setState(currentVolumePercent, isVolumeMuted, if (lastAccentColor != 0) lastAccentColor else 0xFFFF9F43.toInt())
        layoutParams = LinearLayout.LayoutParams(0, Ui.dp(context, 28f), 1f).apply {
            marginEnd = Ui.dp(context, 6f)
            rightMargin = Ui.dp(context, 6f)
        }
        onStartDrag = {
            isDraggingVolume = true
            handler.removeCallbacks(volumeDrawerAutoCollapseRunnable)
        }
        onVolumeScrub = { pct -> onUserVolumeScrub(pct) }
        onVolumeCommit = { pct ->
            isDraggingVolume = false
            commitUserVolume(pct)
            resetVolumeDrawerAutoCollapse()
        }
    }

    private fun onUserVolumeScrub(vol: Int, throttleMs: Long = 55L) {
        val safe = vol.coerceIn(0, 100)
        currentVolumePercent = safe
        if (safe > 0) {
            isVolumeMuted = false
            lastNonZeroVolume = safe
        } else {
            isVolumeMuted = true
        }
        val now = SystemClock.uptimeMillis()
        lastUserVolumeChangeMs = now
        if (now - lastSentVolumeMs >= throttleMs) {
            lastSentVolumeMs = now
            MediaMonitor.setVolume(safe, context)
        }
        syncVolumeUi()
        resetFullStageKnobAutoFadeIfVisible()
    }

    private fun commitUserVolume(vol: Int) {
        val safe = vol.coerceIn(0, 100)
        currentVolumePercent = safe
        if (safe > 0) {
            isVolumeMuted = false
            lastNonZeroVolume = safe
        } else {
            isVolumeMuted = true
        }
        lastUserVolumeChangeMs = SystemClock.uptimeMillis()
        lastSentVolumeMs = lastUserVolumeChangeMs
        MediaMonitor.setVolume(safe, context)
        syncVolumeUi()
        resetFullStageKnobAutoFadeIfVisible()
    }

    private fun stepUserVolume(delta: Int) {
        val base = if (isVolumeMuted) 0 else currentVolumePercent.coerceIn(0, 100)
        val next = (base + delta).coerceIn(0, 100)
        commitUserVolume(next)
    }

    private fun toggleVolumeMute() {
        lastUserVolumeChangeMs = SystemClock.uptimeMillis()
        lastSentVolumeMs = lastUserVolumeChangeMs
        if (isVolumeMuted || currentVolumePercent == 0) {
            isVolumeMuted = false
            if (currentVolumePercent <= 0) {
                currentVolumePercent = lastNonZeroVolume.coerceIn(10, 100)
            }
            MediaMonitor.setMute(false, context)
            MediaMonitor.setVolume(currentVolumePercent, context)
        } else {
            lastNonZeroVolume = currentVolumePercent.coerceIn(10, 100)
            isVolumeMuted = true
            MediaMonitor.setMute(true, context)
        }
        syncVolumeUi()
        resetVolumeDrawerAutoCollapse()
        resetFullStageKnobAutoFadeIfVisible()
    }

    private fun syncVolumeUi() {
        val effVol = if (isVolumeMuted) 0 else currentVolumePercent.coerceIn(0, 100)
        val mutedNow = isVolumeMuted || effVol == 0
        val label = if (mutedNow) "Mute" else "$effVol%"
        val labelColor = if (mutedNow) 0xFFFF6961.toInt() else 0xF2FFFFFF.toInt()
        val iconRes = if (mutedNow) R.drawable.ic_volume_off else R.drawable.ic_volume_up
        val iconTint = if (mutedNow) 0xFFFF6961.toInt() else Color.WHITE
        val muteBg = if (mutedNow) 0x47FF453A else 0x22FFFFFF
        val dialAccent = if (lastAccentColor != 0) lastAccentColor else 0xFFFF9F43.toInt()

        val waveBars = buildList {
            if (::volumeDrawerSeekBar.isInitialized) add(volumeDrawerSeekBar)
            if (::stageVolumeSeekBar.isInitialized) add(stageVolumeSeekBar)
        }
        waveBars.forEach { bar ->
            bar.setState(effVol, mutedNow, dialAccent)
        }

        val pctLabels = buildList {
            if (::volumeDrawerPctText.isInitialized) add(volumeDrawerPctText)
            if (::stageVolumePctText.isInitialized) add(stageVolumePctText)
        }
        pctLabels.forEach { tv ->
            tv.text = label
            tv.setTextColor(labelColor)
        }

        if (::fullStageVolumePctText.isInitialized) {
            fullStageVolumePctText.text = label
            fullStageVolumePctText.setTextColor(if (mutedNow) Color.WHITE else 0xFF14161A.toInt())
        }
        if (::fullStageVolumeDialPill.isInitialized) {
            fullStageVolumeDialPill.background = Ui.roundRect(
                if (mutedNow) 0xE6FF453A.toInt() else 0xF2FFFFFF.toInt(),
                Ui.dp(context, 22f)
            )
        }
        if (::fullStageVolumeDialIcon.isInitialized) {
            fullStageVolumeDialIcon.setColorFilter(if (mutedNow) Color.WHITE else 0xFF14161A.toInt())
        }
        if (::halfStageVolumePctText.isInitialized) {
            halfStageVolumePctText.text = label
            halfStageVolumePctText.setTextColor(if (mutedNow) 0xFFFF6961.toInt() else Color.WHITE)
        }
        if (::halfStageVolumePill.isInitialized) {
            halfStageVolumePill.background = Ui.roundRect(
                if (mutedNow) 0x47FF453A else 0x29FFFFFF,
                Ui.dp(context, 24f)
            ).apply {
                setStroke(Ui.dp(context, 1.1f), if (mutedNow) 0x77FF6961 else 0x3DFFFFFF)
            }
        }
        if (::fullStageKnobDialView.isInitialized) {
            val activeOrigin = if (stageLaunchedAsSonosHub) {
                MediaMonitor.PlaybackOrigin.SONOS
            } else {
                MediaMonitor.classifySource(lastMediaState?.source ?: "", lastMediaState?.packageName ?: "")
            }
            fullStageKnobDialView.setState(
                currentVolumePercent.coerceIn(0, 100),
                mutedNow,
                dialAccent,
                RotaryVolumeDialView.formatDialLabel(activeOrigin)
            )
        }
        if (::fullStageKnobMuteBtn.isInitialized) {
            fullStageKnobMuteBtn.background = Ui.roundRect(
                if (mutedNow) 0xE6FF453A.toInt() else 0xF2FFFFFF.toInt(),
                Ui.dp(context, 24f)
            )
            fullStageKnobMuteLabel.text = if (mutedNow) "Unmute All" else "Mute All"
            fullStageKnobMuteLabel.setTextColor(if (mutedNow) Color.WHITE else 0xFF14161A.toInt())
            fullStageKnobMuteIcon.setImageResource(iconRes)
            fullStageKnobMuteIcon.setColorFilter(if (mutedNow) Color.WHITE else 0xFF14161A.toInt())
        }
        fullStageKnobNormalizeBtn?.text = "⚖ Match All ($effVol%)"
        if (fullStageKnobRoomRows.isNotEmpty()) {
            val membersByIp = SonosMonitor.getActiveGroupMembers().associateBy { it.ip }
            for ((ip, bar, pctTv) in fullStageKnobRoomRows) {
                if (mutedNow) {
                    bar.setState(0, muted = true, accent = dialAccent)
                    pctTv.text = "Mute"
                    pctTv.setTextColor(0xFFFF8A80.toInt())
                } else {
                    val v = membersByIp[ip]?.volume ?: bar.getVolume()
                    bar.setState(v, muted = false, accent = dialAccent)
                    pctTv.text = "$v%"
                    pctTv.setTextColor(0xEBFFFFFF.toInt())
                }
            }
        }

        val muteSpecs = buildList {
            if (::volumeDrawerMuteBtn.isInitialized) add(volumeDrawerMuteBtn to 14f)
            if (::stageMuteBtn.isInitialized) add(stageMuteBtn to 17f)
        }
        muteSpecs.forEach { (btn, radDp) ->
            btn.setImageResource(iconRes)
            btn.setColorFilter(iconTint)
            btn.background = Ui.roundRect(muteBg, Ui.dp(context, radDp))
        }

        if (::pillVolumeBtn.isInitialized) {
            pillVolumeBtn.setImageResource(iconRes)
            pillVolumeBtn.setColorFilter(if (mutedNow) 0xFFFF6961.toInt() else Color.WHITE)
            val strokeColor = if (volumeDrawerOpen) lastAccentColor else 0x2BFFFFFF
            val bgColor = if (volumeDrawerOpen) 0x3DFFFFFF else 0x26FFFFFF
            pillVolumeBtn.background = Ui.roundRect(bgColor, Ui.dp(context, 16f)).apply {
                setStroke(Ui.dp(context, 1.2f), strokeColor)
            }
        }
    }

    private fun resetVolumeDrawerAutoCollapse() {
        handler.removeCallbacks(volumeDrawerAutoCollapseRunnable)
        if (volumeDrawerOpen && !isDraggingVolume) {
            handler.postDelayed(volumeDrawerAutoCollapseRunnable, VOLUME_DRAWER_TIMEOUT_MS)
        }
    }

    private fun setVolumeDrawerExpanded(expand: Boolean) {
        if (!::volumePillRow.isInitialized) return
        handler.removeCallbacks(volumeDrawerAutoCollapseRunnable)
        if (volumeDrawerOpen == expand) {
            if (expand) resetVolumeDrawerAutoCollapse()
            return
        }
        volumeDrawerOpen = expand
        syncVolumeUi()
        if (expand) {
            if (!isDraggingVolume && SystemClock.uptimeMillis() - lastUserVolumeChangeMs > 1500L) {
                val reported = lastMediaState?.volume?.takeIf { it >= 0 }
                    ?: MediaMonitor.getStreamVolumePercent(context)
                currentVolumePercent = reported.coerceIn(0, 100)
                isVolumeMuted = (currentVolumePercent == 0)
                if (currentVolumePercent > 0) lastNonZeroVolume = currentVolumePercent
                syncVolumeUi()
            }
            if (::mediaPillRow.isInitialized && mediaPillRow.width > 0) {
                val vlp = volumePillRow.layoutParams
                if (vlp != null && vlp.width != mediaPillRow.width) {
                    vlp.width = mediaPillRow.width
                    volumePillRow.layoutParams = vlp
                }
            }
            volumePillRow.animate().cancel()
            volumePillRow.alpha = 0f
            volumePillRow.translationY = Ui.dp(context, 8f).toFloat()
            volumePillRow.visibility = View.VISIBLE
            volumePillRow.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(200)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .withEndAction { applyMediaWidgetScale() }
                .start()
            resetVolumeDrawerAutoCollapse()
        } else {
            volumePillRow.animate().cancel()
            volumePillRow.animate()
                .alpha(0f)
                .translationY(Ui.dp(context, 8f).toFloat())
                .setDuration(180)
                .withEndAction {
                    volumePillRow.visibility = View.GONE
                    volumePillRow.translationY = 0f
                    applyMediaWidgetScale()
                }
                .start()
        }
    }

    private fun initNowPlayingStage() {
        nowPlayingStageBackdrop = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0xAD0A0C10.toInt())
            visibility = View.GONE
            alpha = 0f
            isClickable = true
            isFocusable = true
            setOnClickListener { dismissMediaStage() }
        }

        nowPlayingStageGlow = View(context).apply {
            val w = Ui.dp(context, 480f)
            val h = Ui.dp(context, 340f)
            layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
            alpha = 0.45f
        }

        nowPlayingStageCard = LinearLayout(context).apply {
            orientation = if (screenPortrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val maxCardW = min(
                (reqW * 0.82f).toInt().coerceAtLeast(Ui.dp(context, 340f)),
                Ui.dp(context, 660f)
            )
            layoutParams = FrameLayout.LayoutParams(
                maxCardW,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            val pad = Ui.dp(context, 22f)
            setPadding(pad, pad, pad, pad)
            background = Ui.roundRect(0xE014171E.toInt(), Ui.dp(context, 28f)).apply {
                setStroke(Ui.dp(context, 1.4f), 0x3DFFFFFF)
            }
            elevation = Ui.dp(context, 24f).toFloat()
            clipToOutline = true
            isClickable = true
            isFocusable = true
        }

        val artSize = Ui.dp(context, if (screenPortrait) 180f else 210f)
        stageArtContainer = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(artSize, artSize).apply {
                if (screenPortrait) {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = Ui.dp(context, 16f)
                } else {
                    marginEnd = Ui.dp(context, 24f)
                    rightMargin = Ui.dp(context, 24f)
                }
            }
            background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, 20f))
            clipToOutline = true
            elevation = Ui.dp(context, 10f).toFloat()
        }

        stageArtImageView = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.ic_music)
        }

        val stageEqPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val pH = Ui.dp(context, 8f)
            val pV = Ui.dp(context, 5f)
            setPadding(pH, pV, pH, pV)
            background = Ui.roundRect(0x88000000.toInt(), Ui.dp(context, 12f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                bottomMargin = Ui.dp(context, 10f)
                marginEnd = Ui.dp(context, 10f)
                rightMargin = Ui.dp(context, 10f)
            }
        }
        stageVisualizer = AudioVisualizerView(context, barCount = 4)
        stageEqPill.addView(stageVisualizer)

        stageArtContainer.addView(stageArtImageView)
        stageArtContainer.addView(stageEqPill)

        val rightCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                if (screenPortrait) LinearLayout.LayoutParams.MATCH_PARENT else 0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                if (screenPortrait) 0f else 1f
            )
        }

        // Top row: Source badge + Close ("✕ Photos")
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = Ui.dp(context, 10f)
            }
        }

        val sourceBadge = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(context, 10f), Ui.dp(context, 5f), Ui.dp(context, 12f), Ui.dp(context, 5f))
            background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, 14f)).apply {
                setStroke(Ui.dp(context, 1f), 0x26FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        stageSourceDot = View(context).apply {
            val ds = Ui.dp(context, 8f)
            layoutParams = LinearLayout.LayoutParams(ds, ds).apply {
                marginEnd = Ui.dp(context, 7f)
                rightMargin = Ui.dp(context, 7f)
            }
            background = Ui.roundRect(lastAccentColor, Ui.dp(context, 4f))
        }
        stageSourceText = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            text = "Now Playing"
        }
        sourceBadge.addView(stageSourceDot)
        sourceBadge.addView(stageSourceText)

        val headerSpacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val stageFullScreenBtn = createStageActionPill("⛶ Full Screen", accent = true) {
            switchMediaStageMode(fullScreen = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = Ui.dp(context, 8f)
                rightMargin = Ui.dp(context, 8f)
            }
        }

        val stageCloseBtn = createStageActionPill("✕ Photos", accent = false) {
            dismissMediaStage()
        }
        headerRow.addView(sourceBadge)
        headerRow.addView(headerSpacer)
        headerRow.addView(stageFullScreenBtn)
        headerRow.addView(stageCloseBtn)

        stageTitleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            text = "Now Playing"
        }
        stageArtistView = TextView(context).apply {
            setTextColor(0xC8FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(context, 3f)
                bottomMargin = Ui.dp(context, 16f)
            }
            text = "Audio Playback"
        }

        // Transport row: Prev, Play/Pause, Next, [Open App]
        val transportRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = Ui.dp(context, 16f)
            }
        }
        val stagePrevBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_skip_previous)
            setColorFilter(Color.WHITE)
            val s = Ui.dp(context, 42f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                marginEnd = Ui.dp(context, 12f)
                rightMargin = Ui.dp(context, 12f)
            }
            val p = Ui.dp(context, 10f)
            setPadding(p, p, p, p)
            background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, 21f))
            isClickable = true
            setOnClickListener { MediaMonitor.prev(context) }
        }
        stagePlayBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_play)
            setColorFilter(Color.BLACK)
            val s = Ui.dp(context, 52f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                marginEnd = Ui.dp(context, 12f)
                rightMargin = Ui.dp(context, 12f)
            }
            val p = Ui.dp(context, 13f)
            setPadding(p, p, p, p)
            background = Ui.roundRect(Color.WHITE, Ui.dp(context, 26f))
            elevation = Ui.dp(context, 6f).toFloat()
            isClickable = true
            setOnClickListener { MediaMonitor.playPause(context) }
        }
        val stageNextBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_skip_next)
            setColorFilter(Color.WHITE)
            val s = Ui.dp(context, 42f)
            layoutParams = LinearLayout.LayoutParams(s, s)
            val p = Ui.dp(context, 10f)
            setPadding(p, p, p, p)
            background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, 21f))
            isClickable = true
            setOnClickListener { MediaMonitor.next(context) }
        }
        val transportSpacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        stageOpenAppBtn = TextView(context).apply {
            text = "Open Spotify"
            setTextColor(0xE6FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(Ui.dp(context, 13f), Ui.dp(context, 7f), Ui.dp(context, 13f), Ui.dp(context, 7f))
            background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, 16f)).apply {
                setStroke(Ui.dp(context, 1f), 0x2BFFFFFF)
            }
            isClickable = true
            setOnClickListener { launchExternalPlayerForSource() }
        }
        transportRow.addView(stagePrevBtn)
        transportRow.addView(stagePlayBtn)
        transportRow.addView(stageNextBtn)
        transportRow.addView(transportSpacer)
        transportRow.addView(stageOpenAppBtn)

        // Integrated volume bar inside Now Playing Stage
        stageMuteBtn = createMuteButton(sizeDp = 34f, padDp = 8f)
        stageVolumeSeekBar = createWaveVolumeBar()
        stageVolumePctText = TextView(context).apply {
            setTextColor(0xF2FFFFFF.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), LinearLayout.LayoutParams.WRAP_CONTENT)
            text = "50%"
        }
        val stageVolumeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(context, 10f), Ui.dp(context, 6f), Ui.dp(context, 12f), Ui.dp(context, 6f))
            background = Ui.roundRect(0x1EFFFFFF, Ui.dp(context, 22f)).apply {
                setStroke(Ui.dp(context, 1f), 0x22FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(stageMuteBtn)
            addView(stageVolumeSeekBar)
            addView(stageVolumePctText)
        }

        rightCol.addView(headerRow)
        rightCol.addView(stageTitleView)
        rightCol.addView(stageArtistView)
        rightCol.addView(transportRow)
        rightCol.addView(stageVolumeRow)

        nowPlayingStageCard.addView(stageArtContainer)
        nowPlayingStageCard.addView(rightCol)

        nowPlayingStageBackdrop.addView(nowPlayingStageGlow)
        nowPlayingStageBackdrop.addView(nowPlayingStageCard)

        initFullScreenFlowStage()
        initHalfScreenSplitStage()
        nowPlayingStageBackdrop.addView(fullStageRoot)
        nowPlayingStageBackdrop.addView(halfStageRoot)
    }

    private fun createStageActionPill(
        labelText: String,
        accent: Boolean,
        lightSurface: Boolean = false,
        large: Boolean = false,
        onClickAction: () -> Unit,
    ): TextView = TextView(context).apply {
        text = labelText
        val textColor = when {
            lightSurface -> 0xFF14161A.toInt()
            accent -> 0xFFFFD8C4.toInt()
            else -> 0xF2FFFFFF.toInt()
        }
        setTextColor(textColor)
        typeface = Ui.bold(context)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (large) 16f else 12.5f)
        val padH = Ui.dp(context, if (large) 22f else 13f)
        val padV = Ui.dp(context, if (large) 11f else 6f)
        setPadding(padH, padV, padH, padV)
        val fill = when {
            lightSurface -> 0xF2FFFFFF.toInt()
            accent -> 0x42FF6B35
            else -> 0x2EFFFFFF
        }
        val stroke = when {
            lightSurface -> 0xFFFFFFFF.toInt()
            accent -> 0x99FF6B35.toInt()
            else -> 0x42FFFFFF
        }
        val radius = Ui.dp(context, if (large) 24f else 16f)
        background = Ui.roundRect(fill, radius).apply {
            setStroke(Ui.dp(context, 1.1f), stroke)
        }
        elevation = Ui.dp(context, if (lightSurface) 6f else 2f).toFloat()
        isClickable = true
        isFocusable = true
        setOnClickListener { onClickAction() }
    }

    private fun createStageTransportButton(
        iconRes: Int,
        sizeDp: Float,
        padDp: Float,
        primaryWhite: Boolean = false,
        onClickAction: () -> Unit,
    ): ImageView = ImageView(context).apply {
        setImageResource(iconRes)
        setColorFilter(if (primaryWhite) 0xFF14161A.toInt() else Color.WHITE)
        val s = Ui.dp(context, sizeDp)
        layoutParams = LinearLayout.LayoutParams(s, s)
        val p = Ui.dp(context, padDp)
        setPadding(p, p, p, p)
        background = if (primaryWhite) {
            Ui.roundRect(0xF5FFFFFF.toInt(), Ui.dp(context, sizeDp / 2f)).apply {
                setStroke(Ui.dp(context, 1f), 0xFFFFFFFF.toInt())
            }
        } else {
            Ui.roundRect(0x2EFFFFFF, Ui.dp(context, sizeDp / 2f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x40FFFFFF)
            }
        }
        elevation = Ui.dp(context, if (primaryWhite) 14f else 4f).toFloat()
        clipToOutline = true
        isClickable = true
        isFocusable = true
        setOnClickListener { onClickAction() }
    }

    private fun initFullScreenFlowStage() {
        fullStageRoot = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0xFF141214.toInt())
            visibility = View.GONE
            isClickable = true
            isFocusable = true
        }

        fullStageBackdropImageView = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0.92f
        }
        fullStageRoot.addView(fullStageBackdropImageView)

        val scrimOverlay = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x660B0C10, 0x3D121014, 0x8C08090C.toInt())
            )
        }
        fullStageRoot.addView(scrimOverlay)

        fullStagePrimaryGlow = View(context).apply {
            val w = Ui.dp(context, 760f)
            val h = Ui.dp(context, 560f)
            layoutParams = FrameLayout.LayoutParams(w, h, Gravity.START or Gravity.CENTER_VERTICAL).apply {
                leftMargin = -Ui.dp(context, 60f)
            }
            alpha = 0.55f
        }
        fullStageSecondaryGlow = View(context).apply {
            val w = Ui.dp(context, 620f)
            val h = Ui.dp(context, 520f)
            layoutParams = FrameLayout.LayoutParams(w, h, Gravity.END or Gravity.TOP).apply {
                rightMargin = -Ui.dp(context, 80f)
                topMargin = -Ui.dp(context, 60f)
            }
            alpha = 0.40f
        }
        fullStageRoot.addView(fullStagePrimaryGlow)
        fullStageRoot.addView(fullStageSecondaryGlow)

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = Ui.dp(context, 38f)
            val padV = Ui.dp(context, 26f)
            setPadding(padH, padV, padH, padV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Clean Top Bar: Merged Room + Source Pill left | Sonos App + Red Exit Pill right
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        fullStageSourcePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(context, 18f), Ui.dp(context, 11f), Ui.dp(context, 20f), Ui.dp(context, 11f))
            background = Ui.roundRect(0x2EFFFFFF, Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x42FFFFFF)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (SonosMonitor.hasDiscoveredSpeakers() || SendspinManager.isConnected) {
                    val cb = onOpenSpeakerPicker
                    if (cb != null) {
                        scheduleFullStageIdleDismissIfPaused(forceReset = true)
                        cb.invoke()
                    } else if (SonosMonitor.hasDiscoveredSpeakers()) {
                        openLeftSpeakersSheet()
                    }
                }
            }
        }
        fullStageSourceDot = View(context).apply {
            val ds = Ui.dp(context, 11f)
            layoutParams = LinearLayout.LayoutParams(ds, ds).apply {
                marginEnd = Ui.dp(context, 10f)
                rightMargin = Ui.dp(context, 10f)
            }
            background = Ui.roundRect(lastAccentColor, Ui.dp(context, 5.5f))
        }
        fullStageSourceText = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "Now Playing"
        }
        fullStageSourcePill.addView(fullStageSourceDot)
        fullStageSourcePill.addView(fullStageSourceText)

        val topSpacer = View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        fullStageOpenAppBtn = createStageActionPill("Sonos ↗", accent = false, large = true) {
            launchExternalPlayerForSource()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = Ui.dp(context, 10f)
                rightMargin = Ui.dp(context, 10f)
            }
        }
        lateinit var keepOpenTimerBtnRef: TextView
        val keepOpenCountdownTick: Runnable = object : Runnable {
            override fun run() {
                if (!mediaStageOpen || !mediaStageFullScreen) return
                keepOpenTimerBtnRef.text = keepOpenTimerState.countdownLabel()
                if (keepOpenTimerState.shouldAutoClose()) {
                    dismissMediaStage()
                    return
                }
                if (keepOpenTimerState.mode == NowPlayingStageController.KeepOpenMode.FIVE_MIN ||
                    keepOpenTimerState.mode == NowPlayingStageController.KeepOpenMode.FIFTEEN_MIN
                ) {
                    handler.postDelayed(this, 1000L)
                }
            }
        }
        val keepOpenTimerBtn = TextView(context).apply {
            text = keepOpenTimerState.label()
            setTextColor(0xB3FFFFFF.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            minWidth = Ui.dp(context, 48f)
            minHeight = Ui.dp(context, 48f)
            setPadding(Ui.dp(context, 14f), Ui.dp(context, 10f), Ui.dp(context, 14f), Ui.dp(context, 10f))
            background = Ui.roundRect(0x2EFFFFFF, Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x42FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = Ui.dp(context, 10f)
                rightMargin = Ui.dp(context, 10f)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val nextMode = keepOpenTimerState.cycleMode()
                SendspinManager.suppressIdleClear = nextMode != NowPlayingStageController.KeepOpenMode.AUTO
                text = keepOpenTimerState.countdownLabel()
                setTextColor(if (nextMode == NowPlayingStageController.KeepOpenMode.AUTO) 0xB3FFFFFF.toInt() else Color.WHITE)
                handler.removeCallbacks(keepOpenCountdownTick)
                if (nextMode == NowPlayingStageController.KeepOpenMode.FIVE_MIN ||
                    nextMode == NowPlayingStageController.KeepOpenMode.FIFTEEN_MIN
                ) {
                    handler.postDelayed(keepOpenCountdownTick, 1000L)
                }
            }
        }.also { keepOpenTimerBtnRef = it }
        applySpringTouch(keepOpenTimerBtn)
        val exitStageBtn = TextView(context).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            minWidth = Ui.dp(context, 48f)
            minHeight = Ui.dp(context, 48f)
            setPadding(Ui.dp(context, 16f), Ui.dp(context, 10f), Ui.dp(context, 16f), Ui.dp(context, 10f))
            background = Ui.roundRect(0x2EFFFFFF, Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x42FFFFFF)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                handler.removeCallbacks(keepOpenCountdownTick)
                keepOpenTimerState.resetToAuto()
                SendspinManager.suppressIdleClear = false
                keepOpenTimerBtn.text = keepOpenTimerState.label()
                keepOpenTimerBtn.setTextColor(0xB3FFFFFF.toInt())
                dismissMediaStage()
            }
        }
        applySpringTouch(exitStageBtn)
        fullStageSplitBtn = TextView(context).apply {
            text = "◫"
            contentDescription = "Half-Screen Split"
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            minWidth = Ui.dp(context, 48f)
            minHeight = Ui.dp(context, 48f)
            setPadding(Ui.dp(context, 14f), Ui.dp(context, 10f), Ui.dp(context, 14f), Ui.dp(context, 10f))
            background = Ui.roundRect(0x2EFFFFFF, Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x42FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = Ui.dp(context, 10f)
                rightMargin = Ui.dp(context, 10f)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                this@SlideshowController.handler.removeCallbacks(keepOpenCountdownTick)
                scheduleFullStageIdleDismissIfPaused(forceReset = true)
                switchMediaStageMode(MediaStageMode.HALF_SPLIT)
            }
        }
        applySpringTouch(fullStageSplitBtn)
        topBar.addView(fullStageSourcePill)
        topBar.addView(topSpacer)
        topBar.addView(fullStageOpenAppBtn)
        topBar.addView(fullStageSplitBtn)
        topBar.addView(keepOpenTimerBtn)
        topBar.addView(exitStageBtn)

        // Hero Center Stage: Exact Phase 1 3D Cover Flow + Reflection (Default) <-> Split-View (40% Left | 60% Lyrics/Queue)
        val heroWrapper = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        fullStageCenterStageCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            val maxW = min(
                (reqW * 0.90f).toInt().coerceAtLeast(Ui.dp(context, 360f)),
                Ui.dp(context, 980f)
            )
            layoutParams = FrameLayout.LayoutParams(
                maxW,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        fullStageHeroRow = LinearLayout(context).apply {
            orientation = if (screenPortrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val heroArtDp = if (screenPortrait) 196f else 256f
        val heroArtSize = Ui.dp(context, heroArtDp)
        val heroTotalH = Ui.dp(context, heroArtDp * 1.25f)
        val s1Dp = if (screenPortrait) 168f else 224f
        val s2Dp = if (screenPortrait) 152f else 204f
        val s3Dp = if (screenPortrait) 136f else 184f
        fullArtStack = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(heroArtSize, heroTotalH).apply {
                if (screenPortrait) {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = Ui.dp(context, 10f)
                } else {
                    marginEnd = Ui.dp(context, 34f)
                    rightMargin = Ui.dp(context, 34f)
                }
            }
        }
        fullStagePrevPeek3 = createCoverFlowSideCard(s3Dp, +64f, 2f, 0.80f, 110) { MediaMonitor.prev(context) }
        fullStageNextPeek3 = createCoverFlowSideCard(s3Dp, -64f, 2f, 0.80f, 110)
        fullStagePrevPeek2 = createCoverFlowSideCard(s2Dp, +60f, 6f, 0.90f, 70) { MediaMonitor.prev(context) }
        fullStageNextPeek2 = createCoverFlowSideCard(s2Dp, -60f, 6f, 0.90f, 70)
        fullStagePrevPeek1 = createCoverFlowSideCard(s1Dp, +56f, 12f, 0.96f, 30) { MediaMonitor.prev(context) }
        fullStageNextPeek1 = createCoverFlowSideCard(s1Dp, -56f, 12f, 0.96f, 30)

        fullArtContainer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(heroArtSize, heroTotalH, Gravity.START or Gravity.CENTER_VERTICAL)
            elevation = Ui.dp(context, 22f).toFloat()
        }
        val artSwipeDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > Ui.dp(context, 36f)) {
                    if (dx < 0) MediaMonitor.next(context) else MediaMonitor.prev(context)
                    return true
                }
                if (dy > Ui.dp(context, 56f) && Math.abs(dy) > Math.abs(dx)) {
                    dismissMediaStage()
                    return true
                }
                return false
            }
        })
        fullArtContainer.setOnTouchListener { _, ev ->
            artSwipeDetector.onTouchEvent(ev)
            true
        }

        fullStageArtImageView = CoverFlowArtView(context, cornerRadiusDp = 8f, reflectionRatio = 0.25f).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val fullEqPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val pH = Ui.dp(context, 10f)
            val pV = Ui.dp(context, 6f)
            setPadding(pH, pV, pH, pV)
            background = Ui.roundRect(0xA6000000.toInt(), Ui.dp(context, 14f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                // Sit above the 25% projected reflection strip at the bottom of the cover square
                bottomMargin = Ui.dp(context, (heroArtDp * 0.25f) + 12f)
                marginEnd = Ui.dp(context, 12f)
                rightMargin = Ui.dp(context, 12f)
            }
        }
        fullStageVisualizer = AudioVisualizerView(context, barCount = 4)
        fullEqPill.addView(fullStageVisualizer)
        fullArtContainer.addView(fullStageArtImageView)
        fullArtContainer.addView(fullEqPill)

        fullArtStack.addView(fullStagePrevPeek3)
        fullArtStack.addView(fullStageNextPeek3)
        fullArtStack.addView(fullStagePrevPeek2)
        fullArtStack.addView(fullStageNextPeek2)
        fullArtStack.addView(fullStagePrevPeek1)
        fullArtStack.addView(fullStageNextPeek1)
        fullArtStack.addView(fullArtContainer)

        val metaCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (screenPortrait) gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                if (screenPortrait) LinearLayout.LayoutParams.MATCH_PARENT else 0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                if (screenPortrait) 0f else 1f
            )
        }
        fullStageTitleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (screenPortrait) 29f else 39f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(10f, 0f, 2f, 0x66000000)
            if (screenPortrait) gravity = Gravity.CENTER_HORIZONTAL
            text = "Now Playing"
        }
        fullStageArtistView = TextView(context).apply {
            setTextColor(0xEBFFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(6f, 0f, 1f, 0x55000000)
            if (screenPortrait) gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(context, 10f)
            }
            text = "Sonos"
        }
        fullStageQualityBadge = TextView(context).apply {
            setTextColor(0xD8FFFFFF.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.04f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = Ui.roundRect(0x26FFFFFF, Ui.dp(context, 8f)).apply {
                setStroke(Ui.dp(context, 0.8f), 0x2EFFFFFF)
            }
            setPadding(Ui.dp(context, 9f), Ui.dp(context, 3f), Ui.dp(context, 9f), Ui.dp(context, 3f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (screenPortrait) gravity = Gravity.CENTER_HORIZONTAL
                topMargin = Ui.dp(context, 10f)
            }
            visibility = View.GONE
        }

        metaCol.addView(fullStageTitleView)
        metaCol.addView(fullStageArtistView)
        metaCol.addView(fullStageQualityBadge)

        fullStageHeroRow.addView(fullArtStack)
        fullStageHeroRow.addView(metaCol)

        fullStageCenterStageCol.addView(fullStageHeroRow)

        // Split-View Mode (40% Left | 60% Lyrics/Queue) — hidden by default
        fullStageSplitRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply {
                topMargin = Ui.dp(context, 8f)
                bottomMargin = Ui.dp(context, 8f)
            }
            visibility = View.GONE
        }

        fullStageLeftCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                0.40f
            )
        }

        val splitArtDp = if (screenPortrait) 156f else 196f
        val splitArtSize = Ui.dp(context, splitArtDp)
        fullStageSquareArtCard = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(splitArtSize, splitArtSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, 16f))
            clipToOutline = true
            elevation = Ui.dp(context, 18f).toFloat()
        }
        fullStageSquareArtCard.setOnTouchListener { _, ev ->
            artSwipeDetector.onTouchEvent(ev)
            true
        }
        fullStageSquareArtImage = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.ic_music)
        }
        fullStageSquareArtCard.addView(fullStageSquareArtImage)

        fullStageMetaCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(context, 16f)
            }
        }
        fullStageSplitTitleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (screenPortrait) 22f else 26f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
            setShadowLayer(10f, 0f, 2f, 0x66000000)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            text = "Now Playing"
        }
        fullStageSplitArtistView = TextView(context).apply {
            setTextColor(0xD8FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
            setShadowLayer(6f, 0f, 1f, 0x55000000)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(context, 6f)
            }
            text = "Sonos"
        }
        fullStageMetaCol.addView(fullStageSplitTitleView)
        fullStageMetaCol.addView(fullStageSplitArtistView)

        fullStageLeftCol.addView(fullStageSquareArtCard)
        fullStageLeftCol.addView(fullStageMetaCol)

        // Right Split Panel (~60% width): Synced Lyrics / Queue Up Next
        fullStageRightPanel = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                0.60f
            ).apply {
                marginStart = Ui.dp(context, 24f)
                leftMargin = Ui.dp(context, 24f)
            }
            background = Ui.roundRect(0x14FFFFFF, Ui.dp(context, 22f)).apply {
                setStroke(Ui.dp(context, 1f), 0x24FFFFFF)
            }
            visibility = View.GONE
        }

        fullStageLyricsScroll = android.widget.ScrollView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            visibility = View.GONE
        }
        fullStageLyricsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pH = Ui.dp(context, 28f)
            val pV = Ui.dp(context, 28f)
            setPadding(pH, pV, pH, pV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        fullStageLyricsStatus = TextView(context).apply {
            text = "Loading lyrics…"
            setTextColor(0x99FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        fullStageLyricsContainer.addView(fullStageLyricsStatus)
        fullStageLyricsScroll.addView(fullStageLyricsContainer)

        fullStageQueueScroll = android.widget.ScrollView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
        }
        fullStageQueueContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pH = Ui.dp(context, 22f)
            val pV = Ui.dp(context, 20f)
            setPadding(pH, pV, pH, pV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        fullStageQueueScroll.addView(fullStageQueueContainer)

        fullStageRightPanel.addView(fullStageLyricsScroll)
        fullStageRightPanel.addView(fullStageQueueScroll)

        fullStageSplitRow.addView(fullStageLeftCol)
        fullStageSplitRow.addView(fullStageRightPanel)
        heroWrapper.addView(fullStageCenterStageCol)
        heroWrapper.addView(fullStageSplitRow)

        // Anchored Bottom Dock: Compact Centered Seekbar + Tightly Centered 8-Button Transport + Bottom Bar
        val bottomDock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Compact centered SquigglySeekBarView (~58% of screen width, NOT edge-to-edge)
        val scrubberMaxW = min(
            (reqW * 0.58f).toInt().coerceAtLeast(Ui.dp(context, 320f)),
            Ui.dp(context, 580f)
        )
        fullStageScrubberRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                scrubberMaxW,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = Ui.dp(context, 4f)
                bottomMargin = Ui.dp(context, 12f)
            }
            visibility = View.VISIBLE
        }
        fullStageElapsedText = TextView(context).apply {
            setTextColor(0xD8FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 52f), LinearLayout.LayoutParams.WRAP_CONTENT)
            text = "0:00"
        }
        fullStageWaveSeekBar = SquigglySeekBarView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, Ui.dp(context, 28f), 1f)
            onDraggingChanged = { drag -> isDraggingSeekBar = drag }
            onScrubPreview = { sec ->
                fullStageDisplayedElapsedSec = sec.coerceAtLeast(0)
                fullStageDisplayedPositionMs = fullStageDisplayedElapsedSec * 1000L
                fullStageElapsedText.text = formatMmSs(fullStageDisplayedElapsedSec)
            }
            onSeekCommit = { sec ->
                lastUserSeekMs = SystemClock.uptimeMillis()
                fullStageDisplayedElapsedSec = sec.coerceAtLeast(0)
                fullStageDisplayedPositionMs = fullStageDisplayedElapsedSec * 1000L
                MediaMonitor.seekTo(fullStageDisplayedPositionMs)
                syncStageScrubberUi()
                if (fullStagePanelMode == FullStagePanelMode.LYRICS) {
                    updateActiveLyricHighlight(fullStageDisplayedPositionMs)
                }
            }
        }
        fullStageDurationText = TextView(context).apply {
            setTextColor(0xD8FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 52f), LinearLayout.LayoutParams.WRAP_CONTENT)
            text = "0:00"
        }
        fullStageScrubberRow.addView(fullStageElapsedText)
        fullStageScrubberRow.addView(fullStageWaveSeekBar)
        fullStageScrubberRow.addView(fullStageDurationText)

        // 8-Button Transport Row (Directly Below Seekbar, Above Clock/Volume):
        // [Favorite] [Shuffle]   [Prev] (Play/Pause) [Next]   [Repeat] [Lyrics] [Queue]
        fun createBottomIconBtn(
            iconRes: Int,
            sizeDp: Float = 46f,
            padDp: Float = 11f,
            onClickAction: () -> Unit,
        ): ImageView = ImageView(context).apply {
            setImageResource(iconRes)
            setColorFilter(0xD8FFFFFF.toInt())
            val s = Ui.dp(context, sizeDp)
            layoutParams = LinearLayout.LayoutParams(s, s)
            val p = Ui.dp(context, padDp)
            setPadding(p, p, p, p)
            background = Ui.roundRect(0x00FFFFFF, Ui.dp(context, sizeDp / 2f))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                scheduleFullStageIdleDismissIfPaused(forceReset = true)
                onClickAction()
            }
        }.also { applySpringTouch(it) }

        val transportRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = Ui.dp(context, 10f)
            }
        }

        val btnGap = Ui.dp(context, 20f)
        fullStageFavBtn = createBottomIconBtn(R.drawable.ic_heart_outline) {
            toggleFavoriteCurrentTrack()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = btnGap
        }
        fullStageShuffleBtn = createBottomIconBtn(R.drawable.ic_shuffle) {
            MediaMonitor.toggleShuffle()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = btnGap
        }
        fullStagePrevBtn = createStageTransportButton(R.drawable.ic_skip_previous, 54f, 14f) {
            scheduleFullStageIdleDismissIfPaused(forceReset = true)
            MediaMonitor.prev(context)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = btnGap
        }
        fullStagePlayBtn = createStageTransportButton(R.drawable.ic_play, 68f, 19f, primaryWhite = true) {
            scheduleFullStageIdleDismissIfPaused(forceReset = true)
            if (stageLaunchedAsSonosHub && (lastMediaState?.isPlaying != true || lastMediaState?.title.isNullOrEmpty())) {
                SonosMonitor.resumeOrPlayDefaultAsync()
            } else {
                MediaMonitor.playPause(context)
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = btnGap
        }
        fullStageNextBtn = createStageTransportButton(R.drawable.ic_skip_next, 54f, 14f) {
            scheduleFullStageIdleDismissIfPaused(forceReset = true)
            MediaMonitor.next(context)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = btnGap
        }
        fullStageRepeatBtn = createBottomIconBtn(R.drawable.ic_repeat) {
            MediaMonitor.toggleRepeat()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = btnGap
        }
        fullStageLyricsBtn = createBottomIconBtn(R.drawable.ic_lyrics) {
            val next = if (fullStagePanelMode == FullStagePanelMode.LYRICS) {
                FullStagePanelMode.NONE
            } else {
                FullStagePanelMode.LYRICS
            }
            setFullStagePanelMode(next, animate = true)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = btnGap
        }
        fullStageQueueBtn = createBottomIconBtn(R.drawable.ic_queue_music) {
            val next = if (fullStagePanelMode == FullStagePanelMode.QUEUE) {
                FullStagePanelMode.NONE
            } else {
                FullStagePanelMode.QUEUE
            }
            setFullStagePanelMode(next, animate = true)
        }

        transportRow.addView(fullStageFavBtn)
        transportRow.addView(fullStageShuffleBtn)
        transportRow.addView(fullStagePrevBtn)
        transportRow.addView(fullStagePlayBtn)
        transportRow.addView(fullStageNextBtn)
        transportRow.addView(fullStageRepeatBtn)
        transportRow.addView(fullStageLyricsBtn)
        transportRow.addView(fullStageQueueBtn)

        // Bottom Corner Row: Left = Clock/Battery/Date/Weather | Right = − [15%] + Volume Pill
        val bottomCornerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val unifiedClockCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        fullStageClockTimeView = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 38f)
            includeFontPadding = false
            setShadowLayer(12f, 0f, 2f, 0x7A000000)
            text = "12:00"
        }
        fullStageClockDateView = TextView(context).apply {
            setTextColor(0xEBFFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setShadowLayer(8f, 0f, 1f, 0x6B000000)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(context, 2f)
            }
            text = ""
        }
        unifiedClockCol.addView(fullStageClockTimeView)
        unifiedClockCol.addView(fullStageClockDateView)

        val bottomCornerSpacer = View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }

        fullStageVolumeDialIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_dial)
            setColorFilter(0xFF14161A.toInt())
            val icS = Ui.dp(context, 18f)
            layoutParams = LinearLayout.LayoutParams(icS, icS).apply {
                marginEnd = Ui.dp(context, 6f)
                rightMargin = Ui.dp(context, 6f)
            }
        }
        fullStageVolumePctText = TextView(context).apply {
            setTextColor(0xFF14161A.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            gravity = Gravity.CENTER
            text = "50%"
        }
        fullStageVolumeDialPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(Ui.dp(context, 14f), 0, Ui.dp(context, 16f), 0)
            background = Ui.roundRect(0xF2FFFFFF.toInt(), Ui.dp(context, 21f))
            elevation = Ui.dp(context, 4f).toFloat()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(context, 42f))
            isClickable = true
            isFocusable = true
            setOnClickListener { openFullStageKnobOverlay() }
            addView(fullStageVolumeDialIcon)
            addView(fullStageVolumePctText)
        }
        fun createVolumeStepBtn(label: String, delta: Int) = TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            val s = Ui.dp(context, 40f)
            layoutParams = LinearLayout.LayoutParams(s, s)
            background = Ui.roundRect(0x26FFFFFF, Ui.dp(context, 20f)).apply {
                setStroke(Ui.dp(context, 1f), 0x30FFFFFF)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { stepUserVolume(delta) }
        }
        val volMinusBtn = createVolumeStepBtn("−", -1).apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                marginEnd = Ui.dp(context, 8f)
                rightMargin = Ui.dp(context, 8f)
            }
        }
        val volPlusBtn = createVolumeStepBtn("+", 1).apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                marginStart = Ui.dp(context, 8f)
                leftMargin = Ui.dp(context, 8f)
            }
        }
        val fullStageVolCapsule = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(context, 7f), Ui.dp(context, 6f), Ui.dp(context, 7f), Ui.dp(context, 6f))
            background = Ui.roundRect(0x26FFFFFF, Ui.dp(context, 28f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x3DFFFFFF)
            }
            elevation = Ui.dp(context, 8f).toFloat()
            addView(volMinusBtn)
            addView(fullStageVolumeDialPill)
            addView(volPlusBtn)
        }

        bottomCornerRow.addView(unifiedClockCol)
        bottomCornerRow.addView(bottomCornerSpacer)
        bottomCornerRow.addView(fullStageVolCapsule)

        bottomDock.addView(fullStageScrubberRow)
        bottomDock.addView(transportRow)
        bottomDock.addView(bottomCornerRow)

        contentCol.addView(topBar)
        contentCol.addView(heroWrapper)
        contentCol.addView(bottomDock)
        fullStageRoot.addView(contentCol)

        // Drawer Backdrop Scrim + Frosted Slide-Over Drawers
        fullStageDrawerScrim = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0x4D000000)
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeFullStageSheets() }
        }
        fullStageRoot.addView(fullStageDrawerScrim)

        initFullStageLeftSpeakersSheet()
        initFullStageKnobOverlay()
        fullStageRoot.addView(fullStageLeftSheet)
    }

    private fun initHalfScreenSplitStage() {
        halfStageRoot = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0xFF0A0C10.toInt())
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            clipChildren = true
            clipToPadding = true
        }

        halfStageBackdropImageView = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0.86f
            visibility = View.GONE
        }
        halfStageRoot.addView(halfStageBackdropImageView)

        val halfScrim = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x660B0C10, 0x3D121014, 0x9908090C.toInt())
            )
        }
        halfStageRoot.addView(halfScrim)

        halfStagePrimaryGlow = View(context).apply {
            val w = Ui.dp(context, 460f)
            val h = Ui.dp(context, 420f)
            layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER).apply {
                topMargin = -Ui.dp(context, 40f)
            }
            alpha = 0.50f
        }
        halfStageSecondaryGlow = View(context).apply {
            val w = Ui.dp(context, 380f)
            val h = Ui.dp(context, 360f)
            layoutParams = FrameLayout.LayoutParams(w, h, Gravity.END or Gravity.TOP).apply {
                rightMargin = -Ui.dp(context, 70f)
                topMargin = -Ui.dp(context, 60f)
            }
            alpha = 0.36f
        }
        halfStageRoot.addView(halfStagePrimaryGlow)
        halfStageRoot.addView(halfStageSecondaryGlow)

        // Subtle vertical divider separating live photo slideshow (left 50%) from Now Playing (right 50%)
        val dividerEdge = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                Ui.dp(context, 1.5f).coerceAtLeast(1),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START
            )
            setBackgroundColor(0x36FFFFFF)
        }
        halfStageRoot.addView(dividerEdge)

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = Ui.dp(context, 24f)
            val padV = Ui.dp(context, 22f)
            setPadding(padH, padV, padH, padV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Top Bar: Speaker pill left | Expand (⤢) and Minimize (—) right
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        halfStageSourcePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(context, 16f), Ui.dp(context, 9f), Ui.dp(context, 18f), Ui.dp(context, 9f))
            background = Ui.roundRect(0x2EFFFFFF, Ui.dp(context, 22f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x42FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = Ui.dp(context, 10f)
                rightMargin = Ui.dp(context, 10f)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (SonosMonitor.hasDiscoveredSpeakers() || SendspinManager.isConnected) {
                    val cb = onOpenSpeakerPicker
                    if (cb != null) {
                        scheduleFullStageIdleDismissIfPaused(forceReset = true)
                        cb.invoke()
                    } else if (SonosMonitor.hasDiscoveredSpeakers()) {
                        switchMediaStageMode(MediaStageMode.FULL)
                        openLeftSpeakersSheet()
                    }
                }
            }
        }
        halfStageSourceDot = View(context).apply {
            val ds = Ui.dp(context, 10f)
            layoutParams = LinearLayout.LayoutParams(ds, ds).apply {
                marginEnd = Ui.dp(context, 8f)
                rightMargin = Ui.dp(context, 8f)
            }
            background = Ui.roundRect(lastAccentColor, Ui.dp(context, 5f))
        }
        halfStageSourceText = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "Now Playing"
        }
        halfStageSourcePill.addView(halfStageSourceDot)
        halfStageSourcePill.addView(halfStageSourceText)
        applySpringTouch(halfStageSourcePill)

        halfStageExpandBtn = TextView(context).apply {
            text = "⤢"
            contentDescription = "Expand to Full Screen"
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            minWidth = Ui.dp(context, 44f)
            minHeight = Ui.dp(context, 44f)
            setPadding(Ui.dp(context, 10f), Ui.dp(context, 6f), Ui.dp(context, 10f), Ui.dp(context, 6f))
            background = Ui.roundRect(0x2EFFFFFF, Ui.dp(context, 22f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x42FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = Ui.dp(context, 8f)
                rightMargin = Ui.dp(context, 8f)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                switchMediaStageMode(MediaStageMode.FULL)
            }
        }
        applySpringTouch(halfStageExpandBtn)

        halfStageMinimizeBtn = TextView(context).apply {
            text = "—"
            contentDescription = "Minimize to Pill"
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            minWidth = Ui.dp(context, 44f)
            minHeight = Ui.dp(context, 44f)
            setPadding(Ui.dp(context, 12f), Ui.dp(context, 8f), Ui.dp(context, 12f), Ui.dp(context, 8f))
            background = Ui.roundRect(0x2EFFFFFF, Ui.dp(context, 22f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x42FFFFFF)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dismissMediaStage()
            }
        }
        applySpringTouch(halfStageMinimizeBtn)

        val halfTopSpacer = View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        topBar.addView(halfStageSourcePill)
        topBar.addView(halfTopSpacer)
        topBar.addView(halfStageExpandBtn)
        topBar.addView(halfStageMinimizeBtn)

        // Center: Compacted 3D stacked CoverFlowArtView + mirror reflection + title + subtitle + codec badge
        val centerCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val heroArtDp = 224f
        val heroArtSize = Ui.dp(context, heroArtDp)
        val heroTotalH = Ui.dp(context, heroArtDp * 1.25f)
        val s1Dp = 192f
        val s2Dp = 172f

        halfArtStack = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(heroArtSize, heroTotalH).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = Ui.dp(context, 14f)
            }
        }
        halfStagePrevPeek2 = createCoverFlowSideCard(s2Dp, +58f, 5f, 0.85f, 70) { MediaMonitor.prev(context) }
        halfStageNextPeek2 = createCoverFlowSideCard(s2Dp, -58f, 5f, 0.85f, 70)
        halfStagePrevPeek1 = createCoverFlowSideCard(s1Dp, +52f, 10f, 0.94f, 30) { MediaMonitor.prev(context) }
        halfStageNextPeek1 = createCoverFlowSideCard(s1Dp, -52f, 10f, 0.94f, 30)

        halfArtContainer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(heroArtSize, heroTotalH, Gravity.START or Gravity.CENTER_VERTICAL)
            elevation = Ui.dp(context, 20f).toFloat()
        }
        val halfArtSwipeDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > Ui.dp(context, 36f)) {
                    if (dx < 0) MediaMonitor.next(context) else MediaMonitor.prev(context)
                    return true
                }
                if (dy > Ui.dp(context, 56f) && Math.abs(dy) > Math.abs(dx)) {
                    dismissMediaStage()
                    return true
                }
                return false
            }
        })
        halfArtContainer.setOnTouchListener { _, ev ->
            halfArtSwipeDetector.onTouchEvent(ev)
            true
        }

        halfStageArtImageView = CoverFlowArtView(context, cornerRadiusDp = 10f, reflectionRatio = 0.25f).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val halfEqPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(Ui.dp(context, 9f), Ui.dp(context, 5f), Ui.dp(context, 9f), Ui.dp(context, 5f))
            background = Ui.roundRect(0xA6000000.toInt(), Ui.dp(context, 12f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                bottomMargin = Ui.dp(context, (heroArtDp * 0.25f) + 10f)
                marginEnd = Ui.dp(context, 10f)
                rightMargin = Ui.dp(context, 10f)
            }
        }
        halfStageVisualizer = AudioVisualizerView(context, barCount = 4)
        halfEqPill.addView(halfStageVisualizer)
        halfArtContainer.addView(halfStageArtImageView)
        halfArtContainer.addView(halfEqPill)

        halfArtStack.addView(halfStagePrevPeek2)
        halfArtStack.addView(halfStageNextPeek2)
        halfArtStack.addView(halfStagePrevPeek1)
        halfArtStack.addView(halfStageNextPeek1)
        halfArtStack.addView(halfArtContainer)

        halfStageTitleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
            setShadowLayer(10f, 0f, 2f, 0x66000000)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(Ui.dp(context, 8f), 0, Ui.dp(context, 8f), 0)
            }
            text = "Now Playing"
        }

        halfStageArtistView = TextView(context).apply {
            setTextColor(0xEBFFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
            setShadowLayer(6f, 0f, 1f, 0x55000000)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(context, 6f)
                marginStart = Ui.dp(context, 8f)
                marginEnd = Ui.dp(context, 8f)
            }
            text = "Sonos"
        }

        halfStageQualityBadge = TextView(context).apply {
            setTextColor(0xD8FFFFFF.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.04f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = Ui.roundRect(0x26FFFFFF, Ui.dp(context, 8f)).apply {
                setStroke(Ui.dp(context, 0.8f), 0x2EFFFFFF)
            }
            setPadding(Ui.dp(context, 9f), Ui.dp(context, 3f), Ui.dp(context, 9f), Ui.dp(context, 3f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = Ui.dp(context, 10f)
            }
            visibility = View.GONE
        }

        centerCol.addView(halfArtStack)
        centerCol.addView(halfStageTitleView)
        centerCol.addView(halfStageArtistView)
        centerCol.addView(halfStageQualityBadge)

        // Bottom Dock: Compact SquigglySeekBarView + Centered Transport + Compact - [%] + Volume Pill
        val bottomDock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        halfStageScrubberRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(context, 4f)
                bottomMargin = Ui.dp(context, 14f)
                marginStart = Ui.dp(context, 6f)
                marginEnd = Ui.dp(context, 6f)
            }
        }
        halfStageElapsedText = TextView(context).apply {
            setTextColor(0xD8FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 44f), LinearLayout.LayoutParams.WRAP_CONTENT)
            text = "0:00"
        }
        halfStageWaveSeekBar = SquigglySeekBarView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, Ui.dp(context, 28f), 1f)
            onDraggingChanged = { drag -> isDraggingSeekBar = drag }
            onScrubPreview = { sec ->
                fullStageDisplayedElapsedSec = sec.coerceAtLeast(0)
                fullStageDisplayedPositionMs = fullStageDisplayedElapsedSec * 1000L
                val fmt = formatMmSs(fullStageDisplayedElapsedSec)
                halfStageElapsedText.text = fmt
                if (::fullStageElapsedText.isInitialized) fullStageElapsedText.text = fmt
            }
            onSeekCommit = { sec ->
                lastUserSeekMs = SystemClock.uptimeMillis()
                fullStageDisplayedElapsedSec = sec.coerceAtLeast(0)
                fullStageDisplayedPositionMs = fullStageDisplayedElapsedSec * 1000L
                MediaMonitor.seekTo(fullStageDisplayedPositionMs)
                syncStageScrubberUi()
            }
        }
        halfStageDurationText = TextView(context).apply {
            setTextColor(0xD8FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 44f), LinearLayout.LayoutParams.WRAP_CONTENT)
            text = "0:00"
        }
        halfStageScrubberRow.addView(halfStageElapsedText)
        halfStageScrubberRow.addView(halfStageWaveSeekBar)
        halfStageScrubberRow.addView(halfStageDurationText)

        fun createHalfIconBtn(
            iconRes: Int,
            sizeDp: Float = 42f,
            padDp: Float = 10f,
            onClickAction: () -> Unit,
        ): ImageView = ImageView(context).apply {
            setImageResource(iconRes)
            setColorFilter(0xD8FFFFFF.toInt())
            val s = Ui.dp(context, sizeDp)
            layoutParams = LinearLayout.LayoutParams(s, s)
            val p = Ui.dp(context, padDp)
            setPadding(p, p, p, p)
            background = Ui.roundRect(0x00FFFFFF, Ui.dp(context, sizeDp / 2f))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                scheduleFullStageIdleDismissIfPaused(forceReset = true)
                onClickAction()
            }
        }.also { applySpringTouch(it) }

        val transportRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = Ui.dp(context, 16f)
            }
        }

        val gap = Ui.dp(context, 12f)
        halfStageFavBtn = createHalfIconBtn(R.drawable.ic_heart_outline) {
            toggleFavoriteCurrentTrack()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = gap
        }
        halfStageShuffleBtn = createHalfIconBtn(R.drawable.ic_shuffle) {
            MediaMonitor.toggleShuffle()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = gap
        }
        halfStagePrevBtn = createHalfIconBtn(R.drawable.ic_skip_previous, sizeDp = 46f, padDp = 10f) {
            MediaMonitor.prev(context)
        }.apply {
            setColorFilter(Color.WHITE)
            (layoutParams as LinearLayout.LayoutParams).marginEnd = gap
        }
        halfStagePlayBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_play)
            setColorFilter(0xFF14161A.toInt())
            val s = Ui.dp(context, 58f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                marginEnd = gap
                rightMargin = gap
            }
            val p = Ui.dp(context, 14f)
            setPadding(p, p, p, p)
            background = Ui.roundRect(0xF2FFFFFF.toInt(), Ui.dp(context, 29f))
            elevation = Ui.dp(context, 10f).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener {
                scheduleFullStageIdleDismissIfPaused(forceReset = true)
                if (stageLaunchedAsSonosHub && (lastMediaState?.isPlaying != true || lastMediaState?.title.isNullOrEmpty())) {
                    SonosMonitor.resumeOrPlayDefaultAsync()
                } else {
                    MediaMonitor.playPause(context)
                }
            }
        }.also { applySpringTouch(it) }
        halfStageNextBtn = createHalfIconBtn(R.drawable.ic_skip_next, sizeDp = 46f, padDp = 10f) {
            MediaMonitor.next(context)
        }.apply {
            setColorFilter(Color.WHITE)
            (layoutParams as LinearLayout.LayoutParams).marginEnd = gap
        }
        halfStageRepeatBtn = createHalfIconBtn(R.drawable.ic_repeat) {
            MediaMonitor.toggleRepeat()
        }

        transportRow.addView(halfStageFavBtn)
        transportRow.addView(halfStageShuffleBtn)
        transportRow.addView(halfStagePrevBtn)
        transportRow.addView(halfStagePlayBtn)
        transportRow.addView(halfStageNextBtn)
        transportRow.addView(halfStageRepeatBtn)

        // Compact - [%] + Volume Pill bound to SonosMonitor / MediaMonitor
        halfStageVolumePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(context, 8f), Ui.dp(context, 4f), Ui.dp(context, 8f), Ui.dp(context, 4f))
            background = Ui.roundRect(0x29FFFFFF, Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 1.1f), 0x3DFFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        halfStageVolumeMinusBtn = TextView(context).apply {
            text = "−"
            contentDescription = "Volume Down"
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            minWidth = Ui.dp(context, 48f)
            minHeight = Ui.dp(context, 40f)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                scheduleFullStageIdleDismissIfPaused(forceReset = true)
                stepUserVolume(-1)
            }
        }
        applySpringTouch(halfStageVolumeMinusBtn)

        halfStageVolumePctText = TextView(context).apply {
            text = "50%"
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            minWidth = Ui.dp(context, 62f)
            minHeight = Ui.dp(context, 40f)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                scheduleFullStageIdleDismissIfPaused(forceReset = true)
                openFullStageKnobOverlay()
            }
        }

        halfStageVolumePlusBtn = TextView(context).apply {
            text = "+"
            contentDescription = "Volume Up"
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            minWidth = Ui.dp(context, 48f)
            minHeight = Ui.dp(context, 40f)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                scheduleFullStageIdleDismissIfPaused(forceReset = true)
                stepUserVolume(+1)
            }
        }
        applySpringTouch(halfStageVolumePlusBtn)

        halfStageVolumePill.addView(halfStageVolumeMinusBtn)
        halfStageVolumePill.addView(halfStageVolumePctText)
        halfStageVolumePill.addView(halfStageVolumePlusBtn)

        bottomDock.addView(halfStageScrubberRow)
        bottomDock.addView(transportRow)
        bottomDock.addView(halfStageVolumePill)

        contentCol.addView(topBar)
        contentCol.addView(centerCol)
        contentCol.addView(bottomDock)
        halfStageRoot.addView(contentCol)
    }

    private fun getPillMatchedDialPanelBg(): android.graphics.drawable.GradientDrawable {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val opacity = prefs.getInt(
            ConfigReceiver.KEY_NOW_PLAYING_OPACITY,
            ConfigReceiver.DEFAULT_NOW_PLAYING_OPACITY
        ).coerceIn(2, 100)
        val alphaInt = (opacity * 255 / 100).coerceIn(0, 255)
        val cardColor = (alphaInt shl 24) or 0x181A1E
        return Ui.roundRect(cardColor, Ui.dp(context, 30f)).apply {
            setStroke(Ui.dp(context, 1.2f), 0x42FFFFFF)
        }
    }

    private fun initFullStageKnobOverlay() {
        fullStageKnobOverlay = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0xB3000000.toInt())
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { closeFullStageKnobOverlay() }
        }
        val cardW = min((reqW * 0.90f).toInt(), Ui.dp(context, 460f))
        fullStageKnobPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pH = Ui.dp(context, 24f)
            val pV = Ui.dp(context, 20f)
            setPadding(pH, pV, pH, pV)
            background = Ui.roundRect(0xF2181C24.toInt(), Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 1f), 0x38FFFFFF)
            }
            elevation = Ui.dp(context, 22f).toFloat()
            layoutParams = FrameLayout.LayoutParams(cardW, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            isClickable = true
        }
        val hdr = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val hdrCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        hdrCol.addView(TextView(context).apply {
            text = "VOLUME CONTROL"
            setTextColor(0x99FFFFFF.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.08f
        })
        fullStageKnobRoomTitle = TextView(context).apply {
            text = "Sonos"
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        hdrCol.addView(fullStageKnobRoomTitle)
        val closeBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(Color.WHITE)
            val s = Ui.dp(context, 36f)
            val p = Ui.dp(context, 9f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(s, s)
            background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, 18f))
            isClickable = true
            isFocusable = true
            setOnClickListener { closeFullStageKnobOverlay() }
        }
        hdr.addView(hdrCol)
        hdr.addView(closeBtn)

        val dialSize = Ui.dp(context, if (screenPortrait) 236f else 258f)
        fullStageKnobDialView = RotaryVolumeDialView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dialSize, dialSize).apply {
                topMargin = Ui.dp(context, 10f)
                bottomMargin = Ui.dp(context, 10f)
            }
            onVolumeScrub = { v -> onUserVolumeScrub(v) }
            onVolumeCommit = { v -> commitUserVolume(v) }
        }

        val fineRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        fun fineBtn(label: String, delta: Int) = TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 68f), Ui.dp(context, 48f))
            background = Ui.roundRect(0x1EFFFFFF, Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 1f), 0x2EFFFFFF)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { stepUserVolume(delta) }
        }
        fullStageKnobMuteIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_volume_up)
            setColorFilter(0xFF14161A.toInt())
            val s = Ui.dp(context, 20f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                marginEnd = Ui.dp(context, 8f)
                rightMargin = Ui.dp(context, 8f)
            }
        }
        fullStageKnobMuteLabel = TextView(context).apply {
            text = "Mute"
            setTextColor(0xFF14161A.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        }
        fullStageKnobMuteBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = Ui.roundRect(0xF2FFFFFF.toInt(), Ui.dp(context, 24f))
            layoutParams = LinearLayout.LayoutParams(0, Ui.dp(context, 48f), 1f).apply {
                val gap = Ui.dp(context, 12f)
                marginStart = gap
                marginEnd = gap
                leftMargin = gap
                rightMargin = gap
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleVolumeMute() }
            addView(fullStageKnobMuteIcon)
            addView(fullStageKnobMuteLabel)
        }
        fineRow.addView(fineBtn("−1", -1))
        fineRow.addView(fullStageKnobMuteBtn)
        fineRow.addView(fineBtn("+1", 1))

        fullStageKnobRoomList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(context, 14f)
            }
            visibility = View.GONE
        }

        fullStageKnobPanel.addView(hdr)
        fullStageKnobPanel.addView(fullStageKnobDialView)
        fullStageKnobPanel.addView(fineRow)
        fullStageKnobPanel.addView(fullStageKnobRoomList)
        fullStageKnobOverlay.addView(fullStageKnobPanel)
    }

    private fun resolveActiveVolumeRoomLabel(): String {
        val activeOrigin = MediaMonitor.classifySource(lastMediaState?.source ?: "", lastMediaState?.packageName ?: "")
        val isSonosKnobContext = stageLaunchedAsSonosHub ||
            (activeOrigin == MediaMonitor.PlaybackOrigin.SONOS && SonosMonitor.hasDiscoveredSpeakers())
        return when {
            isSonosKnobContext -> lastMediaState?.groupLabel?.takeIf { it.isNotEmpty() }
                ?: SonosMonitor.getActiveGroupLabel()
            activeOrigin == MediaMonitor.PlaybackOrigin.SENDSPIN ->
                lastMediaState?.deviceName?.takeIf { it.isNotEmpty() } ?: "Music Assistant"
            else -> lastMediaState?.deviceName?.ifEmpty { "Portal Speaker" } ?: "Portal Speaker"
        }
    }

    private fun showSonosTwistRing(pivotX: Float, pivotY: Float, spanPx: Float, angleDeg: Float) {
        if (!::sonosTwistRingView.isInitialized) return
        handler.removeCallbacks(twistRingAutoFadeRunnable)
        sonosTwistRingView.animate().cancel()
        sonosTwistRingView.alpha = 1f
        sonosTwistRingView.visibility = View.VISIBLE
        sonosTwistRingView.bringToFront()
        updateSonosTwistRing(pivotX, pivotY, spanPx, angleDeg)
    }

    private fun updateSonosTwistRing(pivotX: Float, pivotY: Float, spanPx: Float, angleDeg: Float) {
        if (!::sonosTwistRingView.isInitialized) return
        handler.removeCallbacks(twistRingAutoFadeRunnable)
        val vol = if (isVolumeMuted) 0 else currentVolumePercent.coerceIn(0, 100)
        sonosTwistRingView.updateFromTwist(
            pivotX = pivotX,
            pivotY = pivotY,
            spanPx = spanPx,
            angleDeg = angleDeg,
            volume = vol,
            isMuted = isVolumeMuted,
            roomName = resolveActiveVolumeRoomLabel()
        )
    }

    private fun scheduleSonosTwistRingFadeOut() {
        if (!::sonosTwistRingView.isInitialized || sonosTwistRingView.visibility != View.VISIBLE) return
        handler.removeCallbacks(twistRingAutoFadeRunnable)
        handler.postDelayed(twistRingAutoFadeRunnable, twistRingHoldMs)
    }

    private fun fadeOutSonosTwistRing() {
        if (!::sonosTwistRingView.isInitialized || sonosTwistRingView.visibility != View.VISIBLE) return
        sonosTwistRingView.animate().cancel()
        sonosTwistRingView.animate()
            .alpha(0f)
            .setDuration(twistRingFadeMs)
            .withEndAction {
                sonosTwistRingView.visibility = View.GONE
                sonosTwistRingView.alpha = 1f
            }
            .start()
    }

    private fun hideSonosTwistRingImmediate() {
        handler.removeCallbacks(twistRingAutoFadeRunnable)
        if (::sonosTwistRingView.isInitialized) {
            sonosTwistRingView.animate().cancel()
            sonosTwistRingView.visibility = View.GONE
            sonosTwistRingView.alpha = 1f
        }
    }

    private fun resetFullStageKnobAutoFadeIfVisible() {
        if (!::fullStageKnobOverlay.isInitialized || fullStageKnobOverlay.visibility != View.VISIBLE) return
        handler.removeCallbacks(fullStageKnobAutoFadeRunnable)
        fullStageKnobOverlay.animate().cancel()
        fullStageKnobOverlay.alpha = 1f
        handler.postDelayed(fullStageKnobAutoFadeRunnable, knobOverlayIdleMs)
    }

    private fun fadeOutFullStageKnobOverlay() {
        if (!::fullStageKnobOverlay.isInitialized || fullStageKnobOverlay.visibility != View.VISIBLE) return
        fullStageKnobOverlay.animate().cancel()
        fullStageKnobOverlay.animate()
            .alpha(0f)
            .setDuration(knobOverlayFadeMs)
            .withEndAction { closeFullStageKnobOverlay() }
            .start()
    }

    private fun openFullStageKnobOverlay() {
        if (!::fullStageKnobOverlay.isInitialized) return
        hideSonosTwistRingImmediate()
        closeFullStageSheets()
        if (::fullStageKnobPanel.isInitialized) {
            fullStageKnobPanel.background = getPillMatchedDialPanelBg()
        }
        scheduleFullStageIdleDismissIfPaused(forceReset = true)
        val activeOrigin = MediaMonitor.classifySource(lastMediaState?.source ?: "", lastMediaState?.packageName ?: "")
        val isSonosKnobContext = stageLaunchedAsSonosHub ||
            (activeOrigin == MediaMonitor.PlaybackOrigin.SONOS && SonosMonitor.hasDiscoveredSpeakers())
        fullStageKnobRoomTitle.text = resolveActiveVolumeRoomLabel()
        syncVolumeUi()
        fullStageKnobOverlay.animate().cancel()
        fullStageKnobOverlay.alpha = 1f
        fullStageKnobOverlay.visibility = View.VISIBLE
        fullStageKnobOverlay.bringToFront()
        resetFullStageKnobAutoFadeIfVisible()
        if (isSonosKnobContext) {
            populateKnobRoomTrimmers()
        } else {
            fullStageKnobNormalizeBtn = null
            fullStageKnobRoomRows.clear()
            if (::fullStageKnobRoomList.isInitialized) {
                fullStageKnobRoomList.removeAllViews()
                fullStageKnobRoomList.visibility = View.GONE
            }
        }
    }

    private fun closeFullStageKnobOverlay() {
        handler.removeCallbacks(fullStageKnobAutoFadeRunnable)
        if (::fullStageKnobOverlay.isInitialized) {
            fullStageKnobOverlay.animate().cancel()
            fullStageKnobOverlay.alpha = 1f
            if (fullStageKnobOverlay.visibility == View.VISIBLE) {
                fullStageKnobOverlay.visibility = View.GONE
                fullStageKnobNormalizeBtn = null
                fullStageKnobRoomRows.clear()
                if (::fullStageKnobRoomList.isInitialized) {
                    fullStageKnobRoomList.removeAllViews()
                    fullStageKnobRoomList.visibility = View.GONE
                }
            }
        }
    }

    private fun populateKnobRoomTrimmers() {
        if (!::fullStageKnobRoomList.isInitialized) return
        fullStageKnobNormalizeBtn = null
        fullStageKnobRoomRows.clear()
        fullStageKnobRoomList.removeAllViews()
        fullStageKnobRoomList.visibility = View.GONE
        if (!SonosMonitor.hasDiscoveredSpeakers()) return
        SonosMonitor.refreshSpeakersAndVolumes { list ->
            if (!mediaStageOpen || fullStageKnobOverlay.visibility != View.VISIBLE) return@refreshSpeakersAndVolumes
            val grouped = list.filter { it.isCoordinator || it.isJoinedToActive }
            if (grouped.size <= 1) {
                fullStageKnobRoomList.visibility = View.GONE
                return@refreshSpeakersAndVolumes
            }
            fullStageKnobNormalizeBtn = null
            fullStageKnobRoomRows.clear()
            fullStageKnobRoomList.removeAllViews()
            fullStageKnobRoomList.visibility = View.VISIBLE
            fullStageKnobRoomList.addView(View(context).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(context, 1f)).apply {
                    bottomMargin = Ui.dp(context, 10f)
                }
                setBackgroundColor(0x22FFFFFF)
            })
            val effTarget = if (isVolumeMuted) 0 else currentVolumePercent.coerceIn(0, 100)
            val normBtn = TextView(context).apply {
                text = "⚖ Match All ($effTarget%)"
                setTextColor(Color.WHITE)
                typeface = Ui.bold(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(Ui.dp(context, 12f), Ui.dp(context, 5f), Ui.dp(context, 12f), Ui.dp(context, 5f))
                background = Ui.roundRect(0x28FFFFFF, Ui.dp(context, 14f)).apply {
                    setStroke(Ui.dp(context, 1f), 0x38FFFFFF)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val target = currentVolumePercent.coerceIn(0, 100)
                    isVolumeMuted = target == 0
                    lastUserVolumeChangeMs = SystemClock.uptimeMillis()
                    lastSentVolumeMs = lastUserVolumeChangeMs
                    SonosMonitor.normalizeGroupVolumeAsync(target)
                    syncVolumeUi()
                }
            }
            fullStageKnobNormalizeBtn = normBtn
            fullStageKnobRoomList.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = Ui.dp(context, 8f)
                }
                addView(TextView(context).apply {
                    text = "ROOM LEVELS"
                    setTextColor(0x99FFFFFF.toInt())
                    typeface = Ui.bold(context)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    letterSpacing = 0.08f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(normBtn)
            })
            val dialAccent = if (lastAccentColor != 0) lastAccentColor else 0xFFFF9F43.toInt()
            for (spk in grouped.take(4)) {
                val pctTv = TextView(context).apply {
                    text = if (isVolumeMuted) "Mute" else "${spk.volume}%"
                    setTextColor(if (isVolumeMuted) 0xFFFF8A80.toInt() else 0xEBFFFFFF.toInt())
                    typeface = Ui.bold(context)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 44f), LinearLayout.LayoutParams.WRAP_CONTENT)
                }
                val bar = WaveVolumeBarView(context).apply {
                    setState(if (isVolumeMuted) 0 else spk.volume.coerceIn(0, 100), isVolumeMuted, dialAccent)
                    layoutParams = LinearLayout.LayoutParams(0, Ui.dp(context, 26f), 1f)
                    onVolumeScrub = { pct ->
                        isVolumeMuted = false
                        lastUserVolumeChangeMs = SystemClock.uptimeMillis()
                        pctTv.text = "$pct%"
                        pctTv.setTextColor(0xEBFFFFFF.toInt())
                    }
                    onVolumeCommit = { pct ->
                        isVolumeMuted = false
                        lastUserVolumeChangeMs = SystemClock.uptimeMillis()
                        SonosMonitor.setSpeakerVolumeAsync(spk.ip, pct)
                        currentVolumePercent = SonosMonitor.getActiveGroupAverageVolume()
                        syncVolumeUi()
                    }
                }
                fullStageKnobRoomRows.add(Triple(spk.ip, bar, pctTv))
                fullStageKnobRoomList.addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = Ui.dp(context, 6f)
                    }
                    addView(TextView(context).apply {
                        text = spk.roomName
                        setTextColor(0xE0FFFFFF.toInt())
                        typeface = Ui.medium(context)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 126f), LinearLayout.LayoutParams.WRAP_CONTENT)
                    })
                    addView(bar)
                    addView(pctTv)
                })
            }
        }
    }

    private fun initFullStageLeftSpeakersSheet() {
        val sheetW = min((reqW * 0.36f).toInt().coerceAtLeast(Ui.dp(context, 290f)), Ui.dp(context, 340f))
        fullStageLeftSheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = Ui.dp(context, 16f)
            setPadding(pad, pad, pad, pad)
            background = Ui.roundRect(0xEE181C24.toInt(), Ui.dp(context, 24f)).apply {
                setStroke(Ui.dp(context, 1f), 0x38FFFFFF)
            }
            elevation = Ui.dp(context, 20f).toFloat()
            layoutParams = FrameLayout.LayoutParams(sheetW, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START).apply {
                val m = Ui.dp(context, 14f)
                setMargins(m, m, m, m)
            }
            visibility = View.GONE
            isClickable = true
        }
        val hdr = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Ui.dp(context, 6f)
            }
        }
        val titleTv = TextView(context).apply {
            text = "SPEAKERS & GROUPING"
            setTextColor(0xFF6E6E73.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextColor(0xFF1C1C1E.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            val s = Ui.dp(context, 30f)
            layoutParams = LinearLayout.LayoutParams(s, s)
            background = Ui.roundRect(0x14000000, Ui.dp(context, 15f))
            isClickable = true
            setOnClickListener { closeFullStageSheets() }
        }
        hdr.addView(titleTv)
        hdr.addView(closeBtn)

        val helperTv = TextView(context).apply {
            text = "Tap Join to group other Sonos rooms with this speaker."
            setTextColor(0xFF6E6E73.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Ui.dp(context, 10f)
            }
        }
        val scroll = android.widget.ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        fullStageSpeakerList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        scroll.addView(fullStageSpeakerList)
        fullStageLeftSheet.addView(hdr)
        fullStageLeftSheet.addView(helperTv)
        fullStageLeftSheet.addView(scroll)
    }

    private fun openLeftSpeakersSheet() {
        if (!::fullStageLeftSheet.isInitialized) return
        closeFullStageSheets()
        fullStageDrawerScrim.visibility = View.VISIBLE
        fullStageLeftSheet.visibility = View.VISIBLE
        fullStageLeftSheet.bringToFront()
        scheduleFullStageIdleDismissIfPaused(forceReset = true)
        renderSpeakersLoading("Loading Sonos rooms…")
        SonosMonitor.refreshSpeakersAndVolumes { list ->
            if (!mediaStageOpen || fullStageLeftSheet.visibility != View.VISIBLE) return@refreshSpeakersAndVolumes
            renderSpeakersSheetRows(list)
        }
    }

    private fun renderSpeakersLoading(msg: String) {
        fullStageSpeakerList.removeAllViews()
        fullStageSpeakerList.addView(TextView(context).apply {
            text = msg
            setTextColor(0xFF6E6E73.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(Ui.dp(context, 6f), Ui.dp(context, 12f), Ui.dp(context, 6f), Ui.dp(context, 12f))
        })
    }

    private fun renderSpeakersSheetRows(list: List<SonosMonitor.SpeakerSummary>) {
        fullStageSpeakerList.removeAllViews()
        if (list.isEmpty()) {
            renderSpeakersLoading("No Sonos speakers found on Wi-Fi yet.")
            return
        }
        for (spk in list) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val pad = Ui.dp(context, 11f)
                setPadding(pad, pad, pad, pad)
                background = Ui.roundRect(Color.WHITE, Ui.dp(context, 14f))
                elevation = Ui.dp(context, 2f).toFloat()
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = Ui.dp(context, 8f)
                }
            }
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val infoCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(context).apply {
                text = spk.roomName
                setTextColor(0xFF1C1C1E.toInt())
                typeface = Ui.bold(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            })
            infoCol.addView(TextView(context).apply {
                text = spk.subtitle
                setTextColor(0xFF6E6E73.toInt())
                typeface = Ui.medium(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            })
            val actionView: TextView = if (spk.isCoordinator) {
                TextView(context).apply {
                    text = "Playing"
                    setTextColor(0xFFE87722.toInt())
                    typeface = Ui.bold(context)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                }
            } else {
                TextView(context).apply {
                    text = if (spk.isJoinedToActive) "Joined ✓" else "+ Join"
                    setTextColor(if (spk.isJoinedToActive) Color.WHITE else 0xFF1C1C1E.toInt())
                    typeface = Ui.bold(context)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(Ui.dp(context, 12f), Ui.dp(context, 6f), Ui.dp(context, 12f), Ui.dp(context, 6f))
                    background = Ui.roundRect(
                        if (spk.isJoinedToActive) 0xFFE87722.toInt() else 0xFFF2F2F7.toInt(),
                        Ui.dp(context, 14f)
                    )
                    isClickable = true
                    setOnClickListener {
                        if (spk.isJoinedToActive) {
                            SonosMonitor.leaveGroup(spk.ip) { openLeftSpeakersSheet() }
                        } else {
                            SonosMonitor.joinSpeakerToActive(spk.ip) { openLeftSpeakersSheet() }
                        }
                    }
                }
            }
            top.addView(infoCol)
            top.addView(actionView)

            val volPctTv = TextView(context).apply {
                text = "${spk.volume}%"
                setTextColor(0xFF1C1C1E.toInt())
                typeface = Ui.bold(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 38f), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            val volSlider = WaveVolumeBarView(context).apply {
                setState(spk.volume.coerceIn(0, 100), muted = false, accent = 0xFFE87722.toInt())
                layoutParams = LinearLayout.LayoutParams(0, Ui.dp(context, 26f), 1f)
                onVolumeScrub = { p -> volPctTv.text = "$p%" }
                onVolumeCommit = { p ->
                    volPctTv.text = "$p%"
                    SonosMonitor.setSpeakerVolumeAsync(spk.ip, p)
                }
            }
            val volRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Ui.dp(context, 8f)
                }
                addView(TextView(context).apply {
                    text = "🔊"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                })
                addView(volSlider)
                addView(volPctTv)
            }
            card.addView(top)
            card.addView(volRow)
            fullStageSpeakerList.addView(card)
        }
    }

    private fun closeFullStageSheets() {
        closeFullStageKnobOverlay()
        hideSonosTwistRingImmediate()
        if (::fullStageDrawerScrim.isInitialized) fullStageDrawerScrim.visibility = View.GONE
        if (::fullStageLeftSheet.isInitialized) {
            fullStageLeftSheet.visibility = View.GONE
            if (::fullStageSpeakerList.isInitialized) fullStageSpeakerList.removeAllViews()
        }
    }

    fun closeFullStageSheetsIfOpen(): Boolean {
        val knobOpen = ::fullStageKnobOverlay.isInitialized && fullStageKnobOverlay.visibility == View.VISIBLE
        val leftOpen = ::fullStageLeftSheet.isInitialized && fullStageLeftSheet.visibility == View.VISIBLE
        if (!knobOpen && !leftOpen) return false
        closeFullStageSheets()
        return true
    }

    internal fun setFullStagePanelMode(mode: FullStagePanelMode, animate: Boolean = true) {
        if (!::fullStageSplitRow.isInitialized) return
        if (fullStagePanelMode == mode && (mode == FullStagePanelMode.NONE || fullStageRightPanel.visibility == View.VISIBLE)) {
            return
        }
        fullStagePanelMode = mode
        if (animate && fullStageRoot.isAttachedToWindow) {
            android.transition.TransitionManager.beginDelayedTransition(
                fullStageRoot,
                android.transition.AutoTransition().setDuration(260L)
            )
        }
        val splitActive = mode != FullStagePanelMode.NONE
        if (splitActive) {
            if (::fullStageCenterStageCol.isInitialized) {
                fullStageCenterStageCol.visibility = View.GONE
            }
            fullStageSplitRow.visibility = View.VISIBLE
            fullStageRightPanel.visibility = View.VISIBLE
            fullStageLyricsScroll.visibility = if (mode == FullStagePanelMode.LYRICS) View.VISIBLE else View.GONE
            fullStageQueueScroll.visibility = if (mode == FullStagePanelMode.QUEUE) View.VISIBLE else View.GONE
            if (::fullStageSplitTitleView.isInitialized && ::fullStageTitleView.isInitialized) {
                fullStageSplitTitleView.text = fullStageTitleView.text
            }
            if (::fullStageSplitArtistView.isInitialized && ::fullStageArtistView.isInitialized) {
                fullStageSplitArtistView.text = fullStageArtistView.text
            }
        } else {
            if (::fullStageCenterStageCol.isInitialized) {
                fullStageCenterStageCol.visibility = View.VISIBLE
            }
            fullStageSplitRow.visibility = View.GONE
            fullStageRightPanel.visibility = View.GONE
            fullStageLyricsScroll.visibility = View.GONE
            fullStageQueueScroll.visibility = View.GONE
        }

        val lyricsActive = mode == FullStagePanelMode.LYRICS
        val queueActive = mode == FullStagePanelMode.QUEUE
        if (::fullStageLyricsBtn.isInitialized) {
            fullStageLyricsBtn.background = Ui.roundRect(if (lyricsActive) 0x38FFFFFF else 0x00FFFFFF, Ui.dp(context, 24f))
            fullStageLyricsBtn.setColorFilter(if (lyricsActive) Color.WHITE else 0xA6FFFFFF.toInt())
        }
        if (::fullStageQueueBtn.isInitialized) {
            fullStageQueueBtn.background = Ui.roundRect(if (queueActive) 0x38FFFFFF else 0x00FFFFFF, Ui.dp(context, 24f))
            fullStageQueueBtn.setColorFilter(if (queueActive) Color.WHITE else 0xA6FFFFFF.toInt())
        }

        if (lyricsActive) {
            loadLyricsForCurrentTrack(force = false)
            handler.removeCallbacks(stageProgressTick)
            val state = lastMediaState
            if (mediaStageOpen && mediaStageFullScreen && state != null &&
                MediaMonitor.shouldAdvanceProgressTicker(state.isPlaying, fullStageDisplayedPositionMs, fullStageCurrentDurationMs)
            ) {
                handler.postDelayed(stageProgressTick, 300L)
            }
        } else if (queueActive) {
            loadQueueForCurrentTrack()
        }
    }

    fun resetFullStageTransientUi() {
        closeFullStageSheets()
        lyricsFetchGen++
        queueFetchGen++
        lastQueueSyncedTitle = ""
        if (fullStagePanelMode != FullStagePanelMode.NONE && ::fullStageSplitRow.isInitialized) {
            setFullStagePanelMode(FullStagePanelMode.NONE, animate = false)
        }
    }

    private fun currentTrackFavoriteKey(state: MediaMonitor.State?): String {
        if (state == null) return ""
        val uri = state.trackUri.trim()
        if (uri.isNotEmpty()) return uri.lowercase()
        val title = state.title.trim().lowercase()
        val artist = state.artist.trim().lowercase()
        return if (title.isEmpty()) "" else "$title|$artist"
    }

    private fun syncFavoriteButtonState(state: MediaMonitor.State?) {
        if (!::fullStageFavBtn.isInitialized) return
        val key = currentTrackFavoriteKey(state)
        val inSonosFavs = state != null && SonosMonitor.isTrackInCachedFavorites(state.title, state.trackUri)
        val isFav = inSonosFavs || (key.isNotEmpty() && localFavorites.contains(key))
        if (::fullStageFavBtn.isInitialized) {
            fullStageFavBtn.setImageResource(if (isFav) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline)
            fullStageFavBtn.setColorFilter(if (isFav) 0xFFFF5E7D.toInt() else 0xD8FFFFFF.toInt())
        }
        if (::halfStageFavBtn.isInitialized) {
            halfStageFavBtn.setImageResource(if (isFav) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline)
            halfStageFavBtn.setColorFilter(if (isFav) 0xFFFF5E7D.toInt() else 0xD8FFFFFF.toInt())
        }
    }

    private fun toggleFavoriteCurrentTrack() {
        val state = lastMediaState ?: return
        val key = currentTrackFavoriteKey(state)
        if (key.isEmpty()) return
        val added = if (localFavorites.contains(key)) {
            localFavorites.remove(key)
            false
        } else {
            localFavorites.add(key)
            true
        }
        try {
            val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            prefs.edit().putStringSet(favoritePrefKey, HashSet(localFavorites)).apply()
        } catch (_: Exception) {}
        syncFavoriteButtonState(state)
        Log.d(TAG, "Favorite toggled: $key -> $added")
    }

    private fun syncShuffleRepeatButtons(state: MediaMonitor.State?) {
        val playMode = state?.playMode.orEmpty()
        val shuffleOn = state?.shuffleEnabled == true || SonosMonitor.isShuffleMode(playMode)
        val repeatMode = when {
            playMode.isNotEmpty() -> SonosMonitor.parseRepeatMode(playMode)
            state?.repeatEnabled == true -> SonosMonitor.RepeatMode.ALL
            else -> SonosMonitor.RepeatMode.OFF
        }
        if (::fullStageShuffleBtn.isInitialized) {
            fullStageShuffleBtn.setColorFilter(if (shuffleOn) 0xFFFFFFFF.toInt() else 0x80FFFFFF.toInt())
            fullStageShuffleBtn.background = Ui.roundRect(if (shuffleOn) 0x30FFFFFF else 0x00FFFFFF, Ui.dp(context, 24f))
        }
        if (::halfStageShuffleBtn.isInitialized) {
            halfStageShuffleBtn.setColorFilter(if (shuffleOn) 0xFFFFFFFF.toInt() else 0x80FFFFFF.toInt())
            halfStageShuffleBtn.background = Ui.roundRect(if (shuffleOn) 0x30FFFFFF else 0x00FFFFFF, Ui.dp(context, 21f))
        }
        if (::fullStageRepeatBtn.isInitialized) {
            val repeatOn = repeatMode != SonosMonitor.RepeatMode.OFF
            fullStageRepeatBtn.setImageResource(
                if (repeatMode == SonosMonitor.RepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
            )
            fullStageRepeatBtn.setColorFilter(if (repeatOn) 0xFFFFFFFF.toInt() else 0x80FFFFFF.toInt())
            fullStageRepeatBtn.background = Ui.roundRect(if (repeatOn) 0x30FFFFFF else 0x00FFFFFF, Ui.dp(context, 24f))
        }
        if (::halfStageRepeatBtn.isInitialized) {
            val repeatOn = repeatMode != SonosMonitor.RepeatMode.OFF
            halfStageRepeatBtn.setImageResource(
                if (repeatMode == SonosMonitor.RepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
            )
            halfStageRepeatBtn.setColorFilter(if (repeatOn) 0xFFFFFFFF.toInt() else 0x80FFFFFF.toInt())
            halfStageRepeatBtn.background = Ui.roundRect(if (repeatOn) 0x30FFFFFF else 0x00FFFFFF, Ui.dp(context, 21f))
        }
    }

    private fun loadLyricsForCurrentTrack(force: Boolean = false) {
        if (!::fullStageLyricsContainer.isInitialized) return
        val state = lastMediaState ?: return
        val key = LyricsClient.buildCacheKey(state.artist, state.title, state.album)
        if (!force && key == currentLyricsTrackKey && currentLyricsResult != null) {
            updateActiveLyricHighlight(fullStageDisplayedPositionMs)
            return
        }
        currentLyricsTrackKey = key
        currentLyricsResult = null
        lastActiveLyricIndex = -2
        val gen = ++lyricsFetchGen
        fullStageLyricsContainer.removeAllViews()
        fullStageLyricsStatus.text = if (state.title.isBlank()) "No lyrics found" else "Loading lyrics…"
        fullStageLyricsContainer.addView(fullStageLyricsStatus)
        if (state.title.isBlank()) return

        LyricsClient.fetchLyrics(
            artist = state.artist,
            title = state.title,
            album = state.album,
            durationSec = state.durationSec,
        ) { result ->
            if (gen != lyricsFetchGen || !::fullStageLyricsContainer.isInitialized) return@fetchLyrics
            currentLyricsResult = result
            renderLyricsResult(result)
        }
    }

    private fun renderLyricsResult(result: LyricsClient.LyricsResult) {
        fullStageLyricsContainer.removeAllViews()
        currentLyricsLineViews = emptyList()
        lastActiveLyricIndex = -2

        if (result.instrumental) {
            fullStageLyricsStatus.text = "♪ Instrumental"
            fullStageLyricsContainer.addView(fullStageLyricsStatus)
            return
        }
        if (result.isEmpty) {
            fullStageLyricsStatus.text = "No lyrics found"
            fullStageLyricsContainer.addView(fullStageLyricsStatus)
            return
        }

        val views = ArrayList<TextView>()
        if (result.isSynced) {
            for (line in result.syncedLines) {
                val tv = TextView(context).apply {
                    text = line.text
                    setTextColor(0x70FFFFFF)
                    typeface = Ui.bold(context)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                    setLineSpacing(Ui.dp(context, 4f).toFloat(), 1f)
                    setPadding(0, Ui.dp(context, 9f), 0, Ui.dp(context, 9f))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    isClickable = fullStageCanSeek
                    setOnClickListener {
                        if (fullStageCanSeek) {
                            lastUserSeekMs = SystemClock.uptimeMillis()
                            fullStageDisplayedPositionMs = line.timeMs
                            fullStageDisplayedElapsedSec = (line.timeMs / 1000L).toInt()
                            MediaMonitor.seekTo(line.timeMs)
                            updateActiveLyricHighlight(line.timeMs)
                        }
                    }
                }
                fullStageLyricsContainer.addView(tv)
                views.add(tv)
            }
            currentLyricsLineViews = views
            updateActiveLyricHighlight(fullStageDisplayedPositionMs)
        } else {
            for (lineText in result.plainLines) {
                val tv = TextView(context).apply {
                    text = lineText
                    setTextColor(0xD8FFFFFF.toInt())
                    typeface = Ui.medium(context)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setLineSpacing(Ui.dp(context, 4f).toFloat(), 1f)
                    setPadding(0, Ui.dp(context, 6f), 0, Ui.dp(context, 6f))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                fullStageLyricsContainer.addView(tv)
            }
        }
    }

    private fun updateActiveLyricHighlight(positionMs: Long) {
        val result = currentLyricsResult ?: return
        if (!result.isSynced || currentLyricsLineViews.isEmpty()) return
        val activeIdx = LyricsClient.findActiveLineIndex(result.syncedLines, positionMs)
        if (activeIdx == lastActiveLyricIndex) return
        lastActiveLyricIndex = activeIdx
        for (i in currentLyricsLineViews.indices) {
            val tv = currentLyricsLineViews[i]
            when {
                i == activeIdx -> {
                    tv.setTextColor(Color.WHITE)
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
                    tv.alpha = 1f
                }
                i < activeIdx -> {
                    tv.setTextColor(0x99FFFFFF.toInt())
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
                    tv.alpha = 0.55f
                }
                else -> {
                    tv.setTextColor(0xB3FFFFFF.toInt())
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
                    tv.alpha = 0.72f
                }
            }
        }
        if (activeIdx in currentLyricsLineViews.indices && ::fullStageLyricsScroll.isInitialized) {
            val activeView = currentLyricsLineViews[activeIdx]
            fullStageLyricsScroll.post {
                val targetY = (activeView.top - (fullStageLyricsScroll.height * 0.34f).toInt()).coerceAtLeast(0)
                fullStageLyricsScroll.smoothScrollTo(0, targetY)
            }
        }
    }

    private fun loadQueueForCurrentTrack() {
        if (!::fullStageQueueContainer.isInitialized) return
        val gen = ++queueFetchGen
        val state = lastMediaState
        lastQueueSyncedTitle = state?.title.orEmpty()
        val isSonos = state != null && MediaMonitor.classifySource(state.source, state.packageName) == MediaMonitor.PlaybackOrigin.SONOS
        fullStageQueueContainer.removeAllViews()
        renderQueueHeader("NOW PLAYING")
        if (state != null && state.title.isNotEmpty()) {
            fullStageQueueContainer.addView(
                buildQueueRowView(
                    title = state.title,
                    artist = state.artist.ifEmpty { state.album },
                    durationSec = state.durationSec,
                    artBitmap = state.art,
                    artUrl = "",
                    isCurrent = true,
                    onClick = null,
                )
            )
        }
        if (!isSonos) {
            fullStageQueueContainer.addView(TextView(context).apply {
                text = "Up Next queue is available for Sonos playback."
                setTextColor(0x80FFFFFF.toInt())
                typeface = Ui.medium(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, Ui.dp(context, 18f), 0, 0)
            })
            return
        }
        val loadingTv = TextView(context).apply {
            text = "Loading queue…"
            setTextColor(0x80FFFFFF.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, Ui.dp(context, 18f), 0, 0)
        }
        fullStageQueueContainer.addView(loadingTv)

        SonosMonitor.browseQueue(50) { items ->
            if (gen != queueFetchGen || !::fullStageQueueContainer.isInitialized) return@browseQueue
            val curTrackNum = SonosMonitor.getActiveQueueTrackNumber()
            val curTitle = lastMediaState?.title.orEmpty()
            val upNext = items.filter { item ->
                if (curTrackNum > 0) item.trackNumber > curTrackNum else !item.title.equals(curTitle, ignoreCase = true)
            }
            fullStageQueueContainer.removeAllViews()
            renderQueueHeader("NOW PLAYING")
            val curState = lastMediaState
            if (curState != null && curState.title.isNotEmpty()) {
                fullStageQueueContainer.addView(
                    buildQueueRowView(
                        title = curState.title,
                        artist = curState.artist.ifEmpty { curState.album },
                        durationSec = curState.durationSec,
                        artBitmap = curState.art,
                        artUrl = "",
                        isCurrent = true,
                        onClick = null,
                    )
                )
            }
            renderQueueHeader("UP NEXT (${upNext.size})")
            if (upNext.isEmpty()) {
                fullStageQueueContainer.addView(TextView(context).apply {
                    text = "No upcoming tracks in queue"
                    setTextColor(0x80FFFFFF.toInt())
                    typeface = Ui.medium(context)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setPadding(0, Ui.dp(context, 12f), 0, 0)
                })
            } else {
                for (item in upNext) {
                    fullStageQueueContainer.addView(
                        buildQueueRowView(
                            title = item.title,
                            artist = item.subtitle,
                            durationSec = item.durationSec,
                            artBitmap = null,
                            artUrl = item.artUrl,
                            isCurrent = false,
                            onClick = {
                                SonosMonitor.jumpToQueueTrackAsync(item.trackNumber)
                            },
                        )
                    )
                }
            }
        }
    }

    private fun renderQueueHeader(label: String) {
        fullStageQueueContainer.addView(TextView(context).apply {
            text = label
            setTextColor(0x99FFFFFF.toInt())
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.08f
            setPadding(0, Ui.dp(context, if (fullStageQueueContainer.childCount == 0) 2f else 18f), 0, Ui.dp(context, 8f))
        })
    }

    private fun buildQueueRowView(
        title: String,
        artist: String,
        durationSec: Int,
        artBitmap: Bitmap?,
        artUrl: String,
        isCurrent: Boolean,
        onClick: (() -> Unit)?,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(Ui.dp(context, 10f), Ui.dp(context, 9f), Ui.dp(context, 12f), Ui.dp(context, 9f))
        background = Ui.roundRect(if (isCurrent) 0x26FFFFFF else 0x00FFFFFF, Ui.dp(context, 12f))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = Ui.dp(context, 4f)
        }
        val thumbSize = Ui.dp(context, 46f)
        val thumbIv = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                marginEnd = Ui.dp(context, 12f)
                rightMargin = Ui.dp(context, 12f)
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.roundRect(0x22FFFFFF, Ui.dp(context, 8f))
            clipToOutline = true
            if (artBitmap != null && !artBitmap.isRecycled) {
                setImageBitmap(artBitmap)
            } else {
                setImageResource(R.drawable.ic_music)
                if (artUrl.isNotBlank()) {
                    val tagUrl = artUrl
                    tag = tagUrl
                    MediaMonitor.loadThumbAsync(tagUrl, tagUrl) { bmp ->
                        if (bmp != null && tag == tagUrl) {
                            setImageBitmap(bmp)
                        }
                    }
                }
            }
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            typeface = if (isCurrent) Ui.bold(context) else Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (artist.isNotBlank()) {
            textCol.addView(TextView(context).apply {
                text = artist
                setTextColor(0xA6FFFFFF.toInt())
                typeface = Ui.medium(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        addView(thumbIv)
        addView(textCol)
        if (durationSec > 0) {
            addView(TextView(context).apply {
                text = formatMmSs(durationSec)
                setTextColor(0x99FFFFFF.toInt())
                typeface = Ui.medium(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(Ui.dp(context, 10f), 0, 0, 0)
            })
        }
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun syncStageScrubberUi() {
        if (!::fullStageScrubberRow.isInitialized) return
        val atTrackEnd = fullStageCurrentDurationSec > 0 && fullStageDisplayedElapsedSec >= fullStageCurrentDurationSec
        val isPlayingNow = lastMediaState?.isPlaying == true &&
            !atTrackEnd &&
            mediaStageOpen && (mediaStageMode == MediaStageMode.FULL || mediaStageMode == MediaStageMode.HALF_SPLIT)
        if (fullStageCurrentDurationSec <= 0) {
            if (isMusicAssistantPlayback(lastMediaState, lastLaunchedMusicId) && isPlayingNow) {
                val elText = formatMmSs(fullStageDisplayedElapsedSec)
                fullStageScrubberRow.visibility = View.VISIBLE
                fullStageWaveSeekBar.setProgressState(1, 2, isPlayingNow = true, seekEnabled = false)
                fullStageElapsedText.text = elText
                fullStageDurationText.text = "LIVE"
                if (::halfStageScrubberRow.isInitialized) {
                    halfStageScrubberRow.visibility = View.VISIBLE
                    halfStageWaveSeekBar.setProgressState(1, 2, isPlayingNow = true, seekEnabled = false)
                    halfStageElapsedText.text = elText
                    halfStageDurationText.text = "LIVE"
                }
            } else {
                fullStageScrubberRow.visibility = View.GONE
                fullStageWaveSeekBar.setProgressState(0, 0, isPlayingNow = false, seekEnabled = false)
                if (::halfStageScrubberRow.isInitialized) {
                    halfStageScrubberRow.visibility = View.GONE
                    halfStageWaveSeekBar.setProgressState(0, 0, isPlayingNow = false, seekEnabled = false)
                }
            }
            return
        }
        val safeEl = fullStageDisplayedElapsedSec.coerceIn(0, fullStageCurrentDurationSec)
        val elText = formatMmSs(safeEl)
        val durText = formatMmSs(fullStageCurrentDurationSec)
        fullStageScrubberRow.visibility = View.VISIBLE
        fullStageWaveSeekBar.setProgressState(safeEl, fullStageCurrentDurationSec, isPlayingNow, fullStageCanSeek)
        fullStageElapsedText.text = elText
        fullStageDurationText.text = durText
        if (::halfStageScrubberRow.isInitialized) {
            halfStageScrubberRow.visibility = View.VISIBLE
            halfStageWaveSeekBar.setProgressState(safeEl, fullStageCurrentDurationSec, isPlayingNow, fullStageCanSeek)
            halfStageElapsedText.text = elText
            halfStageDurationText.text = durText
        }
    }

    private fun formatMmSs(seconds: Int): String {
        val s = seconds.coerceAtLeast(0)
        val m = s / 60
        val rem = s % 60
        return "$m:%02d".format(Locale.US, rem)
    }

    fun getMediaStageMode(): MediaStageMode = if (!mediaStageOpen) MediaStageMode.PILL else mediaStageMode

    fun getDefaultMediaStageMode(): MediaStageMode = defaultMediaStageMode

    fun openDefaultMediaStage(animate: Boolean = true) {
        when (defaultMediaStageMode) {
            MediaStageMode.PILL -> {
                animatePillPulse()
            }
            MediaStageMode.HALF_SPLIT -> openNowPlayingStage(MediaStageMode.HALF_SPLIT, animate = animate)
            MediaStageMode.FULL -> openNowPlayingStage(MediaStageMode.FULL, animate = animate)
        }
    }

    private fun openNowPlayingStage(fullScreen: Boolean = false) {
        openNowPlayingStage(if (fullScreen) MediaStageMode.FULL else MediaStageMode.HALF_SPLIT, animate = true)
    }

    fun openNowPlayingStage(mode: MediaStageMode, animate: Boolean = true) {
        if (mode == MediaStageMode.PILL) {
            dismissMediaStage(immediate = !animate)
            return
        }
        if (!::nowPlayingStageBackdrop.isInitialized || clockOnly) return
        if (mediaStageOpen) {
            switchMediaStageMode(mode, animate = animate)
            return
        }
        setVolumeDrawerExpanded(false)
        isMediaIdleDismissScheduled = false
        isFullStageIdleDismissScheduled = false
        handler.removeCallbacks(mediaIdleDismissRunnable)
        handler.removeCallbacks(fullStageIdleDismissRunnable)
        pendingHideNowPlayingCard = false
        wasPausedBeforeMediaStage = slideshowPaused
        mediaStageOpen = true
        mediaStageMode = mode
        mediaStageFullScreen = (mode == MediaStageMode.FULL)
        scheduleFullStageIdleDismissIfPaused(forceReset = true)

        if (mode == MediaStageMode.FULL) {
            // Pause photo rotation quietly in Full Screen (no "Paused on this photo" banner or pause dock)
            suspendSlideshowForOverlay()
        }

        if (::nowPlayingCard.isInitialized) {
            nowPlayingCard.visibility = View.GONE
        }
        if (::musicShortcutsContainer.isInitialized) {
            musicShortcutsContainer.visibility = View.GONE
        }

        updateMediaStageFromState(lastMediaState)
        updateClock()
        handler.removeCallbacks(stageProgressTick)
        val curState = lastMediaState
        if (curState != null && MediaMonitor.shouldAdvanceProgressTicker(curState.isPlaying, fullStageDisplayedPositionMs, fullStageCurrentDurationMs)) {
            handler.postDelayed(stageProgressTick, 1000L)
        }
        if (!isDraggingVolume && SystemClock.uptimeMillis() - lastUserVolumeChangeMs > 1500L) {
            val reported = lastMediaState?.volume?.takeIf { it >= 0 }
                ?: MediaMonitor.getStreamVolumePercent(context)
            currentVolumePercent = reported.coerceIn(0, 100)
            isVolumeMuted = (currentVolumePercent == 0)
            if (currentVolumePercent > 0) lastNonZeroVolume = currentVolumePercent
            syncVolumeUi()
        }

        applyMediaStageModeVisibility(mode)
        applyViewportLayoutForMode(mode, animate = animate)
        nowPlayingStageBackdrop.bringToFront()
        nowPlayingStageBackdrop.animate().cancel()
        nowPlayingStageCard.animate().cancel()
        if (animate) {
            nowPlayingStageBackdrop.alpha = 0f
            nowPlayingStageBackdrop.visibility = View.VISIBLE
            nowPlayingStageBackdrop.animate().alpha(1f).setDuration(220).start()
        } else {
            nowPlayingStageBackdrop.alpha = 1f
            nowPlayingStageBackdrop.visibility = View.VISIBLE
        }
    }

    private fun switchMediaStageMode(fullScreen: Boolean) {
        switchMediaStageMode(if (fullScreen) MediaStageMode.FULL else MediaStageMode.HALF_SPLIT, animate = true)
    }

    fun switchMediaStageMode(mode: MediaStageMode, animate: Boolean = true) {
        if (mode == MediaStageMode.PILL) {
            dismissMediaStage(immediate = !animate)
            return
        }
        if (!mediaStageOpen) {
            openNowPlayingStage(mode, animate = animate)
            return
        }
        val prevMode = mediaStageMode
        if (prevMode == mode) return
        if (prevMode == MediaStageMode.FULL && mode == MediaStageMode.HALF_SPLIT) {
            resetFullStageTransientUi()
        }
        mediaStageMode = mode
        mediaStageFullScreen = (mode == MediaStageMode.FULL)
        if (mode == MediaStageMode.FULL) {
            suspendSlideshowForOverlay()
        } else if (prevMode == MediaStageMode.FULL && !wasPausedBeforeMediaStage) {
            maybeResumeSlideshowFromOverlay()
        }
        applyMediaStageModeVisibility(mode)
        applyViewportLayoutForMode(mode, animate = animate)
        updateMediaStageFromState(lastMediaState)
        updateClock()
        handler.removeCallbacks(stageProgressTick)
        val curState = lastMediaState
        if (curState != null && MediaMonitor.shouldAdvanceProgressTicker(curState.isPlaying, fullStageDisplayedPositionMs, fullStageCurrentDurationMs)) {
            handler.postDelayed(stageProgressTick, 1000L)
        }
    }

    private fun applyMediaStageModeVisibility(mode: MediaStageMode) {
        val isFull = mode == MediaStageMode.FULL
        val isHalf = mode == MediaStageMode.HALF_SPLIT
        if (::nowPlayingStageGlow.isInitialized) {
            nowPlayingStageGlow.visibility = View.GONE
        }
        if (::nowPlayingStageCard.isInitialized) {
            nowPlayingStageCard.visibility = View.GONE
        }
        if (::fullStageRoot.isInitialized) {
            fullStageRoot.visibility = if (isFull) View.VISIBLE else View.GONE
        }
        if (::halfStageRoot.isInitialized) {
            halfStageRoot.visibility = if (isHalf) View.VISIBLE else View.GONE
        }
        // Hide bottom-right photo-date caption while in HALF_SPLIT so it never collides with bottom-left clock
        info.visibility = if (isHalf || clockOnly || !captions) View.GONE else View.VISIBLE
        if (::nowPlayingStageBackdrop.isInitialized) {
            val totalW = if (stageRootContainer.width > 0) stageRootContainer.width else reqW
            val halfW = (totalW / 2).coerceAtLeast(1)
            val lp = (nowPlayingStageBackdrop.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            if (isHalf) {
                lp.width = halfW
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.END
                nowPlayingStageBackdrop.setBackgroundColor(Color.TRANSPARENT)
            } else {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.NO_GRAVITY
                nowPlayingStageBackdrop.setBackgroundColor(0xAD0A0C10.toInt())
            }
            nowPlayingStageBackdrop.layoutParams = lp
        }
    }

    private fun applyViewportLayoutForMode(mode: MediaStageMode, animate: Boolean) {
        viewportWidthAnimator?.cancel()
        viewportWidthAnimator = null
        val totalW = if (stageRootContainer.width > 0) stageRootContainer.width else reqW
        val targetW = when (mode) {
            MediaStageMode.HALF_SPLIT -> (totalW / 2).coerceAtLeast(1)
            MediaStageMode.PILL, MediaStageMode.FULL -> FrameLayout.LayoutParams.MATCH_PARENT
        }
        val lp = (slideshowViewport.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START or Gravity.TOP
            )
        if (!animate || stageRootContainer.width <= 0) {
            lp.width = targetW
            lp.gravity = Gravity.START or Gravity.TOP
            slideshowViewport.layoutParams = lp
            slideshowViewport.requestLayout()
            return
        }
        val startW = if (lp.width > 0) lp.width else totalW
        val endW = if (targetW == FrameLayout.LayoutParams.MATCH_PARENT) totalW else targetW
        if (startW == endW) {
            lp.width = targetW
            slideshowViewport.layoutParams = lp
            return
        }
        viewportWidthAnimator = ValueAnimator.ofInt(startW, endW).apply {
            duration = 240L
            interpolator = android.view.animation.DecelerateInterpolator(1.2f)
            addUpdateListener { anim ->
                val cur = anim.animatedValue as Int
                val curLp = slideshowViewport.layoutParams as FrameLayout.LayoutParams
                curLp.width = cur
                slideshowViewport.layoutParams = curLp
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (targetW == FrameLayout.LayoutParams.MATCH_PARENT && mediaStageMode != MediaStageMode.HALF_SPLIT) {
                        val endLp = slideshowViewport.layoutParams as FrameLayout.LayoutParams
                        endLp.width = FrameLayout.LayoutParams.MATCH_PARENT
                        slideshowViewport.layoutParams = endLp
                    }
                }
            })
            start()
        }
    }

    fun isMediaStageOpen(): Boolean = mediaStageOpen

    @JvmOverloads
    fun dismissMediaStage(immediate: Boolean = false) {
        onDismissOverlaysRequested?.invoke()
        if (!::nowPlayingStageBackdrop.isInitialized) return
        handler.removeCallbacks(stageProgressTick)
        isFullStageIdleDismissScheduled = false
        handler.removeCallbacks(fullStageIdleDismissRunnable)
        resetFullStageTransientUi()
        coverFlowCoordinator.reset()
        MediaDiagnostics.recordCoverFlowTransition("dismiss_stage", "immediate=$immediate")
        val wasOpen = mediaStageOpen
        val wasFull = mediaStageMode == MediaStageMode.FULL
        mediaStageOpen = false
        mediaStageMode = MediaStageMode.PILL
        mediaStageFullScreen = false
        stageLaunchedAsSonosHub = false
        applyViewportLayoutForMode(MediaStageMode.PILL, animate = !immediate && wasOpen)
        if (!wasOpen && nowPlayingStageBackdrop.visibility != View.VISIBLE) {
            updateOverlayShortcuts()
            return
        }

        nowPlayingStageBackdrop.animate().cancel()
        nowPlayingStageCard.animate().cancel()
        if (immediate) {
            nowPlayingStageBackdrop.visibility = View.GONE
            nowPlayingStageBackdrop.alpha = 0f
            applyMediaStageModeVisibility(MediaStageMode.PILL)
        } else {
            nowPlayingStageBackdrop.animate()
                .alpha(0f)
                .setDuration(180)
                .withEndAction {
                    nowPlayingStageBackdrop.visibility = View.GONE
                    applyMediaStageModeVisibility(MediaStageMode.PILL)
                }
                .start()
        }

        // Restore mini-pill if media is still active
        if (pendingHideNowPlayingCard || lastMediaState?.isPlaying != true) {
            pendingHideNowPlayingCard = false
            hideNowPlaying(forceDismissStage = false)
        } else if (::nowPlayingCard.isInitialized) {
            nowPlayingCard.visibility = View.VISIBLE
            nowPlayingCard.alpha = 1f
        }
        updateOverlayShortcuts()

        // Resume photo rotation quietly from where it left off if Full Screen had paused it
        if (wasFull && !wasPausedBeforeMediaStage) {
            maybeResumeSlideshowFromOverlay()
        }
    }

    private fun updateMediaStageFromState(state: MediaMonitor.State?) {
        if (!::nowPlayingStageCard.isInitialized) return
        if (state == null || (state.title.isEmpty() && !state.isPlaying)) {
            if (!stageLaunchedAsSonosHub || !::fullStageRoot.isInitialized) return
            val sonosAccent = 0xFFE87722.toInt()
            val groupLabel = resolveSonosRoomPillLabel()
            fullStageSourceText.text = formatSonosHeaderPill(groupLabel, "Sonos")
            fullStageSourceDot.background = Ui.roundRect(sonosAccent, Ui.dp(context, 5.5f))
            fullStageTitleView.text = "Open Music Library to play"
            fullStageArtistView.text = "Browse Favorites, Playlists & Radio · or press ▶ to Resume"
            if (::fullStageSplitTitleView.isInitialized) fullStageSplitTitleView.text = fullStageTitleView.text
            if (::fullStageSplitArtistView.isInitialized) fullStageSplitArtistView.text = fullStageArtistView.text
            if (::fullStageQualityBadge.isInitialized) fullStageQualityBadge.visibility = View.GONE
            fullStagePlayBtn.setImageResource(R.drawable.ic_play)
            fullStageVisualizer.setColor(sonosAccent)
            fullStageVisualizer.setPlaying(false)
            if (SonosMonitor.hasDiscoveredSpeakers()) {
                fullStageOpenAppBtn.text = "Music Library"
                fullStageOpenAppBtn.visibility = View.VISIBLE
            } else {
                fullStageOpenAppBtn.visibility = View.GONE
            }
            fullStageCurrentDurationMs = 0L
            fullStageDisplayedPositionMs = 0L
            fullStageCurrentDurationSec = 0
            fullStageDisplayedElapsedSec = 0
            fullStageCanSeek = false
            handler.removeCallbacks(stageProgressTick)
            syncStageScrubberUi()
            val prevBlurred = currentFullStageBlurredBitmap
            currentFullStageBlurredBitmap = null
            fullStageBackdropSourceArt = null
            if (::fullStageSquareArtImage.isInitialized) {
                fullStageSquareArtImage.setImageResource(R.drawable.ic_sonos)
            }
            if (::fullStageArtImageView.isInitialized) {
                fullStageArtImageView.setArtBitmap(null, androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_sonos))
            }
            fullStageBackdropImageView.setImageDrawable(null)
            fullStageBackdropImageView.visibility = View.GONE
            if (prevBlurred != null && !prevBlurred.isRecycled) prevBlurred.recycle()
            if (::fullStagePrevPeek1.isInitialized) {
                updateCoverFlowCards(MediaMonitor.State(source = "Sonos"), isSonosSource = true)
            }
            syncShuffleRepeatButtons(null)
            syncFavoriteButtonState(null)
            fullStagePrimaryGlow.background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = Ui.dp(context, 380f).toFloat()
                setGradientCenter(0.5f, 0.5f)
                colors = intArrayOf((sonosAccent and 0x00FFFFFF) or 0x77000000, 0x00000000)
            }
            fullStageSecondaryGlow.background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = Ui.dp(context, 340f).toFloat()
                setGradientCenter(0.5f, 0.5f)
                colors = intArrayOf((sonosAccent and 0x00FFFFFF) or 0x44000000, 0x00000000)
            }
            return
        }
        stageLaunchedAsSonosHub = false
        val displayTitle = if (state.title.isNotEmpty()) state.title else "Playing Audio"
        val rawArtist = state.artist.trim()
        val rawAlbum = state.album.trim()
        val displayArtist = when {
            rawArtist.isNotEmpty() && rawAlbum.isNotEmpty() &&
                !rawAlbum.equals(state.title, ignoreCase = true) &&
                !rawAlbum.equals(rawArtist, ignoreCase = true) -> "$rawArtist • $rawAlbum"
            rawArtist.isNotEmpty() -> rawArtist
            rawAlbum.isNotEmpty() -> rawAlbum
            state.source.isNotEmpty() -> state.source
            else -> "Media"
        }
        val sourceLabel = state.source.ifEmpty { "Media" }
        val origin = MediaMonitor.classifySource(sourceLabel, state.packageName)
        val accent = when (origin) {
            MediaMonitor.PlaybackOrigin.AIRPLAY -> 0xFF0A84FF.toInt()
            MediaMonitor.PlaybackOrigin.SONOS -> 0xFFE87722.toInt()
            MediaMonitor.PlaybackOrigin.SENDSPIN -> 0xFFFF6B35.toInt()
            else -> 0xFF1DB954.toInt()
        }
        val playIconRes = if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        val appLabel = externalAppLabelForSource(state)
        val glowColor = if (state.art != null) (AmbientColor.extract(state.art) ?: accent) else accent

        // Pop-up Stage
        stageTitleView.text = displayTitle
        stageArtistView.text = displayArtist
        stageSourceText.text = sourceLabel
        stageSourceDot.background = Ui.roundRect(accent, Ui.dp(context, 4f))
        stagePlayBtn.setImageResource(playIconRes)
        stageVisualizer.setColor(accent)
        stageVisualizer.setPlaying(state.isPlaying)
        if (appLabel != null) {
            stageOpenAppBtn.text = appLabel
            stageOpenAppBtn.visibility = View.VISIBLE
        } else {
            stageOpenAppBtn.visibility = View.GONE
        }
        if (state.art != null) {
            stageArtImageView.setImageBitmap(state.art)
        } else {
            stageArtImageView.setImageResource(R.drawable.ic_music)
        }
        val radial = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = Ui.dp(context, 260f).toFloat()
            setGradientCenter(0.5f, 0.5f)
            colors = intArrayOf((glowColor and 0x00FFFFFF) or 0xAA000000.toInt(), 0x00000000)
        }
        nowPlayingStageGlow.background = radial

        // Full-Screen Flow / Sonos Stage
        if (::fullStageRoot.isInitialized) {
            val isSonosSource = origin == MediaMonitor.PlaybackOrigin.SONOS
            fullStageTitleView.text = displayTitle
            fullStageArtistView.text = displayArtist
            if (::fullStageSplitTitleView.isInitialized) fullStageSplitTitleView.text = displayTitle
            if (::fullStageSplitArtistView.isInitialized) fullStageSplitArtistView.text = displayArtist
            if (::fullStageQualityBadge.isInitialized) {
                val quality = state.audioQuality.trim()
                if (quality.isNotEmpty()) {
                    fullStageQualityBadge.text = quality
                    fullStageQualityBadge.visibility = View.VISIBLE
                } else {
                    fullStageQualityBadge.visibility = View.GONE
                }
            }
            val roomBase = when {
                isSonosSource -> resolveSonosRoomPillLabel(state.groupLabel)
                origin == MediaMonitor.PlaybackOrigin.SENDSPIN -> "Sendspin"
                else -> sourceLabel
            }
            val subQuality = resolveCurrentSonosSubLabel(state)
            val mergedHeader = formatSonosHeaderPill(roomBase, subQuality)
            fullStageSourceText.text = mergedHeader
            fullStageSourceDot.background = Ui.roundRect(accent, Ui.dp(context, 5.5f))

            fullStagePlayBtn.setImageResource(playIconRes)
            fullStageVisualizer.setColor(accent)
            fullStageVisualizer.setPlaying(state.isPlaying)

            if (::halfStageRoot.isInitialized) {
                halfStageTitleView.text = displayTitle
                halfStageArtistView.text = displayArtist
                halfStageSourceText.text = mergedHeader
                halfStageSourceDot.background = Ui.roundRect(accent, Ui.dp(context, 5f))
                halfStagePlayBtn.setImageResource(playIconRes)
                halfStageVisualizer.setColor(accent)
                halfStageVisualizer.setPlaying(state.isPlaying)
                val quality = state.audioQuality.trim()
                if (quality.isNotEmpty()) {
                    halfStageQualityBadge.text = quality
                    halfStageQualityBadge.visibility = View.VISIBLE
                } else {
                    halfStageQualityBadge.visibility = View.GONE
                }
            }
            syncShuffleRepeatButtons(state)
            syncFavoriteButtonState(state)
            if (shouldClearLastLaunchedMusicId(state)) {
                lastLaunchedMusicId = ""
            }
            val isMa = isMusicAssistantPlayback(state, lastLaunchedMusicId)
            val resolvedTarget = currentExternalPlayerTarget(state)
            val resolvedAppLabel = appLabel ?: if (isMa) "Music Assistant" else null
            if (resolvedTarget?.id == "sonos") {
                if (SonosMonitor.hasDiscoveredSpeakers()) {
                    fullStageOpenAppBtn.text = "Music Library"
                    fullStageOpenAppBtn.visibility = View.VISIBLE
                } else {
                    fullStageOpenAppBtn.visibility = View.GONE
                }
            } else if (resolvedAppLabel != null) {
                fullStageOpenAppBtn.text = "$resolvedAppLabel ↗"
                fullStageOpenAppBtn.visibility = View.VISIBLE
            } else {
                fullStageOpenAppBtn.visibility = View.GONE
            }

            // Progress Scrubber sync (strictly gated by isPlaying && durationMs > 0 && positionMs < durationMs)
            handler.removeCallbacks(stageProgressTick)
            fullStageCurrentDurationMs = state.durationMs.coerceAtLeast(0L)
            fullStageCurrentDurationSec = (fullStageCurrentDurationMs / 1000L).toInt()
            if (!isDraggingSeekBar && SystemClock.uptimeMillis() - lastUserSeekMs > 1800L) {
                fullStageDisplayedPositionMs = MediaMonitor.computeInterpolatedPositionMs(
                    isPlaying = state.isPlaying,
                    positionMs = state.positionMs,
                    durationMs = state.durationMs,
                    stateUpdatedAtMs = state.stateUpdatedAtMs,
                )
                fullStageDisplayedElapsedSec = (fullStageDisplayedPositionMs / 1000L).toInt()
            }
            fullStageCanSeek = state.canSeek
            syncStageScrubberUi()
            if (mediaStageOpen && (mediaStageMode == MediaStageMode.FULL || mediaStageMode == MediaStageMode.HALF_SPLIT) &&
                MediaMonitor.shouldAdvanceProgressTicker(state.isPlaying, fullStageDisplayedPositionMs, fullStageCurrentDurationMs)
            ) {
                val intervalMs = if (fullStagePanelMode == FullStagePanelMode.LYRICS) 300L else 1000L
                handler.postDelayed(stageProgressTick, intervalMs)
            }

            if (state.art != null) {
                if (::fullStageSquareArtImage.isInitialized) {
                    fullStageSquareArtImage.setImageBitmap(state.art)
                }
                if (::fullStageArtImageView.isInitialized) {
                    fullStageArtImageView.setArtBitmap(state.art)
                }
                if (::halfStageArtImageView.isInitialized) {
                    halfStageArtImageView.setArtBitmap(state.art)
                }
                if (fullStageBackdropSourceArt !== state.art) {
                    fullStageBackdropSourceArt = state.art
                    val blurred = ImageLoader.createBlurredBackdrop(
                        src = state.art,
                        targetW = if (screenPortrait) 54 else 96,
                        targetH = if (screenPortrait) 96 else 54,
                        blurRadius = 7,
                        passes = 3,
                    )
                    val prevBlurred = currentFullStageBlurredBitmap
                    if (blurred != null) {
                        currentFullStageBlurredBitmap = blurred
                        fullStageBackdropImageView.setImageBitmap(blurred)
                        fullStageBackdropImageView.visibility = View.VISIBLE
                        if (::halfStageBackdropImageView.isInitialized) {
                            halfStageBackdropImageView.setImageBitmap(blurred)
                            halfStageBackdropImageView.visibility = View.VISIBLE
                        }
                    } else {
                        currentFullStageBlurredBitmap = null
                        fullStageBackdropImageView.setImageDrawable(null)
                        fullStageBackdropImageView.visibility = View.GONE
                        if (::halfStageBackdropImageView.isInitialized) {
                            halfStageBackdropImageView.setImageDrawable(null)
                            halfStageBackdropImageView.visibility = View.GONE
                        }
                    }
                    if (prevBlurred != null && prevBlurred !== blurred && !prevBlurred.isRecycled) {
                        prevBlurred.recycle()
                    }
                }
            } else {
                val prevBlurred = currentFullStageBlurredBitmap
                currentFullStageBlurredBitmap = null
                fullStageBackdropSourceArt = null
                if (::fullStageSquareArtImage.isInitialized) {
                    fullStageSquareArtImage.setImageResource(R.drawable.ic_music)
                }
                if (::fullStageArtImageView.isInitialized) {
                    fullStageArtImageView.setArtBitmap(null, androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_music))
                }
                if (::halfStageArtImageView.isInitialized) {
                    halfStageArtImageView.setArtBitmap(null, androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_music))
                }
                fullStageBackdropImageView.setImageDrawable(null)
                fullStageBackdropImageView.visibility = View.GONE
                if (::halfStageBackdropImageView.isInitialized) {
                    halfStageBackdropImageView.setImageDrawable(null)
                    halfStageBackdropImageView.visibility = View.GONE
                }
                if (prevBlurred != null && !prevBlurred.isRecycled) {
                    prevBlurred.recycle()
                }
            }

            if (::fullStagePrevPeek1.isInitialized) {
                // 7-Card 3D iPod Cover Flow with floor reflections: Left = recent tracks, Right = Sonos Queue only (hidden on AirPlay)
                updateCoverFlowCards(state, isSonosSource)
            }
            if (fullStagePanelMode == FullStagePanelMode.LYRICS) {
                val trackKey = LyricsClient.buildCacheKey(state.artist, state.title, state.album)
                if (trackKey != currentLyricsTrackKey) {
                    loadLyricsForCurrentTrack(force = false)
                } else {
                    updateActiveLyricHighlight(fullStageDisplayedPositionMs)
                }
            } else if (fullStagePanelMode == FullStagePanelMode.QUEUE && state.title != lastQueueSyncedTitle) {
                lastQueueSyncedTitle = state.title
                loadQueueForCurrentTrack()
            }

            if (glowColor != lastStageGlowColor || accent != lastStageAccentColor) {
                lastStageGlowColor = glowColor
                lastStageAccentColor = accent
                fullStagePrimaryGlow.background = GradientDrawable().apply {
                    gradientType = GradientDrawable.RADIAL_GRADIENT
                    gradientRadius = Ui.dp(context, 420f).toFloat()
                    setGradientCenter(0.5f, 0.5f)
                    colors = intArrayOf((glowColor and 0x00FFFFFF) or 0xAA000000.toInt(), 0x00000000)
                }
                fullStageSecondaryGlow.background = GradientDrawable().apply {
                    gradientType = GradientDrawable.RADIAL_GRADIENT
                    gradientRadius = Ui.dp(context, 360f).toFloat()
                    setGradientCenter(0.5f, 0.5f)
                    colors = intArrayOf((accent and 0x00FFFFFF) or 0x66000000, 0x00000000)
                }
                if (::halfStagePrimaryGlow.isInitialized) {
                    halfStagePrimaryGlow.background = GradientDrawable().apply {
                        gradientType = GradientDrawable.RADIAL_GRADIENT
                        gradientRadius = Ui.dp(context, 300f).toFloat()
                        setGradientCenter(0.5f, 0.5f)
                        colors = intArrayOf((glowColor and 0x00FFFFFF) or 0xAA000000.toInt(), 0x00000000)
                    }
                }
                if (::halfStageSecondaryGlow.isInitialized) {
                    halfStageSecondaryGlow.background = GradientDrawable().apply {
                        gradientType = GradientDrawable.RADIAL_GRADIENT
                        gradientRadius = Ui.dp(context, 260f).toFloat()
                        setGradientCenter(0.5f, 0.5f)
                        colors = intArrayOf((accent and 0x00FFFFFF) or 0x66000000, 0x00000000)
                    }
                }
            }
        }
    }

    private fun createCoverFlowSideCard(
        sizeDp: Float,
        rotationYDeg: Float,
        elevationDp: Float,
        cardAlpha: Float,
        shadeAlpha: Int,
        onClickAction: (() -> Unit)? = null,
    ): CoverFlowArtView = CoverFlowArtView(
        context = context,
        cornerRadiusDp = 7f,
        reflectionRatio = 0.25f,
        sideShadeAlpha = shadeAlpha,
    ).apply {
        val w = Ui.dp(context, sizeDp)
        val h = Ui.dp(context, sizeDp * 1.25f)
        layoutParams = FrameLayout.LayoutParams(w, h, Gravity.START or Gravity.CENTER_VERTICAL)
        cameraDistance = context.resources.displayMetrics.density * 9000f
        rotationY = rotationYDeg
        elevation = Ui.dp(context, elevationDp).toFloat()
        alpha = cardAlpha
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        if (onClickAction != null) {
            setOnClickListener { onClickAction() }
        }
    }

    private fun updateCoverFlowCards(state: MediaMonitor.State, isSonosSource: Boolean) {
        val trackKey = coverFlowCoordinator.buildTrackKey(state.title, state.artist)

        // 1. Left Stack (up to 3): Past tracks from bounded MediaMonitor LRU cache (excluding current track)
        val pastTracks = MediaMonitor.getRecentTracks().filter { it.key != trackKey }
        val prevThumb1 = pastTracks.getOrNull(0)?.let { MediaMonitor.getCachedThumb(it.thumbKey) }
        val prevThumb2 = pastTracks.getOrNull(1)?.let { MediaMonitor.getCachedThumb(it.thumbKey) }
        val prevThumb3 = pastTracks.getOrNull(2)?.let { MediaMonitor.getCachedThumb(it.thumbKey) }
        val hasLeft1 = prevThumb1 != null && !prevThumb1.isRecycled
        val hasLeft2 = prevThumb2 != null && !prevThumb2.isRecycled
        val hasLeft3 = prevThumb3 != null && !prevThumb3.isRecycled
        bindCoverFlowHistoryCard(fullStagePrevPeek1, if (hasLeft1) prevThumb1 else null)
        bindCoverFlowHistoryCard(fullStagePrevPeek2, if (hasLeft2) prevThumb2 else null)
        bindCoverFlowHistoryCard(fullStagePrevPeek3, if (hasLeft3) prevThumb3 else null)
        if (::halfStagePrevPeek1.isInitialized) {
            bindCoverFlowHistoryCard(halfStagePrevPeek1, if (hasLeft1) prevThumb1 else null)
            bindCoverFlowHistoryCard(halfStagePrevPeek2, if (hasLeft2) prevThumb2 else null)
        }

        // 2. Right Stack (up to 3): Delegated to CoverFlowQueueCoordinator state machine
        when (val directive = coverFlowCoordinator.evaluate(state, isSonosSource, SonosMonitor.hasDiscoveredSpeakers())) {
            is CoverFlowQueueCoordinator.FetchDirective.ClearRightWings -> {
                applyCoverFlowQueueAndLayout(hasLeft1, hasLeft2, hasLeft3)
            }
            is CoverFlowQueueCoordinator.FetchDirective.FetchQueue -> {
                applyCoverFlowQueueAndLayout(hasLeft1, hasLeft2, hasLeft3)
                SonosMonitor.browseUpcomingQueue(6) { items ->
                    if (!::fullStageRoot.isInitialized) return@browseUpcomingQueue
                    val curTrackNum = SonosMonitor.getActiveQueueTrackNumber()
                    if (coverFlowCoordinator.onBrowseResult(directive.epoch, state.title, curTrackNum, items)) {
                        applyCoverFlowQueueAndLayout(hasLeft1, hasLeft2, hasLeft3)
                    }
                }
            }
            CoverFlowQueueCoordinator.FetchDirective.ReuseCurrent -> {
                applyCoverFlowQueueAndLayout(hasLeft1, hasLeft2, hasLeft3)
            }
        }
    }

    private fun applyCoverFlowQueueAndLayout(hasLeft1: Boolean, hasLeft2: Boolean, hasLeft3: Boolean) {
        val nextItems = coverFlowCoordinator.nextQueueItems
        val q1 = nextItems.getOrNull(0)
        val q2 = nextItems.getOrNull(1)
        val q3 = nextItems.getOrNull(2)
        bindCoverFlowQueueCard(fullStageNextPeek1, q1)
        bindCoverFlowQueueCard(fullStageNextPeek2, q2)
        bindCoverFlowQueueCard(fullStageNextPeek3, q3)
        if (::halfStageNextPeek1.isInitialized) {
            bindCoverFlowQueueCard(halfStageNextPeek1, q1)
            bindCoverFlowQueueCard(halfStageNextPeek2, q2)
        }
        val wings = coverFlowCoordinator.computeWingVisibility(listOf(hasLeft1, hasLeft2, hasLeft3))
        layoutCoverFlowStack(
            hasLeft1 = wings.hasLeft1,
            hasLeft2 = wings.hasLeft2,
            hasLeft3 = wings.hasLeft3,
            hasRight1 = wings.hasRight1,
            hasRight2 = wings.hasRight2,
            hasRight3 = wings.hasRight3
        )
        if (::halfArtStack.isInitialized) {
            layoutHalfCoverFlowStack(
                hasLeft1 = wings.hasLeft1,
                hasLeft2 = wings.hasLeft2,
                hasRight1 = wings.hasRight1,
                hasRight2 = wings.hasRight2,
            )
        }
    }

    private fun layoutHalfCoverFlowStack(
        hasLeft1: Boolean,
        hasLeft2: Boolean,
        hasRight1: Boolean,
        hasRight2: Boolean,
    ) {
        val heroDp = 224f
        val s1 = 192f
        val s2 = 172f
        val d1 = 62f
        val d2 = 94f
        val leftWing = when {
            hasLeft2 -> 80f
            hasLeft1 -> 52f
            else -> 0f
        }
        val rightWing = when {
            hasRight2 -> 80f
            hasRight1 -> 52f
            else -> 0f
        }
        val heroCenterX = leftWing + heroDp / 2f
        fun setCardLeftMargin(view: View, leftDp: Float) {
            val lp = view.layoutParams as FrameLayout.LayoutParams
            val target = Ui.dp(context, leftDp.coerceAtLeast(0f))
            if (lp.leftMargin != target) {
                lp.leftMargin = target
                view.layoutParams = lp
            }
        }
        setCardLeftMargin(halfArtContainer, leftWing)
        if (hasLeft1) setCardLeftMargin(halfStagePrevPeek1, heroCenterX - d1 - s1 / 2f)
        if (hasLeft2) setCardLeftMargin(halfStagePrevPeek2, heroCenterX - d2 - s2 / 2f)
        if (hasRight1) setCardLeftMargin(halfStageNextPeek1, heroCenterX + d1 - s1 / 2f)
        if (hasRight2) setCardLeftMargin(halfStageNextPeek2, heroCenterX + d2 - s2 / 2f)
        val targetStackW = Ui.dp(context, leftWing + heroDp + rightWing)
        val stackLp = halfArtStack.layoutParams as LinearLayout.LayoutParams
        if (stackLp.width != targetStackW) {
            stackLp.width = targetStackW
            halfArtStack.layoutParams = stackLp
        }
        halfArtStack.requestLayout()
        halfArtStack.invalidate()
    }

    private fun bindCoverFlowHistoryCard(card: CoverFlowArtView, thumb: Bitmap?) {
        if (thumb != null && !thumb.isRecycled) {
            card.tag = null
            card.setArtBitmap(thumb)
            card.visibility = View.VISIBLE
        } else {
            card.tag = null
            card.clearArt()
            card.visibility = View.GONE
        }
    }

    private fun bindCoverFlowQueueCard(card: CoverFlowArtView, item: SonosMonitor.BrowseItem?) {
        if (item == null) {
            card.tag = null
            card.clearArt()
            card.setOnClickListener(null)
            card.visibility = View.GONE
            return
        }
        val key = "cf|${item.id}"
        card.tag = key
        card.visibility = View.VISIBLE
        card.setOnClickListener { SonosMonitor.jumpToQueueTrackAsync(item.trackNumber) }
        val cached = MediaMonitor.getCachedThumb(key)
        val fallback = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_music)
        if (cached != null && !cached.isRecycled) {
            card.setArtBitmap(cached, fallback)
        } else {
            card.setArtBitmap(null, fallback)
            if (item.artUrl.isNotEmpty()) {
                MediaMonitor.loadThumbAsync(key, item.artUrl) { bmp ->
                    if (bmp != null && !bmp.isRecycled && card.tag == key) {
                        card.setArtBitmap(bmp, fallback)
                    }
                }
            }
        }
    }

    private fun layoutCoverFlowStack(
        hasLeft1: Boolean,
        hasLeft2: Boolean,
        hasLeft3: Boolean,
        hasRight1: Boolean,
        hasRight2: Boolean,
        hasRight3: Boolean,
    ) {
        val heroDp = if (screenPortrait) 196f else 256f
        val s1 = if (screenPortrait) 168f else 224f
        val s2 = if (screenPortrait) 152f else 204f
        val s3 = if (screenPortrait) 136f else 184f
        // Tight iPod spine-to-spine fanning offsets from hero center
        val d1 = if (screenPortrait) 64f else 84f
        val d2 = if (screenPortrait) 82f else 108f
        val d3 = if (screenPortrait) 100f else 132f

        val leftWing = when {
            hasLeft3 -> 90f
            hasLeft2 -> 70f
            hasLeft1 -> 50f
            else -> 0f
        }
        val rightWing = when {
            hasRight3 -> 90f
            hasRight2 -> 70f
            hasRight1 -> 50f
            else -> 0f
        }
        val heroCenterX = leftWing + heroDp / 2f

        fun setCardLeftMargin(view: View, leftDp: Float) {
            val lp = view.layoutParams as FrameLayout.LayoutParams
            val target = Ui.dp(context, leftDp.coerceAtLeast(0f))
            if (lp.leftMargin != target) {
                lp.leftMargin = target
                view.layoutParams = lp
            }
        }

        setCardLeftMargin(fullArtContainer, leftWing)
        if (hasLeft1) setCardLeftMargin(fullStagePrevPeek1, heroCenterX - d1 - s1 / 2f)
        if (hasLeft2) setCardLeftMargin(fullStagePrevPeek2, heroCenterX - d2 - s2 / 2f)
        if (hasLeft3) setCardLeftMargin(fullStagePrevPeek3, heroCenterX - d3 - s3 / 2f)
        if (hasRight1) setCardLeftMargin(fullStageNextPeek1, heroCenterX + d1 - s1 / 2f)
        if (hasRight2) setCardLeftMargin(fullStageNextPeek2, heroCenterX + d2 - s2 / 2f)
        if (hasRight3) setCardLeftMargin(fullStageNextPeek3, heroCenterX + d3 - s3 / 2f)

        val targetStackW = Ui.dp(context, leftWing + heroDp + rightWing)
        val stackLp = fullArtStack.layoutParams as LinearLayout.LayoutParams
        if (stackLp.width != targetStackW) {
            stackLp.width = targetStackW
            fullArtStack.layoutParams = stackLp
        }
        fullArtStack.requestLayout()
        fullArtStack.invalidate()
        (fullArtStack.parent as? View)?.requestLayout()
    }

    private fun applyMediaWidgetScale() {
        if (!::nowPlayingCard.isInitialized) return
        if (nowPlayingCard.width == 0 || nowPlayingCard.height == 0) {
            nowPlayingCard.post { applyMediaWidgetScale() }
            return
        }
        nowPlayingCard.pivotX = nowPlayingCard.width.toFloat()
        nowPlayingCard.pivotY = nowPlayingCard.height.toFloat()
        nowPlayingCard.scaleX = mediaWidgetScale
        nowPlayingCard.scaleY = mediaWidgetScale
    }

    private fun persistMediaWidgetScale() {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putFloat(ConfigReceiver.KEY_MEDIA_WIDGET_SCALE, mediaWidgetScale).apply()
    }

    fun applyNowPlayingStyle() {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        mediaWidgetScale = prefs.getFloat(
            ConfigReceiver.KEY_MEDIA_WIDGET_SCALE,
            ConfigReceiver.DEFAULT_MEDIA_WIDGET_SCALE
        ).coerceIn(ConfigReceiver.MIN_MEDIA_WIDGET_SCALE, ConfigReceiver.MAX_MEDIA_WIDGET_SCALE)

        val opacity = prefs.getInt(
            ConfigReceiver.KEY_NOW_PLAYING_OPACITY,
            ConfigReceiver.DEFAULT_NOW_PLAYING_OPACITY
        ).coerceIn(2, 100)
        val alphaInt = (opacity * 255 / 100).coerceIn(0, 255)
        val cardColor = (alphaInt shl 24) or 0x181A1E

        if (::volumePillRow.isInitialized) {
            (volumePillRow.parent as? ViewGroup)?.removeView(volumePillRow)
        }
        if (::mediaPillRow.isInitialized) {
            (mediaPillRow.parent as? ViewGroup)?.removeView(mediaPillRow)
        }
        nowPlayingCard.removeAllViews()

        val lp = (nowPlayingCard.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            bottomMargin = Ui.dp(context, 24f)
            marginEnd = Ui.dp(context, 24f)
            rightMargin = Ui.dp(context, 24f)
        }
        lp.gravity = Gravity.BOTTOM or Gravity.END
        lp.bottomMargin = Ui.dp(context, 24f)
        lp.topMargin = 0
        lp.marginEnd = Ui.dp(context, 24f)
        lp.rightMargin = Ui.dp(context, 24f)
        lp.width = FrameLayout.LayoutParams.WRAP_CONTENT

        nowPlayingCard.background = null
        nowPlayingCard.elevation = 0f
        nowPlayingCard.setPadding(0, 0, 0, 0)
        nowPlayingCard.orientation = LinearLayout.VERTICAL

        val strokeAlpha = (alphaInt * 0.45f).toInt().coerceIn(0x18, 0x66)
        val pillStrokeColor = (strokeAlpha shl 24) or 0x00FFFFFF
        val pillPadH = Ui.dp(context, 9f)
        val pillPadV = Ui.dp(context, 6f)
        val blur = prefs.getInt(
            ConfigReceiver.KEY_NOW_PLAYING_BLUR,
            ConfigReceiver.DEFAULT_NOW_PLAYING_BLUR
        ).coerceIn(0, 40)

        fun styleGlassPill(pill: LinearLayout) {
            pill.background = Ui.roundRect(cardColor, Ui.dp(context, 26f)).apply {
                setStroke(Ui.dp(context, 1.2f), pillStrokeColor)
            }
            pill.elevation = Ui.dp(context, 16f).toFloat()
            pill.setPadding(pillPadH, pillPadV, pillPadH, pillPadV)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                if (blur > 0) {
                    pill.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(blur.toFloat(), blur.toFloat(), android.graphics.Shader.TileMode.CLAMP))
                } else {
                    pill.setRenderEffect(null)
                }
            }
        }

        styleGlassPill(mediaPillRow)
        mediaPillRow.visibility = View.VISIBLE

        if (::volumePillRow.isInitialized) {
            styleGlassPill(volumePillRow)
            volumePillRow.visibility = if (volumeDrawerOpen) View.VISIBLE else View.GONE
            nowPlayingCard.addView(volumePillRow)
        }
        nowPlayingCard.addView(mediaPillRow)
        nowPlayingCard.layoutParams = lp
        nowPlayingCard.post { applyMediaWidgetScale() }
    }

    fun replayCachedMediaState() {
        val latest = lastMediaState ?: MediaMonitor.currentState
        updateNowPlaying(latest)
    }

    private fun updateNowPlaying(state: MediaMonitor.State) {
        handler.post {
            val prevState = lastMediaState
            lastMediaState = state
            val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            val enabled = prefs.getBoolean(ConfigReceiver.KEY_NOW_PLAYING_ENABLED, ConfigReceiver.DEFAULT_NOW_PLAYING_ENABLED)
            if (!enabled) {
                hideNowPlaying(forceDismissStage = true)
                return@post
            }
            if (!shouldShowMediaPill(state, lastLaunchedMusicId)) {
                hideNowPlaying(forceDismissStage = !stageLaunchedAsSonosHub)
                return@post
            }

            val isSonos = state.source.contains("Sonos", ignoreCase = true)
            val isDummySonos = isSonos && !isMusicAssistantPlayback(state, lastLaunchedMusicId) && (
                state.title.isBlank() ||
                state.title.equals("Playing on Sonos", ignoreCase = true) ||
                state.title.equals("Sonos", ignoreCase = true) ||
                state.title.equals("TV", ignoreCase = true)
            )
            if (isDummySonos) {
                handler.removeCallbacks(nowPlayingHideRunnable)
                hideNowPlaying(forceDismissStage = true)
                return@post
            }
            pendingHideNowPlayingCard = false

            val displayTitle = if (state.title.isNotEmpty()) state.title else "Playing Audio"
            val rawArtist = state.artist.trim()
            val rawAlbum = state.album.trim()
            val displayArtist = when {
                rawArtist.isNotEmpty() && rawAlbum.isNotEmpty() &&
                    !rawAlbum.equals(state.title, ignoreCase = true) &&
                    !rawAlbum.equals(rawArtist, ignoreCase = true) -> "$rawArtist • $rawAlbum"
                rawArtist.isNotEmpty() -> rawArtist
                rawAlbum.isNotEmpty() -> rawAlbum
                state.source.isNotEmpty() -> state.source
                else -> "Media"
            }

            if (::pillTitleView.isInitialized) {
                if (pillTitleView.text.toString() != displayTitle) pillTitleView.text = displayTitle
                pillTitleView.setPlaying(state.isPlaying)
            }
            if (::pillArtistView.isInitialized) {
                if (pillArtistView.text.toString() != displayArtist) pillArtistView.text = displayArtist
                pillArtistView.setPlaying(state.isPlaying)
            }

            val origin = MediaMonitor.classifySource(state.source, state.packageName)
            val accentColor = when (origin) {
                MediaMonitor.PlaybackOrigin.AIRPLAY -> 0xFF0A84FF.toInt()
                MediaMonitor.PlaybackOrigin.SONOS -> 0xFFE87722.toInt()
                MediaMonitor.PlaybackOrigin.SENDSPIN -> 0xFFFF6B35.toInt()
                else -> 0xFF1DB954.toInt()
            }
            lastAccentColor = accentColor

            if (!isDraggingVolume && SystemClock.uptimeMillis() - lastUserVolumeChangeMs > 2500L) {
                val reportedVol = if (state.volume >= 0) state.volume else MediaMonitor.getStreamVolumePercent(context)
                currentVolumePercent = reportedVol.coerceIn(0, 100)
                isVolumeMuted = (isSonos && SonosMonitor.isGroupMutedNow()) || (currentVolumePercent == 0)
                if (currentVolumePercent > 0) lastNonZeroVolume = currentVolumePercent
            }
            syncVolumeUi()
            if (mediaStageOpen) {
                updateMediaStageFromState(state)
            }

            val showVisualizer = prefs.getBoolean(
                ConfigReceiver.KEY_MEDIA_WIDGET_SHOW_VISUALIZER,
                ConfigReceiver.DEFAULT_MEDIA_WIDGET_SHOW_VISUALIZER
            )

            if (showVisualizer) {
                AudioVisualizerEngine.updatePlaybackState(
                    playing = state.isPlaying,
                    context = context,
                    title = state.title,
                    source = state.source
                )
            } else {
                AudioVisualizerEngine.updatePlaybackState(
                    playing = false,
                    context = context
                )
            }

            if (::pillVisualizer.isInitialized) {
                pillVisualizer.visibility = if (showVisualizer) View.VISIBLE else View.GONE
                if (showVisualizer) {
                    pillVisualizer.setColor(accentColor)
                    pillVisualizer.setPlaying(state.isPlaying)
                } else {
                    pillVisualizer.setPlaying(false)
                }
            }

            if (state.art != null) {
                if (::pillArtImageView.isInitialized) pillArtImageView.setImageBitmap(state.art)
                updateMediaPaletteGlow(state.art)
            } else {
                if (::pillArtImageView.isInitialized) pillArtImageView.setImageResource(R.drawable.ic_music)
                updateMediaPaletteGlow(null)
            }
            if (::pillPlayBtn.isInitialized) {
                pillPlayBtn.setImageResource(if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            }

            if (state.isPlaying) {
                isMediaIdleDismissScheduled = false
                isFullStageIdleDismissScheduled = false
                handler.removeCallbacks(nowPlayingHideRunnable)
                handler.removeCallbacks(mediaIdleDismissRunnable)
                handler.removeCallbacks(fullStageIdleDismissRunnable)
                if (nowPlayingCard.visibility != View.VISIBLE && !clockOnly) {
                    nowPlayingCard.alpha = 0f
                    nowPlayingCard.translationX = Ui.dp(context, 60f).toFloat()
                    nowPlayingCard.visibility = View.VISIBLE
                    nowPlayingCard.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(400)
                        .setInterpolator(android.view.animation.DecelerateInterpolator(1.2f))
                        .withEndAction {
                            applyMediaWidgetScale()
                        }
                        .start()
                }
                updateOverlayShortcuts()
            } else {
                handler.removeCallbacks(nowPlayingHideRunnable)
                val transitionedToPaused = prevState?.isPlaying == true || prevState?.title != state.title
                if (!isMediaIdleDismissScheduled || transitionedToPaused) {
                    handler.removeCallbacks(mediaIdleDismissRunnable)
                    val configuredTimeoutMs = prefs.getLong(
                        ConfigReceiver.KEY_MEDIA_WIDGET_IDLE_TIMEOUT,
                        ConfigReceiver.DEFAULT_MEDIA_WIDGET_IDLE_TIMEOUT
                    )
                    val idleTimeoutMs = computeMediaPillIdleTimeoutMs(state, configuredTimeoutMs)
                    if (idleTimeoutMs > 0L) {
                        isMediaIdleDismissScheduled = true
                        handler.postDelayed(mediaIdleDismissRunnable, idleTimeoutMs)
                    }
                }
                if (mediaStageOpen && (!isFullStageIdleDismissScheduled || transitionedToPaused)) {
                    scheduleFullStageIdleDismissIfPaused(forceReset = transitionedToPaused)
                }
            }
        }
    }

    private fun hideNowPlaying(forceDismissStage: Boolean = false) {
        isMediaIdleDismissScheduled = false
        handler.removeCallbacks(mediaIdleDismissRunnable)
        if (forceDismissStage) {
            isFullStageIdleDismissScheduled = false
            handler.removeCallbacks(fullStageIdleDismissRunnable)
        }
        setVolumeDrawerExpanded(false)
        if (mediaStageOpen) {
            if (forceDismissStage && !isHoldTimerActive()) {
                dismissMediaStage(immediate = false)
            } else {
                // Keep explicitly expanded Pop-Up / Full-Screen Now Playing open until the user closes it.
                pendingHideNowPlayingCard = true
                handler.removeCallbacks(stageProgressTick)
                if (::stagePlayBtn.isInitialized) stagePlayBtn.setImageResource(R.drawable.ic_play)
                if (::fullStagePlayBtn.isInitialized) fullStagePlayBtn.setImageResource(R.drawable.ic_play)
                if (::stageVisualizer.isInitialized) stageVisualizer.setPlaying(false)
                if (::fullStageVisualizer.isInitialized) fullStageVisualizer.setPlaying(false)
                if (::fullStageWaveSeekBar.isInitialized) {
                    fullStageWaveSeekBar.setProgressState(
                        fullStageDisplayedElapsedSec,
                        fullStageCurrentDurationSec,
                        isPlayingNow = false,
                        seekEnabled = fullStageCanSeek
                    )
                }
                if (::halfStageWaveSeekBar.isInitialized) {
                    halfStageWaveSeekBar.setProgressState(
                        fullStageDisplayedElapsedSec,
                        fullStageCurrentDurationSec,
                        isPlayingNow = false,
                        seekEnabled = fullStageCanSeek
                    )
                }
                AudioVisualizerEngine.updatePlaybackState(playing = false, context = context)
                return
            }
        }
        AudioVisualizerEngine.updatePlaybackState(playing = false, context = context)
        if (::pillVisualizer.isInitialized) pillVisualizer.setPlaying(false)
        if (nowPlayingCard.visibility == View.VISIBLE) {
            nowPlayingCard.animate()
                .alpha(0f)
                .translationX(Ui.dp(context, 50f).toFloat())
                .setDuration(350)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .withEndAction {
                    nowPlayingCard.visibility = View.GONE
                    nowPlayingCard.translationX = 0f
                    nowPlayingCard.translationY = 0f
                    updateOverlayShortcuts()
                }.start()
        }
    }

    fun setOnDismiss(onDismiss: Runnable?) {
        this.onDismiss = onDismiss
    }

    /** Long-press anywhere on the slideshow runs this (used to open Photos setup). */
    fun setOnSettings(onSettings: Runnable?) {
        this.onSettings = onSettings
    }

    fun setOnOpenHomeAssistant(onOpenHomeAssistant: Runnable?) {
        this.onOpenHomeAssistant = onOpenHomeAssistant
    }

    private var lastAnnouncementPollMs = 0L

    fun checkCustomMessage() {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val rawCustom = prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "")?.trim() ?: ""
        if (CloudRelayPoller.isControlCommandMessage(rawCustom)) {
            prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
        }
        val customMsg = prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "")?.trim() ?: ""
        if (customMsg.isNotEmpty()) {
            broadcastBanner.text = customMsg
            broadcastBanner.alpha = 1f
            broadcastBanner.visibility = if (!clockOnly) View.VISIBLE else View.GONE
            broadcastBanner.bringToFront()
        } else {
            val lastMsg = prefs.getString("last_broadcast_msg", "")?.trim() ?: ""
            if (CloudRelayPoller.isControlCommandMessage(lastMsg)) {
                prefs.edit().remove("last_broadcast_msg").apply()
                broadcastBanner.visibility = View.GONE
                return
            }
            val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
            val lastDate = prefs.getString("last_broadcast_date", null)
            val dismissed = prefs.getBoolean("broadcast_dismissed_$todayStr", false)
            if (lastMsg.isNotEmpty() && lastDate == todayStr && !dismissed) {
                broadcastBanner.text = lastMsg
                broadcastBanner.alpha = 1f
                broadcastBanner.visibility = if (!clockOnly) View.VISIBLE else View.GONE
                broadcastBanner.bringToFront()
            } else {
                broadcastBanner.visibility = View.GONE
            }
        }

        updateOverlayShortcuts()

        // Re-apply Now Playing scale if settings changed
        if (::nowPlayingCard.isInitialized) {
            val scale = prefs.getFloat(ConfigReceiver.KEY_MEDIA_WIDGET_SCALE, ConfigReceiver.DEFAULT_MEDIA_WIDGET_SCALE)
                .coerceIn(ConfigReceiver.MIN_MEDIA_WIDGET_SCALE, ConfigReceiver.MAX_MEDIA_WIDGET_SCALE)
            if (scale != mediaWidgetScale) {
                mediaWidgetScale = scale
                applyMediaWidgetScale()
            }
        }

        pollRemoteAnnouncement()
    }

    fun pollRemoteAnnouncement(force: Boolean = false) {
        CloudRelayPoller.poll(context, force)
    }

    fun setStatusHint(text: String?) {
        val t = text ?: ""
        status.text = t
        status.visibility = if (t.isNotEmpty() && !clockOnly) View.VISIBLE else View.GONE
    }



    fun togglePause() {
        if (slideshowPaused) resumeSlideshow() else pauseSlideshow()
    }

    fun pauseSlideshow() {
        if (slideshowPaused) {
            return
        }
        slideshowPaused = true
        liveSnapshot = liveSnapshot.copy(paused = true)
        PortalLogBuffer.append("Slideshow paused")
        cancelPendingSkipRetry()
        handler.removeCallbacks(autoTick)
        handler.removeCallbacks(autoResumeRunnable)
        handler.postDelayed(autoResumeRunnable, PAUSE_AUTO_RESUME_TIMEOUT_MS)
        refreshActionMenuLabels()
        if (running && items.isNotEmpty()) {
            status.text = "Paused on this photo"
            status.visibility = if (!clockOnly) View.VISIBLE else View.GONE
        }
        showPlayButtonOverlay()
    }

    fun resumeSlideshow() {
        if (!slideshowPaused) {
            return
        }
        resetFullStageTransientUi()
        slideshowPaused = false
        liveSnapshot = liveSnapshot.copy(paused = false)
        PortalLogBuffer.append("Slideshow resumed")
        handler.removeCallbacks(autoResumeRunnable)
        refreshActionMenuLabels()
        if (running && items.isNotEmpty()) {
            status.text = ""
            status.visibility = View.GONE
            scheduleAuto()
        }
        hidePlayButtonOverlay()
    }

    private fun showActionMenu() {
        if (editingClock || clockOnly) {
            return
        }
        refreshActionMenuLabels()
        actionMenuBackdrop.visibility = View.VISIBLE
        actionMenuCard.visibility = View.VISIBLE
    }

    private fun hideActionMenu() {
        actionMenuBackdrop.visibility = View.GONE
        actionMenuCard.visibility = View.GONE
    }

    private fun refreshActionMenuLabels() {
        actionMenuPauseResume.text = if (slideshowPaused) "Resume slideshow" else "Pause on current photo"
        actionMenuSettings.text = "Settings"
        actionMenuClose.text = "Close"
    }

    private fun menuActionButton(): TextView = TextView(context).apply {
        setTextColor(Color.WHITE)
        typeface = Ui.medium(context)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setPadding(Ui.dp(context, 18f), Ui.dp(context, 14f), Ui.dp(context, 18f), Ui.dp(context, 14f))
        background = Ui.roundRect(0xFF1E2530.toInt(), Ui.dp(context, 16f)).apply {
            setStroke(Ui.dp(context, 1f), 0x44FFFFFF)
        }
    }

    private fun menuSpacer(h: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            Ui.dp(context, h.toFloat()),
        )
    }

    // ------------------------------------------------ clock move/resize

    /** Re-read the clock transform from prefs and apply it (e.g. after a Settings "reset"). */
    fun applyClockTransform() {
        val p = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        clockDx = p.getFloat(ConfigReceiver.KEY_CLOCK_DX, ConfigReceiver.DEFAULT_CLOCK_DX)
        clockDy = p.getFloat(ConfigReceiver.KEY_CLOCK_DY, ConfigReceiver.DEFAULT_CLOCK_DY)
        clockScale = p.getFloat(ConfigReceiver.KEY_CLOCK_SCALE, ConfigReceiver.DEFAULT_CLOCK_SCALE)
        clockBox.post { applyClockTransformNow() }
    }

    private fun applyClockTransformNow() {
        clockBox.pivotX = clockBox.width / 2f
        clockBox.pivotY = clockBox.height / 2f
        clockBox.scaleX = clockScale
        clockBox.scaleY = clockScale
        clockBox.translationX = clockDx * reqW
        clockBox.translationY = clockDy * reqH
    }

    private fun persistClockTransform() {
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(ConfigReceiver.KEY_CLOCK_DX, clockDx)
            .putFloat(ConfigReceiver.KEY_CLOCK_DY, clockDy)
            .putFloat(ConfigReceiver.KEY_CLOCK_SCALE, clockScale)
            .apply()
    }

    fun applyClockOnlyTransform() {
        val p = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        clockOnlyDx = p.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_DX, ConfigReceiver.DEFAULT_CLOCK_ONLY_DX)
        clockOnlyDy = p.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_DY, ConfigReceiver.DEFAULT_CLOCK_ONLY_DY)
        clockOnlyScale = p.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_SCALE, ConfigReceiver.DEFAULT_CLOCK_ONLY_SCALE)
    }

    private fun persistClockOnlyTransform() {
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(ConfigReceiver.KEY_CLOCK_ONLY_DX, clockOnlyDx)
            .putFloat(ConfigReceiver.KEY_CLOCK_ONLY_DY, clockOnlyDy)
            .putFloat(ConfigReceiver.KEY_CLOCK_ONLY_SCALE, clockOnlyScale)
            .apply()
    }

    fun applyDateTransform() {
        val p = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        dateDx = p.getFloat(ConfigReceiver.KEY_DATE_DX, ConfigReceiver.DEFAULT_DATE_DX)
        dateDy = p.getFloat(ConfigReceiver.KEY_DATE_DY, ConfigReceiver.DEFAULT_DATE_DY)
        dateScale = p.getFloat(ConfigReceiver.KEY_DATE_SCALE, ConfigReceiver.DEFAULT_DATE_SCALE)
        dateLine.post { applyDateTransformNow() }
    }

    private fun applyDateTransformNow() {
        dateLine.pivotX = dateLine.width / 2f
        dateLine.pivotY = dateLine.height / 2f
        dateLine.scaleX = dateScale
        dateLine.scaleY = dateScale
        dateLine.translationX = dateDx * reqW
        dateLine.translationY = dateDy * reqH
    }

    private fun persistDateTransform() {
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(ConfigReceiver.KEY_DATE_DX, dateDx)
            .putFloat(ConfigReceiver.KEY_DATE_DY, dateDy)
            .putFloat(ConfigReceiver.KEY_DATE_SCALE, dateScale)
            .apply()
    }

    /** True if (x,y) in root coords falls on the clock (its scaled bounds, padded for easy grab). */
    private fun isOnClock(x: Float, y: Float): Boolean {
        if (clockBox.width == 0) return false
        val pad = Ui.dp(context, 24f)
        val cx = clockBox.left + clockBox.translationX + clockBox.width / 2f
        val cy = clockBox.top + clockBox.translationY + clockBox.height / 2f
        val halfW = clockBox.width / 2f * clockScale + pad
        val halfH = clockBox.height / 2f * clockScale + pad
        return x >= cx - halfW && x <= cx + halfW && y >= cy - halfH && y <= cy + halfH
    }

    /** True if (x,y) in root coords falls on the date/weather line. */
    private fun isOnDate(x: Float, y: Float): Boolean {
        if (dateLine.width == 0) return false
        val pad = Ui.dp(context, 16f)
        // dateLine is a child of clockBox, so account for clockBox's transform when converting to root coords
        val boxCx = clockBox.left + clockBox.translationX + clockBox.width / 2f
        val boxCy = clockBox.top + clockBox.translationY + clockBox.height / 2f
        val dateLocalCx = dateLine.left + dateLine.translationX + dateLine.width / 2f
        val dateLocalCy = dateLine.top + dateLine.translationY + dateLine.height / 2f
        // Scale and translate from parent box space to root space
        val cx = boxCx + (dateLocalCx - clockBox.width / 2f) * clockScale
        val cy = boxCy + (dateLocalCy - clockBox.height / 2f) * clockScale
        val halfW = dateLine.width / 2f * dateScale * clockScale + pad
        val halfH = dateLine.height / 2f * dateScale * clockScale + pad
        return x >= cx - halfW && x <= cx + halfW && y >= cy - halfH && y <= cy + halfH
    }

    private fun enterClockEdit() {
        editingClock = true
        clockBox.background = Ui.roundRect(0x33000000, Ui.dp(context, 14f)).apply {
            setStroke(Ui.dp(context, 2f), Ui.BLUE)
        }
        clockEditHint.animate().cancel()
        clockEditHint.text = "Drag to move · pinch to resize · tap to finish"
        clockEditHint.alpha = 1f
        clockEditHint.visibility = View.VISIBLE
    }

    private fun exitClockEdit() {
        editingClock = false
        clockBox.background = null
        persistClockTransform()
        clockEditHint.animate().cancel()
        clockEditHint.visibility = View.GONE
        clockEditHint.alpha = 1f
    }

    private fun applySpringTouch(v: View) {
        v.setOnTouchListener { target, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> target.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> target.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
            }
            false
        }
    }

    private fun initPlayButton() {
        playButtonOverlay = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(0x55000000)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnTouchListener(object : View.OnTouchListener {
                private var twoFingerDown = false
                private var twoFingerDownTime = 0L
                private var twoFingerStartX0 = 0f
                private var twoFingerStartY0 = 0f
                private var twoFingerStartX1 = 0f
                private var twoFingerStartY1 = 0f
                private var twoFingerMoved = false
                private var downX = 0f
                private var downY = 0f
                private var downTime = 0L

                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.x
                            downY = event.y
                            downTime = event.eventTime
                            twoFingerDown = false
                            twoFingerMoved = false
                            return true
                        }
                        MotionEvent.ACTION_POINTER_DOWN -> {
                            if (event.pointerCount == 2) {
                                twoFingerDown = true
                                twoFingerMoved = false
                                twoFingerDownTime = event.eventTime
                                twoFingerStartX0 = event.getX(0)
                                twoFingerStartY0 = event.getY(0)
                                twoFingerStartX1 = event.getX(1)
                                twoFingerStartY1 = event.getY(1)
                            }
                            return true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (twoFingerDown && event.pointerCount >= 2) {
                                val d0 = Math.hypot((event.getX(0) - twoFingerStartX0).toDouble(), (event.getY(0) - twoFingerStartY0).toDouble())
                                val d1 = Math.hypot((event.getX(1) - twoFingerStartX1).toDouble(), (event.getY(1) - twoFingerStartY1).toDouble())
                                val limit = Ui.dp(context, 25f)
                                if (d0 > limit || d1 > limit) {
                                    twoFingerMoved = true
                                    twoFingerDown = false
                                }
                            }
                            return true
                        }
                        MotionEvent.ACTION_POINTER_UP -> {
                            if (twoFingerDown && !twoFingerMoved) {
                                val duration = event.eventTime - twoFingerDownTime
                                if (duration < 500L) {
                                    twoFingerDown = false
                                    playButtonOverlay.visibility = View.GONE
                                    onDismiss?.run()
                                    return true
                                }
                            }
                            return true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            twoFingerDown = false
                            twoFingerMoved = false
                            return true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (twoFingerDown) {
                                twoFingerDown = false
                                return true
                            }
                            val dx = abs(event.x - downX)
                            val dy = abs(event.y - downY)
                            val dt = event.eventTime - downTime
                            if (dx < TAP_SLOP && dy < TAP_SLOP && dt < TAP_TIMEOUT_MS) {
                                if (::pauseRemoteQrOverlay.isInitialized && pauseRemoteQrOverlay.visibility == View.VISIBLE) {
                                    hideRemoteQrDialog()
                                } else {
                                    resumeSlideshow()
                                }
                            }
                            return true
                        }
                        else -> return true
                    }
                }
            })
        }

        // Top-Right Home Assistant Icon Button (only if configured)
        pauseHaIconBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_home_assistant)
            setColorFilter(0xFF0A84FF.toInt())
            val s = Ui.dp(context, 48f)
            layoutParams = FrameLayout.LayoutParams(s, s).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = Ui.dp(context, 20f)
                rightMargin = Ui.dp(context, 24f)
                marginEnd = Ui.dp(context, 24f)
            }
            val p = Ui.dp(context, 11f)
            setPadding(p, p, p, p)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xCC181A20.toInt())
                setStroke(Ui.dp(context, 1f), 0x4DFFFFFF)
            }
            elevation = Ui.dp(context, 8f).toFloat()
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener {
                onOpenHomeAssistant?.run()
            }
        }
        applySpringTouch(pauseHaIconBtn)
        playButtonOverlay.addView(pauseHaIconBtn)

        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val opacity = prefs.getInt(
            ConfigReceiver.KEY_NOW_PLAYING_OPACITY,
            ConfigReceiver.DEFAULT_NOW_PLAYING_OPACITY
        ).coerceIn(2, 100)
        val alphaInt = ((opacity * 255 / 100) * 0.70f).toInt().coerceIn(0x28, 0x88)
        val dockColor = (alphaInt shl 24) or 0x181A20

        // Unified Bottom Control Dock: [✕ Exit this Frame App] | [‹] [▶] [›] | [Web Remote] [Settings] [Privacy Clock]
        bottomControlDock = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = Ui.dp(context, 18f)
            val padV = Ui.dp(context, 12f)
            setPadding(padH, padV, padH, padV)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(dockColor)
                cornerRadius = Ui.dp(context, 44f).toFloat()
                setStroke(Ui.dp(context, 1.2f), 0x4DFFFFFF)
            }
            elevation = Ui.dp(context, 16f).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = Ui.dp(context, 48f) // Safe clearance above Portal OS bottom bar
            }
        }

        // 1. Exit Button
        val exitBtn = TextView(context).apply {
            text = "✕ Exit this Frame App"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Ui.bold(context)
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            val paddingH = Ui.dp(context, 20f)
            val paddingV = Ui.dp(context, 14f)
            setPadding(paddingH, paddingV, paddingH, paddingV)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xCCFF3B30.toInt())
                cornerRadius = Ui.dp(context, 28f).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                isEnabled = false
                if (::pauseRemoteQrOverlay.isInitialized) {
                    pauseRemoteQrOverlay.visibility = View.GONE
                }
                playButtonOverlay.visibility = View.GONE
                onDismiss?.run()
            }
        }
        applySpringTouch(exitBtn)

        // Divider 1
        val div1 = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(context, 1.5f),
                Ui.dp(context, 32f),
            ).apply {
                leftMargin = Ui.dp(context, 14f)
                rightMargin = Ui.dp(context, 14f)
            }
            setBackgroundColor(0x33FFFFFF)
        }

        // 2. Previous Photo Button
        val prevBtn = TextView(context).apply {
            text = "‹"
            setTextColor(Color.WHITE)
            textSize = 36f
            typeface = Ui.bold(context)
            gravity = Gravity.CENTER
            val size = Ui.dp(context, 60f)
            layoutParams = LinearLayout.LayoutParams(size, size)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x33FFFFFF)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                resetAutoResumeTimer()
                showPrevious()
            }
        }
        applySpringTouch(prevBtn)

        // 3. Resume / Play Button
        val resumeBtn = TextView(context).apply {
            text = "▶"
            setTextColor(0xFF181A20.toInt())
            textSize = 30f
            typeface = Ui.bold(context)
            gravity = Gravity.CENTER
            setPadding(Ui.dp(context, 4f), 0, 0, 0)
            val size = Ui.dp(context, 68f)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                leftMargin = Ui.dp(context, 12f)
                rightMargin = Ui.dp(context, 12f)
            }
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            elevation = Ui.dp(context, 8f).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener {
                resumeSlideshow()
            }
        }
        applySpringTouch(resumeBtn)

        // 4. Next Photo Button
        val nextBtn = TextView(context).apply {
            text = "›"
            setTextColor(Color.WHITE)
            textSize = 36f
            typeface = Ui.bold(context)
            gravity = Gravity.CENTER
            val size = Ui.dp(context, 60f)
            layoutParams = LinearLayout.LayoutParams(size, size)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x33FFFFFF)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                resetAutoResumeTimer()
                showNext()
            }
        }
        applySpringTouch(nextBtn)

        // Divider 2
        val div2 = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(context, 1.5f),
                Ui.dp(context, 32f),
            ).apply {
                leftMargin = Ui.dp(context, 14f)
                rightMargin = Ui.dp(context, 14f)
            }
            setBackgroundColor(0x33FFFFFF)
        }

        // 5. Settings Button
        val settingsBtn = TextView(context).apply {
            text = "⚙ Settings"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Ui.medium(context)
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            val paddingH = Ui.dp(context, 18f)
            val paddingV = Ui.dp(context, 14f)
            setPadding(paddingH, paddingV, paddingH, paddingV)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x33FFFFFF)
                cornerRadius = Ui.dp(context, 28f).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                onSettings?.run()
            }
        }
        applySpringTouch(settingsBtn)

        bottomControlDock.addView(exitBtn)
        bottomControlDock.addView(div1)
        bottomControlDock.addView(prevBtn)
        bottomControlDock.addView(resumeBtn)
        bottomControlDock.addView(nextBtn)
        bottomControlDock.addView(div2)

        // Web Remote / QR button
        val remoteBtn = TextView(context).apply {
            text = "📱 Web Remote"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Ui.medium(context)
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            val paddingH = Ui.dp(context, 18f)
            val paddingV = Ui.dp(context, 14f)
            setPadding(paddingH, paddingV, paddingH, paddingV)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x330A84FF.toInt())
                cornerRadius = Ui.dp(context, 28f).toFloat()
                setStroke(Ui.dp(context, 1.2f), 0x660A84FF.toInt())
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                showRemoteQrDialog()
            }
        }
        applySpringTouch(remoteBtn)
        bottomControlDock.addView(remoteBtn)

        val dockBtnSpacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 8f), 1)
        }
        bottomControlDock.addView(dockBtnSpacer)
        val privacyBtn = TextView(context).apply {
            text = "Privacy Clock"
            setTextColor(Color.WHITE)
            typeface = Ui.medium(context)
            textSize = 18f
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            val paddingH = Ui.dp(context, 18f)
            val paddingV = Ui.dp(context, 14f)
            setPadding(paddingH, paddingV, paddingH, paddingV)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x33FFFFFF)
                cornerRadius = Ui.dp(context, 28f).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = Ui.dp(context, 8f)
                leftMargin = Ui.dp(context, 8f)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                resumeSlideshow()
                onRequestManualClockOnly?.invoke()
            }
        }
        applySpringTouch(privacyBtn)
        bottomControlDock.addView(settingsBtn)
        bottomControlDock.addView(privacyBtn)

        playButtonOverlay.addView(bottomControlDock)

        initRemoteQrOverlay()
    }

    private fun initRemoteQrOverlay() {
        pauseRemoteQrOverlay = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            elevation = Ui.dp(context, 60f).toFloat()
            isClickable = true
            isFocusable = true
        }

        pauseRemoteQrScreen = FullscreenQrScreen.build(
            context = context,
            titleText = "Web Remote",
            headingText = "Scan with your phone",
            subtitleText = "Scan the QR code to open the Web Remote on your phone.",
            onExit = { hideRemoteQrDialog() },
        )
        pauseRemoteQrImage = pauseRemoteQrScreen.qrImage
        pauseRemoteQrSubtitle = pauseRemoteQrScreen.subtitleView

        pauseRemoteQrOverlay.addView(
            pauseRemoteQrScreen.rootView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        playButtonOverlay.addView(pauseRemoteQrOverlay)
    }

    @androidx.annotation.VisibleForTesting
    internal var localIpOverrideForTesting: (() -> String?)? = null

    @androidx.annotation.VisibleForTesting
    internal var lastRemoteQrPayloadForTesting: String? = null

    @androidx.annotation.VisibleForTesting
    internal fun showRemoteQrDialogForTesting() = showRemoteQrDialog()

    private fun showRemoteQrDialog() {
        try {
            val localIp = if (localIpOverrideForTesting != null) {
                localIpOverrideForTesting!!.invoke()
            } else {
                getLocalIpAddress()
            }
            val lanUrl = AlbumServer.buildLanRemoteUrl(localIp, 8080)
            if (lanUrl != null) {
                try { AlbumServer.startServer(context, 8080) } catch (_: Exception) {}
            }
            val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            val currentChannel = prefs.getString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL) ?: ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
            val shortId = ConfigReceiver.getDeviceShortId(context)
            val displayName = ConfigReceiver.getDeviceDisplayName(context)
            val (pairUrl, isInternet) = AlbumServer.resolvePrimaryRemoteQrUrl(
                context,
                prefs,
                localIp = localIp,
                preferInternet = false,
                port = 8080,
            )
            lastRemoteQrPayloadForTesting = pairUrl

            val qrBmp = FullscreenQrScreen.generateQrBitmap(pairUrl, 280)
            if (qrBmp != null) {
                pauseRemoteQrImage.setImageBitmap(qrBmp)
            }

            val helperLines = buildString {
                if (!isInternet) {
                    append("Scan to control slideshow over fast Local Wi-Fi ($pairUrl)\n")
                    append("Internet / Cloud fallback: http://$localIp:8080/remote\n")
                } else {
                    append("Scan to control slideshow over Internet (Cloud Relay)\n")
                }
                append("$displayName (ID: $shortId) • Network: $currentChannel")
                if (lanUrl != null) {
                    append("\nAPK Sideload: /upload • Slideshow: /slideshow")
                } else {
                    append("\nWi-Fi not connected")
                }
            }
            pauseRemoteQrSubtitle.text = helperLines

            // Prevent auto-resume while user is scanning the QR code
            handler.removeCallbacks(autoResumeRunnable)

            pauseRemoteQrOverlay.alpha = 0f
            pauseRemoteQrOverlay.visibility = View.VISIBLE
            pauseRemoteQrOverlay.bringToFront()
            pauseRemoteQrOverlay.animate().alpha(1f).setDuration(200).start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show Remote QR dialog", e)
        }
    }

    private fun hideRemoteQrDialog() {
        if (!::pauseRemoteQrOverlay.isInitialized || pauseRemoteQrOverlay.visibility != View.VISIBLE) return
        pauseRemoteQrOverlay.animate().alpha(0f).setDuration(150).withEndAction {
            pauseRemoteQrOverlay.visibility = View.GONE
            resetAutoResumeTimer()
        }.start()
    }

    private fun generateQrBitmap(text: String, sizePx: Int): Bitmap? {
        return try {
            val bitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val w = bitMatrix.width
            val h = bitMatrix.height
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                val offset = y * w
                for (x in 0 until w) {
                    pixels[offset + x] = if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            bmp
        } catch (e: Exception) {
            Log.e(TAG, "Failed to generate QR bitmap", e)
            null
        }
    }

    private fun getLocalIpAddress(): String? {
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (!addr.isLoopbackAddress) {
                        val sAddr = addr.hostAddress
                        if (sAddr != null && sAddr.indexOf(':') < 0) {
                            return sAddr
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    private fun showPlayButtonOverlay() {
        if (!clockOnly) {
            clockBox.animate().cancel()
            clockBox.alpha = 1f
        }
        if (::nowPlayingCard.isInitialized && nowPlayingCard.visibility == View.VISIBLE) {
            nowPlayingCard.animate().alpha(0f).setDuration(150).start()
        }
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val haEnabled = prefs.getBoolean(ConfigReceiver.KEY_HA_EMBEDDED, ConfigReceiver.DEFAULT_HA_EMBEDDED)
        val showBtn = prefs.getBoolean(ConfigReceiver.KEY_HA_BUTTON, ConfigReceiver.DEFAULT_HA_BUTTON)
        val haUrl = prefs.getString(ConfigReceiver.KEY_HA_URL, "")?.trim() ?: ""
        if (::pauseHaIconBtn.isInitialized) {
            pauseHaIconBtn.visibility = if (haEnabled && showBtn && haUrl.isNotEmpty() && !clockOnly) View.VISIBLE else View.GONE
        }
        val opacity = prefs.getInt(
            ConfigReceiver.KEY_NOW_PLAYING_OPACITY,
            ConfigReceiver.DEFAULT_NOW_PLAYING_OPACITY
        ).coerceIn(2, 100)
        val alphaInt = ((opacity * 255 / 100) * 0.70f).toInt().coerceIn(0x28, 0x88)
        val dockColor = (alphaInt shl 24) or 0x181A20
        if (::bottomControlDock.isInitialized) {
            (bottomControlDock.background as? android.graphics.drawable.GradientDrawable)?.setColor(dockColor)
        }
        playButtonOverlay.animate().cancel()
        playButtonOverlay.alpha = 0f
        playButtonOverlay.visibility = View.VISIBLE
        playButtonOverlay.elevation = Ui.dp(context, 50f).toFloat()
        playButtonOverlay.bringToFront()
        playButtonOverlay.animate().alpha(1f).setDuration(250).start()
    }

    private fun hidePlayButtonOverlay() {
        clockBox.animate().alpha(1f).setDuration(200).start()
        if (::nowPlayingCard.isInitialized) {
            nowPlayingCard.animate().alpha(1f).setDuration(200).start()
        }
        if (::pauseRemoteQrOverlay.isInitialized) {
            pauseRemoteQrOverlay.visibility = View.GONE
        }
        playButtonOverlay.animate().cancel()
        playButtonOverlay.animate().alpha(0f).setDuration(200).withEndAction {
            playButtonOverlay.visibility = View.GONE
        }.start()
    }

    private fun enterDateEdit() {
        editingDate = true
        dateLine.background = Ui.roundRect(0x33000000, Ui.dp(context, 8f)).apply {
            setStroke(Ui.dp(context, 1f), Ui.BLUE)
        }
    }

    private fun exitDateEdit() {
        editingDate = false
        dateLine.background = null
        persistDateTransform()
    }

    /** Move the date line by a touch delta, clamped so its centre stays on screen. */
    private fun dragDateBy(dx: Float, dy: Float) {
        val baseCx = dateLine.left + dateLine.width / 2f
        val baseCy = dateLine.top + dateLine.height / 2f
        val edge = Ui.dp(context, 8f).toFloat()
        val w = if (reqW > 0) reqW.toFloat() else dateLine.rootView.width.toFloat()
        val h = if (reqH > 0) reqH.toFloat() else dateLine.rootView.height.toFloat()
        val tx = (dateLine.translationX + dx).coerceIn(edge - baseCx, w - edge - baseCx)
        val ty = (dateLine.translationY + dy).coerceIn(edge - baseCy, h - edge - baseCy)
        dateLine.translationX = tx
        dateLine.translationY = ty
        if (w > 0) dateDx = tx / w
        if (h > 0) dateDy = ty / h
    }

    private fun applyDateScale() {
        dateLine.pivotX = dateLine.width / 2f
        dateLine.pivotY = dateLine.height / 2f
        dateLine.scaleX = dateScale
        dateLine.scaleY = dateScale
    }

    /** Move the clock by a touch delta, clamped so its centre stays on screen. */
    private fun dragClockBy(dx: Float, dy: Float) {
        val baseCx = clockBox.left + clockBox.width / 2f
        val baseCy = clockBox.top + clockBox.height / 2f
        val edge = Ui.dp(context, 8f).toFloat()
        val w = if (reqW > 0) reqW.toFloat() else clockBox.rootView.width.toFloat()
        val h = if (reqH > 0) reqH.toFloat() else clockBox.rootView.height.toFloat()
        val tx = (clockBox.translationX + dx).coerceIn(edge - baseCx, w - edge - baseCx)
        val ty = (clockBox.translationY + dy).coerceIn(edge - baseCy, h - edge - baseCy)
        clockBox.translationX = tx
        clockBox.translationY = ty
        if (w > 0) clockDx = tx / w
        if (h > 0) clockDy = ty / h
    }

    private fun applyClockScale() {
        clockBox.pivotX = clockBox.width / 2f
        clockBox.pivotY = clockBox.height / 2f
        clockBox.scaleX = clockScale
        clockBox.scaleY = clockScale
    }

    private fun newImageView(): ImageView {
        val iv = ImageView(context)
        iv.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
        return iv
    }

    private fun buildTouchOverlay(): View {
        val overlay = View(context)
        overlay.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        overlay.isClickable = true
        overlay.isFocusable = true
        overlay.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var downTime = 0L
            private var lastX = 0f
            private var lastY = 0f
            private var handled = false
            private var moved = false
            private var pinching = false
            private var pinchStartDist = 0f
            private var pinchBaseScale = 1f
            private var pendingLong: Runnable? = null
            private var datePinching = false  // track pinch on date layer
            private var datePinchStartDist = 0f
            private var datePinchBaseScale = 1f
            private var twoFingerDown = false
            private var twoFingerDownTime = 0L
            private var twoFingerStartX0 = 0f
            private var twoFingerStartY0 = 0f
            private var twoFingerStartX1 = 0f
            private var twoFingerStartY1 = 0f
            private var twoFingerMoved = false

            private fun cancelLong() {
                pendingLong?.let {
                    handler.removeCallbacks(it)
                    pendingLong = null
                }
            }

            private fun twoPointerDist(e: MotionEvent): Float {
                if (e.pointerCount < 2) return 0f
                return Math.hypot(
                    (e.getX(0) - e.getX(1)).toDouble(), (e.getY(0) - e.getY(1)).toDouble(),
                ).toFloat()
            }

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                        downTime = e.eventTime
                        handled = false
                        moved = false
                        pinching = false
                        twoFingerDown = false
                        twoFingerMoved = false
                        if (editingClock || editingDate) {
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        cancelLong()
                        if (!editingClock && !editingDate) {
                            // Long-press ON the clock → grab it for edit; ON date → edit date; elsewhere → settings.
                            val onClock = isOnClock(e.x, e.y)
                            val onDate = if (clockOnly) false else isOnDate(e.x, e.y)
                            if (onClock || onDate || onSettings != null) {
                                val pl = Runnable {
                                    pendingLong = null
                                    handled = true // suppress the tap-dismiss on release
                                    if (onClock) enterClockEdit() else if (onDate) enterDateEdit() else pauseSlideshow()
                                }
                                pendingLong = pl
                                handler.postDelayed(pl, LONG_PRESS_MS)
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        if (editingClock) {
                            cancelLong()
                            pinching = true
                            pinchStartDist = twoPointerDist(e)
                            pinchBaseScale = if (clockOnly) clockOnlyScale else clockScale
                        } else if (editingDate) {
                            cancelLong()
                            datePinching = true
                            datePinchStartDist = twoPointerDist(e)
                            datePinchBaseScale = dateScale
                        } else if (e.pointerCount == 2) {
                            cancelLong()
                            twoFingerDown = true
                            twoFingerMoved = false
                            twoFingerDownTime = e.eventTime
                            twoFingerStartX0 = e.getX(0)
                            twoFingerStartY0 = e.getY(0)
                            twoFingerStartX1 = e.getX(1)
                            twoFingerStartY1 = e.getY(1)
                        }
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (editingClock) {
                            if (pinching && e.pointerCount >= 2) {
                                val d = twoPointerDist(e)
                                if (pinchStartDist > 0f) {
                                    if (clockOnly) {
                                        clockOnlyScale = (pinchBaseScale * d / pinchStartDist)
                                            .coerceIn(CLOCK_SCALE_MIN, CLOCK_SCALE_MAX)
                                    } else {
                                        clockScale = (pinchBaseScale * d / pinchStartDist)
                                            .coerceIn(CLOCK_SCALE_MIN, CLOCK_SCALE_MAX)
                                    }
                                    applyClockScale()
                                }
                            } else {
                                dragClockBy(e.x - lastX, e.y - lastY)
                                lastX = e.x; lastY = e.y
                                if (abs(e.x - downX) > TAP_SLOP || abs(e.y - downY) > TAP_SLOP) moved = true
                            }
                        } else if (editingDate) {
                            if (datePinching && e.pointerCount >= 2) {
                                val d = twoPointerDist(e)
                                if (datePinchStartDist > 0f) {
                                    dateScale = (datePinchBaseScale * d / datePinchStartDist)
                                        .coerceIn(CLOCK_SCALE_MIN, CLOCK_SCALE_MAX)
                                    applyDateScale()
                                }
                            } else {
                                dragDateBy(e.x - lastX, e.y - lastY)
                                lastX = e.x; lastY = e.y
                                if (abs(e.x - downX) > TAP_SLOP || abs(e.y - downY) > TAP_SLOP) moved = true
                            }
                        } else {
                            if (twoFingerDown && e.pointerCount >= 2) {
                                val d0 = Math.hypot((e.getX(0) - twoFingerStartX0).toDouble(), (e.getY(0) - twoFingerStartY0).toDouble())
                                val d1 = Math.hypot((e.getX(1) - twoFingerStartX1).toDouble(), (e.getY(1) - twoFingerStartY1).toDouble())
                                val limit = Ui.dp(context, 25f)
                                if (d0 > limit || d1 > limit) {
                                    twoFingerMoved = true
                                    twoFingerDown = false
                                }
                            }
                            if (!handled) {
                                val dx = e.x - downX
                                val dy = e.y - downY
                                if (abs(dx) > TAP_SLOP || abs(dy) > TAP_SLOP) {
                                    cancelLong() // finger moved — not a long press
                                }
                                if (abs(dx) > SWIPE_MIN_DISTANCE && abs(dx) > abs(dy)) {
                                    handled = true
                                    if (dx < 0) showPrevious() else showNext()
                                }
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_POINTER_UP -> {
                        if (editingClock && pinching) {
                            if (clockOnly) persistClockOnlyTransform() else persistClockTransform()
                            pinching = false
                            // Continue dragging with whichever pointer remains (avoid a jump).
                            val rem = if (e.actionIndex == 0) 1 else 0
                            if (e.pointerCount > rem) { lastX = e.getX(rem); lastY = e.getY(rem) }
                            moved = true
                        } else if (editingDate && datePinching) {
                            persistDateTransform()
                            datePinching = false
                            val rem = if (e.actionIndex == 0) 1 else 0
                            if (e.pointerCount > rem) { lastX = e.getX(rem); lastY = e.getY(rem) }
                            moved = true
                        } else if (twoFingerDown && !twoFingerMoved && !editingClock && !editingDate) {
                            val duration = e.eventTime - twoFingerDownTime
                            if (duration < 500L) {
                                twoFingerDown = false
                                handled = true
                                cancelLong()
                                onDismiss?.run()
                                return true
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        cancelLong()
                        if (editingClock) {
                            val dt = e.eventTime - downTime
                            if (!moved && !pinching && abs(e.x - downX) < TAP_SLOP &&
                                abs(e.y - downY) < TAP_SLOP && dt < TAP_TIMEOUT_MS
                            ) {
                                exitClockEdit() // a clean tap finishes editing
                            } else {
                                if (clockOnly) persistClockOnlyTransform() else persistClockTransform() // a drag/pinch ended — stay in edit mode
                            }
                            pinching = false
                        } else if (editingDate) {
                            val dt = e.eventTime - downTime
                            if (!moved && !datePinching && abs(e.x - downX) < TAP_SLOP &&
                                abs(e.y - downY) < TAP_SLOP && dt < TAP_TIMEOUT_MS
                            ) {
                                exitDateEdit() // a clean tap finishes editing
                            } else {
                                persistDateTransform() // a drag/pinch ended — stay in edit mode
                            }
                            datePinching = false
                        } else if (twoFingerDown) {
                            twoFingerDown = false
                        } else if (!handled) {
                            val dx = e.x - downX
                            val dy = e.y - downY
                            val dt = e.eventTime - downTime
                            if (abs(dx) > SWIPE_MIN_DISTANCE && abs(dx) > abs(dy)) {
                                if (dx < 0) showPrevious() else showNext()
                            } else if (abs(dx) < TAP_SLOP && abs(dy) < TAP_SLOP &&
                                dt < TAP_TIMEOUT_MS
                            ) {
                                if (slideshowPaused) {
                                    resumeSlideshow()
                                } else {
                                    pauseSlideshow()
                                }
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        cancelLong()
                        twoFingerDown = false
                        if (editingClock) { pinching = false; if (clockOnly) persistClockOnlyTransform() else persistClockTransform() }
                        else if (editingDate) { datePinching = false; persistDateTransform() }
                        return true
                    }
                    else -> return true
                }
            }
        })
        return overlay
    }

    fun start() {
        running = true
        registerBatteryReceiver()
        startClock()
        applyDateTransform()  // apply saved date overlay transform
        startWeather()
        if (!shimmerHidden) {
            shimmer.startSweep()
        }
        if (items.isEmpty()) {
            items = assetItems()
            remote = false
            chromecastFallback = false
        }
        if (items.isEmpty()) {
            status.text = "No slides found in assets/$SLIDES_DIR"
            back.setBackgroundColor(Color.DKGRAY)
            return
        }
        val initialIndex = if (syncPortals) {
            val nowMs = System.currentTimeMillis()
            lastSyncEpochDay = nowMs / 86_400_000L
            items = ArrayList(computeSyncedPermutation(items, shuffle, lastSyncEpochDay))
            computeSyncedSlideSlotIndex(nowMs, intervalMs, items.size)
        } else {
            prepareOrderedDeck(items, prefs)
        }
        index = initialIndex
        Log.i(
            TAG,
            "Slideshow started with " + items.size +
                (if (remote) " album photos" else " bundled slides") +
                " (start=$initialIndex)",
        )
        if (clockOnly) {
            startClock()
            return
        }
        showImmediate(initialIndex)

        // Show discoverability hint for the clock if at default transform
        if (clockDx == 0f && clockDy == 0f && clockScale == ConfigReceiver.DEFAULT_CLOCK_SCALE) {
            clockEditHint.text = "💡 Long-press the clock to move or resize it"
            clockEditHint.animate().cancel()
            clockEditHint.alpha = 0f
            clockEditHint.visibility = View.VISIBLE
            clockEditHint.animate().alpha(1f).setDuration(500).withEndAction {
                clockEditHint.animate().alpha(0f).setStartDelay(8000).setDuration(1000).withEndAction {
                    clockEditHint.visibility = View.GONE
                    clockEditHint.alpha = 1f
                }.start()
            }.start()
        }
    }

    fun stop() {
        running = false
        clockOnly = false
        cancelPendingSkipRetry()
        handler.removeCallbacks(autoTick)
        handler.removeCallbacks(clockTick)
        handler.removeCallbacks(weatherTick)
        handler.removeCallbacks(volumeDrawerAutoCollapseRunnable)
        hideSonosTwistRingImmediate()
        closeFullStageKnobOverlay()
        shimmer.stopSweep()
        front.animate().cancel()
        kbAnim?.let {
            it.cancel()
            kbAnim = null
        }
        if (batteryReceiverRegistered) {
            try {
                context.unregisterReceiver(batteryReceiver)
            } catch (e: Exception) {
                // ignore
            }
            batteryReceiverRegistered = false
        }
        dismissMediaStage(immediate = true)
        dismissMusicPicker()
        musicLibraryOverlayVisible = false
        onMusicLibraryForceDismiss?.invoke()
        hidePlayButtonOverlay()
    }

    /**
     * Completely releases all resources, views, callbacks, and singleton listeners
     * to eliminate memory leaks and instantly return all memory to Portal OS.
     */
    fun release() {
        stop()
        handler.removeCallbacksAndMessages(null)
        MediaMonitor.removeListener(mediaListener)
        SendspinManager.removeStateListener(sendspinShortcutListener)
        SonosMonitor.onSpeakersDiscovered = null
        MediaDiagnostics.coverFlowDiagnosticsProvider = null
        coverFlowCoordinator.reset()
        if (::pillVisualizer.isInitialized) {
            AudioVisualizerEngine.removeListener(pillVisualizer)
        }
        if (::stageVisualizer.isInitialized) {
            AudioVisualizerEngine.removeListener(stageVisualizer)
        }
        if (::fullStageVisualizer.isInitialized) {
            AudioVisualizerEngine.removeListener(fullStageVisualizer)
        }
        front.animate().cancel()
        back.animate().cancel()
        front.setImageBitmap(null)
        back.setImageBitmap(null)
        if (::pillArtImageView.isInitialized) {
            pillArtImageView.setImageBitmap(null)
        }
        if (::stageArtImageView.isInitialized) {
            stageArtImageView.setImageBitmap(null)
        }
        if (::fullStageArtImageView.isInitialized) {
            fullStageArtImageView.clearArt()
            for (cfCard in listOf(
                fullStagePrevPeek1, fullStagePrevPeek2, fullStagePrevPeek3,
                fullStageNextPeek1, fullStageNextPeek2, fullStageNextPeek3
            )) {
                cfCard.clearArt()
            }
        }
        if (::fullStageBackdropImageView.isInitialized) {
            fullStageBackdropImageView.setImageDrawable(null)
        }
        currentFullStageBlurredBitmap?.let { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        }
        currentFullStageBlurredBitmap = null
        fullStageBackdropSourceArt = null
        items.clear()
        recentIds.clear()
        slideHistory.clear()
        forwardHistory.clear()
        kbAnim = null
        kbPath = null
    }

    /**
     * Re-read the screen size/orientation after a device rotation. The host Activity handles
     * orientation config changes itself (it isn't recreated), so without this the controller keeps
     * the dimensions and pairing axis it captured at construction — leaving e.g. top/bottom stacks
     * on a now-landscape screen. Updates the Ken Burns target size and the pairing axis, then
     * re-renders the current slide so side-by-side ↔ top/bottom flips to match the new orientation.
     */
    fun onScreenConfigChanged() {
        val dm = context.resources.displayMetrics
        val w = if (dm.widthPixels > 0) dm.widthPixels else reqW
        val h = if (dm.heightPixels > 0) dm.heightPixels else reqH
        if (w == reqW && h == reqH) {
            return // no real dimension change
        }
        reqW = w
        reqH = h
        screenPortrait = reqH > reqW
        if (running && items.isNotEmpty() && index in items.indices) {
            showImmediate(index) // rebuild the current frame for the new orientation
        }
    }

    /**
     * Clear both image layers to black immediately. Called when the frame comes to
     * the foreground so a resumed/relaunched instance doesn't briefly show the
     * PREVIOUS run's last photo (retained in the ImageView) before the new first
     * frame loads. Bumps the anim generation so any in-flight load is discarded.
     */
    fun blank() {
        animGen++
        kbAnim?.let {
            it.cancel()
            kbAnim = null
        }
        front.animate().cancel()
        back.animate().cancel()
        front.setImageDrawable(null)
        front.alpha = 0f
        front.scaleX = 1f
        front.scaleY = 1f
        front.translationX = 0f
        front.translationY = 0f
        back.setImageDrawable(null)
        back.alpha = 1f
        back.scaleX = 1f
        back.scaleY = 1f
        back.translationX = 0f
        back.translationY = 0f
        back.colorFilter = null
        front.colorFilter = null
        info.text = ""
        ambientGlow.alpha = 0f
    }

    private var lastLoadedShuffle: Boolean = false
    private var lastLoadedRecentFirst: Boolean = ConfigReceiver.DEFAULT_RECENT_FIRST
    private var lastLoadedOnThisDay: Boolean = ConfigReceiver.DEFAULT_ON_THIS_DAY
    private var lastLoadIntervalChanged: Boolean = false
    private var activeAlbumDeckKey: String? = null

    internal fun currentIntervalMs(): Long = intervalMs

    private fun loadSettingsFromPrefs(): Boolean {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val oldTransition = transitionMode
        val oldIntervalMs = intervalMs
        intervalMs = ConfigReceiver.resolveDelayMs(prefs)
        val intervalChanged = intervalMs != oldIntervalMs
        lastLoadIntervalChanged = intervalChanged
        if (intervalChanged) {
            DiagLogger.log(
                "Photos",
                "slide_interval_updated",
                "oldMs=$oldIntervalMs newMs=$intervalMs chromecast=$chromecastFallback syncPortals=$syncPortals",
            )
            PortalLogBuffer.append("Slide interval updated: ${oldIntervalMs}ms -> ${intervalMs}ms (chromecast=$chromecastFallback)")
        }
        transitionDurationMs = prefs.getLong(ConfigReceiver.KEY_FADE_MS, ConfigReceiver.DEFAULT_FADE_MS)
        defaultMediaStageMode = MediaStageMode.fromPref(
            prefs.getString(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, ConfigReceiver.DEFAULT_MEDIA_STAGE_MODE)
        )
        val rawTrans = prefs.getString(ConfigReceiver.KEY_TRANSITION, ConfigReceiver.DEFAULT_TRANSITION)
            ?: ConfigReceiver.DEFAULT_TRANSITION
        transitionMode = when (rawTrans.trim().lowercase(Locale.US)) {
            TRANSITION_CROSSFADE, TRANSITION_SLIDE, TRANSITION_INSTANT, TRANSITION_PUSH -> rawTrans.trim().lowercase(Locale.US)
            else -> ConfigReceiver.DEFAULT_TRANSITION
        }
        use24Hour = if (prefs.contains(ConfigReceiver.KEY_CLOCK_24H)) {
            prefs.getBoolean(ConfigReceiver.KEY_CLOCK_24H, ConfigReceiver.DEFAULT_CLOCK_24H)
        } else {
            android.text.format.DateFormat.is24HourFormat(context)
        }
        val prevSync = syncPortals
        val prevShuffle = shuffle
        val prevRecentFirst = recentFirst
        val prevOnThisDay = onThisDay
        shuffle = prefs.getBoolean(ConfigReceiver.KEY_SHUFFLE, false)
        syncPortals = prefs.getBoolean(ConfigReceiver.KEY_SYNC_PORTALS, ConfigReceiver.DEFAULT_SYNC_PORTALS)
        recentFirst = prefs.getBoolean(ConfigReceiver.KEY_RECENT_FIRST, ConfigReceiver.DEFAULT_RECENT_FIRST)
        pairs = prefs.getBoolean(ConfigReceiver.KEY_PAIRS, ConfigReceiver.DEFAULT_PAIRS)
        kenBurns = prefs.getBoolean(ConfigReceiver.KEY_KEN_BURNS, ConfigReceiver.DEFAULT_KEN_BURNS)
        showClock = prefs.getBoolean(ConfigReceiver.KEY_CLOCK, ConfigReceiver.DEFAULT_CLOCK)
        fahrenheit = prefs.getBoolean(
            ConfigReceiver.KEY_WEATHER_FAHRENHEIT,
            ConfigReceiver.DEFAULT_WEATHER_FAHRENHEIT,
        )
        nightMode = prefs.getBoolean(ConfigReceiver.KEY_NIGHT, ConfigReceiver.DEFAULT_NIGHT)
        onThisDay = prefs.getBoolean(ConfigReceiver.KEY_ON_THIS_DAY, ConfigReceiver.DEFAULT_ON_THIS_DAY)
        captions = prefs.getBoolean(ConfigReceiver.KEY_CAPTIONS, ConfigReceiver.DEFAULT_CAPTIONS)
        faceFraming = prefs.getBoolean(ConfigReceiver.KEY_FACE, ConfigReceiver.DEFAULT_FACE)
        ambientColor = prefs.getBoolean(ConfigReceiver.KEY_AMBIENT, ConfigReceiver.DEFAULT_AMBIENT)
        enhance = prefs.getBoolean(ConfigReceiver.KEY_ENHANCE, ConfigReceiver.DEFAULT_ENHANCE)
        zoomFill = prefs.getBoolean(ConfigReceiver.KEY_ZOOM_FILL, ConfigReceiver.DEFAULT_ZOOM_FILL)
        clockDx = prefs.getFloat(ConfigReceiver.KEY_CLOCK_DX, ConfigReceiver.DEFAULT_CLOCK_DX)
        clockDy = prefs.getFloat(ConfigReceiver.KEY_CLOCK_DY, ConfigReceiver.DEFAULT_CLOCK_DY)
        clockScale = prefs.getFloat(ConfigReceiver.KEY_CLOCK_SCALE, ConfigReceiver.DEFAULT_CLOCK_SCALE)
        dateDx = prefs.getFloat(ConfigReceiver.KEY_DATE_DX, ConfigReceiver.DEFAULT_DATE_DX)
        dateDy = prefs.getFloat(ConfigReceiver.KEY_DATE_DY, ConfigReceiver.DEFAULT_DATE_DY)
        dateScale = prefs.getFloat(ConfigReceiver.KEY_DATE_SCALE, ConfigReceiver.DEFAULT_DATE_SCALE)
        clockOnlyDx = prefs.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_DX, ConfigReceiver.DEFAULT_CLOCK_ONLY_DX)
        clockOnlyDy = prefs.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_DY, ConfigReceiver.DEFAULT_CLOCK_ONLY_DY)
        clockOnlyScale = prefs.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_SCALE, ConfigReceiver.DEFAULT_CLOCK_ONLY_SCALE)
        val orderChanged = (shuffle != prevShuffle) || (recentFirst != prevRecentFirst) || (onThisDay != prevOnThisDay)
        lastLoadedShuffle = shuffle
        lastLoadedRecentFirst = recentFirst
        lastLoadedOnThisDay = onThisDay
        if (syncPortals != prevSync && running && items.isNotEmpty()) {
            if (syncPortals) {
                val nowMs = System.currentTimeMillis()
                lastSyncEpochDay = nowMs / 86_400_000L
                items = ArrayList(computeSyncedPermutation(items, shuffle, lastSyncEpochDay))
                val targetIdx = computeSyncedSlideSlotIndex(nowMs, intervalMs, items.size)
                if (!clockOnly && !isOverlayPauseActive()) {
                    showImmediate(targetIdx)
                }
            } else {
                val targetIdx = prepareOrderedDeck(items, prefs)
                index = targetIdx
                if (!clockOnly && !isOverlayPauseActive()) {
                    showImmediate(targetIdx)
                } else {
                    scheduleAuto()
                }
            }
        } else if (orderChanged && !syncPortals && running && items.isNotEmpty()) {
            slideHistory.clear()
            forwardHistory.clear()
            isNavigatingHistory = false
            val targetIdx = prepareOrderedDeck(items, prefs)
            index = targetIdx
            if (!clockOnly && !isOverlayPauseActive()) {
                showImmediate(targetIdx)
            } else {
                pendingDeferredSlideSync = true
            }
        }
        return oldTransition != transitionMode
    }

    /**
     * Updates the slideshow transition mode dynamically.
     * If [triggerImmediate] is true (or if the transition changed), immediately transitions
     * to the next slide so the user can see the newly selected transition in action.
     */
    fun updateTransitionMode(newMode: String? = null, triggerImmediate: Boolean = false) {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val raw = (newMode ?: prefs.getString(ConfigReceiver.KEY_TRANSITION, ConfigReceiver.DEFAULT_TRANSITION)
            ?: ConfigReceiver.DEFAULT_TRANSITION).trim().lowercase(Locale.US)
        val valid = when (raw) {
            TRANSITION_CROSSFADE, TRANSITION_SLIDE, TRANSITION_INSTANT, TRANSITION_PUSH -> raw
            else -> ConfigReceiver.DEFAULT_TRANSITION
        }
        val changed = (transitionMode != valid)
        transitionMode = valid
        Log.i(TAG, "Slideshow transition mode updated to: $transitionMode (changed=$changed, triggerImmediate=$triggerImmediate)")
        if (triggerImmediate || changed) {
            if (running && !clockOnly && items.isNotEmpty()) {
                next()
            }
        }
    }

    /**
     * Reloads all user preferences from SharedPreferences into runtime variables,
     * reapplying clock transforms, widget positions, and optionally auto-triggering
     * the next slide if the transition or configuration changed.
     */
    fun reloadSettings(triggerImmediateTransition: Boolean = false) {
        val transChanged = loadSettingsFromPrefs()
        val intervalChanged = lastLoadIntervalChanged
        lastLoadIntervalChanged = false
        applyClockTransform()
        applyClockOnlyTransform()
        applyDateTransform()
        applyNowPlayingStyle()
        updateClock()
        updateOverlayShortcuts()

        if (triggerImmediateTransition || transChanged) {
            if (running && !clockOnly && items.isNotEmpty()) {
                next()
            }
        } else if (intervalChanged && running && !clockOnly && !slideshowPaused && !isOverlayPauseActive() && items.size > 1) {
            scheduleAuto()
        }
    }

    /**
     * Low-light "clock only" mode: now hosted by [NativeClockHostView] via [PortalScreenMode].
     */
    fun setBroadcastMessage(msg: String) {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val rawCustom = prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "")?.trim() ?: ""
        if (CloudRelayPoller.isControlCommandMessage(rawCustom)) {
            prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
        }
        val customMsg = prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "")?.trim() ?: ""
        if (customMsg.isNotEmpty()) {
            broadcastBanner.text = customMsg
            broadcastBanner.alpha = 1f
            broadcastBanner.visibility = if (!clockOnly) View.VISIBLE else View.GONE
            broadcastBanner.bringToFront()
            return
        }

        val message = msg.trim()
        if (message.isEmpty() || CloudRelayPoller.isControlCommandMessage(message)) {
            broadcastBanner.visibility = View.GONE
            return
        }

        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        val lastMsg = prefs.getString("last_broadcast_msg", null)
        val lastDate = prefs.getString("last_broadcast_date", null)
        val dismissed = prefs.getBoolean("broadcast_dismissed_$todayStr", false)

        if (message != lastMsg) {
            // New broadcast message received
            prefs.edit()
                .putString("last_broadcast_msg", message)
                .putString("last_broadcast_date", todayStr)
                .putBoolean("broadcast_dismissed_$todayStr", false)
                .apply()
            broadcastBanner.text = message
            broadcastBanner.alpha = 1f
            broadcastBanner.visibility = if (!clockOnly) View.VISIBLE else View.GONE
            broadcastBanner.bringToFront()
        } else {
            // Same message: verify it belongs to today's local date and hasn't been dismissed
            if (lastDate == todayStr && !dismissed) {
                broadcastBanner.text = message
                broadcastBanner.alpha = 1f
                broadcastBanner.visibility = if (!clockOnly) View.VISIBLE else View.GONE
                broadcastBanner.bringToFront()
            } else {
                // Expired next day or dismissed by user
                broadcastBanner.visibility = View.GONE
            }
        }
    }



    private val hideBannerRunnable = Runnable {
        broadcastBanner.animate().alpha(0f).setDuration(600).withEndAction {
            broadcastBanner.visibility = View.GONE
        }
    }

    fun showTemporaryBanner(message: String, durationMs: Long = 6000L) {
        handler.post {
            broadcastBanner.text = message
            broadcastBanner.alpha = 1f
            broadcastBanner.visibility = if (!clockOnly) View.VISIBLE else View.GONE
            broadcastBanner.bringToFront()
            handler.removeCallbacks(hideBannerRunnable)
            handler.postDelayed(hideBannerRunnable, durationMs)
        }
    }

    fun setForceDescending(force: Boolean, applyNow: Boolean = true) {
        forceDescending = force
        if (!force) forceAddedOrder = false
        if (applyNow && force && items.isNotEmpty()) {
            items = ArrayList(sortByCaptureDescending(items))
            index = 0
            if (running && !clockOnly) {
                if (isOverlayPauseActive()) {
                    pendingDeferredSlideSync = true
                } else {
                    showImmediate(0)
                }
            }
        }
    }

    /**
     * Aligns playback ordering with the active showcase [mode] ("recently_added" sorts by upload
     * timestamp descending; other showcase modes sort by capture timestamp descending; "all" uses
     * normal user shuffle/recentFirst preferences).
     */
    fun setShowcaseOrder(mode: String?, applyNow: Boolean = true) {
        forceFreshMix = (mode == "fresh_mix")
        forceAddedOrder = (mode == "recently_added")
        forceDescending = (mode != "recently_added") && ShowcaseCommandParser.isDescendingShowcaseMode(mode)
        if (applyNow && items.isNotEmpty() && !syncPortals) {
            val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            slideHistory.clear()
            forwardHistory.clear()
            isNavigatingHistory = false
            val targetIdx = prepareOrderedDeck(items, prefs)
            index = targetIdx
            if (running && !clockOnly) {
                if (isOverlayPauseActive()) pendingDeferredSlideSync = true else showImmediate(targetIdx)
            }
        }
    }

    private fun activeDeckMode(): String? = when {
        syncPortals -> null
        forceFreshMix -> DECK_FRESH_MIX
        forceAddedOrder -> DECK_ADDED_DESC
        forceDescending -> DECK_DATE_DESC
        shuffle -> DECK_SHUFFLE
        else -> DECK_SEQUENTIAL
    }

    private fun activeDeckKey(prefs: SharedPreferences): String? {
        val mode = activeDeckMode() ?: return null
        val albumUrls = when {
            !remote -> emptyList()
            chromecastFallback -> listOf(ChromecastBackdropSource.DECK_SOURCE_ID)
            else -> Albums.enabled(prefs)
        }
        val showcaseMode = prefs.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ConfigReceiver.DEFAULT_SHOWCASE_MODE)
            ?: ConfigReceiver.DEFAULT_SHOWCASE_MODE
        val showcaseLocation = prefs.getString(ConfigReceiver.KEY_SHOWCASE_LOCATION, ConfigReceiver.DEFAULT_SHOWCASE_LOCATION)
            ?: ConfigReceiver.DEFAULT_SHOWCASE_LOCATION
        return ShuffleDeckStore.buildDeckKey(mode, albumUrls, showcaseMode, showcaseLocation)
    }

    /**
     * Reconciles [sourceSlides] against the persisted deck/cursor for the active album and mode,
     * saves the updated deck, updates [items], and returns the index to resume from.
     * Single entry point used by `start()`, `setItems()`, `setShowcaseOrder()`, and `reloadSettings()`.
     */
    private fun prepareOrderedDeck(sourceSlides: List<Slide>, prefs: SharedPreferences): Int {
        // Deduplicate by slide id (preserving first occurrence) so items.size == deck.ids.size always holds.
        val seen = HashSet<String>(sourceSlides.size * 2)
        val canonical = ArrayList<Slide>(sourceSlides.size)
        for (s in sourceSlides) {
            if (seen.add(s.id)) canonical.add(s)
        }
        val mode = activeDeckMode() ?: return 0
        val sortedCanonical: MutableList<Slide> = when (mode) {
            DECK_ADDED_DESC -> ArrayList(sortByAddedDescending(canonical))
            DECK_DATE_DESC -> ArrayList(sortByCaptureDescending(canonical))
            DECK_SEQUENTIAL -> if (recentFirst) {
                canonical.toMutableList().apply { sortByDescending { it.timeMs } }
            } else {
                canonical
            }
            else -> canonical
        }
        val applyOnThisDay = onThisDay && !forceFreshMix && !forceDescending && !forceAddedOrder && !syncPortals
        if (applyOnThisDay) {
            annotateOnThisDayInPlace(sortedCanonical)
        }
        val isShuffleDeck = (mode == DECK_SHUFFLE || mode == DECK_FRESH_MIX)
        val deckKey = activeDeckKey(prefs) ?: mode
        activeAlbumDeckKey = deckKey
        val persisted = ShuffleDeckStore.loadDeck(prefs, deckKey)
        val deck = ShuffleDeckStore.reconcileDeck(
            persistedIds = persisted.ids,
            persistedCursor = persisted.cursor,
            currentSlides = sortedCanonical,
            random = rnd,
            lastShownId = lastShownId,
            freshOrderProvider = when {
                mode == DECK_FRESH_MIX -> { slides, rng -> buildFreshMixPool(slides, random = rng).map { it.id } }
                applyOnThisDay -> { slides, rng ->
                    val copy = slides.toMutableList()
                    if (isShuffleDeck) {
                        ShuffleDeckStore.fisherYatesShuffle(copy, rng)
                    }
                    promoteOnThisDay(copy)
                    copy.map { it.id }
                }
                else -> null
            },
            shuffleNewItems = isShuffleDeck,
            avoidLastShownRepeat = isShuffleDeck,
        )
        ShuffleDeckStore.saveDeck(prefs, deckKey, deck)
        items = ArrayList(ShuffleDeckStore.orderSlidesByDeck(sortedCanonical, deck.ids))
        return deck.cursor.coerceIn(0, (items.size - 1).coerceAtLeast(0))
    }

    /**
     * Advances the active deck by [step] slides. When reaching the end of the current cycle,
     * builds and persists a fresh full-album cycle (reshuffled for shuffle / fresh_mix modes,
     * deterministic index 0 for sequential modes) so no photo repeats until all are shown.
     */
    private fun advanceCycleOrWrap(step: Int): Int {
        if (items.isEmpty()) return 0
        if (index + step < items.size) {
            return index + step
        }
        val mode = activeDeckMode()
        if (mode != null && items.size > 1) {
            val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            val isShuffleDeck = (mode == DECK_SHUFFLE || mode == DECK_FRESH_MIX)
            val applyOnThisDay = onThisDay && !forceFreshMix && !forceDescending && !forceAddedOrder && !syncPortals
            val freshDeck = ShuffleDeckStore.reconcileDeck(
                persistedIds = emptyList(),
                persistedCursor = 0,
                currentSlides = items,
                random = rnd,
                lastShownId = lastShownId,
                freshOrderProvider = when {
                    mode == DECK_FRESH_MIX -> { slides, rng -> buildFreshMixPool(slides, random = rng).map { it.id } }
                    applyOnThisDay -> { slides, rng ->
                        val copy = slides.toMutableList()
                        if (isShuffleDeck) ShuffleDeckStore.fisherYatesShuffle(copy, rng)
                        promoteOnThisDay(copy)
                        copy.map { it.id }
                    }
                    else -> null
                },
                shuffleNewItems = isShuffleDeck,
                avoidLastShownRepeat = isShuffleDeck,
            )
            val deckKey = activeAlbumDeckKey ?: activeDeckKey(prefs) ?: mode
            activeAlbumDeckKey = deckKey
            ShuffleDeckStore.saveDeck(prefs, deckKey, freshDeck)
            items = ArrayList(ShuffleDeckStore.orderSlidesByDeck(items, freshDeck.ids))
        }
        slideHistory.clear()
        forwardHistory.clear()
        return 0
    }

    /** Swap the photo source at runtime (e.g. bundled samples -> album or Chromecast fallback). */
    @JvmOverloads
    fun setItems(
        newItems: List<Slide>?,
        isChromecastFallback: Boolean = false,
        isRemote: Boolean = true,
    ) {
        if (newItems == null || newItems.isEmpty()) {
            return
        }
        slideHistory.clear()
        forwardHistory.clear()
        isNavigatingHistory = false
        transitionDirection = 0
        remote = isRemote
        chromecastFallback = isRemote && isChromecastFallback
        consecutiveLoadFailures = 0
        cancelPendingSkipRetry()
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        intervalMs = ConfigReceiver.resolveDelayMs(prefs)
        val initialIndex = if (syncPortals) {
            items = ArrayList(newItems)
            val nowMs = System.currentTimeMillis()
            lastSyncEpochDay = nowMs / 86_400_000L
            items = ArrayList(computeSyncedPermutation(items, shuffle, lastSyncEpochDay))
            computeSyncedSlideSlotIndex(nowMs, intervalMs, items.size)
        } else {
            prepareOrderedDeck(newItems, prefs)
        }
        if (clockOnly) {
            return // keep showing the clock; the new photos display when light returns
        }
        cancelPendingSkipRetry()
        handler.removeCallbacks(autoTick)
        registerBatteryReceiver()
        startClock()
        if (showClock) {
            startWeather()
        }
        if (!shimmerHidden) {
            shimmer.startSweep()
        }
        front.animate().cancel()
        front.alpha = 0f
        index = initialIndex
        running = true
        val sourceLabel = when {
            !remote -> "bundled fallback slides"
            chromecastFallback -> "chromecast backdrop photos"
            else -> "album photos"
        }
        Log.i(TAG, "Source switched to ${items.size} $sourceLabel (syncPortals=$syncPortals start=$initialIndex intervalMs=$intervalMs)")
        if (isOverlayPauseActive()) {
            pendingDeferredSlideSync = true
            return
        }
        showImmediate(initialIndex)
    }

    fun showNext() {
        if (items.isEmpty() || isOverlayPauseActive()) return
        resetAutoResumeTimer()
        scheduleAuto()
        transitionDirection = 1
        val targetIndex: Int
        if (forwardHistory.isNotEmpty()) {
            val nextFromForward = forwardHistory.removeLast()
            slideHistory.addLast(nextFromForward)
            targetIndex = nextFromForward
            isNavigatingHistory = true
        } else {
            isNavigatingHistory = false
            val step = if (curIsPair) 2 else 1
            targetIndex = advanceCycleOrWrap(step)
        }
        transitionTo(targetIndex, transitionDurationMs)
    }

    fun showPrevious() {
        if (items.isEmpty() || isOverlayPauseActive()) return
        resetAutoResumeTimer()
        scheduleAuto()
        transitionDirection = -1
        isNavigatingHistory = true
        val targetIndex: Int
        if (slideHistory.size > 1) {
            val current = slideHistory.removeLast()
            forwardHistory.addLast(current)
            targetIndex = slideHistory.last()
        } else {
            val step = if (curIsPair) 2 else 1
            targetIndex = (index - step + items.size) % items.size
        }
        transitionTo(targetIndex, transitionDurationMs)
    }

    private fun cancelPendingSkipRetry() {
        pendingSkipRetry?.let { handler.removeCallbacks(it) }
        pendingSkipRetry = null
    }

    internal fun handleSlideLoadFailure(
        failedIndex: Int,
        isPair: Boolean,
        gen: Long,
        isInitialShow: Boolean,
    ) {
        if (gen != animGen) return
        val failedId = items.getOrNull(failedIndex)?.id
        if (failedId != null) {
            val httpErr = ImageLoader.consumePermanentHttpError(failedId)
            if (httpErr != null && chromecastFallback) {
                ChromecastBackdropSource.markDeadUrl(context, failedId)
                DiagLogger.log(
                    "Photos",
                    "chromecast_dead_url_pruned",
                    "code=$httpErr index=$failedIndex url=${failedId.take(80)}",
                )
            }
        }
        if (remote && running && !slideshowPaused && !isOverlayPauseActive() && items.size > 1) {
            consecutiveLoadFailures++
            if (consecutiveLoadFailures < MAX_CONSECUTIVE_LOAD_FAILURES) {
                val skipNext = nextStart(failedIndex, isPair)
                DiagLogger.log(
                    "Photos",
                    "slide_load_skip",
                    "failed=$consecutiveLoadFailures/$MAX_CONSECUTIVE_LOAD_FAILURES index=$failedIndex next=$skipNext",
                )
                cancelPendingSkipRetry()
                val retryRunnable = Runnable {
                    pendingSkipRetry = null
                    if (gen != animGen || !running || slideshowPaused || isOverlayPauseActive() || items.isEmpty()) {
                        return@Runnable
                    }
                    if (isInitialShow) {
                        index = skipNext
                        showImmediate(skipNext)
                    } else {
                        transitionTo(skipNext, transitionDurationMs)
                    }
                }
                pendingSkipRetry = retryRunnable
                handler.postDelayed(retryRunnable, FAST_SKIP_DELAY_MS)
                return
            }
            if (chromecastFallback) {
                Log.w(TAG, "Too many consecutive Chromecast load failures ($consecutiveLoadFailures) — switching to bundled fallback slides")
                DiagLogger.log(
                    "Photos",
                    "chromecast_consecutive_failures_fallback",
                    "failures=$consecutiveLoadFailures",
                )
                consecutiveLoadFailures = 0
                setItems(
                    ChromecastBackdropSource.offlineFallbackSlides(),
                    isRemote = false,
                    isChromecastFallback = false,
                )
                return
            }
        }
        if (!isInitialShow) {
            index = failedIndex
            curIsPair = isPair
        }
        scheduleAuto()
    }

    private fun scheduleAuto() {
        cancelPendingSkipRetry()
        handler.removeCallbacks(autoTick)
        if (running && !slideshowPaused && !isOverlayPauseActive() && items.size > 1) {
            val delay = if (syncPortals) {
                computeSyncedNextDelayMs(System.currentTimeMillis(), intervalMs)
            } else {
                intervalMs
            }
            handler.postDelayed(autoTick, delay)
        }
    }

    fun next() {
        if (clockOnly || !running || isOverlayPauseActive() || items.isEmpty()) return
        showNext()
    }

    fun prev() {
        if (clockOnly || !running || isOverlayPauseActive() || items.isEmpty()) return
        showPrevious()
    }

    /**
     * Snooze/hide the currently displayed photo for [durationDays] days (or permanently if <= 0),
     * remove it from the active deck, and advance to the next photo.
     */
    fun hideCurrentPhoto(durationDays: Int = 30): String? {
        if (items.isEmpty()) return null
        val safeIdx = index.coerceIn(0, items.lastIndex)
        val current = items[safeIdx]
        val durationMs = if (durationDays <= 0) 0L else durationDays.toLong() * 86_400_000L
        SnoozedPhotosStore.snooze(context, current.id, durationMs)
        val deckKey = activeAlbumDeckKey
        if (deckKey != null) {
            val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            val persisted = ShuffleDeckStore.loadDeck(prefs, deckKey)
            val updatedDeck = ShuffleDeckStore.removeId(persisted, current.id)
            ShuffleDeckStore.saveDeck(prefs, deckKey, updatedDeck)
        }
        val mutable = items.toMutableList()
        if (mutable.size > 1) {
            mutable.removeAt(safeIdx)
            items = mutable
            fun shiftHistory(deque: ArrayDeque<Int>) {
                val kept = ArrayList<Int>(deque.size)
                for (entry in deque) {
                    when {
                        entry == safeIdx -> {}
                        entry > safeIdx -> kept.add(entry - 1)
                        else -> kept.add(entry)
                    }
                }
                deque.clear()
                kept.forEach { deque.addLast(it) }
            }
            shiftHistory(slideHistory)
            shiftHistory(forwardHistory)
            isNavigatingHistory = false
            val targetIdx = safeIdx % items.size
            index = targetIdx
            transitionTo(targetIdx, transitionDurationMs)
        }
        return current.id
    }

    private val autoTick = Runnable {
        if (running && !slideshowPaused && !clockOnly && !isOverlayPauseActive() && items.isNotEmpty()) {
            if (syncPortals) {
                val nowMs = System.currentTimeMillis()
                val today = nowMs / 86_400_000L
                if (today != lastSyncEpochDay) {
                    lastSyncEpochDay = today
                    items = ArrayList(computeSyncedPermutation(items, shuffle, today))
                }
                val syncedIdx = computeSyncedSlideSlotIndex(nowMs, intervalMs, items.size)
                transitionTo(syncedIdx, transitionDurationMs)
                return@Runnable
            }
            val next: Int
            if (forwardHistory.isNotEmpty()) {
                next = forwardHistory.removeLast()
                slideHistory.addLast(next)
                isNavigatingHistory = true
            } else {
                isNavigatingHistory = false
                val step = if (curIsPair) 2 else 1
                next = advanceCycleOrWrap(step)
            }
            transitionTo(next, transitionDurationMs)
        }
    }

    /** Show item i directly (no crossfade) — used for the first frame. */
    private fun showImmediate(i: Int) {
        if (isOverlayPauseActive() || clockOnly) {
            pendingDeferredSlideSync = true
            return
        }
        val gen = ++animGen
        val j = pairWith(i)
        val isPair = j >= 0
        val cb = ImageLoader.Callback { b ->
            if (gen != animGen) {
                return@Callback
            }
            if (b != null) {
                consecutiveLoadFailures = 0
                back.setImageBitmap(b)
                front.setImageDrawable(null)
                front.alpha = 0f
                index = i
                curIsPair = isPair
                status.text = ""
                status.visibility = View.GONE
                val captionText = if (isPair) captionForPair(i, j) else captionOf(i)
                info.text = captionText
                info.visibility = if (captions && captionText.isNotEmpty() && !clockOnly) View.VISIBLE else View.GONE
                noteShown(i, if (isPair) j else -1)
                hideShimmer()
                kbPath = newKenBurnsPath(b)
                applyKenBurnsStart(back, kbPath)
                startKenBurnsOnBack(gen)
                updateAmbient(b)
                enhanceFilter = if (enhance) makeEnhance(b) else null
                back.colorFilter = enhanceFilter
                checkCustomMessage()
                prefetchNext(nextStart(i, isPair))
                scheduleAuto()
            } else {
                handleSlideLoadFailure(i, isPair, gen, isInitialShow = true)
            }
        }
        if (isPair) {
            loader.loadPair(items[i].id, items[j].id, reqW, reqH, screenPortrait, cb)
        } else {
            loader.load(items[i].id, reqW, reqH, zoomFill, cb)
        }
    }

    /** Transition to start item [next]; loads async, safe to call mid-animation. */
    private fun transitionTo(next: Int, durationMs: Long) {
        if (items.isEmpty()) {
            return
        }
        cancelPendingSkipRetry()
        handler.removeCallbacks(autoTick)
        val gen = ++animGen
        val j = pairWith(next)
        val isPair = j >= 0
        val cb = ImageLoader.Callback { bmp ->
            if (gen != animGen) {
                return@Callback // superseded by a newer request
            }
            if (bmp == null) {
                handleSlideLoadFailure(next, isPair, gen, isInitialShow = false)
                return@Callback
            }
            consecutiveLoadFailures = 0
            front.animate().cancel()
            back.animate().cancel()
            front.setImageBitmap(bmp)
            index = next
            curIsPair = isPair
            status.text = ""
            status.visibility = View.GONE
            val captionText = if (isPair) captionForPair(next, j) else captionOf(next)
            info.text = captionText
            info.visibility = if (captions && captionText.isNotEmpty() && !clockOnly) View.VISIBLE else View.GONE
            noteShown(next, if (isPair) j else -1)
            hideShimmer()
            checkCustomMessage()
            // Incoming image shows the path's START transform during the fade; when it
            // settles onto `back` we hand off at the same transform and animate to the end.
            kbPath = newKenBurnsPath(bmp)
            applyKenBurnsStart(front, kbPath)
            enhanceFilter = if (enhance) makeEnhance(bmp) else null
            front.colorFilter = enhanceFilter
            prepareTransitionStart(durationMs)
            runTransition(durationMs) {
                if (gen != animGen) {
                    return@runTransition
                }
                back.setImageBitmap(bmp)
                applyKenBurnsStart(back, kbPath)
                back.colorFilter = enhanceFilter
                back.alpha = 1f
                back.rotationY = 0f
                back.pivotX = back.width.toFloat() / 2f
                back.pivotY = back.height.toFloat() / 2f
                
                front.alpha = 0f
                front.translationX = 0f
                front.translationY = 0f
                front.scaleX = 1f
                front.scaleY = 1f
                front.rotationY = 0f
                front.pivotX = front.width.toFloat() / 2f
                front.pivotY = front.height.toFloat() / 2f
                
                applyKenBurnsStart(front, null) // reset incoming view for reuse
                front.colorFilter = null
                front.setImageBitmap(null)
                startKenBurnsOnBack(gen)
                updateAmbient(bmp)
                prefetchNext(nextStart(next, isPair))
                scheduleAuto()
                isNavigatingHistory = false
                transitionDirection = 0
            }
        }
        if (isPair) {
            loader.loadPair(items[next].id, items[j].id, reqW, reqH, screenPortrait, cb)
        } else {
            loader.load(items[next].id, reqW, reqH, zoomFill, cb)
        }
    }

    private fun prepareTransitionStart(durationMs: Long) {
        front.alpha = if (transitionMode == TRANSITION_INSTANT) 1f else 0f
        front.translationX = 0f
        front.translationY = 0f
        front.scaleX = 1f
        front.scaleY = 1f
        back.alpha = 1f
        back.translationX = 0f
        back.translationY = 0f

        when (transitionMode) {
            TRANSITION_SLIDE, TRANSITION_PUSH -> {
                front.translationX = if (transitionDirection < 0) -reqW.toFloat() else reqW.toFloat()
            }
            TRANSITION_CROSSFADE -> {
                if (transitionDirection != 0) {
                    front.translationX = if (transitionDirection < 0) -Ui.dp(context, 40f).toFloat() else Ui.dp(context, 40f).toFloat()
                }
            }
        }
        if (durationMs <= 0L) {
            front.alpha = 1f
            front.translationX = 0f
            front.scaleX = 1f
            front.scaleY = 1f
        }
    }

    private fun runTransition(durationMs: Long, onEnd: () -> Unit) {
        if (transitionMode == TRANSITION_INSTANT || durationMs <= 0L) {
            onEnd()
            return
        }
        if (::pillTitleView.isInitialized) pillTitleView.setSuspended(true)
        if (::pillArtistView.isInitialized) pillArtistView.setSuspended(true)

        val wrappedOnEnd = {
            if (::pillTitleView.isInitialized) pillTitleView.setSuspended(false)
            if (::pillArtistView.isInitialized) pillArtistView.setSuspended(false)
            onEnd()
        }

        val anim = front.animate().setDuration(durationMs).withLayer()
        when (transitionMode) {
            TRANSITION_SLIDE -> anim.alpha(1f).translationX(0f)
            TRANSITION_PUSH -> {
                val backTargetX = if (transitionDirection < 0) reqW.toFloat() else -reqW.toFloat()
                back.animate().translationX(backTargetX).setDuration(durationMs).withLayer()
                anim.alpha(1f).translationX(0f)
            }
            else -> {
                if (transitionDirection != 0) {
                    anim.translationX(0f).alpha(1f)
                } else {
                    anim.alpha(1f)
                }
            }
        }
        anim.withEndAction(wrappedOnEnd)
    }

    /**
     * Index this slide pairs with, or -1 if it doesn't pair. We pair two consecutive photos whose
     * orientation is OPPOSITE the screen's, so together they fill it: portrait photos side-by-side
     * on a landscape screen, landscape photos stacked top/bottom on a vertical screen. A photo that
     * matches the screen orientation already fills it, so it's shown alone (full-screen).
     */
    private fun pairWith(start: Int): Int =
        PhotoPairMatcher.findPairIndex(items, start, pairs && mediaStageMode != MediaStageMode.HALF_SPLIT, screenPortrait)

    /** The start index after this one, stepping over a pair, wrapping to 0. */
    private fun nextStart(start: Int, isPair: Boolean): Int =
        PhotoPairMatcher.nextStartIndex(start, items.size, isPair)

    private fun prefetchNext(startIndex: Int) {
        if (items.size > 1 && startIndex >= 0 && startIndex < items.size) {
            loader.prefetch(items[startIndex].id, reqW, reqH, zoomFill)
        }
    }

    // ---------------------------------------------------------------- ambient color

    /** Tint the edge vignette to the photo's mood color (no-op when disabled). */
    private fun updateAmbient(bmp: Bitmap?) {
        if (!ambientColor || bmp == null) {
            return
        }
        val c = AmbientColor.extract(bmp)
        if (c == null) {
            ambientGlow.animate().alpha(0f).setDuration(600)
            return
        }
        val edge = (c and 0x00FFFFFF) or 0x70000000.toInt() // ~44% alpha at the edges
        val g = GradientDrawable()
        g.gradientType = GradientDrawable.RADIAL_GRADIENT
        g.gradientRadius = max(reqW, reqH) * 0.62f
        g.setGradientCenter(0.5f, 0.5f)
        g.colors = intArrayOf(0x00000000, 0x00000000, edge) // clear core -> color rim
        ambientGlow.background = g
        ambientGlow.animate().alpha(1f).setDuration(600)
    }

    // ---------------------------------------------------------------- auto-enhance

    /** Per-photo auto-levels + vibrance color filter (null when off / not needed). */
    private fun makeEnhance(bmp: Bitmap?): ColorMatrixColorFilter? {
        val cm = PhotoEnhance.compute(bmp) ?: return null
        return ColorMatrixColorFilter(cm)
    }

    // ---------------------------------------------------------------- Ken Burns

    /** Put a view at the start of the current path (or reset to identity if off). */
    private fun applyKenBurnsStart(v: View, p: KenBurns?) {
        if (p == null) {
            v.scaleX = 1f
            v.scaleY = 1f
            v.translationX = 0f
            v.translationY = 0f
        } else {
            p.applyAt(v, 0f)
        }
    }

    /** Animate the settled image ([back]) along the path over the hold time. */
    private fun startKenBurnsOnBack(gen: Long) {
        kbAnim?.let {
            it.cancel()
            kbAnim = null
        }
        if (isOverlayPauseActive() || clockOnly || slideshowPaused) return
        val p = kbPath ?: return
        val a = ValueAnimator.ofFloat(0f, 1f)
        // Run the pan/zoom over the hold (+ the outgoing fade), but cap it: with long "time per
        // photo" values (up to a day) an uncapped animator would run a multi-hour ValueAnimator at
        // ~60fps. Past the cap the motion has finished and the image simply holds at its end frame.
        a.duration = min(max(intervalMs, 1200L) + transitionDurationMs, KEN_BURNS_MAX_MS)
        a.interpolator = LinearInterpolator()
        a.addUpdateListener { va ->
            if (gen != animGen) {
                va.cancel()
                return@addUpdateListener
            }
            p.applyAt(back, va.animatedValue as Float)
        }
        kbAnim = a
        a.start()
    }

    /** Build the path for the slide just loaded (face-biased when available). */
    private fun newKenBurnsPath(bmp: Bitmap?): KenBurns? {
        if (!kenBurns) {
            return null
        }
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val intensity = prefs.getFloat(ConfigReceiver.KEY_KEN_BURNS_SCALE, ConfigReceiver.DEFAULT_KEN_BURNS_SCALE)
        val focus = if (faceFraming && bmp != null) FaceFocus.find(bmp) else null
        return KenBurns.random(reqW, reqH, rnd, focus, intensity)
    }

    /**
     * A slow zoom-in + gentle pan applied to the settled image while it's held — the cinematic
     * "Ken Burns" motion. Each photo STARTS at exactly minimum fill (scale 1.0, centred) so it's
     * first shown zoomed the minimum amount, then eases gently inward. The pan starts at zero and
     * grows with the scale, so the image always covers the view (no edge reveal). When a focal
     * point is given (e.g. a detected face), the drift eases toward it.
     */
    private class KenBurns private constructor(
        val s0: Float,
        val s1: Float,
        val tx0: Float,
        val tx1: Float,
        val ty0: Float,
        val ty1: Float,
    ) {

        fun applyAt(v: View, f: Float) {
            val s = s0 + (s1 - s0) * f
            v.scaleX = s
            v.scaleY = s
            v.translationX = tx0 + (tx1 - tx0) * f
            v.translationY = ty0 + (ty1 - ty0) * f
        }

        companion object {
            // The path always starts at 1.0 (exact minimum fill) and zooms gently toward a target
            // in this range — so a photo is first shown zoomed the minimum amount, not pre-zoomed.
            private const val END_ZOOM_MIN = 1.04f
            private const val END_ZOOM_MAX = 1.10f

            /**
             * @param focus optional FaceFocusResult to drift toward and zoom out for; null = random.
             */
            fun random(w: Int, h: Int, r: Random, focus: FaceFocusResult?, intensity: Float = 1.0f): KenBurns {
                // Start at exact fill (scale 1.0, centred) and zoom IN to a gentle target. Pan
                // starts at zero (1.0 has no cover slack) and grows linearly with the scale toward
                // the end scale's slack — edge-safe at every point along the path.
                val baseZoom = END_ZOOM_MIN + r.nextFloat() * (END_ZOOM_MAX - END_ZOOM_MIN)
                var s1 = 1.0f + (baseZoom - 1f) * intensity
                if (focus != null) {
                    // Zoom out a bit depending on the zoomFactor (fewer zoom-in scale = "zooming out")
                    s1 = 1.0f + (s1 - 1f) * focus.zoomFactor
                }

                val slackX = (s1 - 1f) / 2f * w * 0.9f // 90% of the end scale's cover slack
                val slackY = (s1 - 1f) / 2f * h * 0.9f
                val tx1: Float
                val ty1: Float
                if (focus != null) {
                    // Drift toward the focal point (e.g. centroid of detected faces) as it zooms in.
                    tx1 = clamp((0.5f - focus.fx) * 2f, -1f, 1f) * slackX
                    ty1 = clamp((0.5f - focus.fy) * 2f, -1f, 1f) * slackY
                } else {
                    tx1 = (r.nextFloat() * 2f - 1f) * slackX
                    ty1 = (r.nextFloat() * 2f - 1f) * slackY
                }
                return KenBurns(1f, s1, 0f, tx1, 0f, ty1)
            }

            private fun clamp(v: Float, lo: Float, hi: Float): Float =
                if (v < lo) lo else if (v > hi) hi else v
        }
    }

    private fun captionOf(i: Int): String {
        if (i < 0 || i >= items.size) return ""
        val s = items[i]
        val cleanCaption = Slide.sanitizeCaption(s.caption)
        val timeStr = if (cleanCaption != null && (cleanCaption.contains("today", ignoreCase = true) || cleanCaption.contains("ago", ignoreCase = true))) {
            cleanCaption // explicit override (e.g. an "On this day" badge)
        } else if (s.timeMs != Slide.NO_DATE) {
            relativeTime(s.timeMs)
        } else {
            cleanCaption ?: ""
        }
        val loc = s.location?.trim()
        val cleanLoc = loc?.takeIf { l ->
            !l.contains("–") && !l.contains("..") && !l.matches(Regex(""".*\b20\d{2}\b.*"""))
        }
        return if (!cleanLoc.isNullOrEmpty() && timeStr.isNotEmpty()) {
            "📍 $cleanLoc · $timeStr"
        } else if (!cleanLoc.isNullOrEmpty()) {
            "📍 $cleanLoc"
        } else {
            timeStr
        }
    }

    private fun captionForPair(i: Int, j: Int): String {
        val c1 = captionOf(i)
        if (j < 0 || j >= items.size) return c1
        val c2 = captionOf(j)
        if (c1.isEmpty()) return c2
        if (c2.isEmpty() || c1 == c2) return c1
        return "$c1  ·  $c2"
    }

    /** Granular relative memory milestones: "Today", "Yesterday", "N days ago", "1/2/3/4 weeks ago", "N months ago", "MMM yyyy". */
    private fun relativeTime(timeMs: Long): String {
        val now = System.currentTimeMillis()
        val todayDays = (now + TimeZone.getDefault().getOffset(now)) / 86400000L
        val days = todayDays - timeMs / 86400000L // timeMs is already a UTC wall clock
        if (days <= 0) {
            return "Today"
        }
        if (days == 1L) {
            return "Yesterday"
        }
        if (days < 7) {
            return "$days days ago"
        }
        if (days < 35) {
            val w = Math.max(1, Math.round(days / 7.0).toInt())
            return if (w == 1) "1 week ago" else "$w weeks ago"
        }
        if (days < 365) {
            val m = Math.max(1, Math.round(days / 30.0).toInt())
            return if (m == 1) "1 month ago" else "$m months ago"
        }
        return monthYearFmt.format(Date(timeMs))
    }

    // ---------------------------------------------------------------- smart shuffle

    /** Remember a shown frame so cycle persistence and reshuffle de-weighting stay exact. */
    private fun noteShown(i: Int, pairIndex: Int = -1) {
        if (items.isEmpty() || i !in items.indices) {
            return
        }
        val id = items[i].id
        lastShownId = id
        recentIds.remove(id)
        recentIds.addFirst(id)
        if (pairIndex in items.indices && pairIndex != i) {
            val pairId = items[pairIndex].id
            recentIds.remove(pairId)
            recentIds.addFirst(pairId)
        }
        val cap = max(1, items.size / 3)
        while (recentIds.size > cap) {
            recentIds.removeLast()
        }
        if (!isNavigatingHistory) {
            if (slideHistory.isEmpty() || slideHistory.last() != i) {
                slideHistory.addLast(i)
                if (slideHistory.size > 50) {
                    slideHistory.removeFirst()
                }
            }
            if (!syncPortals && items.isNotEmpty()) {
                val deckKey = activeAlbumDeckKey ?: activeDeckKey(prefs)
                if (deckKey != null) {
                    val highestShown = if (pairIndex in items.indices) max(i, pairIndex) else i
                    ShuffleDeckStore.saveCursor(prefs, deckKey, (highestShown + 1).coerceAtMost(items.size))
                }
            }
        }
        logSlideAdvance(i)
    }

    private fun logSlideAdvance(i: Int) {
        if (i !in items.indices) return
        val slide = items[i]
        val dateStr = if (slide.timeMs == Slide.NO_DATE) {
            "undated"
        } else {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(slide.timeMs))
        }
        val bucket = classifySlideBucket(slide)
        val msg = "Slide advance: (${i + 1}/${items.size}, date=$dateStr, bucket=$bucket, delay=${intervalMs}ms)"
        Log.i(TAG, msg)
        PortalLogBuffer.append(msg)
        liveSnapshot = liveSnapshot.copy(
            index = i + 1,
            total = items.size,
            date = dateStr,
            bucket = bucket,
            paused = slideshowPaused,
        )
    }

    private fun classifySlideBucket(slide: Slide, nowMs: Long = System.currentTimeMillis()): String {
        if (syncPortals) return "synced"
        if (forceFreshMix) {
            if (slide.timeMs == Slide.NO_DATE) return "fresh_mix:archive"
            if (slide.timeMs >= nowMs - 60L * 86_400_000L) return "fresh_mix:recent"
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            cal.timeInMillis = nowMs
            val currentYear = cal.get(Calendar.YEAR)
            val currentMonth = cal.get(Calendar.MONTH)
            val currentDayOfYear = cal.get(Calendar.DAY_OF_YEAR)
            cal.timeInMillis = slide.timeMs
            val y = cal.get(Calendar.YEAR)
            val m = cal.get(Calendar.MONTH)
            val doy = cal.get(Calendar.DAY_OF_YEAR)
            val diff = kotlin.math.abs(doy - currentDayOfYear)
            return if (y < currentYear && (m == currentMonth || diff <= 14 || diff >= 351)) {
                "fresh_mix:seasonal"
            } else {
                "fresh_mix:archive"
            }
        }
        if (forceAddedOrder) return "recently_added"
        if (forceDescending) return "date_descending"
        if (shuffle) return "shuffle"
        return "ordered"
    }

    /**
     * Shuffle, then push recently shown photos toward the back (stable sort keeps
     * the shuffled order within each group) and make sure we don't open with the
     * photo just shown — so it never feels like "didn't I just see that?".
     */
    private fun smartShuffle(list: MutableList<Slide>) {
        Collections.shuffle(list)
        if (recentIds.isEmpty() && lastShownId == null) {
            return
        }
        val recent: Set<String> = HashSet(recentIds)
        Collections.sort(list) { a, b ->
            Integer.compare(
                if (recent.contains(a.id)) 1 else 0,
                if (recent.contains(b.id)) 1 else 0,
            )
        }
        if (list.size > 1 && lastShownId != null && list[0].id == lastShownId) {
            var swap = 1
            for (i in 1 until list.size) {
                if (!recent.contains(list[i].id)) {
                    swap = i
                    break
                }
            }
            val tmp = list[0]
            list[0] = list[swap]
            list[swap] = tmp
        }
    }

    // ---------------------------------------------------------------- On this day

    /** Annotates "N years ago today ✨" captions in place without moving slides across the deck cursor. */
    private fun annotateOnThisDayInPlace(list: MutableList<Slide>) {
        val now = Calendar.getInstance()
        val curMonth = now.get(Calendar.MONTH)
        val curDay = now.get(Calendar.DAY_OF_MONTH)
        val curYear = now.get(Calendar.YEAR)
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        for (idx in list.indices) {
            val s = list[idx]
            if (s.timeMs == Slide.NO_DATE) continue
            c.timeInMillis = s.timeMs
            if (c.get(Calendar.MONTH) != curMonth || c.get(Calendar.DAY_OF_MONTH) != curDay) continue
            val yearsAgo = curYear - c.get(Calendar.YEAR)
            if (yearsAgo < 1) continue
            val badge = if (yearsAgo == 1) "1 year ago today ✨" else "$yearsAgo years ago today ✨"
            list[idx] = Slide(s.id, badge, s.timeMs, s.portrait, s.location, s.addedMs)
        }
    }

    /**
     * Move photos taken on today's month+day in a past year to the front (most
     * recent memory first), re-captioned "N years ago today ✨". No-op for items
     * without a capture date (bundled samples).
     */
    private fun promoteOnThisDay(list: MutableList<Slide>) {
        val now = Calendar.getInstance()
        val curMonth = now.get(Calendar.MONTH)
        val curDay = now.get(Calendar.DAY_OF_MONTH)
        val curYear = now.get(Calendar.YEAR)

        // timeMs is the capture wall-clock expressed in UTC, so read it back in UTC.
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        val memories = ArrayList<Slide>()
        val it = list.iterator()
        while (it.hasNext()) {
            val s = it.next()
            if (s.timeMs == Slide.NO_DATE) {
                continue
            }
            c.timeInMillis = s.timeMs
            if (c.get(Calendar.MONTH) != curMonth || c.get(Calendar.DAY_OF_MONTH) != curDay) {
                continue
            }
            val yearsAgo = curYear - c.get(Calendar.YEAR)
            if (yearsAgo < 1) {
                continue // taken today this year, not a memory
            }
            val badge = if (yearsAgo == 1) {
                "1 year ago today ✨"
            } else {
                "$yearsAgo years ago today ✨"
            }
            memories.add(Slide(s.id, badge, s.timeMs, s.portrait))
            it.remove()
        }
        if (memories.isEmpty()) {
            return
        }
        Collections.sort(memories) { a, b ->
            java.lang.Long.compare(b.timeMs, a.timeMs) // most recent first
        }
        list.addAll(0, memories)
        Log.i(TAG, "On this day: promoted " + memories.size + " memory photo(s)")
    }

    // ---------------------------------------------------------------- clock + date

    private val clockTick = object : Runnable {
        override fun run() {
            // Briefly pause Ken Burns to smooth the clock update visual
            val wasAnimating = kbAnim?.isRunning ?: false
            kbAnim?.pause()
            updateClock()
            if (wasAnimating) {
                kbAnim?.resume()
            }
            val nextDelay = (60000L - (System.currentTimeMillis() % 60000L)).coerceIn(500L, 60000L)
            handler.postDelayed(this, nextDelay)
        }
    }

    private fun startClock() {
        handler.removeCallbacks(clockTick)
        updateClock()
        val nextDelay = (60000L - (System.currentTimeMillis() % 60000L)).coerceIn(500L, 60000L)
        handler.postDelayed(clockTick, nextDelay)
    }

    private fun getBatterySuffix(): String {
        val showBattery = prefs.getBoolean(ConfigReceiver.KEY_BATTERY, ConfigReceiver.DEFAULT_BATTERY)
        if (!showBattery || batteryLevel < 0) return ""
        val icon = if (batteryIsCharging) "⚡" else "🔋"
        return "  ·  $batteryLevel% $icon"
    }

    private fun updateClock() {
        val c = Calendar.getInstance()
        nightTint.alpha = if (nightMode) {
            warmthForHour(c.get(Calendar.HOUR_OF_DAY) + c.get(Calendar.MINUTE) / 60f)
        } else {
            0f
        }
        val hour = c.get(Calendar.HOUR_OF_DAY)
        val minute = c.get(Calendar.MINUTE)
        if (minute == 0) {
            if (lastChimedHour != hour) {
                triggerHourlyChime(c)
                lastChimedHour = hour
            }
        }
        val time = timeFmt.format(c.time)
        val date = dateFmt.format(c.time)
        // Centered low-light clock (no weather) — kept current even when the overlay is off.
        if (::fullStageClockTimeView.isInitialized) {
            fullStageClockTimeView.text = time
            fullStageClockDateView.text = buildClockStatusLine(date)
        }
        if (!showClock) {
            return // night tint still updates above; the overlay clock/weather text is off
        }

        clock.text = time
        trimLeftBearing(clock)
        dateLine.text = buildClockStatusLine(date)
        trimLeftBearing(dateLine)
    }

    private fun buildClockStatusLine(date: String): SpannableStringBuilder {
        val showBattery = prefs.getBoolean(ConfigReceiver.KEY_BATTERY, ConfigReceiver.DEFAULT_BATTERY)
        val sb = SpannableStringBuilder()
        if (showBattery && batteryLevel >= 0) {
            val batDrawable = BatteryPillDrawable(batteryLevel, batteryIsCharging)
            val dpW = Ui.dp(context, 22f)
            val dpH = Ui.dp(context, 11f)
            batDrawable.setBounds(0, 0, dpW, dpH)
            sb.append(" ")
            sb.setSpan(ImageSpan(batDrawable, ImageSpan.ALIGN_CENTER), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (batteryIsCharging) {
                sb.append(" ⚡$batteryLevel% | ")
            } else {
                sb.append(" $batteryLevel% | ")
            }
        }
        sb.append(date)

        val w = weather
        if (w != null) {
            if (w.moon) {
                sb.append("   ")
                val startIdx = sb.length
                sb.append(" ")
                sb.setSpan(ImageSpan(moonDrawable, ImageSpan.ALIGN_CENTER), startIdx, startIdx + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append("  ${w.temp}°")
            } else {
                sb.append("   ${w.label()}")
            }
        }
        return sb
    }

    private fun buildBigDateLine(c: Calendar, w: Weather.Now?): SpannableStringBuilder {
        val date = bigDateFmt.format(c.time)
        val sb = SpannableStringBuilder()
        val showBattery = prefs.getBoolean(ConfigReceiver.KEY_BATTERY, ConfigReceiver.DEFAULT_BATTERY)
        if (showBattery && batteryLevel >= 0) {
            val batDrawable = BatteryPillDrawable(batteryLevel, batteryIsCharging)
            val dpW = Ui.dp(context, 22f)
            val dpH = Ui.dp(context, 11f)
            batDrawable.setBounds(0, 0, dpW, dpH)
            sb.append(" ")
            sb.setSpan(ImageSpan(batDrawable, ImageSpan.ALIGN_CENTER), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (batteryIsCharging) {
                sb.append(" ⚡$batteryLevel% | ")
            } else {
                sb.append(" $batteryLevel% | ")
            }
        }
        sb.append(date)
        if (w != null) {
            sb.append("  ${w.temp}°  ${w.summary()}")
        }
        return sb
    }

    /**
     * Remove a TextView's first-glyph left side-bearing by setting a matching negative left padding,
     * so the visible text starts flush at the view's left edge. Applied to the clock and the date
     * line (which use different fonts) so their left edges line up exactly.
     */
    private fun trimLeftBearing(tv: TextView) {
        val s = tv.text?.toString() ?: return
        if (s.isEmpty()) return
        val r = Rect()
        tv.paint.getTextBounds(s, 0, 1, r)
        tv.setPadding(-r.left, 0, 0, 0)
    }

    private fun registerBatteryReceiver() {
        val showBattery = prefs.getBoolean(ConfigReceiver.KEY_BATTERY, ConfigReceiver.DEFAULT_BATTERY)
        if (showBattery && !batteryReceiverRegistered) {
            try {
                val stickyIntent = context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (stickyIntent != null) {
                    val level = stickyIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = stickyIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    batteryLevel = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
                    val status = stickyIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val plugged = stickyIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                    batteryIsCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                                        status == BatteryManager.BATTERY_STATUS_FULL ||
                                        plugged > 0
                }
                batteryReceiverRegistered = true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register battery receiver", e)
            }
        }
    }

    private fun triggerHourlyChime(c: Calendar) {
        val enabled = prefs.getBoolean(ConfigReceiver.KEY_CHIME, ConfigReceiver.DEFAULT_CHIME)
        if (!enabled) return

        val startMin = prefs.getInt(ConfigReceiver.KEY_CHIME_START_MIN, ConfigReceiver.DEFAULT_CHIME_START_MIN)
        val endMin = prefs.getInt(ConfigReceiver.KEY_CHIME_END_MIN, ConfigReceiver.DEFAULT_CHIME_END_MIN)

        val currentMin = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)

        if (!isMinuteInRangeChime(currentMin, startMin, endMin)) return

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        if (am.mode == AudioManager.MODE_IN_CALL ||
            am.mode == AudioManager.MODE_IN_COMMUNICATION ||
            am.mode == AudioManager.MODE_RINGTONE) {
            return
        }

        playChimeSound()
    }

    private fun isMinuteInRangeChime(minute: Int, start: Int, end: Int): Boolean {
        if (start == end) return true
        return if (start < end) {
            minute in start..end
        } else {
            minute >= start || minute <= end
        }
    }

    fun playChimeSound() {
        synthesizeAndPlayChime()
    }

    // ---------------------------------------------------------------- weather

    private val weatherTick = object : Runnable {
        override fun run() {
            refreshWeather()
            handler.postDelayed(this, WEATHER_INTERVAL_MS)
        }
    }

    private fun startWeather() {
        handler.removeCallbacks(weatherTick)
        // Fetch immediately if we have nothing yet; otherwise keep the periodic cadence.
        handler.postDelayed(weatherTick, if (weather == null) 0 else WEATHER_INTERVAL_MS)
    }

    private fun refreshWeather() {
        loader.executor().execute {
            val now = Weather.fetch(fahrenheit, context) ?: return@execute
            handler.post {
                weather = now
                onWeatherUpdated?.invoke(now)
                updateClock()
            }
        }
    }

    // ---------------------------------------------------------------- loading shimmer

    private fun hideShimmer() {
        if (shimmerHidden) {
            return
        }
        shimmerHidden = true
        shimmer.animate().alpha(0f).setDuration(400).withEndAction {
            shimmer.stopSweep()
            shimmer.visibility = View.GONE
        }
    }

    /** A soft diagonal light band sweeping across a dark surface — a calm "loading". */
    private class ShimmerView(c: Context) : View(c) {
        private val paint = Paint()
        private val anim: ValueAnimator
        private var pos = -0.3f // sweep centre as a fraction of width

        init {
            setBackgroundColor(0xFF1A1A1A.toInt())
            anim = ValueAnimator.ofFloat(-0.3f, 1.3f)
            anim.duration = 1600
            anim.repeatCount = ValueAnimator.INFINITE
            anim.interpolator = LinearInterpolator()
            anim.addUpdateListener { a ->
                pos = a.animatedValue as Float
                invalidate()
            }
        }

        fun startSweep() {
            if (!anim.isStarted) {
                anim.start()
            }
        }

        fun stopSweep() {
            anim.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width
            val h = height
            if (w == 0 || h == 0) {
                return
            }
            val band = w * 0.35f
            val cx = pos * w
            paint.shader = LinearGradient(
                cx - band, 0f, cx + band, 0f,
                intArrayOf(0x00FFFFFF, 0x14FFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        }
    }

    /**
     * Seamless, infinite looping marquee text ticker modeled after the Spotify mobile player.
     * When text exceeds view width, pauses briefly so the user can read the opening (1.5s),
     * then continuously translates leftwards with sub-pixel precision on hardware VSYNC pulses.
     * Eliminates text jitter by enabling subpixel anti-aliasing.
     */
    private class ContinuousMarqueeTextView @JvmOverloads constructor(
        c: Context,
        attrs: android.util.AttributeSet? = null,
        defStyleAttr: Int = 0
    ) : androidx.appcompat.widget.AppCompatTextView(c, attrs, defStyleAttr) {

        private var textWidth = 0f
        private val gap = Ui.dp(context, 48f).toFloat()
        private val speedPxPerMs = Ui.dp(context, 25f).toFloat() / 1000f // 25 dp/sec relaxed readable speed
        private var animStartTime = 0L
        private var isScrolling = false
        private var isSuspended = false
        private var isPlaying = true

        fun setSuspended(suspended: Boolean) {
            if (isSuspended != suspended) {
                isSuspended = suspended
                if (!isSuspended && isPlaying && isScrolling && isShown) {
                    postInvalidateOnAnimation()
                }
            }
        }

        fun setPlaying(playing: Boolean) {
            if (isPlaying != playing) {
                isPlaying = playing
                if (isPlaying && !isSuspended && isScrolling && isShown) {
                    postInvalidateOnAnimation()
                }
            }
        }

        init {
            setSingleLine(true)
            ellipsize = null
            paint.isAntiAlias = true
            paint.isSubpixelText = true
            paint.isLinearText = true
        }

        private var lastMeasuredText = ""

        override fun isFocused(): Boolean = true

        override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
            super.onTextChanged(text, start, lengthBefore, lengthAfter)
            val newText = text?.toString() ?: ""
            if (newText != lastMeasuredText) {
                measureAndRestart()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            measureAndRestart()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (isScrolling) {
                animStartTime = android.os.SystemClock.uptimeMillis() + 1000L
                postInvalidateOnAnimation()
            }
        }

        override fun onVisibilityChanged(changedView: View, vis: Int) {
            super.onVisibilityChanged(changedView, vis)
            if (vis == VISIBLE && isScrolling) {
                postInvalidateOnAnimation()
            }
        }

        override fun onWindowVisibilityChanged(vis: Int) {
            super.onWindowVisibilityChanged(vis)
            if (vis == VISIBLE && isScrolling) {
                postInvalidateOnAnimation()
            }
        }

        private fun measureAndRestart() {
            val textStr = text?.toString() ?: ""
            lastMeasuredText = textStr
            if (textStr.isEmpty() || width <= 0) {
                isScrolling = false
                return
            }
            textWidth = paint.measureText(textStr)
            val availableW = (width - paddingLeft - paddingRight).toFloat()
            if (textWidth <= availableW) {
                isScrolling = false
                invalidate()
            } else {
                isScrolling = true
                animStartTime = android.os.SystemClock.uptimeMillis() + 1500L // 1.5s initial pause like Spotify
                postInvalidateOnAnimation()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val textStr = text?.toString() ?: ""
            if (textStr.isEmpty()) return
            paint.color = currentTextColor
            val availableW = (width - paddingLeft - paddingRight).toFloat()
            val fm = paint.fontMetrics
            val baseline = (height - fm.descent - fm.ascent) / 2f

            if (!isScrolling || textWidth <= availableW) {
                canvas.drawText(textStr, paddingLeft.toFloat(), baseline, paint)
                return
            }

            val now = android.os.SystemClock.uptimeMillis()
            val elapsed = now - animStartTime
            val totalDistance = textWidth + gap

            val xOffset = if (elapsed < 0L) {
                0f // Initial pause before marquee begins
            } else {
                ((elapsed * speedPxPerMs) % totalDistance).toFloat()
            }

            canvas.save()
            canvas.clipRect(paddingLeft.toFloat(), 0f, (width - paddingRight).toFloat(), height.toFloat())
            val x1 = paddingLeft - xOffset
            canvas.drawText(textStr, x1, baseline, paint)
            val x2 = x1 + totalDistance
            canvas.drawText(textStr, x2, baseline, paint)
            canvas.restore()

            if (isShown && isPlaying && !isSuspended) {
                postInvalidateOnAnimation()
            }
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            isScrolling = false
        }
    }

    /**
     * Dynamic frequency audio visualizer connected to AudioVisualizerEngine.
     * Renders real frequency spectrum bands with responsive attack and gravity decay physics.
     * Settles into subtle resting dots when paused (0% CPU when paused/hidden).
     */
    private class AudioVisualizerView @JvmOverloads constructor(
        c: Context,
        attrs: android.util.AttributeSet? = null,
        defStyleAttr: Int = 0,
        private val barCount: Int = 4
    ) : View(c, attrs, defStyleAttr), AudioVisualizerEngine.Listener {

        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private var isPlaying = false
        private var primaryColor: Int = Color.WHITE
        private var highlightColor: Int = Color.WHITE

        private val barWidth = Ui.dp(c, if (barCount >= 5) 3.2f else 3.0f).toFloat()
        private val barGap = Ui.dp(c, 2.2f).toFloat()
        private val minH = Ui.dp(c, 3.2f).toFloat()
        private val maxH = Ui.dp(c, if (barCount >= 5) 17f else 15f).toFloat()

        private val currentHeights = FloatArray(barCount) { minH }
        private val targetHeights = FloatArray(barCount) { minH }
        private var cachedShader: LinearGradient? = null

        init {
            setColor(Color.WHITE)
        }

        private fun updateShader() {
            cachedShader = LinearGradient(
                0f, 0f, 0f, maxH,
                highlightColor, primaryColor,
                Shader.TileMode.CLAMP
            )
            barPaint.shader = cachedShader
        }

        fun setColor(color: Int) {
            primaryColor = color
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            val hlR = (r + (255 - r) * 0.40f).toInt().coerceIn(0, 255)
            val hlG = (g + (255 - g) * 0.40f).toInt().coerceIn(0, 255)
            val hlB = (b + (255 - b) * 0.40f).toInt().coerceIn(0, 255)
            highlightColor = Color.rgb(hlR, hlG, hlB)
            updateShader()
            invalidate()
        }

        fun setPlaying(playing: Boolean) {
            if (isPlaying == playing) return
            isPlaying = playing
            if (!playing) {
                for (i in 0 until barCount) {
                    targetHeights[i] = minH
                }
            }
            invalidate()
        }

        override fun onAudioBands(bands: FloatArray) {
            if (!isPlaying || !isShown) return
            for (i in 0 until barCount) {
                val bandIdx = if (barCount == 4) {
                    when (i) {
                        0 -> 0 // Sub-bass
                        1 -> 1 // Low-mid
                        2 -> 2 // Mid/Vocals
                        else -> 4 // Treble
                    }
                } else {
                    i.coerceIn(0, bands.size - 1)
                }
                val rawNorm = bands.getOrElse(bandIdx) { 0.05f }
                targetHeights[i] = minH + (maxH - minH) * rawNorm
            }
            postInvalidateOnAnimation()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val totalW = (barWidth * barCount + barGap * (barCount - 1)).toInt()
            val totalH = maxH.toInt()
            setMeasuredDimension(totalW, totalH)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            AudioVisualizerEngine.addListener(this)
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            AudioVisualizerEngine.removeListener(this)
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == VISIBLE && isPlaying) {
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val midY = height.toFloat()
            val corner = barWidth / 2f
            var needsMoreAnimation = false

            barPaint.alpha = if (isPlaying) 255 else 115

            for (i in 0 until barCount) {
                val x = i * (barWidth + barGap)
                val targetH = if (isPlaying) targetHeights[i] else minH
                val currH = currentHeights[i]

                // Slow, graceful low-pass smoothing (0.14f) for calm and fluid motion
                val newH = currH + (targetH - currH) * 0.14f
                currentHeights[i] = newH

                if (Math.abs(targetH - newH) > 0.15f) {
                    needsMoreAnimation = true
                }

                val top = midY - newH
                canvas.drawRoundRect(x, top, x + barWidth, midY, corner, corner, barPaint)
            }

            if (needsMoreAnimation && isPlaying) {
                postInvalidateOnAnimation()
            }
        }
    }

    internal data class FlipClockPalette(
        val digitColor: Int,
        val ampmColor: Int,
        val cardTopColor: Int,
        val cardBottomColor: Int,
        val cardStrokeColor: Int,
        val splitLineColor: Int,
        val groupStrokeColor: Int,
    )

    internal class FlipClockView(
        c: Context,
        digitTypeface: android.graphics.Typeface,
        labelTypeface: android.graphics.Typeface,
    ) : View(c) {
        private val minCardW = Ui.dp(c, 126f).toFloat()
        private val minCardH = Ui.dp(c, 146f).toFloat()
        private val minGroupGap = Ui.dp(c, 40f).toFloat()
        private val minLabelGap = Ui.dp(c, 34f).toFloat()
        private val groupBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() }
        private val groupStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x14FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = Ui.dp(c, 1.5f).toFloat()
        }
        private val cardBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF11141A.toInt() }
        private val cardTop = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF181D24.toInt() }
        private val cardBottom = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF11141A.toInt() }
        private val cardStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x2CFFFFFF
            style = Paint.Style.STROKE
            strokeWidth = Ui.dp(c, 1.2f).toFloat()
        }
        private val splitLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x3CFFFFFF
            strokeWidth = Ui.dp(c, 2f).toFloat()
        }
        private val flapShade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x4A000000 }
        private val digitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFAFBFC.toInt()
            textAlign = Paint.Align.CENTER
            typeface = digitTypeface
            setShadowLayer(14f, 0f, 4f, 0xFF000000.toInt())
        }
        private val ampmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF9AA0AE.toInt()
            textAlign = Paint.Align.CENTER
            typeface = labelTypeface
            textSize = Ui.dp(c, 18f).toFloat()
        }
        private val currentDigits = charArrayOf('0', '0', '0', '0')
        private val oldDigits = charArrayOf('0', '0', '0', '0')
        private val nextDigits = charArrayOf('0', '0', '0', '0')
        private val progress = FloatArray(4)
        private val animators = arrayOfNulls<ValueAnimator>(4)
        private var lastRendered = ""
        private var ampm = ""
        private var showAmPm = true
        private var cardRadius = Ui.dp(c, 15f).toFloat()
        private var groupRadius = Ui.dp(c, 26f).toFloat()
        private var cardGap = Ui.dp(c, 14f).toFloat()
        private var groupGap = Ui.dp(c, 56f).toFloat()
        private var groupPadH = Ui.dp(c, 24f).toFloat()
        private var groupPadV = Ui.dp(c, 22f).toFloat()
        private var cardW = minCardW
        private var cardH = minCardH
        private var panelW = 0f
        private var panelH = 0f
        private var labelGap = minLabelGap

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        fun setPalette(palette: FlipClockPalette) {
            digitPaint.color = palette.digitColor
            ampmPaint.color = palette.ampmColor
            cardTop.color = palette.cardTopColor
            cardBottom.color = palette.cardBottomColor
            cardBg.color = palette.cardBottomColor
            cardStroke.color = palette.cardStrokeColor
            splitLine.color = palette.splitLineColor
            groupStroke.color = palette.groupStrokeColor
            invalidate()
        }

        fun setTime(hour24: Int, minute: Int, use24Hour: Boolean) {
            showAmPm = !use24Hour
            ampm = if (use24Hour) "" else if (hour24 < 12) "AM" else "PM"
            val hour = if (use24Hour) hour24 else ((hour24 + 11) % 12) + 1
            val digits = String.format(Locale.US, "%02d%02d", hour, minute)
            if (lastRendered.isEmpty()) {
                for (i in currentDigits.indices) {
                    currentDigits[i] = digits[i]
                    oldDigits[i] = digits[i]
                    nextDigits[i] = digits[i]
                    progress[i] = 1f
                }
                lastRendered = digits
                invalidate()
                return
            }
            if (digits == lastRendered) return
            for (i in currentDigits.indices) {
                val next = digits[i]
                if (currentDigits[i] != next) {
                    animators[i]?.cancel()
                    oldDigits[i] = currentDigits[i]
                    nextDigits[i] = next
                    progress[i] = 0f
                    animators[i] = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = 380L  // smooth flip animation
                        interpolator = LinearInterpolator()
                        addUpdateListener {
                            progress[i] = it.animatedValue as Float
                            invalidate()
                        }
                        start()
                    }
                } else {
                    oldDigits[i] = currentDigits[i]
                    nextDigits[i] = currentDigits[i]
                    progress[i] = 1f
                }
            }
            lastRendered = digits
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            for (i in animators.indices) {
                animators[i]?.cancel()
                animators[i] = null
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val widthSize = MeasureSpec.getSize(widthMeasureSpec)
            val heightMode = MeasureSpec.getMode(heightMeasureSpec)
            val heightSize = MeasureSpec.getSize(heightMeasureSpec)

            val availW = when (widthMode) {
                MeasureSpec.UNSPECIFIED -> (minCardW * 4f + minGroupGap + Ui.dp(context, 96f)).toInt()
                else -> widthSize
            }.toFloat()
            val availH = when (heightMode) {
                MeasureSpec.UNSPECIFIED -> (availW * 0.46f).toInt()
                else -> heightSize
            }.toFloat()

            updateGeometry(availW, availH)
            val wantedH = (panelH + if (showAmPm) labelGap + ampmPaint.textSize else 0f).toInt()
            val finalH = when (heightMode) {
                MeasureSpec.EXACTLY -> heightSize
                MeasureSpec.AT_MOST -> minOf(wantedH, heightSize)
                else -> wantedH
            }
            setMeasuredDimension(availW.toInt(), finalH)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            updateGeometry(width.toFloat(), height.toFloat())
            val contentW = panelW * 2f + groupGap
            val contentH = panelH + if (showAmPm && ampm.isNotEmpty()) labelGap + ampmPaint.textSize else 0f
            val left = (width - contentW) / 2f
            val top = (height - contentH) / 2f
            val hourGroup = RectF(left, top, left + panelW, top + panelH)
            val minuteGroup = RectF(
                hourGroup.right + groupGap,
                top,
                hourGroup.right + groupGap + panelW,
                top + panelH,
            )
            drawGroup(canvas, hourGroup, 0)
            drawGroup(canvas, minuteGroup, 2)
            if (showAmPm && ampm.isNotEmpty()) {
                val baseY = hourGroup.bottom + labelGap
                canvas.drawText(ampm, minuteGroup.centerX(), baseY, ampmPaint)
            }
        }

        private fun updateGeometry(availW: Float, availH: Float) {
            val contentW = (availW - paddingLeft - paddingRight).coerceAtLeast(minCardW * 4f)
            val contentH = (availH - paddingTop - paddingBottom).coerceAtLeast(minCardH + minLabelGap)
            val usableW = contentW * 0.92f
            val usableH = if (showAmPm) contentH * 0.78f else contentH * 0.86f
            val widthScale = usableW / (minCardW * 4f + minGroupGap + Ui.dp(context, 96f))
            val heightScale = usableH / (minCardH + Ui.dp(context, 44f))
            val scale = max(1f, min(widthScale, heightScale))

            cardW = minCardW * scale
            cardH = minCardH * scale
            cardGap = Ui.dp(context, 14f) * scale
            groupGap = max(minGroupGap, Ui.dp(context, 56f) * scale)
            groupPadH = Ui.dp(context, 24f) * scale
            groupPadV = Ui.dp(context, 22f) * scale
            cardRadius = Ui.dp(context, 15f) * scale
            groupRadius = Ui.dp(context, 26f) * scale
            labelGap = max(minLabelGap, Ui.dp(context, 24f) * scale)
            panelW = groupPadH * 2f + cardW * 2f + cardGap
            panelH = groupPadV * 2f + cardH
            digitPaint.textSize = cardH * 0.7f
            ampmPaint.textSize = max(Ui.dp(context, 18f).toFloat(), Ui.dp(context, 18f) * scale * 0.9f)
        }

        private fun drawGroup(canvas: Canvas, group: RectF, startIdx: Int) {
            canvas.drawRoundRect(group, groupRadius, groupRadius, groupBg)
            canvas.drawRoundRect(group, groupRadius, groupRadius, groupStroke)
            val cardTopY = group.top + groupPadV
            val first = RectF(
                group.left + groupPadH,
                cardTopY,
                group.left + groupPadH + cardW,
                cardTopY + cardH,
            )
            val second = RectF(
                first.right + cardGap,
                cardTopY,
                first.right + cardGap + cardW,
                cardTopY + cardH,
            )
            drawCard(canvas, first, startIdx)
            drawCard(canvas, second, startIdx + 1)
        }

        private fun drawCard(canvas: Canvas, rect: RectF, idx: Int) {
            val mid = rect.centerY()
            canvas.drawRoundRect(rect, cardRadius, cardRadius, cardBg)
            val topRect = RectF(rect.left, rect.top, rect.right, mid)
            val bottomRect = RectF(rect.left, mid, rect.right, rect.bottom)
            canvas.drawRoundRect(topRect, cardRadius, cardRadius, cardTop)
            canvas.drawRoundRect(bottomRect, cardRadius, cardRadius, cardBottom)
            canvas.drawRoundRect(rect, cardRadius, cardRadius, cardStroke)
            canvas.drawLine(rect.left, mid, rect.right, mid, splitLine)

            val p = progress[idx]
            if (p >= 1f) {
                currentDigits[idx] = nextDigits[idx]
                drawDigitHalf(canvas, rect, currentDigits[idx], true)
                drawDigitHalf(canvas, rect, currentDigits[idx], false)
                return
            }

            val oldChar = oldDigits[idx]
            val newChar = nextDigits[idx]
            if (p < 0.5f) {
                drawDigitHalf(canvas, rect, oldChar, true)
                drawDigitHalf(canvas, rect, oldChar, false)
                val flap = 1f - (p / 0.5f)
                drawAnimatedHalf(canvas, rect, oldChar, true, flap)
            } else {
                drawDigitHalf(canvas, rect, newChar, true)
                drawDigitHalf(canvas, rect, oldChar, false)
                val flap = (p - 0.5f) / 0.5f
                drawAnimatedHalf(canvas, rect, newChar, false, flap)
            }
        }

        private fun drawAnimatedHalf(canvas: Canvas, rect: RectF, ch: Char, topHalf: Boolean, scaleY: Float) {
            val mid = rect.centerY()
            val half = if (topHalf) RectF(rect.left, rect.top, rect.right, mid) else RectF(rect.left, mid, rect.right, rect.bottom)
            canvas.save()
            canvas.clipRect(half)
            canvas.scale(1f, scaleY.coerceAtLeast(0.02f), rect.centerX(), mid)
            drawDigitHalf(canvas, rect, ch, topHalf)
            canvas.drawRect(half, flapShade)
            canvas.restore()
        }

        private fun drawDigitHalf(canvas: Canvas, rect: RectF, ch: Char, topHalf: Boolean) {
            val mid = rect.centerY()
            canvas.save()
            if (topHalf) {
                canvas.clipRect(rect.left, rect.top, rect.right, mid)
            } else {
                canvas.clipRect(rect.left, mid, rect.right, rect.bottom)
            }
            val fm = digitPaint.fontMetrics
            val baseline = rect.centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(ch.toString(), rect.centerX(), baseline, digitPaint)
            canvas.restore()
        }
    }

    private fun assetItems(): MutableList<Slide> {
        val names = ArrayList<String>()
        try {
            val am = context.assets
            val list = am.list(SLIDES_DIR)
            if (list != null) {
                for (n in list) {
                    val lower = n.lowercase()
                    if (lower.endsWith(".png") || lower.endsWith(".jpg") ||
                        lower.endsWith(".jpeg") || lower.endsWith(".webp")
                    ) {
                        names.add("$SLIDES_DIR/$n")
                    }
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to list slides", e)
        }
        Collections.sort(names)
        val found = ArrayList<Slide>()
        for (n in names) {
            found.add(Slide(n, null))
        }
        return found
    }

    companion object {
        private const val DECK_SHUFFLE = "shuffle"
        private const val DECK_FRESH_MIX = "fresh_mix"
        private const val DECK_SEQUENTIAL = "sequential"
        private const val DECK_DATE_DESC = "date_desc"
        private const val DECK_ADDED_DESC = "added_desc"

        data class SlideshowSnapshot(
            val index: Int = 0,
            val total: Int = 0,
            val date: String = "",
            val bucket: String = "",
            val paused: Boolean = false,
        )

        @Volatile
        var liveSnapshot: SlideshowSnapshot = SlideshowSnapshot()
            private set

        internal const val SONOS_MINI_PILL_GRACE_MS = 60_000L

        @JvmStatic
        fun computeMediaPillIdleTimeoutMs(
            state: MediaMonitor.State?,
            configuredIdleTimeoutMs: Long,
        ): Long {
            if (configuredIdleTimeoutMs <= 0L) return 0L
            if (state != null && MediaMonitor.classifySource(state.source, state.packageName) == MediaMonitor.PlaybackOrigin.SONOS) {
                return maxOf(configuredIdleTimeoutMs, SONOS_MINI_PILL_GRACE_MS)
            }
            return configuredIdleTimeoutMs
        }

        @JvmStatic
        fun shouldShowMediaPill(
            state: MediaMonitor.State?,
            lastLaunchedMusicId: String?,
            maHostOrUrl: String? = null,
            transportState: String? = null,
        ): Boolean {
            if (state == null) return false
            val isBufferingOrTransitioning = transportState.equals("BUFFERING", ignoreCase = true) ||
                transportState.equals("TRANSITIONING", ignoreCase = true)
            if ((state.isPlaying || isBufferingOrTransitioning) &&
                isMusicAssistantPlayback(state, lastLaunchedMusicId, maHostOrUrl)
            ) {
                return true
            }
            return state.title.isNotEmpty() || state.isPlaying
        }

        @JvmStatic
        fun isMaLauncherId(id: String?): Boolean = id == "ma" || id == "music_assistant"

        @JvmStatic
        fun shouldClearLastLaunchedMusicId(
            state: MediaMonitor.State?,
            maHostOrUrl: String? = null,
        ): Boolean {
            if (state == null) return false
            val origin = MediaMonitor.classifySource(state.source, state.packageName)
            if (origin == MediaMonitor.PlaybackOrigin.SENDSPIN) return false
            val srcLower = state.source.lowercase(Locale.US)
            val titleLower = state.title.lowercase(Locale.US)
            val albumLower = state.album.lowercase(Locale.US)
            val hasMaSig = srcLower.contains("music assistant") || srcLower.contains(":8095") ||
                srcLower.contains("/flow/") || albumLower.contains(":8095") || titleLower.contains(":8095") ||
                (!maHostOrUrl.isNullOrBlank() && run {
                    val h = maHostOrUrl.substringAfter("://").substringBefore("/").substringBefore(":").lowercase(Locale.US)
                    h.isNotBlank() && (srcLower.contains(h) || albumLower.contains(h))
                })
            if (hasMaSig) return false
            return origin == MediaMonitor.PlaybackOrigin.AIRPLAY ||
                origin == MediaMonitor.PlaybackOrigin.SPOTIFY ||
                origin == MediaMonitor.PlaybackOrigin.SONOS
        }

        @JvmStatic
        fun isMusicAssistantPlayback(
            state: MediaMonitor.State?,
            lastLaunchedMusicId: String?,
            maHostOrUrl: String? = null,
        ): Boolean {
            if (state == null) return isMaLauncherId(lastLaunchedMusicId)
            val origin = MediaMonitor.classifySource(state.source, state.packageName)
            if (origin == MediaMonitor.PlaybackOrigin.SENDSPIN) return true
            val srcLower = state.source.lowercase(Locale.US)
            val titleLower = state.title.lowercase(Locale.US)
            val albumLower = state.album.lowercase(Locale.US)
            if (srcLower.contains("music assistant") || srcLower.contains(":8095") || srcLower.contains("/flow/") ||
                albumLower.contains(":8095") || titleLower.contains(":8095")
            ) {
                return true
            }
            if (!maHostOrUrl.isNullOrBlank()) {
                val host = maHostOrUrl.substringAfter("://").substringBefore("/").substringBefore(":").lowercase(Locale.US)
                if (host.isNotBlank() && (srcLower.contains(host) || albumLower.contains(host))) return true
            }
            if (origin == MediaMonitor.PlaybackOrigin.SPOTIFY) return false
            return isMaLauncherId(lastLaunchedMusicId)
        }

        private const val TAG = "PortalFrame"
        private const val SLIDES_DIR = "slides"
        const val PAUSE_AUTO_RESUME_TIMEOUT_MS = 300_000L // 5 minutes safeguard
        const val MEDIA_IDLE_DISMISS_TIMEOUT_MS = 300_000L // 5 minutes media idle dismiss
        const val SONOS_HUB_IDLE_DISMISS_MS = 35_000L

        /**
         * Returns the idle return-to-slideshow timeout (ms) when a full/pop-up media stage
         * is open while nothing is playing (`isPlaying == false`), or -1L if disabled.
         * When opened as an empty Sonos Hub (nothing playing at all), always returns within 35-60s.
         */
        internal fun computeFullStageIdleTimeoutMs(prefTimeoutMs: Long, isSonosHub: Boolean): Long {
            if (isSonosHub) {
                return if (prefTimeoutMs > 0L) prefTimeoutMs.coerceIn(30_000L, 60_000L) else SONOS_HUB_IDLE_DISMISS_MS
            }
            if (prefTimeoutMs <= 0L) return -1L
            return prefTimeoutMs.coerceAtLeast(30_000L)
        }

        /**
         * Produces a canonical, optionally daily-seeded deterministic slide order so every Portal
         * sharing the same albums shows the exact same photo list order with zero network traffic.
         */
        internal fun computeSyncedPermutation(
            source: List<Slide>,
            shuffle: Boolean,
            epochDay: Long,
        ): List<Slide> {
            val canonical = source.sortedBy { it.id }
            if (!shuffle || canonical.size <= 1) return canonical
            val rng = java.util.Random((epochDay + 1L) * 0x9E3779B97F4A7C15UL.toLong())
            val mutable = canonical.toMutableList()
            java.util.Collections.shuffle(mutable, rng)
            return mutable
        }

        /** Computes the wall-clock synchronized slide index shared by all Portals at [nowMs]. */
        internal fun computeSyncedSlideSlotIndex(nowMs: Long, intervalMs: Long, itemCount: Int): Int {
            if (itemCount <= 0) return 0
            val safeInterval = intervalMs.coerceAtLeast(1_000L)
            val slot = (nowMs.coerceAtLeast(0L) / safeInterval)
            return (slot % itemCount.toLong()).toInt()
        }

        /** Returns ms remaining until the next global wall-clock transition boundary. */
        internal fun computeSyncedNextDelayMs(nowMs: Long, intervalMs: Long): Long {
            val safeInterval = intervalMs.coerceAtLeast(1_000L)
            val rem = safeInterval - (nowMs.coerceAtLeast(0L) % safeInterval)
            return rem.coerceAtLeast(250L)
        }

        /**
         * Pure timer-gating decision for slideshow auto-advance.
         * Never advances when paused, in clock-only/night mode, under a full-screen overlay,
         * or when fewer than 2 items are available.
         */
        internal fun shouldScheduleAutoAdvance(
            paused: Boolean,
            overlayPaused: Boolean,
            clockOnlyActive: Boolean,
            nightClockActive: Boolean,
            itemCount: Int,
        ): Boolean {
            if (paused || overlayPaused || clockOnlyActive || nightClockActive) return false
            return itemCount > 1
        }

        data class MusicSourceOption(
            val id: String,
            val title: String,
            val subtitle: String,
            val accentColor: Int,
            val iconRes: Int,
        )

        data class ExternalPlayerTarget(
            val id: String,
            val label: String,
        )

        private const val LAUNCHER_CONTEXT_TTL_MS = 4L * 60L * 60L * 1000L // 4 hours

        /**
         * Resolves the external-player shortcut button label + target dynamically based on both
         * playback origin/subLabel AND which music launcher (e.g. Music Assistant casting to Sonos)
         * the user started playback from.
         */
        internal fun resolveExternalPlayerTarget(
            origin: MediaMonitor.PlaybackOrigin,
            subLabel: String,
            lastLaunchedMusicId: String,
            sonosAppInstalled: Boolean,
            spotifyInstalled: Boolean,
        ): ExternalPlayerTarget? {
            if (origin == MediaMonitor.PlaybackOrigin.AIRPLAY || subLabel.contains("AirPlay", ignoreCase = true)) {
                return null
            }
            return when (origin) {
                MediaMonitor.PlaybackOrigin.SENDSPIN -> ExternalPlayerTarget("ma", "Music Assistant")
                MediaMonitor.PlaybackOrigin.SPOTIFY -> ExternalPlayerTarget("spotify", "Open Spotify")
                MediaMonitor.PlaybackOrigin.SONOS -> when {
                    isMaLauncherId(lastLaunchedMusicId) -> ExternalPlayerTarget("ma", "Music Assistant")
                    (lastLaunchedMusicId == "spotify" || subLabel.contains("Spotify", ignoreCase = true)) && spotifyInstalled ->
                        ExternalPlayerTarget("spotify", "Open Spotify")
                    else -> ExternalPlayerTarget("sonos", if (sonosAppInstalled) "Sonos App" else "Sonos Web")
                }
                MediaMonitor.PlaybackOrigin.AIRPLAY -> null
                MediaMonitor.PlaybackOrigin.OTHER -> ExternalPlayerTarget("spotify", "Open Spotify")
            }
        }

        /**
         * Dynamically builds the Music Picker options based on what is actually discovered
         * on the home network (Sonos speakers, Music Assistant server) and installed APKs (Spotify).
         */
        internal fun resolveAvailableMusicSources(
            sonosEnabled: Boolean,
            sonosSpeakerCount: Int,
            sonosGroupLabel: String,
            maEnabled: Boolean,
            sendspinConnected: Boolean,
            sendspinServerName: String,
            hasMaEndpoint: Boolean,
            spotifyEnabled: Boolean,
            spotifyInstalled: Boolean,
        ): List<MusicSourceOption> {
            val out = ArrayList<MusicSourceOption>(3)
            if (sonosEnabled && sonosSpeakerCount > 0) {
                val roomText = sonosGroupLabel.takeIf { it.isNotEmpty() && !it.equals("Sonos", ignoreCase = true) }
                    ?: "$sonosSpeakerCount speaker${if (sonosSpeakerCount == 1) "" else "s"} on Wi-Fi"
                out.add(
                    MusicSourceOption(
                        id = "sonos",
                        title = "Sonos",
                        subtitle = "$roomText · Favorites & Queue",
                        accentColor = 0xFFE87722.toInt(),
                        iconRes = R.drawable.ic_sonos,
                    )
                )
            }
            if (maEnabled && (sendspinConnected || hasMaEndpoint)) {
                val maSub = when {
                    sendspinConnected && sendspinServerName.isNotEmpty() -> "Connected · $sendspinServerName"
                    sendspinConnected -> "Sendspin connected on LAN"
                    else -> "Server ready on home network"
                }
                out.add(
                    MusicSourceOption(
                        id = "ma",
                        title = "Music Assistant",
                        subtitle = maSub,
                        accentColor = 0xFFFF6B35.toInt(),
                        iconRes = R.drawable.ic_music,
                    )
                )
            }
            if (spotifyEnabled && spotifyInstalled) {
                out.add(
                    MusicSourceOption(
                        id = "spotify",
                        title = "Spotify",
                        subtitle = "Installed on Portal · Tap to launch",
                        accentColor = 0xFF1DB954.toInt(),
                        iconRes = R.drawable.ic_spotify,
                    )
                )
            }
            return out
        }

        @JvmStatic
        fun synthesizeAndPlayChime() {
            kotlin.concurrent.thread(name = "ChimePlayer") {
                val sampleRate = 44100
                val duration = 1.5
                val numSamples = (duration * sampleRate).toInt()
                val buffer = ShortArray(numSamples)

                for (i in 0 until numSamples) {
                    val t = i.toDouble() / sampleRate
                    val attack = (1.0 - Math.exp(-t / 0.01)).coerceIn(0.0, 1.0)
                    val decay = Math.exp(-3.0 * t)
                    val value = (0.6 * Math.sin(2.0 * Math.PI * 880.0 * t) +
                                 0.25 * Math.sin(2.0 * Math.PI * 1320.0 * t) +
                                 0.15 * Math.sin(2.0 * Math.PI * 1760.0 * t)) * decay * attack
                    buffer[i] = (value.coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort()
                }

                try {
                    val audioTrack = AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                        .setAudioFormat(AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                        .setBufferSizeInBytes(numSamples * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()

                    audioTrack.write(buffer, 0, numSamples)
                    audioTrack.play()

                    Thread.sleep((duration * 1000).toLong() + 300)
                    try {
                        audioTrack.stop()
                        audioTrack.release()
                    } catch (_: Exception) {}
                } catch (e: Exception) {
                    Log.e("SlideshowController", "Failed to play synthesized chime", e)
                }
            }
        }

        /**
         * Filter a list of slides according to the active showcase mode:
         * - "all": return all slides.
         * - "recent_trip": detect the most recent cluster of photos (e.g. photos taken within a
         *   contiguous travel window around the newest capture date).
         * - "last_7_days": photos captured within the last 7 days.
         * - "last_30_days": photos captured within the last 30 days.
         * - "location": photos whose location or caption matches [locationQuery].
         */
        @JvmStatic
        fun filterForShowcase(
            allSlides: List<Slide>,
            mode: String,
            locationQuery: String = "",
        ): List<Slide> {
            if (allSlides.isEmpty()) return allSlides

            // 1. Check for explicit or detected Date Range (e.g. 2024-09, September 2024, 2024-06-14, 07-04)
            val dateRange = DateRangeParser.parse(locationQuery) ?: DateRangeParser.parse(mode)
            if (dateRange != null) {
                val matching = if (dateRange.isRecurring) {
                    val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
                    allSlides.filter { slide ->
                        if (slide.timeMs == Slide.NO_DATE) return@filter false
                        cal.timeInMillis = slide.timeMs
                        cal.get(Calendar.MONTH) + 1 == dateRange.recurringMonth &&
                            cal.get(Calendar.DAY_OF_MONTH) == dateRange.recurringDay
                    }
                } else {
                    allSlides.filter { it.timeMs != Slide.NO_DATE && it.timeMs in dateRange.startMs..dateRange.endMs }
                }
                return if (matching.isNotEmpty()) sortByCaptureDescending(matching) else emptyList()
            }

            // 2. If location mode or locationQuery is provided, prioritize matching vacation photos!
            if (mode == "location" || locationQuery.isNotBlank()) {
                val locClue = LocationExtractor.extractLocation(locationQuery)
                val isRemote = { s: Slide -> s.id.startsWith("http://", true) || s.id.startsWith("https://", true) }
                val matching = if (locClue != null) {
                    allSlides.filter { LocationExtractor.matches(it, locClue) }
                } else {
                    val q = locationQuery.trim().lowercase(Locale.US)
                    allSlides.filter { slide ->
                        (slide.location?.contains(q, ignoreCase = true) == true) ||
                        (slide.caption?.contains(q, ignoreCase = true) == true) ||
                        (!isRemote(slide) && slide.id.contains(q, ignoreCase = true))
                    }
                }
                if (matching.isNotEmpty()) {
                    // Expand confirmed location photos to include all photos from that trip window,
                    // and return ONLY those trip photos (never leak photos from other locations).
                    val expanded = expandMatchingToTripDates(allSlides, matching)
                    return sortByCaptureDescending(expanded)
                }
                // If mode is explicitly "location", do NOT leak photos from other locations!
                // Return empty list so caller knows no photos matched this location.
                if (mode == "location") {
                    return emptyList()
                }
                // If no photos matched the location query, default to capture date descending as fallback
                return sortByCaptureDescending(allSlides)
            }

            return when (mode) {
                "fresh_mix" -> buildFreshMixPool(allSlides)
                "date_descending" -> sortByCaptureDescending(allSlides)
                "recently_added" -> sortByAddedDescending(allSlides).take(30)
                "recent_trip" -> extractRecentTrip(allSlides)
                "last_7_days" -> {
                    val cutoff = System.currentTimeMillis() - 7L * 86400000L
                    val filtered = allSlides.filter { it.timeMs != Slide.NO_DATE && it.timeMs >= cutoff }
                    if (filtered.isNotEmpty()) sortByCaptureDescending(filtered) else sortByCaptureDescending(allSlides)
                }
                "last_30_days" -> {
                    val cutoff = System.currentTimeMillis() - 30L * 86400000L
                    val filtered = allSlides.filter { it.timeMs != Slide.NO_DATE && it.timeMs >= cutoff }
                    if (filtered.isNotEmpty()) sortByCaptureDescending(filtered) else sortByCaptureDescending(allSlides)
                }
                "all" -> allSlides
                else -> allSlides
            }
        }

        @JvmStatic
        fun sortByCaptureDescending(slides: List<Slide>): List<Slide> {
            val dated = slides.filter { it.timeMs != Slide.NO_DATE }.sortedByDescending { it.timeMs }
            val undated = slides.filter { it.timeMs == Slide.NO_DATE }
            return dated + undated
        }

        @JvmStatic
        fun sortByAddedDescending(slides: List<Slide>): List<Slide> {
            val effectiveAdded = { s: Slide -> if (s.addedMs != Slide.NO_DATE) s.addedMs else s.timeMs }
            val dated = slides.filter { effectiveAdded(it) != Slide.NO_DATE }.sortedByDescending { effectiveAdded(it) }
            val undated = slides.filter { effectiveAdded(it) == Slide.NO_DATE }
            return dated + undated
        }

        /**
         * Build a weighted "fresh_mix" composite pool:
         * - 50% Deep Archive: deck-shuffled photos from the full enabled album set
         * - 35% Recent Cluster: photos from the last 60 days (fallback: extractRecentTrip)
         * - 15% "On This Day" / Seasonal: photos matching currentMonth or +/- 14 days of dayOfYear across prior years
         */
        @JvmStatic
        @JvmOverloads
        fun buildFreshMixPool(
            allSlides: List<Slide>,
            nowMs: Long = System.currentTimeMillis(),
            random: java.util.Random = java.util.Random(),
        ): List<Slide> {
            if (allSlides.size <= 1) return allSlides

            val deepArchive = allSlides.toMutableList().also {
                ShuffleDeckStore.fisherYatesShuffle(it, random)
            }
            val recentCutoff = nowMs - 60L * 86400000L
            val recentRaw = allSlides.filter { it.timeMs != Slide.NO_DATE && it.timeMs >= recentCutoff }
            val recentCluster = (if (recentRaw.isNotEmpty()) recentRaw else extractRecentTrip(allSlides))
                .toMutableList()
                .also { ShuffleDeckStore.fisherYatesShuffle(it, random) }

            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            cal.timeInMillis = nowMs
            val currentYear = cal.get(Calendar.YEAR)
            val currentMonth = cal.get(Calendar.MONTH)
            val currentDayOfYear = cal.get(Calendar.DAY_OF_YEAR)

            val seasonal = allSlides.filter { slide ->
                if (slide.timeMs == Slide.NO_DATE) return@filter false
                cal.timeInMillis = slide.timeMs
                val y = cal.get(Calendar.YEAR)
                if (y >= currentYear) return@filter false
                val m = cal.get(Calendar.MONTH)
                val doy = cal.get(Calendar.DAY_OF_YEAR)
                val diff = kotlin.math.abs(doy - currentDayOfYear)
                m == currentMonth || diff <= 14 || diff >= 351
            }.toMutableList().also {
                ShuffleDeckStore.fisherYatesShuffle(it, random)
            }

            // 20-slot weighted pattern: 10 Deep (50%), 7 Recent (35%), 3 Seasonal (15%)
            // 0=Deep, 1=Recent, 2=Deep, 3=Recent, 4=Seasonal, ...
            val pattern = intArrayOf(
                0, 1, 0, 1, 2,
                0, 1, 0, 1, 0,
                1, 0, 2, 0, 1,
                0, 1, 0, 2, 0
            )
            val seenIds = HashSet<String>(allSlides.size)
            val result = ArrayList<Slide>(allSlides.size)
            var deepIdx = 0
            var recentIdx = 0
            var seasonalIdx = 0

            fun nextUnused(pool: List<Slide>, startIdx: Int): Pair<Slide?, Int> {
                var idx = startIdx
                while (idx < pool.size) {
                    val candidate = pool[idx++]
                    if (seenIds.add(candidate.id)) return candidate to idx
                }
                return null to idx
            }

            var step = 0
            val maxSteps = allSlides.size * 3
            while (result.size < allSlides.size && step < maxSteps) {
                val bucket = pattern[step % pattern.size]
                step++
                val picked: Slide? = when (bucket) {
                    1 -> {
                        val (s, nextI) = nextUnused(recentCluster, recentIdx)
                        recentIdx = nextI
                        s
                    }
                    2 -> {
                        val (s, nextI) = nextUnused(seasonal, seasonalIdx)
                        seasonalIdx = nextI
                        s
                    }
                    else -> {
                        val (s, nextI) = nextUnused(deepArchive, deepIdx)
                        deepIdx = nextI
                        s
                    }
                }
                if (picked != null) {
                    result.add(picked)
                } else {
                    val (fallback, nextI) = nextUnused(deepArchive, deepIdx)
                    deepIdx = nextI
                    if (fallback != null) result.add(fallback)
                }
            }
            if (result.size < allSlides.size) {
                for (s in deepArchive) {
                    if (seenIds.add(s.id)) result.add(s)
                }
            }
            return result
        }

        /**
         * Automatically groups and extracts the most recent "trip / visit":
         * 1. Sorts dated photos in reverse-chronological order.
         * 2. Finds the newest photo's date.
         * 3. Gathers all photos taken during that visit (continuing backwards in time
         *    as long as the gap between consecutive photo days is <= 3 days, up to a 14-day trip span).
         * 4. If photos have no EXIF dates, returns the newest 30 photos.
         */
        @JvmStatic
        fun extractRecentTrip(allSlides: List<Slide>): List<Slide> {
            val dated = allSlides.filter { it.timeMs != Slide.NO_DATE }.sortedByDescending { it.timeMs }
            if (dated.isEmpty()) {
                return allSlides.take(30)
            }
            val newestTime = dated.first().timeMs
            val maxTripSpanMs = 14L * 86400000L
            val maxGapMs = 3L * 86400000L

            val tripPhotos = ArrayList<Slide>()
            var previousTime = newestTime

            for (s in dated) {
                val gap = previousTime - s.timeMs
                val totalSpan = newestTime - s.timeMs
                if (gap > maxGapMs || totalSpan > maxTripSpanMs) {
                    break
                }
                tripPhotos.add(s)
                previousTime = s.timeMs
            }

            return if (tripPhotos.size >= 3) tripPhotos else dated.take(25)
        }

        /**
         * Expands confirmed matching location slides to include all photos taken during the same
         * trip/vacation window (photos captured within +/- 24 hours of matching photos, or
         * within contiguous travel clusters where consecutive photos are within <= 3 days of each other).
         * This ensures photos without EXIF GPS data taken on the same trip are smoothly included,
         * while keeping photos from other destinations completely excluded.
         */
        @JvmStatic
        fun expandMatchingToTripDates(allSlides: List<Slide>, matching: List<Slide>): List<Slide> {
            if (matching.isEmpty()) return emptyList()
            val datedMatching = matching.filter { it.timeMs != Slide.NO_DATE }.sortedBy { it.timeMs }
            if (datedMatching.isEmpty()) return matching

            // Build trip time intervals from the matching photos.
            // Consecutive matching photos within 3 days of each other belong to the same trip window.
            val intervals = ArrayList<Pair<Long, Long>>()
            val maxGapMs = 3L * 86400000L // 3 days
            val bufferMs = 24L * 3600000L // 24 hours buffer on each side

            var clusterStart = datedMatching.first().timeMs
            var clusterEnd = clusterStart

            for (i in 1 until datedMatching.size) {
                val t = datedMatching[i].timeMs
                if (t - clusterEnd <= maxGapMs) {
                    clusterEnd = t
                } else {
                    intervals.add(Pair(clusterStart - bufferMs, clusterEnd + bufferMs))
                    clusterStart = t
                    clusterEnd = t
                }
            }
            intervals.add(Pair(clusterStart - bufferMs, clusterEnd + bufferMs))

            val matchingSet = matching.toSet()
            val result = ArrayList<Slide>(matching)

            for (slide in allSlides) {
                if (slide in matchingSet) continue
                if (slide.timeMs != Slide.NO_DATE) {
                    val inTrip = intervals.any { (start, end) -> slide.timeMs in start..end }
                    if (inTrip) {
                        result.add(slide)
                    }
                }
            }
            return result
        }
        // Cap the Ken Burns animation length so long "time per photo" values (up to a day) don't
        // run a multi-hour ValueAnimator; past this the motion holds at its end frame.
        private const val KEN_BURNS_MAX_MS = 30_000L
        private const val CLOCK_SCALE_MIN = 0.5f // pinch-to-resize bounds for the clock widget
        private const val CLOCK_SCALE_MAX = 3.0f
        private const val SWIPE_FADE_MS = 300L // manual swipe fade
        private const val SWIPE_MIN_DISTANCE = 60f
        private const val TAP_SLOP = 30f
        private const val TAP_TIMEOUT_MS = 350L
        private const val LONG_PRESS_MS = 700L // hold to open Photos setup
        private const val VOLUME_DRAWER_TIMEOUT_MS = 4000L // auto-collapse slim volume pill after inactivity
        private const val WEATHER_INTERVAL_MS = 30 * 60 * 1000L // refresh weather
        const val TRANSITION_CROSSFADE = "crossfade"
        const val TRANSITION_SLIDE = "slide"
        const val TRANSITION_INSTANT = "instant"
        const val TRANSITION_PUSH = "push"


        /**
         * Warm-overlay strength by time of day (Ambient-EQ-lite): none in daylight,
         * easing in 20:00→23:00, full overnight, easing out 06:00→08:00.
         */
        private fun warmthForHour(h: Float): Float {
            val max = 0.14f
            if (h >= 8f && h < 20f) {
                return 0f
            }
            if (h >= 20f && h < 23f) {
                return max * (h - 20f) / 3f
            }
            if (h >= 23f || h < 6f) {
                return max
            }
            return max * (8f - h) / 2f // 06:00–08:00
        }
    }
}

/**
 * Native vector battery pill drawable matching Meta Portal Go layout:
 * Rounded outline + terminal cap + proportional dynamic colored fill.
 */
class BatteryPillDrawable(private val level: Int, private val isCharging: Boolean) : Drawable() {
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.WHITE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = when {
            isCharging -> Color.rgb(52, 199, 89)
            level > 20 -> Color.rgb(52, 199, 89)
            level > 10 -> Color.rgb(255, 204, 0)
            else -> Color.rgb(255, 59, 48)
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        val capW = 2.5f
        val capH = h * 0.45f
        val bodyW = w - capW - 1.5f
        val radius = 3.5f

        // Body outline
        val bodyRect = RectF(b.left.toFloat(), b.top.toFloat(), b.left + bodyW, b.top + h)
        canvas.drawRoundRect(bodyRect, radius, radius, strokePaint)

        // Terminal cap on right
        val capTop = b.top + (h - capH) / 2f
        val capRect = RectF(b.left + bodyW + 0.5f, capTop, b.left + w, capTop + capH)
        canvas.drawRoundRect(capRect, 1.5f, 1.5f, fillPaint)

        // Inner battery level fill
        val pad = 3f
        val fillMaxW = bodyW - pad * 2
        val pct = (level.coerceIn(0, 100) / 100f)
        val fillW = (fillMaxW * pct).coerceAtLeast(1f)
        val fillRect = RectF(b.left + pad, b.top + pad, b.left + pad + fillW, b.top + h - pad)
        canvas.drawRoundRect(fillRect, 2f, 2f, fillPaint)

        // Native vector lightning bolt charging indicator centered inside the battery pill
        if (isCharging) {
            val cx = b.left + bodyW * 0.48f
            val cy = b.top + h * 0.50f
            val bw = h * 0.40f
            val bh = h * 0.72f

            val boltPath = Path().apply {
                moveTo(cx + bw * 0.15f, cy - bh * 0.50f)
                lineTo(cx - bw * 0.45f, cy + bh * 0.05f)
                lineTo(cx - bw * 0.05f, cy + bh * 0.05f)
                lineTo(cx - bw * 0.25f, cy + bh * 0.50f)
                lineTo(cx + bw * 0.45f, cy - bh * 0.05f)
                lineTo(cx + bw * 0.05f, cy - bh * 0.05f)
                close()
            }

            val boltShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.6f
                color = Color.argb(190, 0, 0, 0)
            }
            canvas.drawPath(boltPath, boltShadowPaint)

            val boltFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.WHITE
            }
            canvas.drawPath(boltPath, boltFillPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
        fillPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        strokePaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
