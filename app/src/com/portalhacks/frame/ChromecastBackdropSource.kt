package com.portalhacks.frame

import android.content.Context
import android.util.Log
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches curated Chromecast Backdrop Archive wallpapers for Guest / Privacy Mode
 * and as the automatic fallback when no user albums are configured or all albums
 * are disabled. Caches the JSON locally for 7 days and falls back to bundled
 * landscape assets only when offline / fetch fails.
 */
object ChromecastBackdropSource {
    private const val TAG = "ChromecastBackdrop"
    const val ARCHIVE_URL = "https://raw.githubusercontent.com/dconnolly/chromecast-backgrounds/master/backgrounds.json"
    const val DECK_SOURCE_ID = "chromecast://backdrop"
    private const val CACHE_FILE = "chromecast_backdrop_cache.json"
    const val CACHE_TTL_MS = 7L * 86_400_000L

    private val BUNDLED_FALLBACKS = listOf(
        "slides/01_canyon.jpg",
        "slides/02_hills.jpg",
        "slides/03_forest.jpg",
        "slides/04_waterfall.jpg",
        "slides/05_valley.jpg",
    )

    data class Result(
        val slides: List<Slide>,
        val isChromecast: Boolean,
        val source: String,
        val error: String? = null,
    )

    /** Optional hook for unit/Robolectric tests to avoid live network calls. */
    @Volatile
    internal var fetcherOverride: ((Context) -> Result)? = null

    /** Optional seam for unit tests to stub the HTTP GET (returns status code to response body). */
    @Volatile
    internal var httpGetOverride: (() -> Pair<Int, String>)? = null

    @JvmStatic
    fun sizeBackdropUrl(rawUrl: String): String {
        val clean = rawUrl.trim()
        if (clean.contains("lh3.googleusercontent.com") && !clean.contains("=w")) {
            return "$clean=w1280-h800-no"
        }
        return clean
    }

    @JvmStatic
    fun parseJson(json: String): List<Slide> {
        val list = mutableListOf<Slide>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url", "").trim()
                if (url.isEmpty() || !url.startsWith("https://", ignoreCase = true)) continue
                val author = obj.optString("author", "").trim()
                val location = obj.optString("location", "").trim()
                val caption = listOf(location, author).filter { it.isNotEmpty() }.joinToString(" • ").ifEmpty { null }
                list.add(
                    Slide(
                        id = sizeBackdropUrl(url),
                        caption = caption,
                        location = location.ifEmpty { null },
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse backdrop JSON: ${e.message}")
        }
        return list
    }

    @JvmStatic
    fun offlineFallbackSlides(): List<Slide> =
        BUNDLED_FALLBACKS.map { Slide(id = it, caption = null) }

    fun fetch(ctx: Context, nowMs: Long = System.currentTimeMillis()): List<Slide> =
        fetchWithStatus(ctx, nowMs).slides

    fun fetchWithStatus(ctx: Context, nowMs: Long = System.currentTimeMillis()): Result {
        fetcherOverride?.let { return it(ctx) }
        val cacheFile = File(ctx.cacheDir, CACHE_FILE)
        if (cacheFile.exists() && (nowMs - cacheFile.lastModified()) < CACHE_TTL_MS) {
            val cached = runCatching { parseJson(cacheFile.readText()) }.getOrDefault(emptyList())
            if (cached.isNotEmpty()) {
                Log.i(TAG, "Loaded ${cached.size} Chromecast backdrop slides from fresh cache")
                return Result(slides = cached, isChromecast = true, source = "cache")
            }
        }
        var lastError: String? = null
        try {
            val httpResp: Pair<Int, String> = httpGetOverride?.let { it() } ?: run {
                val conn = (URL(ARCHIVE_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 10_000
                }
                try {
                    val code = conn.responseCode
                    val body = if (code in 200..299) {
                        conn.inputStream.bufferedReader().use { it.readText() }
                    } else {
                        ""
                    }
                    code to body
                } finally {
                    conn.disconnect()
                }
            }
            val (code, body) = httpResp
            if (code in 200..299) {
                val parsed = parseJson(body)
                if (parsed.isNotEmpty()) {
                    runCatching { cacheFile.writeText(body) }
                    Log.i(TAG, "Fetched ${parsed.size} Chromecast backdrop slides from network")
                    return Result(slides = parsed, isChromecast = true, source = "network")
                }
                lastError = "empty_archive"
            } else {
                lastError = "http_$code"
                Log.w(TAG, "Chromecast backdrop HTTP $code")
            }
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "Network fetch failed, checking stale cache: $lastError")
        }
        if (cacheFile.exists()) {
            val stale = runCatching { parseJson(cacheFile.readText()) }.getOrDefault(emptyList())
            if (stale.isNotEmpty()) {
                Log.i(TAG, "Loaded ${stale.size} Chromecast backdrop slides from stale cache")
                return Result(slides = stale, isChromecast = true, source = "stale_cache", error = lastError)
            }
        }
        Log.w(TAG, "Falling back to bundled slides (error=${lastError ?: "unknown"})")
        return Result(
            slides = offlineFallbackSlides(),
            isChromecast = false,
            source = "bundled",
            error = lastError ?: "unavailable",
        )
    }
}
