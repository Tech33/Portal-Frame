package com.portalhacks.frame

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.LinkedHashSet
import java.util.regex.Pattern

/**
 * Fetches photos from a public Google Photos *shared album* link by scraping the
 * share page (the official Library API was deprecated 2025-03-31). The page
 * embeds each media item as a JS array; we segment by media item and, per item,
 * pull the thumbnail URL, classify photo-vs-video, and read the capture date.
 *
 * Unofficial — can break if Google changes the page format. Callers should fall
 * back to bundled images when this returns empty.
 */
internal object GooglePhotosSource : PhotoProvider {

    override val displayName = "Google Photos"

    override fun matches(url: String): Boolean =
        url.startsWith("https://photos.app.goo.gl/") ||
            url.startsWith("https://photos.google.com/share/")

    private const val TAG = "PortalFrame"
    private const val IMG_PARAM = "=s2560-k-no"

    // Start of each media item: ["<AF1Qip mediaKey>",["https://lh3...
    private val ITEM: Pattern = Pattern.compile(
        "\\[\"AF1Qip[A-Za-z0-9_\\-]+\",\\[\"https://lh3\\.googleusercontent\\.com/",
    )

    // First thumbnail (base url, width, height) within an item.
    private val THUMB: Pattern = Pattern.compile(
        "\"(https://lh3\\.googleusercontent\\.com/[^\"]+?)\",(\\d{2,5}),(\\d{2,5})",
    )

    // Capture time (ms) , "mediaId" , tzOffset(ms) — tzOffset can be 0 (UTC/GMT, 1 digit) up to +/-14h (8-9 digits).
    private val DATE: Pattern = Pattern.compile(
        ",(\\d{13}),\"[A-Za-z0-9_\\-]+\",(-?\\d{1,9})[,\\]]",
    )

    // Relaxed capture time when mediaId or tzOffset is empty or null.
    private val DATE_RELAXED: Pattern = Pattern.compile(
        ",(\\d{13}),(?:\"[^\"]*\"|null),(-?\\d{1,9}|null)[,\\]]",
    )

    // Fallback: any 13-digit epoch-ms timestamp in the item array (e.g. upload timestamp).
    private val ANY_EPOCH_MS: Pattern = Pattern.compile(
        ",(\\d{13})(?=[,\\]])",
    )

    private const val MIN_VALID_TS_MS = 315_532_800_000L // 1980-01-01T00:00:00Z
    private const val MAX_VALID_TS_MS = 4_102_444_800_000L // 2100-01-01T00:00:00Z
    private const val MAX_TZ_OFFSET_MS = 50_400_000L // +14h max UTC offset

    // The only reliable POSITIVE video signal: a transcoded download URL on this
    // host. The earlier heuristics (absence of EXIF/filesize, "video-only"
    // metadata keys) were false-positives that discarded ~95% of a large mixed
    // album as "videos" — see isVideo().
    private const val VIDEO_MARKER = "video-downloads.googleusercontent.com"

    private val SHARE_URL: Pattern = Pattern.compile(
        "(https://photos\\.google\\.com/share/[A-Za-z0-9_\\-]+\\?key=[A-Za-z0-9_\\-]+)",
    )

    // Album name from Open Graph or standard <title> tags.
    private val OG_TITLE_META: Pattern = Pattern.compile(
        """<meta[^>]+(?:property|name)=["'](?:og:title|title|twitter:title)["'][^>]+content=["']([^"']*)["']""",
        Pattern.CASE_INSENSITIVE
    )
    private val OG_TITLE_META_REV: Pattern = Pattern.compile(
        """<meta[^>]+content=["']([^"']*)["'][^>]+(?:property|name)=["'](?:og:title|title|twitter:title)["']""",
        Pattern.CASE_INSENSITIVE
    )
    private val HTML_TITLE: Pattern = Pattern.compile(
        """<title>([^<]+)</title>""",
        Pattern.CASE_INSENSITIVE
    )

    @Throws(Exception::class)
    override fun fetch(shareUrl: String): Album {
        var (html, resolvedShareUrl) = httpGet(shareUrl)
        var title = parseTitle(html)
        var slides = parse(html, title)
        if (slides.isEmpty()) {
            val sm = SHARE_URL.matcher(html)
            if (sm.find()) {
                val longUrl = sm.group(1)!!.replace("\\u003d", "=").replace("\\/", "/")
                Log.i(TAG, "following embedded share url: $longUrl")
                val (nextHtml, nextUrl) = httpGet(longUrl)
                html = nextHtml
                resolvedShareUrl = nextUrl
                if (title.isEmpty()) title = parseTitle(html)
                slides = parse(html, title)
            }
        }

        // Paginate beyond the initial ~300-photo HTML limit via batchexecute
        val allById = LinkedHashMap<String, Slide>(slides.size)
        for (s in slides) allById[s.id] = s
        paginateBatchexecute(resolvedShareUrl, html, title, allById)

        val sortedSlides = SlideshowController.sortByCaptureDescending(allById.values.toList())
        Log.i(TAG, "Google Photos album: ${sortedSlides.size} photos, title='$title'")
        return Album(title, sortedSlides)
    }

    private const val MAX_BATCHEXECUTE_PAGES = 100
    private const val RPC_ID = "snAcKc"
    private const val RPC_URL = "https://photos.google.com/_/PhotosUi/data/batchexecute?rpcids=$RPC_ID"
    private val CANONICAL: Pattern = Pattern.compile(
        "<link\\s+rel=\"canonical\"\\s+href=\"([^\"]+)\"",
    )
    private val SHARE_ID_AND_KEY: Pattern = Pattern.compile(
        "https://photos\\.google\\.com/share/([A-Za-z0-9_\\-]+)(?:\\?key=([A-Za-z0-9_\\-]+))?",
    )
    private val SHARE_PATH: Pattern = Pattern.compile("/share/([A-Za-z0-9_\\-]+)")
    private val KEY_PARAM: Pattern = Pattern.compile("[?&]key=([A-Za-z0-9_\\-]+)")
    private val CONTINUATION_TOKEN: Pattern = Pattern.compile(
        ",\"([A-Za-z0-9_\\-+=]{24,})\"(?:,null|,\\[|\\])",
    )

    private fun paginateBatchexecute(
        resolvedShareUrl: String,
        initialHtml: String,
        title: String,
        allById: LinkedHashMap<String, Slide>,
    ) {
        val canonicalMatcher = CANONICAL.matcher(initialHtml)
        val shareUrl = if (canonicalMatcher.find()) {
            canonicalMatcher.group(1)!!.replace("&amp;", "&")
        } else {
            resolvedShareUrl
        }
        val pathM = SHARE_PATH.matcher(shareUrl)
        val albumId = if (pathM.find()) pathM.group(1) else null
        val keyM = KEY_PARAM.matcher(shareUrl)
        var authKey = if (keyM.find()) keyM.group(1) else null
        if (authKey == null) {
            val fallbackKeyM = KEY_PARAM.matcher(resolvedShareUrl)
            if (fallbackKeyM.find()) authKey = fallbackKeyM.group(1)
        }
        if (albumId.isNullOrBlank() || authKey.isNullOrBlank()) return

        var token: String? = null
        val seenTokens = HashSet<String>()
        var page = 0
        while (page < MAX_BATCHEXECUTE_PAGES) {
            if (token != null && !seenTokens.add(token)) break
            page++
            try {
                val rawResp = postBatchexecute(albumId, authKey, token)
                val (payload, nextToken) = extractSnAcKcPayloadAndNextToken(rawResp)
                val pageSlides = parse(payload, title)
                var added = 0
                for (s in pageSlides) {
                    if (!allById.containsKey(s.id)) {
                        allById[s.id] = s
                        added++
                    }
                }
                Log.i(TAG, "batchexecute snAcKc page $page: +$added photos (total=${allById.size}, hasNext=${nextToken != null})")
                if ((token != null && added == 0) || nextToken.isNullOrEmpty()) break
                token = nextToken
            } catch (e: Exception) {
                Log.w(TAG, "batchexecute pagination stopped at page $page: ${e.message}")
                break
            }
        }
    }

    internal fun extractSnAcKcPayloadAndNextToken(body: String): Pair<String, String?> {
        val start = body.indexOf('[')
        if (start < 0) throw IOException("Unexpected album paging response")
        val outer = org.json.JSONArray(body.substring(start).trim())
        var payload: String? = null
        for (i in 0 until outer.length()) {
            val entry = outer.optJSONArray(i) ?: continue
            if (entry.length() > 2 && entry.optString(0) == "wrb.fr" && entry.optString(1) == RPC_ID) {
                val p = entry.optString(2, "")
                if (p.isNotEmpty()) {
                    payload = p
                    break
                }
            }
        }
        if (payload == null) throw IOException("Album paging returned no photos")
        val inner = org.json.JSONArray(payload)
        val nextTok = if (inner.length() > 2 && inner.opt(2) is String) {
            inner.optString(2).takeIf { it.isNotEmpty() }
        } else null
        return payload to nextTok
    }

    internal fun extractContinuationToken(payload: String): String? {
        // For initial HTML, scope strictly to the ds:1 AF_initDataCallback block (never footer scripts).
        val ds1Start = payload.indexOf("key: 'ds:1'")
        val scoped = if (ds1Start >= 0) {
            val ds1End = payload.indexOf("</script>", ds1Start).takeIf { it > ds1Start } ?: payload.length
            payload.substring(ds1Start, ds1End)
        } else {
            payload
        }
        val lastPhotoIdx = scoped.lastIndexOf("lh3.googleusercontent.com")
        val tail = if (lastPhotoIdx >= 0) {
            scoped.substring(lastPhotoIdx, minOf(scoped.length, lastPhotoIdx + 16_384))
        } else {
            scoped.substring(maxOf(0, scoped.length - 16_384))
        }
        val afterItems = Pattern.compile("\\]\\],\"([A-Za-z0-9_\\-+=]{16,})\"").matcher(tail)
        if (afterItems.find()) {
            val candidate = afterItems.group(1)
            if (candidate != null && !candidate.startsWith("AF1Qip") && !candidate.startsWith("https")) {
                return candidate
            }
        }
        if (ds1Start < 0) {
            val m = CONTINUATION_TOKEN.matcher(tail)
            while (m.find()) {
                val candidate = m.group(1) ?: continue
                if (!candidate.startsWith("AF1Qip") && !candidate.startsWith("https")) {
                    return candidate
                }
            }
        }
        return null
    }

    internal fun unescapeBatchexecutePayload(raw: String): String {
        return raw
            .replace("\\\"", "\"")
            .replace("\\\\/", "/")
            .replace("\\/", "/")
            .replace("\\u003d", "=")
            .replace("\\u0026", "&")
    }

    @Throws(IOException::class)
    private fun postBatchexecute(albumId: String, authKey: String, pageToken: String?): String {
        val innerArg = org.json.JSONArray().apply {
            put(albumId)
            put(pageToken ?: org.json.JSONObject.NULL)
            put(org.json.JSONObject.NULL)
            put(authKey)
        }.toString()
        val fReq = org.json.JSONArray().put(
            org.json.JSONArray().put(
                org.json.JSONArray().apply {
                    put(RPC_ID)
                    put(innerArg)
                    put(org.json.JSONObject.NULL)
                    put("generic")
                }
            )
        ).toString()
        val body = "f.req=" + java.net.URLEncoder.encode(fReq, "UTF-8")
        val c = (URL(RPC_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
            setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
        }
        try {
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val bis = BufferedInputStream(c.inputStream)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = bis.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            return out.toString("UTF-8")
        } finally {
            c.disconnect()
        }
    }

    private fun parseTitle(html: String): String {
        var raw = ""
        var m = OG_TITLE_META.matcher(html)
        if (m.find()) {
            raw = m.group(1) ?: ""
        } else {
            m = OG_TITLE_META_REV.matcher(html)
            if (m.find()) {
                raw = m.group(1) ?: ""
            } else {
                val tm = HTML_TITLE.matcher(html)
                if (tm.find()) {
                    raw = tm.group(1) ?: ""
                }
            }
        }
        var t = raw
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("""\s*[-–|]\s*Google Photos.*$""", RegexOption.IGNORE_CASE), "")
            .trim()
        // The generic site title isn't an album name.
        if (t.equals("Google Photos", ignoreCase = true) ||
            t.equals("Photos", ignoreCase = true) ||
            t.equals("Shared Album", ignoreCase = true)) {
            return ""
        }
        return t
    }

    /**
     * Extract actual quoted string literals from a JS/JSON item array without ever matching
     * unquoted array syntax between closing and opening quotes (e.g. `,0,1794174977781,[`).
     */
    private fun extractQuotedStrings(item: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        val n = item.length
        while (i < n) {
            if (item[i] == '"') {
                val sb = StringBuilder()
                i++
                var closed = false
                while (i < n) {
                    val ch = item[i]
                    if (ch == '\\' && i + 1 < n) {
                        val next = item[i + 1]
                        when (next) {
                            'n', 't' -> sb.append(' ')
                            'r' -> {}
                            '"', '\\', '/' -> sb.append(next)
                            'u' -> {
                                if (i + 5 < n) {
                                    val code = item.substring(i + 2, i + 6).toIntOrNull(16)
                                    if (code != null) {
                                        sb.append(code.toChar())
                                        i += 4
                                    }
                                }
                            }
                            else -> sb.append(next)
                        }
                        i += 2
                    } else if (ch == '"') {
                        closed = true
                        i++
                        break
                    } else {
                        sb.append(ch)
                        i++
                    }
                }
                if (closed && sb.isNotEmpty()) {
                    out.add(sb.toString())
                }
            } else {
                i++
            }
        }
        return out
    }

    internal fun extractItemCaption(item: String): String? {
        for (raw in extractQuotedStrings(item)) {
            if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) continue
            val clean = Slide.sanitizeCaption(raw) ?: continue
            // Require multi-word human caption text so internal JSON keys/tokens never leak as captions.
            if (clean.length in 3..80 && clean.contains(' ')) {
                return clean
            }
        }
        return null
    }

    internal fun parse(html: String, title: String = ""): List<Slide> {
        val out = ArrayList<Slide>()
        val seen: MutableSet<String> = LinkedHashSet()

        val starts = ArrayList<Int>()
        val im = ITEM.matcher(html)
        while (im.find()) {
            starts.add(im.start())
        }
        var videos = 0
        for (k in starts.indices) {
            val s = starts[k]
            val e = if (k + 1 < starts.size) starts[k + 1] else html.length
            val item = html.substring(s, e)

            val tm = THUMB.matcher(item)
            if (!tm.find()) {
                continue
            }
            val w = tm.group(2)!!.toInt()
            val h = tm.group(3)!!.toInt()
            if (w < 256 || h < 256) {
                continue
            }

            if (isVideo(item)) {
                videos++
                continue
            }

            var base = tm.group(1)!!
            val eq = base.indexOf('=')
            if (eq > 0) {
                base = base.substring(0, eq)
            }
            base = base.replace("\\/", "/")
            if (!seen.add(base)) {
                continue
            }
            val tms = captureMillis(item)
            val ams = addedMillis(item, tms)
            val caption = extractItemCaption(item)
            out.add(Slide(base + IMG_PARAM, caption, tms, h > w, location = null, addedMs = ams))
        }
        if (videos > 0) {
            Log.i(TAG, "skipped $videos video(s)")
        }
        return out
    }

    /**
     * Treat a media item as a video only on the reliable positive signal — a
     * transcoded `video-downloads` URL. We deliberately do NOT infer "video" from
     * the absence of EXIF/filesize or from "unexpected" metadata keys: those
     * heuristics false-positived on most photos of a large mixed album and dropped
     * them. A video whose marker is lazy-loaded (absent here) just shows its still
     * poster frame, which is fine for a photo frame.
     */
    private fun isVideo(item: String): Boolean = item.contains(VIDEO_MARKER)

    /**
     * Capture instant in epoch millis, shifted by the photo's timezone offset so
     * the value reads as the local wall clock when formatted in UTC. Returns
     * [Slide.NO_DATE] when the item carries no timestamp.
     */
    internal fun captureMillis(item: String): Long {
        val dm = DATE.matcher(item)
        if (dm.find()) {
            try {
                val t = dm.group(1)!!.toLong()
                val tz = dm.group(2)!!.toLong()
                if (t in MIN_VALID_TS_MS..MAX_VALID_TS_MS && kotlin.math.abs(tz) <= MAX_TZ_OFFSET_MS) {
                    return t + tz
                }
            } catch (_: NumberFormatException) {
            }
        }
        val drm = DATE_RELAXED.matcher(item)
        if (drm.find()) {
            try {
                val t = drm.group(1)!!.toLong()
                val tzGroup = drm.group(2)
                val tz = if (tzGroup == null || tzGroup == "null") 0L else tzGroup.toLong()
                if (t in MIN_VALID_TS_MS..MAX_VALID_TS_MS && kotlin.math.abs(tz) <= MAX_TZ_OFFSET_MS) {
                    return t + tz
                }
            } catch (_: NumberFormatException) {
            }
        }
        val am = ANY_EPOCH_MS.matcher(item)
        while (am.find()) {
            try {
                val t = am.group(1)!!.toLong()
                if (t in MIN_VALID_TS_MS..MAX_VALID_TS_MS) {
                    return t
                }
            } catch (_: NumberFormatException) {
            }
        }
        return Slide.NO_DATE
    }

    /**
     * Best-effort album-upload / server-added timestamp in epoch millis. When an item contains
     * both an EXIF capture timestamp and a later upload timestamp (e.g. `,0,1794174977781,[`),
     * returns the newest valid timestamp so "Recently Added" can surface newly shared old photos.
     */
    internal fun addedMillis(item: String, fallbackCaptureMs: Long = Slide.NO_DATE): Long {
        var count = 0
        var newest = Slide.NO_DATE
        val am = ANY_EPOCH_MS.matcher(item)
        while (am.find()) {
            try {
                val t = am.group(1)!!.toLong()
                if (t in MIN_VALID_TS_MS..MAX_VALID_TS_MS) {
                    count++
                    if (newest == Slide.NO_DATE || t > newest) {
                        newest = t
                    }
                }
            } catch (_: NumberFormatException) {
            }
        }
        if (count >= 2 && newest != Slide.NO_DATE) {
            return newest
        }
        return if (fallbackCaptureMs != Slide.NO_DATE) fallbackCaptureMs else newest
    }

    // Cap how much of the share page we'll buffer: it's normally a few MB, but for large
    // albums (1500+ items) it can be 20-30 MB.
    private const val MAX_HTML_BYTES = 32 * 1024 * 1024

    @Throws(Exception::class)
    private fun httpGet(urlStr: String?): Pair<String, String> {
        if (urlStr == null || !urlStr.startsWith("https://")) {
            throw IOException("refusing non-HTTPS album URL")
        }
        var c: HttpURLConnection? = null
        try {
            c = URL(urlStr).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = true
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.setRequestProperty("User-Agent", ImageLoader.UA)
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            val code = c.responseCode
            Log.i(TAG, "album http $code -> ${c.url}")
            val `in` = BufferedInputStream(c.inputStream)
            val bos = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var n: Int
            var total = 0
            while (`in`.read(buf).also { n = it } != -1) {
                total += n
                if (total > MAX_HTML_BYTES) {
                    `in`.close()
                    throw IOException("album page exceeds $MAX_HTML_BYTES bytes")
                }
                bos.write(buf, 0, n)
            }
            `in`.close()
            return bos.toString("UTF-8") to c.url.toString()
        } finally {
            c?.disconnect()
        }
    }
}
