package com.portalhacks.frame

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Fetches and caches synced LRC / plain-text lyrics from https://lrclib.net/api/get.
 * UTF-8 safe for Devanagari / Hindi and other non-Latin scripts.
 */
object LyricsClient {

    private const val TAG = "LyricsClient"
    private const val BASE_URL = "https://lrclib.net/api/get"
    private const val MAX_CACHE_ENTRIES = 40
    private const val MAX_RESPONSE_BYTES = 512 * 1024

    data class LyricLine(
        val timeMs: Long,
        val text: String,
    )

    data class LyricsResult(
        val syncedLines: List<LyricLine> = emptyList(),
        val plainLines: List<String> = emptyList(),
        val instrumental: Boolean = false,
        val notFound: Boolean = false,
    ) {
        val isSynced: Boolean get() = syncedLines.isNotEmpty()
        val isEmpty: Boolean get() = !instrumental && syncedLines.isEmpty() && plainLines.isEmpty()
    }

    private val lrcLineTimestampRegex = Regex("""\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val cacheLock = Any()
    private val memoryCache = object : LinkedHashMap<String, LyricsResult>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricsResult>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Portal-Lyrics").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun buildCacheKey(artist: String, title: String, album: String): String {
        return "${artist.trim().lowercase()}|${title.trim().lowercase()}|${album.trim().lowercase()}"
    }

    fun getCached(artist: String, title: String, album: String): LyricsResult? {
        val key = buildCacheKey(artist, title, album)
        synchronized(cacheLock) {
            return memoryCache[key]
        }
    }

    internal fun putCacheForTest(artist: String, title: String, album: String, result: LyricsResult) {
        val key = buildCacheKey(artist, title, album)
        synchronized(cacheLock) {
            memoryCache[key] = result
        }
    }

    internal fun clearCache() {
        synchronized(cacheLock) {
            memoryCache.clear()
        }
    }

    /**
     * Parses LRC-formatted synced lyrics into sorted [LyricLine] entries.
     * Supports `[mm:ss.xx]`, `[mm:ss.xxx]`, `[mm:ss]`, and multiple timestamps per line.
     * Preserves UTF-8 characters (including Hindi / Devanagari).
     */
    fun parseLrc(rawLrc: String?): List<LyricLine> {
        if (rawLrc.isNullOrBlank()) return emptyList()
        val out = ArrayList<LyricLine>()
        for (rawLine in rawLrc.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val matches = lrcLineTimestampRegex.findAll(line).toList()
            if (matches.isEmpty()) continue
            val text = line.replace(lrcLineTimestampRegex, "").trim()
            if (text.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: continue
                val sec = m.groupValues[2].toLongOrNull() ?: continue
                val fracRaw = m.groupValues[3]
                val ms = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val timeMs = (min * 60_000L) + (sec * 1000L) + ms
                out.add(LyricLine(timeMs = timeMs, text = text))
            }
        }
        out.sortBy { it.timeMs }
        return out
    }

    /**
     * Returns the index of the active lyric line for [positionMs], or `-1` if [lines] is empty
     * or playback hasn't reached the first timestamp yet.
     */
    fun findActiveLineIndex(lines: List<LyricLine>, positionMs: Long): Int {
        if (lines.isEmpty() || positionMs < lines.first().timeMs) return -1
        var lo = 0
        var hi = lines.size - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    internal fun parseResponseJson(jsonBody: String): LyricsResult {
        val obj = JSONObject(jsonBody)
        val instrumental = obj.optBoolean("instrumental", false)
        val rawSynced = if (obj.isNull("syncedLyrics")) "" else obj.optString("syncedLyrics", "")
        val rawPlain = if (obj.isNull("plainLyrics")) "" else obj.optString("plainLyrics", "")
        val synced = parseLrc(rawSynced)
        val plain = if (synced.isEmpty() && rawPlain.isNotBlank()) {
            rawPlain.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        } else {
            emptyList()
        }
        return LyricsResult(
            syncedLines = synced,
            plainLines = plain,
            instrumental = instrumental,
            notFound = !instrumental && synced.isEmpty() && plain.isEmpty(),
        )
    }

    internal fun buildRequestUrl(
        artist: String,
        title: String,
        album: String,
        durationSec: Int,
    ): String {
        val params = ArrayList<String>(4)
        params.add("artist_name=${URLEncoder.encode(artist.trim(), "UTF-8")}")
        params.add("track_name=${URLEncoder.encode(title.trim(), "UTF-8")}")
        if (album.isNotBlank()) {
            params.add("album_name=${URLEncoder.encode(album.trim(), "UTF-8")}")
        }
        if (durationSec > 0) {
            params.add("duration=$durationSec")
        }
        return "$BASE_URL?${params.joinToString("&")}"
    }

    fun fetchLyrics(
        artist: String,
        title: String,
        album: String = "",
        durationSec: Int = 0,
        onResult: (LyricsResult) -> Unit,
    ) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) {
            mainHandler.post { onResult(LyricsResult(notFound = true)) }
            return
        }
        val key = buildCacheKey(cleanArtist, cleanTitle, album)
        synchronized(cacheLock) {
            memoryCache[key]?.let { cached ->
                mainHandler.post { onResult(cached) }
                return
            }
        }
        executor.execute {
            val result = fetchLyricsSync(cleanArtist, cleanTitle, album, durationSec)
            if (result != null) {
                synchronized(cacheLock) {
                    memoryCache[key] = result
                }
                mainHandler.post { onResult(result) }
            } else {
                // Transient network error: do not cache permanently so retry can succeed.
                mainHandler.post { onResult(LyricsResult(notFound = true)) }
            }
        }
    }

    private fun fetchLyricsSync(
        artist: String,
        title: String,
        album: String,
        durationSec: Int,
    ): LyricsResult? {
        var conn: HttpURLConnection? = null
        return try {
            val urlStr = buildRequestUrl(artist, title, album, durationSec)
            if (!urlStr.startsWith("https://")) return null
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Charset", "utf-8")
                setRequestProperty("User-Agent", "PortalFrame/1.0 (https://github.com/portalhacks/frame)")
            }
            val code = conn.responseCode
            when {
                code in 200..299 -> {
                    val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        val sb = StringBuilder()
                        val buf = CharArray(4096)
                        var total = 0
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_RESPONSE_BYTES) return null
                            sb.append(buf, 0, n)
                        }
                        sb.toString()
                    }
                    parseResponseJson(body)
                }
                code == HttpURLConnection.HTTP_NOT_FOUND -> {
                    LyricsResult(notFound = true)
                }
                else -> {
                    Log.d(TAG, "lrclib HTTP $code for '$title' - '$artist'")
                    null
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "lrclib fetch failed for '$title': ${e.message}")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }
}
