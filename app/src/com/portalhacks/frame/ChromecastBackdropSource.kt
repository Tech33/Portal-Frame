package com.portalhacks.frame

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Fetches curated Chromecast Backdrop Archive wallpapers for Guest / Privacy Mode
 * and as the automatic fallback when no user albums are configured or all albums
 * are disabled.
 *
 * Tiered fallback chain:
 *  1. Chromecast Backdrop Archive (fresh cache -> network -> stale cache), minus dead 403/404/410 URLs
 *  2. Bing Daily Wallpaper Archive (fresh cache -> network -> stale cache)
 *  3. Bundled landscape assets (`slides/01_canyon.jpg` .. `05_valley.jpg`)
 */
object ChromecastBackdropSource {
    private const val TAG = "ChromecastBackdrop"
    const val ARCHIVE_URL = "https://raw.githubusercontent.com/dconnolly/chromecast-backgrounds/master/backgrounds.json"
    const val BING_ARCHIVE_URL = "https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=8&mkt=en-US"
    const val DECK_SOURCE_ID = "chromecast://backdrop"
    private const val CACHE_FILE = "chromecast_backdrop_cache.json"
    private const val BING_CACHE_FILE = "bing_backdrop_cache.json"
    private const val DEAD_URLS_FILE = "chromecast_dead_urls.txt"
    const val CACHE_TTL_MS = 7L * 86_400_000L
    const val BING_CACHE_TTL_MS = 24L * 3_600_000L
    private const val MAX_DEAD_URLS = 1000

    private val BUNDLED_FALLBACKS = listOf(
        "slides/01_canyon.jpg",
        "slides/02_hills.jpg",
        "slides/03_forest.jpg",
        "slides/04_waterfall.jpg",
        "slides/05_valley.jpg",
    )

    private val deadUrlsLock = Any()
    private val deadUrlsCache: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    @Volatile private var deadUrlsLoadedForDir: String? = null

    data class Result(
        val slides: List<Slide>,
        val isChromecast: Boolean,
        val source: String,
        val error: String? = null,
    )

    /** Optional hook for unit/Robolectric tests to avoid live network calls. */
    @Volatile
    internal var fetcherOverride: ((Context) -> Result)? = null

    /** Optional seam for unit tests to stub the Chromecast HTTP GET (status code to body). */
    @Volatile
    internal var httpGetOverride: (() -> Pair<Int, String>)? = null

    /** Optional seam for unit tests to stub the Bing HTTP GET (status code to body). */
    @Volatile
    internal var bingHttpGetOverride: (() -> Pair<Int, String>)? = null

    @JvmStatic
    fun sizeBackdropUrl(rawUrl: String): String {
        val clean = rawUrl.trim()
        val alreadySized = clean.contains("=w") ||
            clean.contains("/s1920-") ||
            clean.contains("-w1920-") ||
            clean.contains("-w1280-")
        if (clean.contains("lh3.googleusercontent.com") && !alreadySized) {
            return "$clean=w1280-h800-no"
        }
        return clean
    }

    @JvmStatic
    @JvmOverloads
    fun parseJson(json: String, deadUrls: Set<String> = emptySet()): List<Slide> {
        val list = mutableListOf<Slide>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url", "").trim()
                if (url.isEmpty() || !url.startsWith("https://", ignoreCase = true)) continue
                val sized = sizeBackdropUrl(url)
                if (deadUrls.contains(sized) || deadUrls.contains(url)) continue
                val author = obj.optString("author", "").trim()
                val location = obj.optString("location", "").trim()
                val caption = listOf(location, author).filter { it.isNotEmpty() }.joinToString(" • ").ifEmpty { null }
                list.add(
                    Slide(
                        id = sized,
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
    @JvmOverloads
    fun parseBingJson(json: String, deadUrls: Set<String> = emptySet()): List<Slide> {
        val list = mutableListOf<Slide>()
        try {
            val root = JSONObject(json)
            val arr = root.optJSONArray("images") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawUrl = obj.optString("url", "").trim()
                if (rawUrl.isEmpty()) continue
                val fullUrl = when {
                    rawUrl.startsWith("https://", ignoreCase = true) -> rawUrl
                    rawUrl.startsWith("/") -> "https://www.bing.com$rawUrl"
                    else -> continue
                }
                if (deadUrls.contains(fullUrl)) continue
                val title = obj.optString("title", "").trim()
                val copyright = obj.optString("copyright", "").trim()
                val caption = listOf(title, copyright)
                    .filter { it.isNotEmpty() }
                    .joinToString(" • ")
                    .ifEmpty { null }
                list.add(
                    Slide(
                        id = fullUrl,
                        caption = caption,
                        location = title.ifEmpty { null },
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse Bing backdrop JSON: ${e.message}")
        }
        return list
    }

    fun loadDeadUrls(ctx: Context): Set<String> {
        val dirPath = ctx.cacheDir.absolutePath
        if (deadUrlsLoadedForDir == dirPath) {
            return HashSet(deadUrlsCache)
        }
        synchronized(deadUrlsLock) {
            if (deadUrlsLoadedForDir != dirPath) {
                deadUrlsCache.clear()
                val f = File(ctx.cacheDir, DEAD_URLS_FILE)
                if (f.exists()) {
                    runCatching {
                        f.readLines()
                            .map { it.trim() }
                            .filter { it.startsWith("https://", ignoreCase = true) }
                            .takeLast(MAX_DEAD_URLS)
                            .forEach { deadUrlsCache.add(it) }
                    }
                }
                deadUrlsLoadedForDir = dirPath
            }
            return HashSet(deadUrlsCache)
        }
    }

    fun markDeadUrl(ctx: Context, url: String) {
        val clean = url.trim()
        if (!clean.startsWith("https://", ignoreCase = true)) return
        loadDeadUrls(ctx)
        synchronized(deadUrlsLock) {
            if (!deadUrlsCache.add(clean)) return
            if (deadUrlsCache.size > MAX_DEAD_URLS) {
                val trim = deadUrlsCache.toList().takeLast(MAX_DEAD_URLS)
                deadUrlsCache.clear()
                deadUrlsCache.addAll(trim)
            }
            runCatching {
                File(ctx.cacheDir, DEAD_URLS_FILE).writeText(deadUrlsCache.joinToString("\n"))
            }
        }
        Log.i(TAG, "Blacklisted dead backdrop URL (${deadUrlsCache.size} total): ${clean.take(100)}")
    }

    fun clearDeadUrls(ctx: Context) {
        synchronized(deadUrlsLock) {
            deadUrlsCache.clear()
            deadUrlsLoadedForDir = ctx.cacheDir.absolutePath
            runCatching { File(ctx.cacheDir, DEAD_URLS_FILE).delete() }
        }
    }

    @JvmStatic
    fun offlineFallbackSlides(): List<Slide> =
        BUNDLED_FALLBACKS.map { Slide(id = it, caption = null) }

    fun fetch(ctx: Context, nowMs: Long = System.currentTimeMillis()): List<Slide> =
        fetchWithStatus(ctx, nowMs).slides

    private fun httpGet(urlStr: String): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
        }
        return try {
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

    private fun fetchBingSlides(
        ctx: Context,
        deadUrls: Set<String>,
        nowMs: Long,
    ): List<Slide> {
        val cacheFile = File(ctx.cacheDir, BING_CACHE_FILE)
        if (cacheFile.exists() && (nowMs - cacheFile.lastModified()) < BING_CACHE_TTL_MS) {
            val cached = runCatching { parseBingJson(cacheFile.readText(), deadUrls) }.getOrDefault(emptyList())
            if (cached.isNotEmpty()) {
                Log.i(TAG, "Loaded ${cached.size} Bing fallback slides from fresh cache")
                return cached
            }
        }
        try {
            val (code, body) = bingHttpGetOverride?.let { it() } ?: httpGet(BING_ARCHIVE_URL)
            if (code in 200..299) {
                val parsed = parseBingJson(body, deadUrls)
                if (parsed.isNotEmpty()) {
                    runCatching { cacheFile.writeText(body) }
                    Log.i(TAG, "Fetched ${parsed.size} Bing fallback slides from network")
                    return parsed
                }
            } else {
                Log.w(TAG, "Bing fallback HTTP $code")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Bing fallback fetch failed: ${e.message ?: e.javaClass.simpleName}")
        }
        if (cacheFile.exists()) {
            val stale = runCatching { parseBingJson(cacheFile.readText(), deadUrls) }.getOrDefault(emptyList())
            if (stale.isNotEmpty()) {
                Log.i(TAG, "Loaded ${stale.size} Bing fallback slides from stale cache")
                return stale
            }
        }
        return emptyList()
    }

    fun fetchWithStatus(ctx: Context, nowMs: Long = System.currentTimeMillis()): Result {
        fetcherOverride?.let { return it(ctx) }
        val deadUrls = loadDeadUrls(ctx)
        val cacheFile = File(ctx.cacheDir, CACHE_FILE)
        if (cacheFile.exists() && (nowMs - cacheFile.lastModified()) < CACHE_TTL_MS) {
            val cached = runCatching { parseJson(cacheFile.readText(), deadUrls) }.getOrDefault(emptyList())
            if (cached.isNotEmpty()) {
                Log.i(TAG, "Loaded ${cached.size} Chromecast backdrop slides from fresh cache (pruned=${deadUrls.size})")
                return Result(slides = cached, isChromecast = true, source = "cache")
            }
        }
        var lastError: String? = null
        try {
            val (code, body) = httpGetOverride?.let { it() } ?: httpGet(ARCHIVE_URL)
            if (code in 200..299) {
                val parsed = parseJson(body, deadUrls)
                if (parsed.isNotEmpty()) {
                    runCatching { cacheFile.writeText(body) }
                    Log.i(TAG, "Fetched ${parsed.size} Chromecast backdrop slides from network (pruned=${deadUrls.size})")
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
            val stale = runCatching { parseJson(cacheFile.readText(), deadUrls) }.getOrDefault(emptyList())
            if (stale.isNotEmpty()) {
                Log.i(TAG, "Loaded ${stale.size} Chromecast backdrop slides from stale cache (pruned=${deadUrls.size})")
                return Result(slides = stale, isChromecast = true, source = "stale_cache", error = lastError)
            }
        }
        // Tier 2: Bing Daily Wallpaper fallback before falling back to bundled assets.
        val bingSlides = fetchBingSlides(ctx, deadUrls, nowMs)
        if (bingSlides.isNotEmpty()) {
            Log.i(TAG, "Using ${bingSlides.size} Bing Daily Wallpaper fallback slides (castError=${lastError ?: "none"})")
            return Result(
                slides = bingSlides,
                isChromecast = true,
                source = "bing_fallback",
                error = lastError,
            )
        }
        // Tier 3: Bundled landscape JPEGs.
        Log.w(TAG, "Falling back to bundled slides (error=${lastError ?: "unknown"})")
        return Result(
            slides = offlineFallbackSlides(),
            isChromecast = false,
            source = "bundled",
            error = lastError ?: "unavailable",
        )
    }
}
