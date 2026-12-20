package com.portalhacks.frame

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

enum class SonosLibrarySection(
    val label: String,
    val objectId: String,
) {
    FAVORITES("Favorites", "FV:2"),
    PLAYLISTS("Sonos Playlists", "SQ:"),
    ARTISTS("Artists", "A:ARTIST"),
    ALBUMS("Albums", "A:ALBUM"),
    TRACKS("Tracks", "A:TRACKS"),
}

private data class BrowseNavEntry(
    val objectId: String,
    val title: String,
)

private val LibBg = Color(0xFFF5F4F2)
private val LibRailBg = Color(0xFFFBFAF9)
private val LibRailSelectedBg = Color(0xFFE8E6E1)
private val LibCardBg = Color(0xFFFFFFFF)
private val LibMiniBarBg = Color(0xFFFFFFFF)
private val LibBorder = Color(0xFFE3E0DA)
private val LibAccent = Color(0xFF488284)
private val LibTextPrimary = Color(0xFF444444)
private val LibTextSecondary = Color(0xFF5D6066)

private const val PAGE_SIZE = 50

@Composable
fun SonosMusicLibraryOverlay(
    selectedSpeakerIp: String?,
    selectedSpeakerName: String,
    onOpenSpeakerPicker: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onUserInteraction: () -> Unit = {},
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var activeSection by remember { mutableStateOf(SonosLibrarySection.FAVORITES) }
    val navStack = remember { mutableStateListOf<BrowseNavEntry>() }

    var items by remember { mutableStateOf<List<SonosMonitor.BrowseItem>>(emptyList()) }
    var totalMatches by remember { mutableIntStateOf(0) }
    var hasMore by remember { mutableStateOf(false) }
    var isLoadingInitial by remember { mutableStateOf(true) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }
    val liveMediaState by MediaMonitor.stateFlow.collectAsState()
    var miniState by remember { mutableStateOf(SonosMonitor.getSpeakerMiniState(selectedSpeakerIp)) }

    val currentBrowseEntry = navStack.lastOrNull()
        ?: BrowseNavEntry(activeSection.objectId, activeSection.label)

    val gridState = rememberLazyGridState()

    fun loadFirstPage(objectId: String) {
        isLoadingInitial = true
        isLoadingMore = false
        items = emptyList()
        hasMore = false
        totalMatches = 0
        SonosMonitor.browseLibraryPage(
            speakerIp = selectedSpeakerIp,
            objectId = objectId,
            startingIndex = 0,
            requestedCount = PAGE_SIZE,
        ) { page ->
            items = page.items
            totalMatches = page.totalMatches
            hasMore = page.hasMore
            isLoadingInitial = false
        }
    }

    fun loadNextPage() {
        if (isLoadingInitial || isLoadingMore || !hasMore) return
        val nextStart = items.size
        isLoadingMore = true
        SonosMonitor.browseLibraryPage(
            speakerIp = selectedSpeakerIp,
            objectId = currentBrowseEntry.objectId,
            startingIndex = nextStart,
            requestedCount = PAGE_SIZE,
        ) { page ->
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

    LaunchedEffect(activeSection, navStack.size, selectedSpeakerIp) {
        loadFirstPage(currentBrowseEntry.objectId)
        gridState.scrollToItem(0)
    }

    LaunchedEffect(feedbackMessage) {
        if (feedbackMessage != null) {
            delay(2400L)
            feedbackMessage = null
        }
    }

    LaunchedEffect(selectedSpeakerIp) {
        while (true) {
            miniState = SonosMonitor.getSpeakerMiniState(selectedSpeakerIp)
            delay(1500L)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LibBg)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        onUserInteraction()
                    }
                }
            },
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
            // Left Rail
            Column(
                modifier = Modifier
                    .width(220.dp)
                    .fillMaxHeight()
                    .background(LibRailBg)
                    .padding(horizontal = 16.dp, vertical = 22.dp),
            ) {
                Text(
                    text = "MUSIC LIBRARY",
                    color = LibTextSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.4.sp,
                    modifier = Modifier.padding(horizontal = 10.dp),
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(LibAccent),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Sonos",
                        color = LibTextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }

                Spacer(modifier = Modifier.height(22.dp))

                SonosLibrarySection.entries.forEach { section ->
                    val selected = section == activeSection
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) LibRailSelectedBg else Color.Transparent)
                            .clickable {
                                navStack.clear()
                                activeSection = section
                            }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .height(18.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (selected) LibAccent else Color.Transparent),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = section.label,
                            color = if (selected) LibTextPrimary else LibTextSecondary,
                            fontSize = 15.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Right Main Pane + Bottom Mini-Bar
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                // Top Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (navStack.isNotEmpty()) {
                        Surface(
                            onClick = {
                                if (navStack.isNotEmpty()) navStack.removeAt(navStack.lastIndex)
                            },
                            shape = RoundedCornerShape(18.dp),
                            color = LibCardBg,
                            border = BorderStroke(1.dp, LibBorder),
                            modifier = Modifier.padding(end = 12.dp),
                        ) {
                            Text(
                                text = "← Back",
                                color = LibTextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }

                    Text(
                        text = currentBrowseEntry.title,
                        color = LibTextPrimary,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )

                    if (totalMatches > 0) {
                        Text(
                            text = "$totalMatches items",
                            color = LibTextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(end = 14.dp),
                        )
                    }

                    Surface(
                        onClick = onOpenSpeakerPicker,
                        shape = RoundedCornerShape(22.dp),
                        color = LibCardBg,
                        border = BorderStroke(1.dp, LibBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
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
                                text = if (selectedSpeakerName.isNotBlank()) {
                                    "$selectedSpeakerName ▾"
                                } else {
                                    "Choose a speaker ▾"
                                },
                                color = LibTextPrimary,
                                fontSize = 14.sp,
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
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(LibRailSelectedBg)
                            .border(1.dp, LibBorder, CircleShape),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close Music Library",
                            tint = LibTextPrimary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                // Main Grid
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                ) {
                    when {
                        isLoadingInitial -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(color = LibAccent)
                            }
                        }

                        items.isEmpty() -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "No ${currentBrowseEntry.title} found on Sonos.",
                                    color = LibTextSecondary,
                                    fontSize = 16.sp,
                                )
                            }
                        }

                        else -> {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = 156.dp),
                                state = gridState,
                                contentPadding = PaddingValues(bottom = 20.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                itemsIndexed(
                                    items = items,
                                    key = { index, item -> "${item.id}_$index" },
                                ) { index, item ->
                                    if (hasMore && index >= items.size - 8) {
                                        LaunchedEffect(items.size) {
                                            loadNextPage()
                                        }
                                    }
                                    SonosLibraryCard(
                                        item = item,
                                        onClick = {
                                            if (item.uri.isBlank() && item.isContainer) {
                                                navStack.add(BrowseNavEntry(item.id, item.title))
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

                                if (isLoadingMore) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 16.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            CircularProgressIndicator(
                                                color = LibAccent,
                                                modifier = Modifier.size(28.dp),
                                                strokeWidth = 2.5.dp,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Brief Playback Feedback Toast
                    androidx.compose.animation.AnimatedVisibility(
                        visible = feedbackMessage != null,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 14.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = LibCardBg,
                            border = BorderStroke(1.dp, LibAccent),
                            shadowElevation = 8.dp,
                        ) {
                            Text(
                                text = feedbackMessage.orEmpty(),
                                color = LibTextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                            )
                        }
                    }
                }

                // Bottom Mini-Bar (driven by the same live MediaMonitor state as Now Playing)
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
                    onPrev = {
                        val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp ?: return@SonosMiniPlayerBar
                        Thread { SonosMonitor.prev(SonosMonitor.resolveCoordinatorIp(ip)) }.start()
                    },
                    onPlayPause = {
                        val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp ?: return@SonosMiniPlayerBar
                        SonosMonitor.togglePlayPause(ip)
                    },
                    onNext = {
                        val ip = effectiveMiniState?.ip?.takeIf { it.isNotBlank() } ?: selectedSpeakerIp ?: return@SonosMiniPlayerBar
                        Thread { SonosMonitor.next(SonosMonitor.resolveCoordinatorIp(ip)) }.start()
                    },
                )
            }
        }
    }
}

@Composable
private fun SonosLibraryCard(
    item: SonosMonitor.BrowseItem,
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
            .background(LibCardBg)
            .border(1.dp, LibBorder, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(10.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(LibRailSelectedBg),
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
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_music),
                    contentDescription = null,
                    tint = Color(0xFF8B9498),
                    modifier = Modifier.size(40.dp),
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = item.title,
            color = LibTextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 18.sp,
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = item.subtitle.ifBlank { "Sonos" },
            color = LibTextSecondary,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
    onPrev: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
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

    Surface(
        color = LibMiniBarBg,
        border = BorderStroke(1.dp, LibBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (durationMs > 0L) {
                val fraction = (displayPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(LibBorder),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(fraction)
                            .background(LibAccent),
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenNowPlaying)
                    .padding(vertical = 2.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(LibRailSelectedBg),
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
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = miniState?.title?.takeIf { it.isNotBlank() } ?: "Ready to play",
                        color = LibTextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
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
                        fontSize = 12.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            IconButton(onClick = onPrev, modifier = Modifier.size(44.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_skip_previous),
                    contentDescription = "Previous",
                    tint = LibTextPrimary,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(LibAccent)
                    .clickable(onClick = onPlayPause),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(
                        if (miniState?.isPlaying == true) R.drawable.ic_pause else R.drawable.ic_play
                    ),
                    contentDescription = if (miniState?.isPlaying == true) "Pause" else "Play",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            IconButton(onClick = onNext, modifier = Modifier.size(44.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_skip_next),
                    contentDescription = "Next",
                    tint = LibTextPrimary,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            IconButton(
                onClick = onOpenNowPlaying,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(LibRailSelectedBg)
                    .border(1.dp, LibBorder, CircleShape),
            ) {
                    Text(
                        text = "⤢",
                        color = LibTextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
