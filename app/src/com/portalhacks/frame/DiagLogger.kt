package com.portalhacks.frame

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight, toggleable background diagnostic logger with a size-capped rolling JSONL
 * file in [Context.getFilesDir] and optional batched HTTPS POST uploads.
 *
 * Designed for development/field debugging without ever blocking audio or UI threads.
 * Only structured metadata (timestamp, category, event name, short sanitized summary)
 * should be passed to [log] — never sensitive user content.
 */
object DiagLogger {
    private const val TAG = "DiagLogger"
    const val LOG_FILE_NAME = "diag_events.jsonl"
    const val MAX_LOG_BYTES = 2 * 1024 * 1024 // 2 MB cap
    private const val TRIM_TARGET_RATIO = 0.75
    const val UPLOAD_INTERVAL_MS = 60_000L
    private const val MAX_BACKOFF_MS = 10 * 60_000L
    private const val MAX_BATCH_LINES = 200
    private const val MAX_DETAIL_LEN = 240
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 4_000

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var logFileOverride: File? = null

    @Volatile
    private var maxBytesOverride: Int = MAX_LOG_BYTES

    @Volatile
    private var enabledOverride: Boolean? = null

    @Volatile
    private var uploadUrlOverride: String? = null

    /** Optional transport override for unit tests; returns true if upload succeeded. */
    @Volatile
    internal var uploaderOverride: ((url: String, payload: String) -> Boolean)? = null

    private val fileLock = Any()
    private val pendingUploadLines = ArrayDeque<String>(MAX_BATCH_LINES + 1)
    private val uploadStarted = AtomicBoolean(false)
    private val failureCount = AtomicInteger(0)
    private val nextUploadAllowedMs = AtomicLong(0L)

    @Volatile
    var lastUploadStatus: String = "Idle (no uploads yet)"
        private set

    data class LogStats(
        val fileExists: Boolean,
        val sizeBytes: Long,
        val eventCount: Int,
        val lastUploadStatus: String,
    )

    private val isoFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
    }

    @Volatile
    private var executor: ScheduledExecutorService = createExecutor()

    private fun createExecutor(): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "portal-diag-logger").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }

    @JvmStatic
    fun init(context: Context) {
        val app = context.applicationContext
        appCtx = app
        if (uploadStarted.compareAndSet(false, true)) {
            schedulePeriodicUpload()
        }
        log("DiagLogger", "init", "enabled=${isEnabled(app)} hasUploadUrl=${getUploadUrl(app).isNotEmpty()}")
    }

    private fun isDebuggable(context: Context?): Boolean = try {
        val ctx = context ?: return false
        (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    } catch (_: Exception) {
        false
    }

    @JvmStatic
    fun isEnabled(context: Context? = appCtx): Boolean {
        enabledOverride?.let { return it }
        val ctx = context ?: return false
        val defaultEnabled = isDebuggable(ctx)
        return try {
            val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            prefs.getBoolean(ConfigReceiver.KEY_DIAG_LOGGING_ENABLED, defaultEnabled)
        } catch (_: Exception) {
            defaultEnabled
        }
    }

    @JvmStatic
    fun getUploadUrl(context: Context? = appCtx): String {
        uploadUrlOverride?.let { return it }
        val ctx = context ?: return ""
        return try {
            val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            val raw = prefs.getString(ConfigReceiver.KEY_DIAG_UPLOAD_URL, "")?.trim().orEmpty()
            if (isValidUploadUrl(raw)) raw else ""
        } catch (_: Exception) {
            ""
        }
    }

    @JvmStatic
    fun isValidUploadUrl(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return trimmed.startsWith("https://", ignoreCase = true)
    }

    @JvmStatic
    fun computeBackoffMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0L
        val shift = (consecutiveFailures - 1).coerceIn(0, 4)
        return (UPLOAD_INTERVAL_MS * (1L shl shift)).coerceAtMost(MAX_BACKOFF_MS)
    }

    @JvmStatic
    @JvmOverloads
    fun log(
        category: String,
        event: String,
        detail: String = "",
        urgent: Boolean = false,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        if (!isEnabled()) return
        val cleanCat = sanitizeField(category, 32).ifEmpty { "App" }
        val cleanEvent = sanitizeField(event, 48).ifEmpty { "event" }
        val cleanDetail = sanitizeField(detail, MAX_DETAIL_LEN)
        val line = buildJsonLine(timestampMs, cleanCat, cleanEvent, cleanDetail)
        runCatching {
            executor.execute {
                appendLineInternal(line)
                enqueueForUploadInternal(line)
                if (urgent) {
                    flushUploadInternal(nowMs = System.currentTimeMillis())
                }
            }
        }
    }

    @JvmStatic
    fun getLogFile(context: Context? = appCtx): File? {
        logFileOverride?.let { return it }
        val ctx = context ?: return null
        return File(ctx.filesDir, LOG_FILE_NAME)
    }

    @JvmStatic
    fun readRecentLines(maxLines: Int = 100): List<String> {
        val file = getLogFile() ?: return emptyList()
        return synchronized(fileLock) {
            if (!file.exists()) return emptyList()
            runCatching {
                file.readLines(Charsets.UTF_8).takeLast(maxLines.coerceAtLeast(1))
            }.getOrDefault(emptyList())
        }
    }

    @JvmStatic
    fun setEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(ConfigReceiver.KEY_DIAG_LOGGING_ENABLED, enabled).apply()
        if (enabled) {
            log("DiagLogger", "enabled_via_settings", "enabled=true")
        }
    }

    @JvmStatic
    fun setUploadUrl(context: Context, rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isNotEmpty() && !isValidUploadUrl(trimmed)) {
            return false
        }
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(ConfigReceiver.KEY_DIAG_UPLOAD_URL, trimmed).apply()
        if (trimmed.isEmpty()) {
            lastUploadStatus = "Upload URL not set"
        } else {
            failureCount.set(0)
            nextUploadAllowedMs.set(0L)
            lastUploadStatus = "Ready (HTTPS configured)"
        }
        return true
    }

    @JvmStatic
    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }

    @JvmStatic
    fun getLogStats(context: Context? = appCtx): LogStats {
        val file = getLogFile(context) ?: return LogStats(false, 0L, 0, lastUploadStatus)
        return synchronized(fileLock) {
            if (!file.exists()) {
                LogStats(false, 0L, 0, lastUploadStatus)
            } else {
                val size = file.length()
                val lines = runCatching {
                    var count = 0
                    file.forEachLine(Charsets.UTF_8) { if (it.isNotBlank()) count++ }
                    count
                }.getOrDefault(0)
                LogStats(true, size, lines, lastUploadStatus)
            }
        }
    }

    @JvmStatic
    fun flushUploadAsync(onComplete: ((success: Boolean, status: String) -> Unit)? = null) {
        val url = getUploadUrl()
        if (!isValidUploadUrl(url)) {
            lastUploadStatus = "Set an HTTPS upload URL first"
            onComplete?.invoke(false, lastUploadStatus)
            return
        }
        runCatching {
            executor.execute {
                val ok = flushUploadInternal(nowMs = System.currentTimeMillis(), bypassBackoff = true)
                onComplete?.invoke(ok, lastUploadStatus)
            }
        }.onFailure { err ->
            lastUploadStatus = "Error: ${err.message ?: "executor failed"}"
            onComplete?.invoke(false, lastUploadStatus)
        }
    }

    internal fun flushUploadNow(nowMs: Long = System.currentTimeMillis()): Boolean {
        return flushUploadInternal(nowMs, bypassBackoff = false)
    }

    internal fun appendLineSync(
        category: String,
        event: String,
        detail: String = "",
        timestampMs: Long = System.currentTimeMillis(),
    ): String {
        val cleanCat = sanitizeField(category, 32).ifEmpty { "App" }
        val cleanEvent = sanitizeField(event, 48).ifEmpty { "event" }
        val cleanDetail = sanitizeField(detail, MAX_DETAIL_LEN)
        val line = buildJsonLine(timestampMs, cleanCat, cleanEvent, cleanDetail)
        appendLineInternal(line)
        enqueueForUploadInternal(line)
        return line
    }

    private fun buildJsonLine(tsMs: Long, cat: String, ev: String, detail: String): String {
        val iso = isoFormat.get()?.format(Date(tsMs)) ?: tsMs.toString()
        return JSONObject()
            .put("ts", iso)
            .put("tsMs", tsMs)
            .put("cat", cat)
            .put("ev", ev)
            .put("detail", detail)
            .toString()
    }

    private fun sanitizeField(value: String, maxLen: Int): String =
        value.replace('\n', ' ').replace('\r', ' ').trim().take(maxLen)

    private fun appendLineInternal(line: String) {
        val file = getLogFile() ?: return
        val maxBytes = maxBytesOverride.coerceAtLeast(256)
        val entryBytes = (line + "\n").toByteArray(Charsets.UTF_8)
        synchronized(fileLock) {
            runCatching {
                file.parentFile?.mkdirs()
                val existingLen = if (file.exists()) file.length() else 0L
                if (existingLen + entryBytes.size > maxBytes) {
                    trimFileToTarget(file, maxBytes, entryBytes.size)
                }
                file.appendBytes(entryBytes)
            }.onFailure {
                Log.w(TAG, "appendLineInternal failed: ${it.message}")
            }
        }
    }

    private fun trimFileToTarget(file: File, maxBytes: Int, incomingBytes: Int) {
        if (!file.exists()) return
        val targetBytes = ((maxBytes * TRIM_TARGET_RATIO).toInt() - incomingBytes).coerceAtLeast(0)
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        if (lines.isEmpty()) {
            file.writeText("")
            return
        }
        val kept = ArrayDeque<String>()
        var totalBytes = 0
        for (i in lines.indices.reversed()) {
            val line = lines[i]
            val sz = line.toByteArray(Charsets.UTF_8).size + 1
            if (totalBytes + sz > targetBytes) break
            kept.addFirst(line)
            totalBytes += sz
        }
        val content = if (kept.isEmpty()) "" else kept.joinToString("\n", postfix = "\n")
        file.writeText(content, Charsets.UTF_8)
    }

    private fun enqueueForUploadInternal(line: String) {
        if (getUploadUrl().isEmpty()) return
        synchronized(pendingUploadLines) {
            pendingUploadLines.addLast(line)
            while (pendingUploadLines.size > MAX_BATCH_LINES) {
                pendingUploadLines.removeFirst()
            }
        }
    }

    private fun schedulePeriodicUpload() {
        runCatching {
            executor.scheduleWithFixedDelay(
                { flushUploadInternal(System.currentTimeMillis()) },
                UPLOAD_INTERVAL_MS,
                UPLOAD_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun flushUploadInternal(nowMs: Long, bypassBackoff: Boolean = false): Boolean {
        val url = getUploadUrl()
        if (!isValidUploadUrl(url)) {
            lastUploadStatus = "Set an HTTPS upload URL first"
            return false
        }
        if (!bypassBackoff && nowMs < nextUploadAllowedMs.get()) return false
        val batch: List<String> = synchronized(pendingUploadLines) {
            if (pendingUploadLines.isEmpty()) {
                if (bypassBackoff) {
                    val tail = readRecentLines(MAX_BATCH_LINES)
                    if (tail.isEmpty()) {
                        lastUploadStatus = "No log events to send"
                        return false
                    }
                    tail
                } else {
                    return false
                }
            } else {
                pendingUploadLines.toList()
            }
        }
        val arr = JSONArray()
        for (line in batch) {
            runCatching { arr.put(JSONObject(line)) }
        }
        if (arr.length() == 0) {
            lastUploadStatus = "No valid log events to send"
            return false
        }
        val payload = JSONObject()
            .put("device", appCtx?.let { runCatching { ConfigReceiver.getDeviceDisplayName(it) }.getOrNull() } ?: "Portal")
            .put("count", arr.length())
            .put("events", arr)
            .toString()

        var errorSummary = ""
        val success = try {
            val override = uploaderOverride
            if (override != null) {
                override(url, payload)
            } else {
                postJson(url, payload)
            }
        } catch (e: Exception) {
            errorSummary = e.message?.take(60).orEmpty()
            Log.w(TAG, "DiagLogger upload failed: ${e.message}")
            false
        }

        if (success) {
            synchronized(pendingUploadLines) {
                repeat(minOf(batch.size, pendingUploadLines.size)) {
                    pendingUploadLines.removeFirst()
                }
            }
            failureCount.set(0)
            nextUploadAllowedMs.set(0L)
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(nowMs))
            lastUploadStatus = "Sent ${arr.length()} events at $ts"
        } else {
            val failures = failureCount.incrementAndGet()
            val backoffMs = computeBackoffMs(failures)
            nextUploadAllowedMs.set(nowMs + backoffMs)
            val suffix = if (errorSummary.isNotEmpty()) " ($errorSummary)" else ""
            lastUploadStatus = "Upload failed (retry in ${backoffMs / 1000L}s)$suffix"
        }
        return success
    }

    private fun postJson(urlStr: String, payload: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val bytes = payload.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            code in 200..299
        } catch (e: Exception) {
            Log.w(TAG, "POST $urlStr failed: ${e.message}")
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    internal fun configureForTest(
        logFile: File?,
        maxBytes: Int = MAX_LOG_BYTES,
        enabled: Boolean? = true,
        uploadUrl: String? = "",
        uploader: ((url: String, payload: String) -> Boolean)? = null,
    ) {
        logFileOverride = logFile
        maxBytesOverride = maxBytes
        enabledOverride = enabled
        uploadUrlOverride = uploadUrl
        uploaderOverride = uploader
        synchronized(pendingUploadLines) {
            pendingUploadLines.clear()
        }
        failureCount.set(0)
        nextUploadAllowedMs.set(0L)
        lastUploadStatus = "Idle (no uploads yet)"
    }

    internal fun resetForTest() {
        logFileOverride = null
        maxBytesOverride = MAX_LOG_BYTES
        enabledOverride = null
        uploadUrlOverride = null
        uploaderOverride = null
        synchronized(pendingUploadLines) {
            pendingUploadLines.clear()
        }
        failureCount.set(0)
        nextUploadAllowedMs.set(0L)
        lastUploadStatus = "Idle (no uploads yet)"
    }

    internal fun consecutiveFailuresForTest(): Int = failureCount.get()
    internal fun nextUploadAllowedMsForTest(): Long = nextUploadAllowedMs.get()
}
