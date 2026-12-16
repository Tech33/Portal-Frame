package com.portalhacks.frame

import android.content.Context
import android.util.Log
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches curated Chromecast Backdrop Archive wallpapers for Guest / Privacy Mode,
 * caching the JSON locally for 7 days and falling back to bundled assets offline.
 */
object ChromecastBackdropSource {
    private const val TAG = "ChromecastBackdrop"
    const val ARCHIVE_URL = "https://raw.githubusercontent.com/dconnolly/chromecast-backgrounds/master/backgrounds.json"
    private const val CACHE_FILE = "chromecast_backdrop_cache.json"
    const val CACHE_TTL_MS = 7L * 86_400_000L

    private val BUNDLED_FALLBACKS = listOf(
        "slides/01_canyon.jpg",
        "slides/02_coast.jpg",
        "slides/03_forest.jpg",
        "slides/04_peaks.jpg",
        "slides/05_valley.jpg",
    )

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
                if (url.isEmpty()) continue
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
        return list.shuffled()
    }

    @JvmStatic
    fun offlineFallbackSlides(): List<Slide> =
        BUNDLED_FALLBACKS.map { Slide(id = it, caption = null) }

    fun fetch(ctx: Context, nowMs: Long = System.currentTimeMillis()): List<Slide> {
        val cacheFile = File(ctx.cacheDir, CACHE_FILE)
        if (cacheFile.exists() && (nowMs - cacheFile.lastModified()) < CACHE_TTL_MS) {
            val cached = parseJson(cacheFile.readText())
            if (cached.isNotEmpty()) return cached
        }
        try {
            val conn = (URL(ARCHIVE_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 10_000
            }
            try {
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val parsed = parseJson(body)
                    if (parsed.isNotEmpty()) {
                        cacheFile.writeText(body)
                        return parsed
                    }
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Network fetch failed, checking stale cache: ${e.message}")
        }
        if (cacheFile.exists()) {
            val stale = parseJson(cacheFile.readText())
            if (stale.isNotEmpty()) return stale
        }
        return offlineFallbackSlides()
    }
}
