package com.portalhacks.frame

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure Kotlin state machine managing Cover Flow right-wing upcoming Sonos queue state,
 * cross-source AirPlay <-> Sonos cache invalidation, async epoch cancellation, and
 * wing visibility calculation.
 *
 * Extracted from SlideshowController so transition sequences (`Sonos -> AirPlay -> Sonos`,
 * deep queue offsets, stale async callbacks, retry limits) are 100% unit-testable on the JVM.
 */
class CoverFlowQueueCoordinator {

    data class WingVisibility(
        val hasLeft1: Boolean,
        val hasLeft2: Boolean,
        val hasLeft3: Boolean,
        val hasRight1: Boolean,
        val hasRight2: Boolean,
        val hasRight3: Boolean,
    )

    sealed class FetchDirective {
        /** Stream is AirPlay, Line-In, non-Sonos, or stopped — clear all right-wing upcoming cards. */
        data class ClearRightWings(val epoch: Int, val reason: String) : FetchDirective()
        /** Cache already valid or fetch in flight — reuse current [nextQueueItems]. */
        object ReuseCurrent : FetchDirective()
        /** Issue a Sonos UPnP upcoming-queue browse under [epoch] and [cacheKey]. */
        data class FetchQueue(val epoch: Int, val cacheKey: String) : FetchDirective()
    }

    var queueTrackKey: String = ""
        private set
    var queueLoading: Boolean = false
        private set
    var queueEpoch: Int = 0
        private set
    var queueRetries: Int = 0
        private set
    var queueRetryKey: String = ""
        private set
    var nextQueueItems: List<SonosMonitor.BrowseItem> = emptyList()
        private set
    var lastAllowRightQueue: Boolean = false
        private set
    var lastWingVisibility: WingVisibility = WingVisibility(false, false, false, false, false, false)
        private set

    fun buildTrackKey(title: String, artist: String): String =
        "${title.trim().lowercase()}|${artist.trim().lowercase()}"

    fun buildQueueCacheKey(state: MediaMonitor.State): String {
        val trackKey = buildTrackKey(state.title, state.artist)
        return "$trackKey|${state.subLabel.trim().lowercase()}|${state.trackUri.trim()}"
    }

    /**
     * Determines whether right-wing Sonos queue cards are allowed for this playback state.
     * AirPlay (`x-sonos-vli:` or `subLabel` containing `AirPlay`), Line-In, TV, and non-Sonos sources return false.
     */
    fun isRightQueueAllowed(
        state: MediaMonitor.State,
        isSonosSource: Boolean,
        hasSonosSpeakers: Boolean,
    ): Boolean {
        return isSonosSource &&
            state.title.trim().isNotEmpty() &&
            hasSonosSpeakers &&
            !SonosMonitor.isVirtualLineInUri(state.trackUri) &&
            !state.subLabel.contains("AirPlay", ignoreCase = true) &&
            !state.subLabel.contains("Line-In", ignoreCase = true)
    }

    fun evaluate(
        state: MediaMonitor.State,
        isSonosSource: Boolean,
        hasSonosSpeakers: Boolean,
    ): FetchDirective {
        val allowRight = isRightQueueAllowed(state, isSonosSource, hasSonosSpeakers)
        lastAllowRightQueue = allowRight
        if (!allowRight) {
            val wasNonEmpty = nextQueueItems.isNotEmpty() || queueTrackKey.isNotEmpty() || queueLoading
            queueEpoch++
            queueTrackKey = ""
            queueRetryKey = ""
            queueRetries = 0
            queueLoading = false
            nextQueueItems = emptyList()
            val reason = when {
                !isSonosSource -> "non_sonos(${state.source})"
                !hasSonosSpeakers -> "no_sonos_speakers"
                SonosMonitor.isVirtualLineInUri(state.trackUri) || state.subLabel.contains("AirPlay", ignoreCase = true) ->
                    "virtual_line_in(${state.subLabel})"
                else -> "idle_or_line_in"
            }
            if (wasNonEmpty) {
                MediaDiagnostics.recordCoverFlowTransition("clear_right_wings", "epoch=$queueEpoch reason=$reason")
            }
            return FetchDirective.ClearRightWings(queueEpoch, reason)
        }

        val cacheKey = buildQueueCacheKey(state)
        if (cacheKey != queueTrackKey && !queueLoading) {
            if (cacheKey != queueRetryKey) {
                queueRetryKey = cacheKey
                queueRetries = 0
            }
            queueTrackKey = cacheKey
            queueLoading = true
            val epoch = ++queueEpoch
            MediaDiagnostics.recordCoverFlowTransition(
                "fetch_queue",
                "epoch=$epoch key='${state.title}' sub='${state.subLabel}' retries=$queueRetries"
            )
            return FetchDirective.FetchQueue(epoch, cacheKey)
        }
        return FetchDirective.ReuseCurrent
    }

    /**
     * Applies an asynchronous `browseUpcomingQueue` callback. Returns `false` if [epoch] is stale
     * (e.g. user switched back to AirPlay while Sonos browse was in flight) and should be dropped.
     */
    fun onBrowseResult(
        epoch: Int,
        currentTitle: String,
        activeQueueTrackNumber: Int,
        items: List<SonosMonitor.BrowseItem>,
    ): Boolean {
        if (epoch != queueEpoch) {
            MediaDiagnostics.recordCoverFlowTransition(
                "stale_drop",
                "callbackEpoch=$epoch activeEpoch=$queueEpoch items=${items.size}",
                staleDrop = true
            )
            return false
        }
        queueLoading = false
        nextQueueItems = sliceUpcomingItems(currentTitle, activeQueueTrackNumber, items)
        if (nextQueueItems.isEmpty() && queueRetries < 2) {
            // Allow transient empty result after AirPlay -> Sonos switch to retry cleanly on next poll
            queueRetries++
            queueTrackKey = ""
            MediaDiagnostics.recordCoverFlowTransition(
                "empty_retry_armed",
                "epoch=$epoch retry=$queueRetries trackNum=$activeQueueTrackNumber items=${items.size}"
            )
        } else {
            MediaDiagnostics.recordCoverFlowTransition(
                "queue_resolved",
                "epoch=$epoch trackNum=$activeQueueTrackNumber fetched=${items.size} upcoming=${nextQueueItems.size}"
            )
        }
        return true
    }

    fun sliceUpcomingItems(
        currentTitle: String,
        activeQueueTrackNumber: Int,
        items: List<SonosMonitor.BrowseItem>,
    ): List<SonosMonitor.BrowseItem> {
        if (items.isEmpty()) return emptyList()
        val cleanTitle = currentTitle.trim()
        val curIdx = when {
            activeQueueTrackNumber > 0 -> items.indexOfFirst { it.trackNumber == activeQueueTrackNumber }
            else -> -1
        }.let { idx ->
            if (idx >= 0) idx
            else items.indexOfFirst { cleanTitle.isNotEmpty() && it.title.equals(cleanTitle, ignoreCase = true) }
        }
        return when {
            curIdx >= 0 -> items.drop(curIdx + 1).take(3)
            activeQueueTrackNumber > 0 && items.isNotEmpty() -> items.drop(1).take(3)
            else -> emptyList()
        }
    }

    fun computeWingVisibility(leftThumbsPresent: List<Boolean>): WingVisibility {
        val w = WingVisibility(
            hasLeft1 = leftThumbsPresent.getOrElse(0) { false },
            hasLeft2 = leftThumbsPresent.getOrElse(1) { false },
            hasLeft3 = leftThumbsPresent.getOrElse(2) { false },
            hasRight1 = nextQueueItems.getOrNull(0) != null,
            hasRight2 = nextQueueItems.getOrNull(1) != null,
            hasRight3 = nextQueueItems.getOrNull(2) != null,
        )
        lastWingVisibility = w
        return w
    }

    fun reset() {
        queueEpoch++
        queueTrackKey = ""
        queueRetryKey = ""
        queueRetries = 0
        queueLoading = false
        nextQueueItems = emptyList()
        lastAllowRightQueue = false
        lastWingVisibility = WingVisibility(false, false, false, false, false, false)
    }

    fun toDiagnosticsJson(): JSONObject {
        val nextArr = JSONArray()
        for (item in nextQueueItems) {
            nextArr.put("${item.trackNumber}: ${item.title}")
        }
        return JSONObject()
            .put("epoch", queueEpoch)
            .put("loading", queueLoading)
            .put("retries", queueRetries)
            .put("allowRightQueue", lastAllowRightQueue)
            .put("cacheKey", queueTrackKey)
            .put("nextQueueCount", nextQueueItems.size)
            .put("nextTitles", nextArr)
            .put(
                "visibleWings",
                JSONObject()
                    .put("left1", lastWingVisibility.hasLeft1)
                    .put("left2", lastWingVisibility.hasLeft2)
                    .put("left3", lastWingVisibility.hasLeft3)
                    .put("right1", lastWingVisibility.hasRight1)
                    .put("right2", lastWingVisibility.hasRight2)
                    .put("right3", lastWingVisibility.hasRight3)
            )
    }
}
