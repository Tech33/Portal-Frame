package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

object AutoUpdateWorker {
    private const val TAG = "AutoUpdateWorker"
    private const val KEY_PENDING_OTA_FROM_CODE = "pending_ota_from_code"
    const val KEY_PENDING_UPDATE_VERSION = "pending_update_version"
    const val KEY_PENDING_UPDATE_URL = "pending_update_url"
    const val KEY_PENDING_UPDATE_NOTES = "pending_update_notes"
    const val KEY_PENDING_UPDATE_TS = "pending_update_ts"
    const val KEY_SNOOZED_UPDATE_VERSION = "snoozed_update_version"
    const val KEY_SNOOZED_UPDATE_UNTIL_MS = "snoozed_update_until_ms"
    const val DEFAULT_UPDATE_SNOOZE_MS = 24L * 60L * 60L * 1000L
    const val UPDATE_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L

    data class PendingUpdate(
        val version: String,
        val url: String,
        val notes: String,
        val timestampMs: Long,
    )

    @JvmStatic
    fun shouldDeferUpdatePrompt(isInteractive: Boolean, isNightClockActive: Boolean): Boolean =
        !isInteractive || isNightClockActive

    @JvmStatic
    fun shouldShowUpdatePopup(
        isInteractive: Boolean,
        isNightClockActive: Boolean,
        isSnoozed: Boolean,
        isNewerVersion: Boolean,
    ): Boolean = isNewerVersion && isInteractive && !isNightClockActive && !isSnoozed

    @JvmStatic
    @JvmOverloads
    fun snoozeUpdate(
        context: Context,
        version: String,
        nowMs: Long = System.currentTimeMillis(),
        durationMs: Long = DEFAULT_UPDATE_SNOOZE_MS,
    ) {
        val cleanVersion = version.trim()
        if (cleanVersion.isEmpty()) return
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SNOOZED_UPDATE_VERSION, cleanVersion)
            .putLong(KEY_SNOOZED_UPDATE_UNTIL_MS, nowMs + durationMs.coerceAtLeast(0L))
            .apply()
    }

    @JvmStatic
    @JvmOverloads
    fun isUpdateSnoozed(
        context: Context,
        version: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val cleanVersion = version.trim()
        if (cleanVersion.isEmpty()) return false
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val snoozedVersion = prefs.getString(KEY_SNOOZED_UPDATE_VERSION, null)?.trim().orEmpty()
        val snoozedUntilMs = prefs.getLong(KEY_SNOOZED_UPDATE_UNTIL_MS, 0L)
        return snoozedVersion == cleanVersion && nowMs < snoozedUntilMs
    }

    @JvmStatic
    fun clearSnooze(context: Context) {
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_SNOOZED_UPDATE_VERSION)
            .remove(KEY_SNOOZED_UPDATE_UNTIL_MS)
            .apply()
    }

    @JvmStatic
    @JvmOverloads
    fun persistPendingUpdate(
        context: Context,
        version: String,
        url: String,
        notes: String = "",
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_UPDATE_VERSION, version)
            .putString(KEY_PENDING_UPDATE_URL, url)
            .putString(KEY_PENDING_UPDATE_NOTES, notes)
            .putLong(KEY_PENDING_UPDATE_TS, timestampMs)
            .apply()
    }

    @JvmStatic
    fun loadPendingUpdate(context: Context): PendingUpdate? {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val version = prefs.getString(KEY_PENDING_UPDATE_VERSION, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val url = prefs.getString(KEY_PENDING_UPDATE_URL, "").orEmpty()
        val notes = prefs.getString(KEY_PENDING_UPDATE_NOTES, "").orEmpty()
        val ts = prefs.getLong(KEY_PENDING_UPDATE_TS, 0L)
        return PendingUpdate(version = version, url = url, notes = notes, timestampMs = ts)
    }

    @JvmStatic
    fun clearPendingUpdate(context: Context) {
        context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_UPDATE_VERSION)
            .remove(KEY_PENDING_UPDATE_URL)
            .remove(KEY_PENDING_UPDATE_NOTES)
            .remove(KEY_PENDING_UPDATE_TS)
            .apply()
    }
    // keyvalue.immanuel.co rejects URL path values > ~200 chars with HTTP 400.
    // CryptoUtils.encrypt outputs 16-byte IV + PKCS5 ciphertext in hex, so
    // <= 79 UTF-8 plaintext bytes guarantees <= 192 hex chars (<= 96 bytes).
    internal const val MAX_TELEMETRY_PLAINTEXT_BYTES = 79

    private val STATE_TO_CODE = mapOf(
        "idle" to "I",
        "waking" to "W",
        "up_to_date" to "U",
        "downloading" to "D",
        "verifying" to "V",
        "installing" to "N",
        "success" to "S",
        "error" to "E"
    )
    private val CODE_TO_STATE = STATE_TO_CODE.entries.associate { (k, v) -> v to k }

    internal data class CompactTelemetry(
        val shortId: String,
        val name: String,
        val city: String,
        val version: String,
        val state: String,
        val progress: Int,
        val battery: Int,
        val charging: Boolean,
        val timestampMs: Long,
        val message: String
    )

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val telemetryExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "update-telemetry").apply { priority = Thread.MIN_PRIORITY }
    }
    @Volatile private var isUpdating = false
    @Volatile private var lastTelemetryMs = 0L

    private fun sanitizeField(value: String): String =
        value.replace('|', '/').replace('\n', ' ').replace('\r', ' ').trim()

    private fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0 || value.isEmpty()) return ""
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        val sb = StringBuilder()
        var usedBytes = 0
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            val charCount = Character.charCount(cp)
            val piece = value.substring(i, i + charCount)
            val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
            if (usedBytes + pieceBytes > maxBytes) break
            sb.append(piece)
            usedBytes += pieceBytes
            i += charCount
        }
        return sb.toString().trimEnd()
    }

    internal fun encodeCompactTelemetry(
        shortId: String,
        name: String,
        city: String,
        version: String,
        state: String,
        progress: Int,
        battery: Int,
        charging: Boolean,
        timestampMs: Long,
        message: String
    ): String {
        val sid = truncateUtf8(sanitizeField(shortId), 16)
        var cleanName = sanitizeField(name)
        var cleanCity = sanitizeField(city)
        val cleanVer = truncateUtf8(sanitizeField(version), 12)
        val stateCode = STATE_TO_CODE[state] ?: "I"
        val pct = progress.coerceIn(0, 100)
        val batCharge = if (battery < 0) "?" else "${battery.coerceIn(0, 100)}${if (charging) "+" else "-"}"
        val secTs = (timestampMs / 1000L).coerceAtLeast(0L)
        var detail = sanitizeField(message)

        fun build(n: String, c: String, d: String): String =
            "T|$sid|$n|$c|$cleanVer|$stateCode|$pct|$batCharge|$secTs|$d"

        val full = build(cleanName, cleanCity, detail)
        if (full.toByteArray(Charsets.UTF_8).size <= MAX_TELEMETRY_PLAINTEXT_BYTES) return full

        // Trim detail first so identity fields remain intact whenever possible
        val withoutDetail = build(cleanName, cleanCity, "")
        val baseBytes = withoutDetail.toByteArray(Charsets.UTF_8).size
        if (baseBytes <= MAX_TELEMETRY_PLAINTEXT_BYTES) {
            detail = truncateUtf8(detail, MAX_TELEMETRY_PLAINTEXT_BYTES - baseBytes)
            return build(cleanName, cleanCity, detail)
        }

        // Still over budget: cap city and name proportionally, then allocate any leftover to detail
        cleanCity = truncateUtf8(cleanCity, 12)
        cleanName = truncateUtf8(cleanName, 16)
        val cappedBase = build(cleanName, cleanCity, "").toByteArray(Charsets.UTF_8).size
        if (cappedBase > MAX_TELEMETRY_PLAINTEXT_BYTES) {
            val fixedBytes = build("", "", "").toByteArray(Charsets.UTF_8).size
            val rem = (MAX_TELEMETRY_PLAINTEXT_BYTES - fixedBytes).coerceAtLeast(0)
            cleanCity = truncateUtf8(cleanCity, rem / 3)
            val afterCityBytes = build("", cleanCity, "").toByteArray(Charsets.UTF_8).size
            cleanName = truncateUtf8(cleanName, (MAX_TELEMETRY_PLAINTEXT_BYTES - afterCityBytes).coerceAtLeast(0))
        }
        val finalBaseBytes = build(cleanName, cleanCity, "").toByteArray(Charsets.UTF_8).size
        detail = truncateUtf8(detail, (MAX_TELEMETRY_PLAINTEXT_BYTES - finalBaseBytes).coerceAtLeast(0))
        return build(cleanName, cleanCity, detail)
    }

    internal fun parseCompactTelemetry(raw: String): CompactTelemetry? {
        val parts = raw.split('|')
        if (parts.size < 10 || parts[0] != "T") return null
        val state = CODE_TO_STATE[parts[5]] ?: return null
        val pct = parts[6].toIntOrNull()?.coerceIn(0, 100) ?: 0
        val batField = parts[7]
        val charging = batField.endsWith("+")
        val battery = if (batField == "?") {
            -1
        } else {
            batField.trimEnd('+', '-').toIntOrNull() ?: -1
        }
        val secTs = parts[8].toLongOrNull() ?: 0L
        return CompactTelemetry(
            shortId = parts[1],
            name = parts[2],
            city = parts[3],
            version = parts[4],
            state = state,
            progress = pct,
            battery = battery,
            charging = charging,
            timestampMs = secTs * 1000L,
            message = parts.subList(9, parts.size).joinToString("|")
        )
    }

    /**
     * Posts encrypted real-time status and telemetry back to the cloud relay key-value store.
     * remote.html polls these keys to display live fleet update progress across all Portals.
     */
    fun postUpdateStatus(context: Context, state: String, message: String, progress: Int) {
        lastTelemetryMs = System.currentTimeMillis()
        if (state == "success") {
            context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_PENDING_OTA_FROM_CODE)
                .apply()
        }
        telemetryExecutor.execute {
            try {
                val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
                val channel = prefs.getString(
                    ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL,
                    ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
                )?.trim() ?: ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
                if (channel.isEmpty()) return@execute

                val shortId = ConfigReceiver.getDeviceShortId(context)
                val name = ConfigReceiver.getDeviceDisplayName(context)
                val nickname = prefs.getString(ConfigReceiver.KEY_CUSTOM_NICKNAME, "")?.trim() ?: ""
                val city = prefs.getString(ConfigReceiver.KEY_DEVICE_CITY, "")?.trim() ?: ""
                val curVer = UpdateChecker.currentVersionName(context)

                // Read battery and charging state
                var batteryPct = -1
                var isCharging = false
                try {
                    val ifilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                    val bIntent = context.registerReceiver(null, ifilter)
                    val level = bIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                    val scale = bIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                    if (level >= 0 && scale > 0) batteryPct = (level * 100 / scale)
                    val bStatus = bIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                    isCharging = bStatus == BatteryManager.BATTERY_STATUS_CHARGING || bStatus == BatteryManager.BATTERY_STATUS_FULL
                } catch (_: Exception) {}

                val compact = encodeCompactTelemetry(
                    shortId = shortId,
                    name = name,
                    city = city,
                    version = curVer,
                    state = state,
                    progress = progress,
                    battery = batteryPct,
                    charging = isCharging,
                    timestampMs = System.currentTimeMillis(),
                    message = message
                )

                val aesKey = CryptoUtils.deriveAesKey(channel)
                val encHex = CryptoUtils.encrypt(compact, aesKey)
                if (encHex.isEmpty()) return@execute

                val targetKeys = mutableListOf<String>()
                targetKeys.add("${channel}_status_${shortId.lowercase(Locale.US)}")
                if (nickname.isNotEmpty()) {
                    val cleanNick = nickname.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "-")
                    if (cleanNick.isNotEmpty()) {
                        targetKeys.add("${channel}_status_$cleanNick")
                    }
                }
                if (city.isNotEmpty()) {
                    val cleanCity = city.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "-")
                    if (cleanCity.isNotEmpty()) {
                        targetKeys.add("${channel}_status_$cleanCity")
                    }
                }
                targetKeys.add("${channel}_last_beacon")

                for (k in targetKeys.distinct()) {
                    try {
                        val encodedKey = URLEncoder.encode(k, "UTF-8")
                        val url = "https://keyvalue.immanuel.co/api/KeyVal/UpdateValue/cs79vqdm/$encodedKey/$encHex"
                        val conn = URL(url).openConnection() as HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.connectTimeout = 4000
                        conn.readTimeout = 4000
                        conn.setRequestProperty("Content-Length", "0")
                        val code = conn.responseCode
                        if (code !in 200..299) {
                            Log.w(TAG, "Telemetry POST to $k returned HTTP $code (encLen=${encHex.length})")
                        }
                        conn.disconnect()
                    } catch (e: Exception) {
                        Log.d(TAG, "Failed posting status to $k: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "postUpdateStatus error", e)
            }
        }
    }

    /**
     * Send periodic idle heartbeat so remote.html knows Portal is online and its installed version.
     */
    fun postHeartbeat(context: Context, force: Boolean = false) {
        if (isUpdating) return
        val now = System.currentTimeMillis()
        if (!force && now - lastTelemetryMs < 45_000L) return
        lastTelemetryMs = now
        val ver = UpdateChecker.currentVersionName(context)
        postUpdateStatus(context, "idle", "v$ver", 100)
    }

    /**
     * Fallback OTA completion beacon in case MY_PACKAGE_REPLACED wasn't delivered on reboot.
     */
    fun reportSuccessIfUpgraded(context: Context) {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val pendingFromCode = prefs.getLong(KEY_PENDING_OTA_FROM_CODE, -1L)
        if (pendingFromCode <= 0L) return
        val curCode = UpdateChecker.currentVersionCode(context)
        if (curCode > pendingFromCode) {
            val ver = UpdateChecker.currentVersionName(context)
            postUpdateStatus(context, "success", "Updated to v$ver", 100)
        }
    }

    /**
     * Triggers an Apple/Google-style non-destructive, atomic, deep-sleep resilient update.
     */
    fun triggerNow(context: Context, onStatus: ((String) -> Unit)? = null) {
        if (isUpdating) {
            onStatus?.invoke("Update already in progress")
            return
        }
        isUpdating = true

        val appContext = context.applicationContext

        // Acquire WakeLock and WifiLock to prevent deep sleep CPU throttling or Wi-Fi drops
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PortalFrame:AutoUpdateWakeLock")?.apply {
            acquire(15 * 60 * 1000L) // 15 min safety timeout
        }
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PortalFrame:AutoUpdateWifiLock")?.apply {
            acquire()
        }

        ImageLoader(appContext).executor().execute {
            try {
                postUpdateStatus(appContext, "waking", "Waking Portal and checking update manifest…", 5)
                onStatus?.invoke("Checking for updates…")

                val manifest = UpdateChecker.fetchManifest()
                if (manifest == null) {
                    val msg = "Could not reach update server"
                    onStatus?.invoke(msg)
                    postUpdateStatus(appContext, "error", msg, 0)
                    isUpdating = false
                    return@execute
                }

                if (!UpdateChecker.isUpdateAvailable(appContext, manifest)) {
                    val msg = "Already on latest version (v${UpdateChecker.currentVersionName(appContext)})"
                    onStatus?.invoke(msg)
                    postUpdateStatus(appContext, "up_to_date", msg, 100)
                    isUpdating = false
                    return@execute
                }

                // Do NOT wake a turned-off display or interrupt Night Mode with an update prompt.
                // Persist metadata so the next wake/exit surfaces it cleanly.
                val interactive = ScreenControl.isInteractive(appContext)
                val nightActive = ScreenControl.isNightClockActive(appContext)
                if (shouldDeferUpdatePrompt(interactive, nightActive)) {
                    persistPendingUpdate(
                        context = appContext,
                        version = manifest.versionName,
                        url = manifest.apkUrl,
                        notes = manifest.releaseNotes.orEmpty(),
                    )
                    val deferredMsg = "Update v${manifest.versionName} queued for next wake"
                    Log.i(TAG, "$deferredMsg (interactive=$interactive, nightClock=$nightActive)")
                    onStatus?.invoke(deferredMsg)
                    postUpdateStatus(appContext, "idle", deferredMsg, 0)
                    isUpdating = false
                    return@execute
                }

                // Pre-flight disk space check
                if (!UpdateInstaller.ensureDiskHeadroom(appContext)) {
                    val msg = "Insufficient storage space on Portal"
                    onStatus?.invoke(msg)
                    postUpdateStatus(appContext, "error", msg, 0)
                    isUpdating = false
                    return@execute
                }

                val startMsg = "Downloading version ${manifest.versionName}…"
                onStatus?.invoke(startMsg)
                postUpdateStatus(appContext, "downloading", startMsg, 10)

                var lastReportedPct = 10
                val result = UpdateInstaller.download(appContext, manifest) { pct, _, _ ->
                    val overallPct = 10 + (pct * 0.65).toInt()
                    val downloadMsg = "Downloading update ($pct%)…"
                    onStatus?.invoke(downloadMsg)
                    if (overallPct - lastReportedPct >= 15 || pct == 100) {
                        lastReportedPct = overallPct
                        postUpdateStatus(appContext, "downloading", "Downloading v${manifest.versionName} ($pct%)", overallPct)
                    }
                }

                when (result) {
                    is UpdateInstaller.Result.Ready -> {
                        // Pre-flight signature check
                        postUpdateStatus(appContext, "verifying", "Verifying cryptographic signature…", 80)
                        val (sigMatch, sigError) = UpdateInstaller.checkSignatureCompatibility(appContext, result.file)
                        if (!sigMatch) {
                            val err = sigError ?: "Signature mismatch: incompatible release key"
                            Log.e(TAG, err)
                            result.file.delete()
                            onStatus?.invoke(err)
                            postUpdateStatus(appContext, "error", err, 0)
                            return@execute
                        }

                        val installMsg = "Staging zero-touch installation of v${manifest.versionName}…"
                        onStatus?.invoke(installMsg)
                        appContext.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
                            .edit()
                            .putLong(KEY_PENDING_OTA_FROM_CODE, UpdateChecker.currentVersionCode(appContext))
                            .apply()
                        postUpdateStatus(appContext, "installing", installMsg, 90)
                        installSilentlyOrPrompt(appContext, result.file)
                    }
                    is UpdateInstaller.Result.Error -> {
                        val failMsg = "Download failed: ${result.message}"
                        onStatus?.invoke(failMsg)
                        postUpdateStatus(appContext, "error", failMsg, 0)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "update failed", e)
                val err = "Update failed: ${e.message}"
                onStatus?.invoke(err)
                postUpdateStatus(appContext, "error", err, 0)
            } finally {
                isUpdating = false
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {}
                try {
                    if (wifiLock?.isHeld == true) wifiLock.release()
                } catch (_: Exception) {}
            }
        }
    }

    private fun installSilentlyOrPrompt(context: Context, apk: File) {
        UpdateInstaller.installSilentlyOrPrompt(context, apk)
    }
}
