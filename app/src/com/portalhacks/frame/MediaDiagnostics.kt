package com.portalhacks.frame

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded, zero-bitmap-retention ring-buffer tracer for playback arbitration,
 * Sonos UPnP polling, Android MediaController events, and Cover Flow transitions.
 *
 * Safe for 300+ days continuous operation (strictly capped at [MAX_EVENTS]).
 */
object MediaDiagnostics {

    internal const val MAX_EVENTS = 100

    data class TraceEvent(
        val seq: Long,
        val timestampMs: Long,
        val component: String,
        val action: String,
        val detail: String,
    )

    private val seqGen = AtomicLong(0L)
    private val lock = Any()
    private val events = ArrayDeque<TraceEvent>(MAX_EVENTS + 1)

    // Counters for quick health checks without scanning the whole trace
    private val mediaUpdates = AtomicLong(0L)
    private val mediaClears = AtomicLong(0L)
    private val sonosPolls = AtomicLong(0L)
    private val sonosDefers = AtomicLong(0L)
    private val sonosQueueFetches = AtomicLong(0L)
    private val sonosQueueErrors = AtomicLong(0L)
    private val coverFlowTransitions = AtomicLong(0L)
    private val coverFlowStaleDrops = AtomicLong(0L)

    @Volatile
    private var lastStateFingerprint: String = ""

    @Volatile
    private var lastDeferReason: String = ""

    @Volatile
    private var lastCoverFlowSnapshot: String = ""

    @Volatile
    var coverFlowDiagnosticsProvider: (() -> JSONObject)? = null

    fun record(component: String, action: String, detail: String = "") {
        val cleanComp = component.trim().ifEmpty { "Unknown" }
        val cleanAct = action.trim().ifEmpty { "event" }
        val cleanDetail = detail.trim().take(240)
        synchronized(lock) {
            val seq = seqGen.incrementAndGet()
            events.addFirst(
                TraceEvent(
                    seq = seq,
                    timestampMs = System.currentTimeMillis(),
                    component = cleanComp,
                    action = cleanAct,
                    detail = cleanDetail,
                )
            )
            while (events.size > MAX_EVENTS) {
                events.removeLast()
            }
        }
    }

    /** Records a MediaMonitor state transition only when meaningful fields change (suppresses 1s elapsed ticks). */
    fun recordMediaStateTransition(state: MediaMonitor.State, origin: MediaMonitor.PlaybackOrigin) {
        mediaUpdates.incrementAndGet()
        val fp = "${state.isPlaying}|${state.source}|${state.subLabel}|${state.title}|${state.artist}|${state.trackUri}|$origin"
        if (fp == lastStateFingerprint) return
        lastStateFingerprint = fp
        lastDeferReason = ""
        val uriShort = state.trackUri.take(64)
        record(
            component = "MediaMonitor",
            action = if (state.isPlaying) "playing" else "paused_or_idle",
            detail = "src='${state.source}' sub='${state.subLabel}' title='${state.title}' origin=$origin vol=${state.volume} uri='$uriShort'"
        )
    }

    fun recordMediaClear(reason: String) {
        mediaClears.incrementAndGet()
        lastStateFingerprint = ""
        record("MediaMonitor", "clear", reason)
    }

    fun recordSonosPoll() {
        sonosPolls.incrementAndGet()
    }

    fun recordSonosDefer(reason: String) {
        sonosDefers.incrementAndGet()
        if (reason != lastDeferReason) {
            lastDeferReason = reason
            record("SonosMonitor", "defer", reason)
        }
    }

    fun clearSonosDefer() {
        lastDeferReason = ""
    }

    fun recordSonosQueueFetch(count: Int, trackNum: Int, error: Boolean = false) {
        sonosQueueFetches.incrementAndGet()
        if (error) {
            sonosQueueErrors.incrementAndGet()
            record("SonosMonitor", "queue_error", "trackNum=$trackNum")
        } else {
            record("SonosMonitor", "queue_fetch", "trackNum=$trackNum items=$count")
        }
    }

    fun recordCoverFlowTransition(action: String, detail: String, staleDrop: Boolean = false) {
        coverFlowTransitions.incrementAndGet()
        if (staleDrop) coverFlowStaleDrops.incrementAndGet()
        lastCoverFlowSnapshot = "$action: $detail"
        record("CoverFlow", action, detail)
    }

    fun getEvents(limit: Int = MAX_EVENTS): List<TraceEvent> = synchronized(lock) {
        events.take(limit.coerceIn(1, MAX_EVENTS))
    }

    fun getLatestSummary(): String = synchronized(lock) {
        val top = events.peekFirst() ?: return "none"
        "${top.component}.${top.action}: ${top.detail}".take(160)
    }

    fun resetForTest() {
        synchronized(lock) {
            events.clear()
        }
        seqGen.set(0L)
        mediaUpdates.set(0L)
        mediaClears.set(0L)
        sonosPolls.set(0L)
        sonosDefers.set(0L)
        sonosQueueFetches.set(0L)
        sonosQueueErrors.set(0L)
        coverFlowTransitions.set(0L)
        coverFlowStaleDrops.set(0L)
        lastStateFingerprint = ""
        lastDeferReason = ""
        lastCoverFlowSnapshot = ""
    }

    fun buildDiagnosticsJson(coverFlowSummary: JSONObject? = null): JSONObject {
        val state = MediaMonitor.currentState
        val origin = MediaMonitor.classifySource(state.source, state.packageName)
        val ctrl = MediaMonitor.activeController
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

        val mediaJson = JSONObject()
            .put("isPlaying", state.isPlaying)
            .put("title", state.title)
            .put("artist", state.artist)
            .put("album", state.album)
            .put("source", state.source)
            .put("subLabel", state.subLabel)
            .put("groupLabel", state.groupLabel)
            .put("audioQuality", state.audioQuality)
            .put("trackUri", state.trackUri)
            .put("volume", state.volume)
            .put("elapsedSec", state.elapsedSec)
            .put("durationSec", state.durationSec)
            .put("origin", origin.name)
            .put("hasArt", state.art != null)
            .put("listenerConnected", MediaMonitor.isListenerConnected)
            .put("activeControllerPkg", ctrl?.packageName ?: "")
            .put("activeControllerState", ctrl?.playbackState?.state ?: -1)
            .put("recentTracksCount", MediaMonitor.getRecentTracks().size)

        val sonosJson = SonosMonitor.buildDiagnosticsJson()

        val countersJson = JSONObject()
            .put("mediaUpdates", mediaUpdates.get())
            .put("mediaClears", mediaClears.get())
            .put("sonosPolls", sonosPolls.get())
            .put("sonosDefers", sonosDefers.get())
            .put("sonosQueueFetches", sonosQueueFetches.get())
            .put("sonosQueueErrors", sonosQueueErrors.get())
            .put("coverFlowTransitions", coverFlowTransitions.get())
            .put("coverFlowStaleDrops", coverFlowStaleDrops.get())

        val eventsArr = JSONArray()
        for (ev in getEvents(MAX_EVENTS)) {
            eventsArr.put(
                JSONObject()
                    .put("seq", ev.seq)
                    .put("ts", ev.timestampMs)
                    .put("time", fmt.format(Date(ev.timestampMs)))
                    .put("component", ev.component)
                    .put("action", ev.action)
                    .put("detail", ev.detail)
            )
        }

        return JSONObject()
            .put("status", "ok")
            .put("generatedAtMs", System.currentTimeMillis())
            .put("lastDeferReason", lastDeferReason)
            .put("lastCoverFlow", lastCoverFlowSnapshot)
            .put("mediaState", mediaJson)
            .put("sonos", sonosJson)
            .put("sendspin", SendspinManager.buildDiagnosticsJson())
            .put("coverFlow", coverFlowSummary ?: coverFlowDiagnosticsProvider?.invoke() ?: JSONObject())
            .put("counters", countersJson)
            .put("events", eventsArr)
    }
}
