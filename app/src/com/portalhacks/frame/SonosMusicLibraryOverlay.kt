package com.portalhacks.frame

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.atan2
import kotlin.math.hypot
import kotlinx.coroutines.delay

enum class MusicLibrarySource(val label: String) {
    SONOS("Sonos"),
    MUSIC_ASSISTANT("Music Assistant"),
}

enum class SonosLibrarySection(
    val label: String,
    val objectId: String,
) {
    FAVORITES("Favorites", "FV:2"),
    NAS_FOLDERS("NAS Folders", "S:"),
    ALBUMS("Albums", "A:ALBUM"),
    ARTISTS("Artists", "A:ARTIST"),
    PLAYLISTS("Playlists", "SQ:"),
    QUEUE("Queue", "Q:0"),
}

data class BrowseNavEntry(
    val objectId: String,
    val title: String,
)

/**
 * Pure-JVM helper for capability-driven section visibility, source fallback,
 * search placeholder text, and breadcrumb stack management.
 */
object MusicLibraryLogic {
    const val IDLE_TIMEOUT_MS = 60_000L
    const val KEYBOARD_SAFETY_TIMEOUT_MS = 180_000L
    const val KEY_LAST_SOURCE = "music_library_last_source"

    fun resolveInitialSource(
        savedSourceName: String?,
        isMusicAssistantConfigured: Boolean,
    ): MusicLibrarySource {
        val saved = MusicLibrarySource.entries.firstOrNull { it.name == savedSourceName }
        return if (saved == MusicLibrarySource.MUSIC_ASSISTANT && isMusicAssistantConfigured) {
            MusicLibrarySource.MUSIC_ASSISTANT
        } else {
            MusicLibrarySource.SONOS
        }
    }

    fun visibleSections(caps: SonosMonitor.LibraryCapabilities): List<SonosLibrarySection> {
        val out = mutableListOf<SonosLibrarySection>()
        out.add(SonosLibrarySection.FAVORITES)
        if (caps.hasNasFolders) {
            out.add(SonosLibrarySection.NAS_FOLDERS)
        }
        if (caps.hasLocalIndex) {
            out.add(SonosLibrarySection.ALBUMS)
            out.add(SonosLibrarySection.ARTISTS)
        }
        out.add(SonosLibrarySection.PLAYLISTS)
        out.add(SonosLibrarySection.QUEUE)
        return out
    }

    fun fallbackSectionIfHidden(
        current: SonosLibrarySection,
        visible: List<SonosLibrarySection>,
    ): SonosLibrarySection {
        return if (current in visible) current else visible.firstOrNull() ?: SonosLibrarySection.FAVORITES
    }

    fun searchPlaceholder(
        source: MusicLibrarySource,
        caps: SonosMonitor.LibraryCapabilities,
        isMusicAssistantConfigured: Boolean,
    ): String {
        return when {
            source == MusicLibrarySource.MUSIC_ASSISTANT && isMusicAssistantConfigured ->
                "Search NAS, Favorites, Streaming..."
            caps.hasNasFolders ->
                "Search NAS & Favorites..."
            else ->
                "Search Favorites & Playlists..."
        }
    }

    fun pushBreadcrumb(
        stack: List<BrowseNavEntry>,
        entry: BrowseNavEntry,
    ): List<BrowseNavEntry> {
        if (stack.lastOrNull()?.objectId == entry.objectId) return stack
        return stack + entry
    }

    fun popToBreadcrumb(
        stack: List<BrowseNavEntry>,
        targetIndex: Int,
    ): List<BrowseNavEntry> {
        if (targetIndex < 0) return emptyList()
        if (targetIndex >= stack.lastIndex) return stack
        return stack.subList(0, targetIndex + 1).toList()
    }

    fun filterItems(
        items: List<SonosMonitor.BrowseItem>,
        query: String,
    ): List<SonosMonitor.BrowseItem> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return items
        return items.filter {
            it.title.lowercase().contains(q) ||
                it.subtitle.lowercase().contains(q) ||
                it.codecLabel.lowercase().contains(q)
        }
    }

    fun formatDurationSec(seconds: Int): String {
        if (seconds <= 0) return ""
        val mins = seconds / 60
        val secs = seconds % 60
        return "%d:%02d".format(mins, secs)
    }

    fun formatDurationMs(ms: Long): String {
        if (ms <= 0L) return "0:00"
        val totalSec = (ms / 1000L).toInt()
        val mins = totalSec / 60
        val secs = totalSec % 60
        return "%d:%02d".format(mins, secs)
    }

    fun shouldPauseIdleTimer(
        isSearchFocused: Boolean,
        isImeVisible: Boolean,
        isLoading: Boolean,
        isSourceDropdownOpen: Boolean,
        isSpeakerPickerOpen: Boolean,
        isVolumeDialOpen: Boolean = false,
        isTwistRingActive: Boolean = false,
    ): Boolean {
        return isSearchFocused ||
            isImeVisible ||
            isLoading ||
            isSourceDropdownOpen ||
            isSpeakerPickerOpen ||
            isVolumeDialOpen ||
            isTwistRingActive
    }

    fun isItemFolder(item: SonosMonitor.BrowseItem): Boolean {
        if (item.isContainer) return true
        val cls = item.upnpClass.lowercase()
        if (cls.startsWith("object.container")) return true
        return false
    }

    fun shouldShowFolderBadge(
        section: SonosLibrarySection,
        item: SonosMonitor.BrowseItem,
    ): Boolean {
        return section == SonosLibrarySection.NAS_FOLDERS && isItemFolder(item)
    }

    fun cardSubtitle(
        section: SonosLibrarySection,
        item: SonosMonitor.BrowseItem,
    ): String {
        if (shouldShowFolderBadge(section, item)) return "Folder"
        if (item.subtitle.isNotBlank()) return item.subtitle
        return when (section) {
            SonosLibrarySection.FAVORITES -> "Favorite"
            SonosLibrarySection.ALBUMS -> "Album"
            SonosLibrarySection.PLAYLISTS -> "Playlist"
            SonosLibrarySection.ARTISTS -> "Artist"
            else -> "Sonos"
        }
    }

    fun shouldShowPlayAllAndShuffle(
        section: SonosLibrarySection,
        navStackDepth: Int,
        playableTrackCount: Int,
    ): Boolean {
        if (playableTrackCount <= 0) return false
        return navStackDepth > 0 || section == SonosLibrarySection.QUEUE
    }

    fun singleShareAutoDrillTarget(
        objectId: String,
        items: List<SonosMonitor.BrowseItem>,
        totalMatches: Int,
    ): SonosMonitor.BrowseItem? {
        if (objectId != "S:") return null
        if (totalMatches != 1 && items.size != 1) return null
        val only = items.singleOrNull() ?: return null
        return if (isItemFolder(only) && only.id.isNotBlank()) only else null
    }
}

// Warm frosted-glass palette matching the Portal Go Now Playing stage
private val LibBackdropBase = Color(0xFF141214)
private val LibBackdropIdleTop = Color(0xFF1E1816)     // Subtle warm dark ambient when idle
private val LibBackdropIdleBottom = Color(0xFF121012)
private val LibBackdropScrimTop = Color(0xCC141214)    // ~80% warm dark scrim over album art
private val LibBackdropScrimBottom = Color(0xDC100E10) // ~86% warm dark scrim over album art
private val LibRailSelected = Color.White.copy(alpha = 0.14f)
private val LibSurfaceGlass = Color.White.copy(alpha = 0.06f)
private val LibSurfaceCard = Color.White.copy(alpha = 0.08f)
private val LibSurfaceElevated = Color.White.copy(alpha = 0.10f)
private val LibMiniBarGlass = Color.Black.copy(alpha = 0.55f)
private val LibMiniBarTopBorder = Color.White.copy(alpha = 0.14f)
private val LibDividerSubtle = Color.White.copy(alpha = 0.08f)
private val LibAccent = Color(0xFFE89B4F) // Warm amber/orange accent
private val LibAccentText = Color(0xFF1A1208)
private val LibTextPrimary = Color(0xFFF5F1EC)
private val LibTextSecondary = Color(0xFFC2B7AC)
private val LibTextMuted = Color(0xFF8C8178)

private const val PAGE_SIZE = 50

@Composable
fun SonosMusicLibraryOverlay(
    selectedSpeakerIp: String?,
    selectedSpeakerName: String,
    isMusicAssistantConfigured: Boolean = false,
    isSpeakerPickerOpen: Boolean = false,
    onOpenSpeakerPicker: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onUserInteraction: () -> Unit = {},
    onPauseStateChanged: (Boolean) -> Unit = {},
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val prefs = remember(context) {
        context.getSharedPreferences(ConfigReceiver.PREFS, android.content.Context.MODE_PRIVATE)
    }

    var activeSource by remember(isMusicAssistantConfigured) {
        mutableStateOf(
            MusicLibraryLogic.resolveInitialSource(
                savedSourceName = prefs.getString(MusicLibraryLogic.KEY_LAST_SOURCE, null),
                isMusicAssistantConfigured = isMusicAssistantConfigured,
            )
        )
    }
    var sourceDropdownOpen by remember { mutableStateOf(false) }

    var capabilities by remember {
        mutableStateOf(SonosMonitor.LibraryCapabilities(hasNasFolders = false, hasLocalIndex = false))
    }
    var capsProbed by remember { mutableStateOf(false) }
    val visibleSections = remember(capabilities) { MusicLibraryLogic.visibleSections(capabilities) }
    var activeSection by remember { mutableStateOf(SonosLibrarySection.FAVORITES) }
    val navStack = remember { mutableStateListOf<BrowseNavEntry>() }

    var searchQuery by remember { mutableStateOf("") }
    var isSearchFocused by remember { mutableStateOf(false) }
    var lastKeystrokeAtMs by remember { mutableLongStateOf(0L) }

    var items by remember { mutableStateOf<List<SonosMonitor.BrowseItem>>(emptyList()) }
    var totalMatches by remember { mutableIntStateOf(0) }
    var hasMore by remember { mutableStateOf(false) }
    var isLoadingInitial by remember { mutableStateOf(true) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var requestGeneration by remember { mutableIntStateOf(0) }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }
    var showVolumeDial by remember { mutableStateOf(false) }
    var volumeDialInteractionSeq by remember { mutableIntStateOf(0) }
    var isTwistRingActive by remember { mutableStateOf(false) }
    var twistPivotX by remember { mutableStateOf(0f) }
    var twistPivotY by remember { mutableStateOf(0f) }
    var twistSpanPx by remember { mutableStateOf(0f) }
    var twistAngleDeg by remember { mutableStateOf(0f) }
    var twistFadeSeq by remember { mutableIntStateOf(0) }

    val liveMediaState by MediaMonitor.stateFlow.collectAsState()
    var miniState by remember { mutableStateOf(SonosMonitor.getSpeakerMiniState(selectedSpeakerIp)) }

    val currentBrowseEntry = navStack.lastOrNull()
        ?: BrowseNavEntry(activeSection.objectId, activeSection.label)

    val gridState = rememberLazyGridState()
    val filteredItems = remember(items, searchQuery) {
        MusicLibraryLogic.filterItems(items, searchQuery)
    }
    val folderItems = remember(filteredItems) {
        filteredItems.filter { MusicLibraryLogic.isItemFolder(it) }
    }
    val trackItems = remember(filteredItems) {
        filteredItems.filter { !MusicLibraryLogic.isItemFolder(it) }
    }

    val isIdlePaused = MusicLibraryLogic.shouldPauseIdleTimer(
        isSearchFocused = isSearchFocused,
        isImeVisible = isSearchFocused,
        isLoading = isLoadingInitial || isLoadingMore,
        isSourceDropdownOpen = sourceDropdownOpen,
        isSpeakerPickerOpen = isSpeakerPickerOpen,
        isVolumeDialOpen = showVolumeDial,
        isTwistRingActive = isTwistRingActive,
    )

    LaunchedEffect(isIdlePaused) {
        onPauseStateChanged(isIdlePaused)
    }

    // 3-minute walk-away safety valve when search keyboard stays open with zero keystrokes
    LaunchedEffect(isSearchFocused, lastKeystrokeAtMs) {
        if (isSearchFocused) {
            delay(MusicLibraryLogic.KEYBOARD_SAFETY_TIMEOUT_MS)
            focusManager.clearFocus()
            keyboardController?.hide()
            isSearchFocused = false
            onUserInteraction()
        }
    }

    // Capability probe on Sonos init / speaker change
    LaunchedEffect(selectedSpeakerIp) {
        val gen = ++requestGeneration
        SonosMonitor.probeLibraryCapabilities(selectedSpeakerIp) { caps ->
            if (gen == requestGeneration || !capsProbed) {
                capabilities = caps
                capsProbed = true
                val allowed = MusicLibraryLogic.visibleSections(caps)
                val nextSection = MusicLibraryLogic.fallbackSectionIfHidden(activeSection, allowed)
                if (nextSection != activeSection) {
                    navStack.clear()
                    activeSection = nextSection
                }
            }
        }
    }

    fun loadFirstPage(objectId: String) {
        val gen = ++requestGeneration
        isLoadingInitial = true
        isLoadingMore = false
        loadError = null
        items = emptyList()
        hasMore = false
        totalMatches = 0
        if (selectedSpeakerIp.isNullOrBlank() && SonosMonitor.getSpeakersSnapshot().isEmpty()) {
            isLoadingInitial = false
            loadError = "No active Sonos speaker found. Tap \"Choose a speaker\" to reconnect."
            return
        }
        SonosMonitor.browseLibraryPage(
            speakerIp = selectedSpeakerIp,
            objectId = objectId,
            startingIndex = 0,
            requestedCount = PAGE_SIZE,
        ) { page ->
            if (gen != requestGeneration) return@browseLibraryPage
            val autoDrill = MusicLibraryLogic.singleShareAutoDrillTarget(
                objectId = objectId,
                items = page.items,
                totalMatches = page.totalMatches,
            )
            if (autoDrill != null) {
                loadFirstPage(autoDrill.id)
                return@browseLibraryPage
            }
            items = page.items
            totalMatches = page.totalMatches
            hasMore = page.hasMore
            isLoadingInitial = false
        }
    }

    fun loadNextPage() {
        if (isLoadingInitial || isLoadingMore || !hasMore) return
        val gen = requestGeneration
        val nextStart = items.size
        isLoadingMore = true
        SonosMonitor.browseLibraryPage(
            speakerIp = selectedSpeakerIp,
            objectId = currentBrowseEntry.objectId,
            startingIndex = nextStart,
            requestedCount = PAGE_SIZE,
        ) { page ->
            if (gen != requestGeneration) return@browseLibraryPage
            if (page.items.isNotEmpty()) {
                val existingIds = items.asSequence().map { it.id }.toHashSet()
                val deduped = page.items.filter { existingIds.add(it.id) }
                items = items + deduped
            }
            totalMatches = page.totalMatches
            hasMore = page.hasMore && page.items.isNotEmpty()
            isLoadingMore = false
        }
    }

    LaunchedEffect(activeSection, navStack.size, selectedSpeakerIp, activeSource) {
        loadFirstPage(currentBrowseEntry.objectId)
        gridState.scrollToItem(0)
    }

    LaunchedEffect(feedbackMessage) {
        if (feedbackMessage != null) {
            delay(2600L)
            feedbackMessage = null
        }
    }

    LaunchedEffect(selectedSpeakerIp) {
        while (true) {
            miniState = SonosMonitor.getSpeakerMiniState(selectedSpeakerIp)
            delay(1500L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            requestGeneration++
            onPauseStateChanged(false)
        }
    }

    val isSonosMedia = liveMediaState.source.contains("Sonos", ignoreCase = true)
    val effectiveMiniState = if (isSonosMedia && liveMediaState.title.isNotBlank()) {
        SonosMonitor.SpeakerMiniState(
            ip = miniState?.ip ?: selectedSpeakerIp.orEmpty(),
            roomName = miniState?.roomName?.takeIf { it.isNotBlank() } ?: selectedSpeakerName,
            isPlaying = liveMediaState.isPlaying,
            title = liveMediaState.title,
            artist = liveMediaState.artist,
            album = liveMediaState.album,
            artUrl = miniState?.artUrl.orEmpty(),
            artBitmap = liveMediaState.art ?: miniState?.artBitmap,
            volume = if (liveMediaState.volume >= 0) liveMediaState.volume else (miniState?.volume ?: 0),
        )
    } else {
        miniState
    }
    val activeRoomVolume = effectiveMiniState?.volume ?: -1
    val speakerPillText = when {
        selectedSpeakerName.isNotBlank() && activeRoomVolume >= 0 ->
            "$selectedSpeakerName · $activeRoomVolume%"
        selectedSpeakerName.isNotBlank() ->
            selectedSpeakerName
        else ->
            "Choose a speaker"
    }

    // Auto-fade Sonos Twist Ring after 1.2s idle
    LaunchedEffect(isTwistRingActive, twistFadeSeq) {
        if (isTwistRingActive) {
            delay(1_200L)
            isTwistRingActive = false
            onUserInteraction()
        }
    }

    // Auto-fade Sonos Gauge Dial modal after 5s idle
    LaunchedEffect(showVolumeDial, volumeDialInteractionSeq) {
        if (showVolumeDial) {
            delay(5_000L)
            showVolumeDial = false
            onUserInteraction()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LibBackdropBase)
            .pointerInput(selectedSpeakerIp) {
                awaitPointerEventScope {
                    var lastAngleDeg: Float? = null
                    var twistAccumDeg = 0f
                    var activeTwist = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        onUserInteraction()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size == 2) {
                            val p0 = pressed[0].position
                            val p1 = pressed[1].position
                            val dx = p1.x - p0.x
                            val dy = p1.y - p0.y
                            val angleDeg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / Math.PI).toFloat()
                            val spanPx = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                            val pivotX = (p0.x + p1.x) * 0.5f
                            val pivotY = (p0.y + p1.y) * 0.5f
                            val prev = lastAngleDeg
                            if (prev != null) {
                                var delta = angleDeg - prev
                                if (delta > 180f) delta -= 360f
                                if (delta < -180f) delta += 360f
                                if (activeTwist || kotlin.math.abs(delta) > 2.5f) {
                                    activeTwist = true
                                    isTwistRingActive = true
                                    twistPivotX = pivotX
                                    twistPivotY = pivotY
                                    twistSpanPx = spanPx
                                    twistAngleDeg = angleDeg
                                    twistFadeSeq++
                                    twistAccumDeg += delta
                                    val step = (twistAccumDeg / 4.5f).toInt()
                                    if (step != 0) {
                                        twistAccumDeg -= step * 4.5f
                                        val ip = miniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp
                                        val currentVol = (miniState?.volume ?: liveMediaState.volume).coerceIn(0, 100)
                                        val nextVol = (currentVol + step).coerceIn(0, 100)
                                        miniState = miniState?.copy(volume = nextVol)
                                        if (!ip.isNullOrBlank()) {
                                            Thread { SonosMonitor.setVolume(ip, nextVol) }.start()
                                        }
                                    }
                                    pressed.forEach { it.consume() }
                                }
                            }
                            lastAngleDeg = angleDeg
                        } else {
                            lastAngleDeg = null
                            twistAccumDeg = 0f
                            if (activeTwist && pressed.isEmpty()) {
                                activeTwist = false
                                twistFadeSeq++
                            }
                        }
                    }
                }
            },
    ) {
        // Warm album-art-tinted backdrop (or subtle warm ambient gradient when idle)
        val backdropArt = effectiveMiniState?.artBitmap
        if (backdropArt != null) {
            Image(
                bitmap = backdropArt.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(LibBackdropScrimTop, LibBackdropScrimBottom)
                        )
                    ),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(LibBackdropIdleTop, LibBackdropIdleBottom)
                        )
                    ),
            )
        }
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_music),
                    contentDescription = null,
                    tint = LibTextPrimary,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "MUSIC LIBRARY",
                    color = LibTextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.4.sp,
                    modifier = Modifier.weight(1f),
                )

                Surface(
                    onClick = {
                        onUserInteraction()
                        onOpenSpeakerPicker()
                    },
                    shape = RoundedCornerShape(24.dp),
                    color = LibSurfaceElevated,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(LibAccent),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "$speakerPillText ▾",
                            color = LibTextPrimary,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(LibSurfaceElevated),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close Music Library",
                        tint = LibTextPrimary,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            // Two-Pane Body (borderless frosted-glass split with single subtle vertical divider)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
            ) {
                // Left Rail (~22% width)
                Column(
                    modifier = Modifier
                        .weight(0.22f)
                        .fillMaxHeight()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = "SOURCE",
                        color = LibTextMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.4.sp,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )

                    if (isMusicAssistantConfigured) {
                        Box(modifier = Modifier.fillMaxWidth()) {
                            Surface(
                                onClick = {
                                    sourceDropdownOpen = !sourceDropdownOpen
                                    onUserInteraction()
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = LibSurfaceElevated,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(LibAccent),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = activeSource.label,
                                        color = LibTextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "▾",
                                        color = LibTextSecondary,
                                        fontSize = 13.sp,
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = sourceDropdownOpen,
                                onDismissRequest = { sourceDropdownOpen = false },
                            ) {
                                MusicLibrarySource.entries.forEach { src ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = src.label,
                                                fontWeight = if (src == activeSource) FontWeight.Bold else FontWeight.Normal,
                                            )
                                        },
                                        onClick = {
                                            sourceDropdownOpen = false
                                            if (activeSource != src) {
                                                activeSource = src
                                                prefs.edit().putString(MusicLibraryLogic.KEY_LAST_SOURCE, src.name).apply()
                                                navStack.clear()
                                                searchQuery = ""
                                                onUserInteraction()
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    } else {
                        // Clean, non-interactive Sonos badge when MA is not configured
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(LibSurfaceGlass)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(LibAccent),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Sonos",
                                color = LibTextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(18.dp))

                    visibleSections.forEach { section ->
                        val selected = section == activeSection
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .padding(vertical = 2.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected) LibRailSelected else Color.Transparent)
                                .clickable {
                                    navStack.clear()
                                    searchQuery = ""
                                    activeSection = section
                                    onUserInteraction()
                                }
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(4.dp)
                                    .height(24.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(if (selected) LibAccent else Color.Transparent),
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            val tint = if (selected) LibTextPrimary else LibTextSecondary
                            when (section) {
                                SonosLibrarySection.FAVORITES -> Icon(
                                    painter = painterResource(R.drawable.ic_heart_outline),
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(22.dp),
                                )
                                SonosLibrarySection.NAS_FOLDERS -> Icon(
                                    painter = painterResource(R.drawable.ic_folder),
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(22.dp),
                                )
                                SonosLibrarySection.ALBUMS -> Icon(
                                    painter = painterResource(R.drawable.ic_music),
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(22.dp),
                                )
                                SonosLibrarySection.ARTISTS -> Icon(
                                    imageVector = Icons.Default.Person,
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(22.dp),
                                )
                                SonosLibrarySection.PLAYLISTS -> Icon(
                                    painter = painterResource(R.drawable.ic_queue_music),
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(22.dp),
                                )
                                SonosLibrarySection.QUEUE -> Icon(
                                    painter = painterResource(R.drawable.ic_queue_music),
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = section.label,
                                color = if (selected) LibTextPrimary else LibTextSecondary,
                                fontSize = 17.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // Single subtle vertical divider between left rail and right canvas
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .padding(vertical = 8.dp)
                        .background(LibDividerSubtle),
                )

                // Right Main Canvas (~78% width)
                Column(
                    modifier = Modifier
                        .weight(0.78f)
                        .fillMaxHeight()
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                ) {
                    // Search Bar
                    val placeholder = MusicLibraryLogic.searchPlaceholder(
                        source = activeSource,
                        caps = capabilities,
                        isMusicAssistantConfigured = isMusicAssistantConfigured,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(LibSurfaceElevated)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Search",
                            tint = if (isSearchFocused) LibAccent else LibTextSecondary,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = placeholder,
                                    color = LibTextMuted,
                                    fontSize = 17.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = {
                                    searchQuery = it
                                    lastKeystrokeAtMs = System.currentTimeMillis()
                                    onUserInteraction()
                                },
                                singleLine = true,
                                textStyle = TextStyle(color = LibTextPrimary, fontSize = 17.5.sp),
                                cursorBrush = SolidColor(LibAccent),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(
                                    onSearch = {
                                        focusManager.clearFocus()
                                        keyboardController?.hide()
                                        isSearchFocused = false
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onFocusChanged { focusState ->
                                        isSearchFocused = focusState.isFocused
                                        if (focusState.isFocused) {
                                            lastKeystrokeAtMs = System.currentTimeMillis()
                                        }
                                    },
                            )
                        }
                        if (searchQuery.isNotEmpty()) {
                            IconButton(
                                onClick = {
                                    searchQuery = ""
                                    onUserInteraction()
                                },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Clear search",
                                    tint = LibTextSecondary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Breadcrumbs + Play All / Shuffle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val rootLabel = if (activeSection == SonosLibrarySection.NAS_FOLDERS) "NAS" else activeSection.label
                            Text(
                                text = rootLabel,
                                color = if (navStack.isEmpty()) LibTextPrimary else LibAccent,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable(enabled = navStack.isNotEmpty()) {
                                        navStack.clear()
                                        onUserInteraction()
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                            navStack.forEachIndexed { idx, entry ->
                                Text(
                                    text = " › ",
                                    color = LibTextMuted,
                                    fontSize = 19.sp,
                                )
                                val isLast = idx == navStack.lastIndex
                                Text(
                                    text = entry.title,
                                    color = if (isLast) LibTextPrimary else LibAccent,
                                    fontSize = 19.sp,
                                    fontWeight = if (isLast) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(enabled = !isLast) {
                                            val popped = MusicLibraryLogic.popToBreadcrumb(navStack.toList(), idx)
                                            navStack.clear()
                                            navStack.addAll(popped)
                                            onUserInteraction()
                                        }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                        }

                        val playableTracks = trackItems.filter { it.uri.isNotBlank() }
                        val showPlayAllAndShuffle = MusicLibraryLogic.shouldShowPlayAllAndShuffle(
                            section = activeSection,
                            navStackDepth = navStack.size,
                            playableTrackCount = playableTracks.size,
                        )
                        if (showPlayAllAndShuffle) {
                            Surface(
                                onClick = {
                                    onUserInteraction()
                                    val targetLabel = selectedSpeakerName.ifBlank { "Sonos" }
                                    feedbackMessage = "Playing all (${playableTracks.size}) on $targetLabel…"
                                    SonosMonitor.playTracksAsync(
                                        targetIp = selectedSpeakerIp,
                                        tracks = playableTracks,
                                        shuffle = false,
                                    ) { ok ->
                                        feedbackMessage = if (ok) "Playing ${playableTracks.size} tracks" else "Could not start playback"
                                        miniState = SonosMonitor.getSpeakerMiniState(selectedSpeakerIp)
                                    }
                                },
                                shape = RoundedCornerShape(18.dp),
                                color = Color.White,
                                modifier = Modifier.padding(end = 8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        tint = LibBackdropBase,
                                        modifier = Modifier.size(19.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "Play All",
                                        color = LibBackdropBase,
                                        fontSize = 15.5.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                            Surface(
                                onClick = {
                                    onUserInteraction()
                                    val targetLabel = selectedSpeakerName.ifBlank { "Sonos" }
                                    feedbackMessage = "Shuffling ${playableTracks.size} tracks on $targetLabel…"
                                    SonosMonitor.playTracksAsync(
                                        targetIp = selectedSpeakerIp,
                                        tracks = playableTracks,
                                        shuffle = true,
                                    ) { ok ->
                                        feedbackMessage = if (ok) "Shuffling ${playableTracks.size} tracks" else "Could not start shuffle"
                                        miniState = SonosMonitor.getSpeakerMiniState(selectedSpeakerIp)
                                    }
                                },
                                shape = RoundedCornerShape(22.dp),
                                color = LibSurfaceElevated,
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_shuffle),
                                        contentDescription = null,
                                        tint = LibTextPrimary,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    Spacer(modifier = Modifier.width(7.dp))
                                    Text(
                                        text = "Shuffle",
                                        color = LibTextPrimary,
                                        fontSize = 15.5.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        } else if (totalMatches > 0) {
                            Text(
                                text = "$totalMatches items",
                                color = LibTextMuted,
                                fontSize = 12.5.sp,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Content Area
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        when {
                            isLoadingInitial -> {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(color = LibAccent)
                                }
                            }

                            loadError != null -> {
                                Column(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    Text(
                                        text = loadError.orEmpty(),
                                        color = LibTextSecondary,
                                        fontSize = 15.sp,
                                    )
                                    Spacer(modifier = Modifier.height(12.dp))
                                    Surface(
                                        onClick = { loadFirstPage(currentBrowseEntry.objectId) },
                                        shape = RoundedCornerShape(16.dp),
                                        color = LibSurfaceElevated,
                                    ) {
                                        Text(
                                            text = "Retry",
                                            color = LibTextPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                        )
                                    }
                                }
                            }

                            filteredItems.isEmpty() -> {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (searchQuery.isNotBlank()) {
                                            "No matches for \"$searchQuery\"."
                                        } else {
                                            "This folder is empty."
                                        },
                                        color = LibTextSecondary,
                                        fontSize = 15.sp,
                                    )
                                }
                            }

                            else -> {
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(3),
                                    state = gridState,
                                    contentPadding = PaddingValues(bottom = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    // Cards for subfolders / containers / favorites / albums / playlists
                                    val showAsCards = activeSection == SonosLibrarySection.FAVORITES ||
                                        activeSection == SonosLibrarySection.ALBUMS ||
                                        activeSection == SonosLibrarySection.PLAYLISTS ||
                                        activeSection == SonosLibrarySection.ARTISTS
                                    val cardItems = if (folderItems.isNotEmpty()) folderItems else if (showAsCards) filteredItems else emptyList()
                                    val listTracks = if (folderItems.isNotEmpty()) trackItems else if (showAsCards) emptyList() else filteredItems

                                    if (cardItems.isNotEmpty()) {
                                        itemsIndexed(
                                            items = cardItems,
                                            key = { index, item -> "card_${item.id}_$index" },
                                        ) { index, item ->
                                            if (hasMore && listTracks.isEmpty() && index >= cardItems.size - 6) {
                                                LaunchedEffect(items.size) { loadNextPage() }
                                            }
                                            SonosLibraryCard(
                                                item = item,
                                                isFolder = MusicLibraryLogic.shouldShowFolderBadge(activeSection, item),
                                                subtitleText = MusicLibraryLogic.cardSubtitle(activeSection, item),
                                                onClick = {
                                                    onUserInteraction()
                                                    if (MusicLibraryLogic.isItemFolder(item)) {
                                                        val updated = MusicLibraryLogic.pushBreadcrumb(
                                                            navStack.toList(),
                                                            BrowseNavEntry(item.id, item.title),
                                                        )
                                                        navStack.clear()
                                                        navStack.addAll(updated)
                                                    } else if (item.uri.isNotBlank()) {
                                                        val targetLabel = selectedSpeakerName.ifBlank { "Sonos" }
                                                        feedbackMessage = "Starting \"${item.title}\" on $targetLabel…"
                                                        SonosMonitor.playUriOnSpeakerAsync(
                                                            targetIp = selectedSpeakerIp,
                                                            uri = item.uri,
                                                            metaXml = item.metaXml,
                                                        ) { ok ->
                                                            feedbackMessage = if (ok) {
                                                                "Playing \"${item.title}\" on $targetLabel"
                                                            } else {
                                                                "Could not start \"${item.title}\""
                                                            }
                                                            miniState = SonosMonitor.getSpeakerMiniState(selectedSpeakerIp)
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }

                                    // Track list rows
                                    if (listTracks.isNotEmpty()) {
                                        itemsIndexed(
                                            items = listTracks,
                                            span = { _, _ -> GridItemSpan(maxLineSpan) },
                                            key = { index, item -> "track_${item.id}_$index" },
                                        ) { index, item ->
                                            if (hasMore && index >= listTracks.size - 6) {
                                                LaunchedEffect(items.size) { loadNextPage() }
                                            }
                                            SonosTrackRow(
                                                index = index + 1,
                                                item = item,
                                                onClick = {
                                                    onUserInteraction()
                                                    if (item.uri.isNotBlank()) {
                                                        val targetLabel = selectedSpeakerName.ifBlank { "Sonos" }
                                                        feedbackMessage = "Starting \"${item.title}\" on $targetLabel…"
                                                        SonosMonitor.playUriOnSpeakerAsync(
                                                            targetIp = selectedSpeakerIp,
                                                            uri = item.uri,
                                                            metaXml = item.metaXml,
                                                        ) { ok ->
                                                            feedbackMessage = if (ok) {
                                                                "Playing \"${item.title}\" on $targetLabel"
                                                            } else {
                                                                "Could not start \"${item.title}\""
                                                            }
                                                            miniState = SonosMonitor.getSpeakerMiniState(selectedSpeakerIp)
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }

                                    if (isLoadingMore) {
                                        item(span = { GridItemSpan(maxLineSpan) }) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(vertical = 12.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                CircularProgressIndicator(
                                                    color = LibAccent,
                                                    modifier = Modifier.size(26.dp),
                                                    strokeWidth = 2.5.dp,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        androidx.compose.animation.AnimatedVisibility(
                            visible = feedbackMessage != null,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 10.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = LibSurfaceElevated,
                                shadowElevation = 8.dp,
                            ) {
                                Text(
                                    text = feedbackMessage.orEmpty(),
                                    color = LibTextPrimary,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Persistent Bottom Mini-Player Bar
            val livePositionMs = if (isSonosMedia) liveMediaState.positionMs else 0L
            val liveDurationMs = if (isSonosMedia) liveMediaState.durationMs else 0L
            val liveStateUpdatedAtMs = if (isSonosMedia) liveMediaState.stateUpdatedAtMs else 0L
            SonosMiniPlayerBar(
                miniState = effectiveMiniState,
                positionMs = livePositionMs,
                durationMs = liveDurationMs,
                stateUpdatedAtMs = liveStateUpdatedAtMs,
                fallbackRoomName = selectedSpeakerName,
                onOpenNowPlaying = onOpenNowPlaying,
                onOpenSpeakerPicker = onOpenSpeakerPicker,
                onOpenQueue = {
                    navStack.clear()
                    searchQuery = ""
                    activeSection = SonosLibrarySection.QUEUE
                    onUserInteraction()
                },
                onShuffle = {
                    val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp ?: return@SonosMiniPlayerBar
                    Thread { SonosMonitor.toggleShuffle(ip) }.start()
                    onUserInteraction()
                },
                onPrev = {
                    val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp ?: return@SonosMiniPlayerBar
                    Thread { SonosMonitor.prev(SonosMonitor.resolveCoordinatorIp(ip)) }.start()
                    onUserInteraction()
                },
                onPlayPause = {
                    val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp ?: return@SonosMiniPlayerBar
                    SonosMonitor.togglePlayPause(ip)
                    onUserInteraction()
                },
                onNext = {
                    val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp ?: return@SonosMiniPlayerBar
                    Thread { SonosMonitor.next(SonosMonitor.resolveCoordinatorIp(ip)) }.start()
                    onUserInteraction()
                },
                onRepeat = {
                    val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp ?: return@SonosMiniPlayerBar
                    Thread { SonosMonitor.toggleRepeat(ip) }.start()
                    onUserInteraction()
                },
                onVolumeDelta = { delta ->
                    val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp ?: return@SonosMiniPlayerBar
                    val current = (effectiveMiniState?.volume ?: 0).coerceIn(0, 100)
                    val target = (current + delta).coerceIn(0, 100)
                    miniState = miniState?.copy(volume = target)
                    Thread { SonosMonitor.setVolume(ip, target) }.start()
                    onUserInteraction()
                },
                onOpenVolumeDial = {
                    showVolumeDial = true
                    volumeDialInteractionSeq++
                    onUserInteraction()
                },
                onSeekCommit = { sec ->
                    val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp
                    if (!ip.isNullOrBlank()) {
                        Thread { SonosMonitor.seekToSeconds(ip, sec) }.start()
                    }
                    onUserInteraction()
                },
                onUserInteraction = onUserInteraction,
            )
        }

        // Auto-fading Sonos Gauge Dial Modal above the Music Library
        if (showVolumeDial) {
            val dialVolume = (effectiveMiniState?.volume ?: 0).coerceIn(0, 100)
            val dialRoom = effectiveMiniState?.roomName?.takeIf { it.isNotBlank() } ?: selectedSpeakerName.ifBlank { "Sonos" }
            val dialIp = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.52f))
                    .clickable {
                        showVolumeDial = false
                        onUserInteraction()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .width(340.dp)
                        .clip(RoundedCornerShape(28.dp))
                        .background(Color(0xEE1A181A))
                        .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(28.dp))
                        .clickable(enabled = false) {}
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "VOLUME",
                                color = LibTextMuted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.4.sp,
                            )
                            Text(
                                text = dialRoom,
                                color = LibTextPrimary,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = {
                                showVolumeDial = false
                                onUserInteraction()
                            },
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(LibSurfaceElevated),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close Volume Dial",
                                tint = LibTextPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    AndroidView(
                        factory = { ctx ->
                            RotaryVolumeDialView(ctx).apply {
                                onVolumeScrub = { v ->
                                    volumeDialInteractionSeq++
                                    miniState = miniState?.copy(volume = v.coerceIn(0, 100))
                                    onUserInteraction()
                                }
                                onVolumeCommit = { v ->
                                    val target = v.coerceIn(0, 100)
                                    volumeDialInteractionSeq++
                                    miniState = miniState?.copy(volume = target)
                                    if (!dialIp.isNullOrBlank()) {
                                        Thread { SonosMonitor.setVolume(dialIp, target) }.start()
                                    }
                                    onUserInteraction()
                                }
                            }
                        },
                        update = { view ->
                            view.setState(dialVolume, false, label = "SONOS VOL")
                        },
                        modifier = Modifier.size(240.dp),
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            onClick = {
                                val target = (dialVolume - 1).coerceIn(0, 100)
                                volumeDialInteractionSeq++
                                miniState = miniState?.copy(volume = target)
                                if (!dialIp.isNullOrBlank()) {
                                    Thread { SonosMonitor.setVolume(dialIp, target) }.start()
                                }
                                onUserInteraction()
                            },
                            shape = RoundedCornerShape(24.dp),
                            color = LibSurfaceElevated,
                            modifier = Modifier
                                .width(72.dp)
                                .height(48.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(text = "−1", color = LibTextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Surface(
                            onClick = {
                                val target = (dialVolume + 1).coerceIn(0, 100)
                                volumeDialInteractionSeq++
                                miniState = miniState?.copy(volume = target)
                                if (!dialIp.isNullOrBlank()) {
                                    Thread { SonosMonitor.setVolume(dialIp, target) }.start()
                                }
                                onUserInteraction()
                            },
                            shape = RoundedCornerShape(24.dp),
                            color = LibSurfaceElevated,
                            modifier = Modifier
                                .width(72.dp)
                                .height(48.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(text = "+1", color = LibTextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }

        // 2-Finger Twist Ring overlay rendered above Music Library
        if (isTwistRingActive) {
            val vol = (effectiveMiniState?.volume ?: 0).coerceIn(0, 100)
            val room = effectiveMiniState?.roomName?.takeIf { it.isNotBlank() } ?: selectedSpeakerName.ifBlank { "Sonos" }
            AndroidView(
                factory = { ctx -> SonosTwistRingView(ctx) },
                update = { view ->
                    view.updateFromTwist(
                        pivotX = twistPivotX,
                        pivotY = twistPivotY,
                        spanPx = twistSpanPx,
                        angleDeg = twistAngleDeg,
                        volume = vol,
                        isMuted = false,
                        roomName = room,
                    )
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun SonosLibraryCard(
    item: SonosMonitor.BrowseItem,
    isFolder: Boolean,
    subtitleText: String,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    var artBitmap by remember(item.artUrl) { mutableStateOf(SonosArtworkLoader.getCached(item.artUrl)) }

    DisposableEffect(item.artUrl) {
        var active = true
        if (item.artUrl.isNotBlank() && artBitmap == null) {
            SonosArtworkLoader.load(context, item.artUrl) { loaded ->
                if (active) artBitmap = loaded
            }
        }
        onDispose { active = false }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(LibSurfaceCard)
            .clickable(onClick = onClick)
            .padding(10.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1.15f)
                .clip(RoundedCornerShape(10.dp))
                .background(LibSurfaceElevated),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = artBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                if (isFolder) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.55f))
                            .padding(5.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_folder),
                            contentDescription = null,
                            tint = LibTextPrimary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            } else if (isFolder) {
                Icon(
                    painter = painterResource(R.drawable.ic_folder),
                    contentDescription = null,
                    tint = LibAccent,
                    modifier = Modifier.size(40.dp),
                )
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_music),
                    contentDescription = null,
                    tint = LibTextSecondary,
                    modifier = Modifier.size(36.dp),
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = item.title,
            color = LibTextPrimary,
            fontSize = 16.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitleText,
            color = LibTextSecondary,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SonosTrackRow(
    index: Int,
    item: SonosMonitor.BrowseItem,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(LibSurfaceGlass)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "%02d".format(index),
            color = LibTextMuted,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.width(38.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                color = LibTextPrimary,
                fontSize = 18.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.subtitle.isNotBlank()) {
                Text(
                    text = item.subtitle,
                    color = LibTextSecondary,
                    fontSize = 14.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val dur = MusicLibraryLogic.formatDurationSec(item.durationSec)
        if (dur.isNotEmpty()) {
            Text(
                text = dur,
                color = LibTextMuted,
                fontSize = 14.sp,
                modifier = Modifier.padding(end = 12.dp),
            )
        }
        if (item.codecLabel.isNotBlank()) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(LibSurfaceElevated)
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            ) {
                Text(
                    text = item.codecLabel,
                    color = LibTextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun SonosMiniPlayerBar(
    miniState: SonosMonitor.SpeakerMiniState?,
    positionMs: Long,
    durationMs: Long,
    stateUpdatedAtMs: Long,
    fallbackRoomName: String,
    onOpenNowPlaying: () -> Unit,
    onOpenSpeakerPicker: () -> Unit,
    onOpenQueue: () -> Unit,
    onShuffle: () -> Unit,
    onPrev: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onRepeat: () -> Unit,
    onVolumeDelta: (Int) -> Unit,
    onOpenVolumeDial: () -> Unit = {},
    onSeekCommit: (Int) -> Unit = {},
    onUserInteraction: () -> Unit = {},
) {
    val isPlaying = miniState?.isPlaying == true
    var displayPositionMs by remember(positionMs, durationMs, stateUpdatedAtMs, isPlaying) {
        mutableLongStateOf(
            MediaMonitor.computeInterpolatedPositionMs(
                isPlaying = isPlaying,
                positionMs = positionMs,
                durationMs = durationMs,
                stateUpdatedAtMs = stateUpdatedAtMs,
            )
        )
    }

    LaunchedEffect(isPlaying, positionMs, durationMs, stateUpdatedAtMs) {
        displayPositionMs = MediaMonitor.computeInterpolatedPositionMs(
            isPlaying = isPlaying,
            positionMs = positionMs,
            durationMs = durationMs,
            stateUpdatedAtMs = stateUpdatedAtMs,
        )
        while (MediaMonitor.shouldAdvanceProgressTicker(isPlaying, displayPositionMs, durationMs)) {
            delay(1000L)
            displayPositionMs = MediaMonitor.computeInterpolatedPositionMs(
                isPlaying = isPlaying,
                positionMs = positionMs,
                durationMs = durationMs,
                stateUpdatedAtMs = stateUpdatedAtMs,
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(140.dp)
            .background(LibMiniBarGlass),
    ) {
        // Subtle top hairline divider
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .align(Alignment.TopCenter)
                .background(LibMiniBarTopBorder),
        )
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Left: Large 92dp × 92dp cover art + Title/Artist
            Row(
                modifier = Modifier
                    .weight(0.30f)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onOpenNowPlaying)
                    .padding(vertical = 2.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(92.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(LibSurfaceElevated),
                    contentAlignment = Alignment.Center,
                ) {
                    val bmp = miniState?.artBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = miniState.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_sonos),
                            contentDescription = null,
                            tint = LibAccent,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = miniState?.title?.takeIf { it.isNotBlank() } ?: "Ready to play",
                        color = LibTextPrimary,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    val sub = buildString {
                        val artist = miniState?.artist?.trim().orEmpty()
                        val room = miniState?.roomName?.takeIf { it.isNotBlank() } ?: fallbackRoomName
                        if (artist.isNotEmpty()) append(artist)
                        if (room.isNotEmpty()) {
                            if (isNotEmpty()) append(" · ")
                            append(room)
                        }
                    }.ifEmpty { "Sonos" }
                    Text(
                        text = sub,
                        color = LibTextSecondary,
                        fontSize = 15.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Center: Large Transport Controls + SquigglySeekBarView with elapsed/duration
            Column(
                modifier = Modifier.weight(0.44f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onShuffle, modifier = Modifier.size(44.dp)) {
                        Text(text = "⇄", color = LibTextSecondary, fontSize = 20.sp)
                    }
                    IconButton(onClick = onPrev, modifier = Modifier.size(46.dp)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_skip_previous),
                            contentDescription = "Previous",
                            tint = LibTextPrimary,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                            .clickable(onClick = onPlayPause),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(
                                if (miniState?.isPlaying == true) R.drawable.ic_pause else R.drawable.ic_play
                            ),
                            contentDescription = if (miniState?.isPlaying == true) "Pause" else "Play",
                            tint = LibBackdropBase,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    IconButton(onClick = onNext, modifier = Modifier.size(46.dp)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_skip_next),
                            contentDescription = "Next",
                            tint = LibTextPrimary,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    IconButton(onClick = onRepeat, modifier = Modifier.size(44.dp)) {
                        Text(text = "↻", color = LibTextSecondary, fontSize = 20.sp)
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = MusicLibraryLogic.formatDurationMs(displayPositionMs),
                        color = LibTextMuted,
                        fontSize = 13.5.sp,
                        modifier = Modifier.padding(end = 10.dp),
                    )
                    AndroidView(
                        factory = { ctx ->
                            SquigglySeekBarView(ctx).apply {
                                onDraggingChanged = { dragging ->
                                    if (dragging) onUserInteraction()
                                }
                                onScrubPreview = { _ ->
                                    onUserInteraction()
                                }
                                this.onSeekCommit = { sec ->
                                    onSeekCommit(sec)
                                }
                            }
                        },
                        update = { view ->
                            val elapsedSec = (displayPositionMs / 1000L).toInt()
                            val durationSec = (durationMs / 1000L).toInt()
                            view.setProgressState(
                                elapsed = elapsedSec,
                                duration = durationSec,
                                isPlayingNow = isPlaying,
                                seekEnabled = durationSec > 0,
                            )
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(28.dp),
                    )
                    Text(
                        text = if (durationMs > 0L) MusicLibraryLogic.formatDurationMs(durationMs) else "--:--",
                        color = LibTextMuted,
                        fontSize = 13.5.sp,
                        modifier = Modifier.padding(start = 10.dp),
                    )
                }
            }

            // Right: Larger Volume − / XX% / + Pill (50dp height) + Speaker + Queue
            Row(
                modifier = Modifier.weight(0.26f),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .height(50.dp)
                        .clip(RoundedCornerShape(25.dp))
                        .background(LibSurfaceElevated)
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { onVolumeDelta(-5) }, modifier = Modifier.size(38.dp)) {
                        Text(text = "−", color = LibTextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(onClick = onOpenVolumeDial)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        RotaryKnobIcon(
                            color = LibAccent,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "${(miniState?.volume ?: 0).coerceIn(0, 100)}%",
                            color = LibTextPrimary,
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    IconButton(onClick = { onVolumeDelta(5) }, modifier = Modifier.size(38.dp)) {
                        Text(text = "+", color = LibTextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                IconButton(onClick = onOpenVolumeDial, modifier = Modifier.size(42.dp)) {
                    RotaryKnobIcon(
                        color = LibTextSecondary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                IconButton(onClick = onOpenQueue, modifier = Modifier.size(42.dp)) {
                    Text(text = "≡", color = LibTextSecondary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun RotaryKnobIcon(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val strokeWidth = size.minDimension * 0.12f
        val inset = strokeWidth / 2f + 1f
        val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
        // Outer gauge arc (270 degrees open at bottom)
        drawArc(
            color = color.copy(alpha = 0.75f),
            startAngle = 135f,
            sweepAngle = 270f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
        )
        // Inner knob dial dot / indicator needle pointing upper-right
        val cx = size.width / 2f
        val cy = size.height / 2f
        val r = size.minDimension * 0.28f
        drawLine(
            color = color,
            start = Offset(cx, cy),
            end = Offset(cx + r * 0.72f, cy - r * 0.72f),
            strokeWidth = strokeWidth * 1.05f,
            cap = StrokeCap.Round,
        )
        drawCircle(
            color = color,
            radius = strokeWidth * 0.65f,
            center = Offset(cx, cy),
        )
    }
}
