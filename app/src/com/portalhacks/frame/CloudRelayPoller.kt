package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 24/7 Background Cloud Relay Poller & Command Dispatcher.
 *
 * Ensures commands sent via remote.html or the cloud relay (new family albums, announcement
 * notes, OTA updates, rename commands, companion app installs) are continuously fetched,
 * decrypted, processed, and cached to disk even when the SlideshowComposeActivity is closed
 * (e.g. user is on Aloha launcher or another app is running).
 */
object CloudRelayPoller {
    private const val TAG = "PortalFrame"
    private const val THROTTLE_MS = 10_000L

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cloud-relay-poller").apply { priority = Thread.MIN_PRIORITY }
    }
    private val isPolling = AtomicBoolean(false)
    private var lastPollElapsedMs = 0L

    /**
     * Poll the cloud relay if throttle has passed or if [force] is true.
     * Safe to call from any thread or service at any frequency.
     */
    fun poll(context: Context, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastPollElapsedMs < THROTTLE_MS) {
            return
        }
        if (!isPolling.compareAndSet(false, true)) {
            return
        }

        executor.execute {
            try {
                lastPollElapsedMs = SystemClock.elapsedRealtime()
                val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
                val channel = prefs.getString(
                    ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL,
                    ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
                )?.trim() ?: ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
                if (channel.isEmpty()) return@execute

                val url = "https://keyvalue.immanuel.co/api/KeyVal/GetValue/cs79vqdm/${URLEncoder.encode(channel, "UTF-8")}"
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 4000
                conn.readTimeout = 4000

                var resp = ""
                if (conn.responseCode == 200) {
                    val reader = BufferedReader(InputStreamReader(conn.inputStream))
                    resp = reader.readLine()?.trim() ?: ""
                    reader.close()
                    if (resp.startsWith("\"") && resp.endsWith("\"")) {
                        resp = resp.substring(1, resp.length - 1)
                    }
                }
                conn.disconnect()

                if (resp.isNotEmpty() && resp != "null") {
                    val lastSeenRemote = prefs.getString("last_remote_announcement_seen", "") ?: ""
                    if (resp != lastSeenRemote) {
                        val aesKey = CryptoUtils.deriveAesKey(channel)
                        val decrypted = CryptoUtils.decrypt(resp, aesKey).trim()
                        if (decrypted.isNotEmpty()) {
                            prefs.edit().putString("last_remote_announcement_seen", resp).apply()
                            Log.i(TAG, "CloudRelayPoller: received new remote broadcast")
                            dispatchCommand(context.applicationContext, decrypted)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "CloudRelayPoller: fetch error (${e.message})")
            } finally {
                isPolling.set(false)
            }
        }
    }

    /**
     * Parse and dispatch remote commands. Updates SharedPreferences, pre-caches album photos,
     * triggers background updates, and notifies any active UI components.
     */
    fun dispatchCommand(context: Context, rawMsg: String) {
        val trimmed = rawMsg.trim()
        if (trimmed.isEmpty()) return
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

        // 0. Self-heal any previously leaked control command persisted as KEY_CUSTOM_MESSAGE
        val existingCustom = prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "") ?: ""
        if (existingCustom.isNotEmpty() && isControlCommandMessage(existingCustom)) {
            prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
        }

        // 1. Clear Announcement Note
        if (trimmed == "__CLEAR__") {
            prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
            context.sendBroadcast(
                Intent(ConfigReceiver.ACTION_CLEAR_MESSAGE)
                    .setPackage(context.packageName)
            )
            Log.i(TAG, "CloudRelayPoller: cleared custom message")
            return
        }

        // 2. Remote OTA Update: #update or #ota or #update:<targetId>
        if (trimmed.startsWith("#update", ignoreCase = true) || trimmed.startsWith("#ota", ignoreCase = true) ||
            trimmed.contains("#update") || trimmed.contains("#ota")) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 2) parts[1].trim() else "all"
            if (matchesDevice(context, targetId)) {
                Log.i(TAG, "CloudRelayPoller: triggering background auto-update for target: $targetId")
                AutoUpdateWorker.triggerNow(context)
                context.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                        .setPackage(context.packageName)
                        .putExtra("message", trimmed)
                        .putExtra("from_poller", true)
                )
            }
            return
        }

        // 2.5. Remote Status Ping Request: #ping or #status
        if (trimmed.equals("#ping", ignoreCase = true) || trimmed.equals("#status", ignoreCase = true) ||
            trimmed.startsWith("#ping:", ignoreCase = true) || trimmed.startsWith("#status:", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 2) parts[1].trim() else "all"
            if (matchesDevice(context, targetId)) {
                Log.i(TAG, "CloudRelayPoller: responding to status ping request")
                AutoUpdateWorker.postHeartbeat(context, force = true)
            }
            return
        }

        // 2.55. Remote Reclaim Command: #reclaim or #reclaim:<targetId>
        if (trimmed.equals("#reclaim", ignoreCase = true) ||
            trimmed.startsWith("#reclaim:", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 2) parts[1].trim() else "all"
            if (matchesDevice(context, targetId)) {
                Log.i(TAG, "CloudRelayPoller: executing #reclaim for target: $targetId")
                ScreensaverGuardService.reclaimNow(context)
            }
            return
        }

        // 2.56. Remote Display Power: #wake[:targetId] / #sleep[:targetId]
        if (trimmed.equals("#wake", ignoreCase = true) ||
            trimmed.startsWith("#wake:", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 2 && parts[1].isNotBlank()) parts[1].trim() else "all"
            if (matchesDevice(context, targetId)) {
                Log.i(TAG, "CloudRelayPoller: executing #wake for target: $targetId")
                ScreenControl.wake(context)
                context.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_WAKE).setPackage(context.packageName)
                )
                runCatching { MqttManager.getInstance(context).publishAllStates() }
            }
            return
        }
        if (trimmed.equals("#sleep", ignoreCase = true) ||
            trimmed.startsWith("#sleep:", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 2 && parts[1].isNotBlank()) parts[1].trim() else "all"
            if (matchesDevice(context, targetId)) {
                Log.i(TAG, "CloudRelayPoller: executing #sleep for target: $targetId")
                ScreenControl.sleep(context)
                context.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_SLEEP).setPackage(context.packageName)
                )
                runCatching { MqttManager.getInstance(context).publishAllStates() }
            }
            return
        }

        // 2.57. Remote Volume: #volume:<0-100>, #volume:<targetId>:<0-100>, #vol:<0-100>
        if (trimmed.startsWith("#volume:", ignoreCase = true) ||
            trimmed.startsWith("#vol:", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 3) parts[1].trim().ifEmpty { "all" } else "all"
            val volRaw = if (parts.size >= 3) parts[2].trim() else parts.getOrNull(1)?.trim()
            val vol = volRaw?.toIntOrNull()
            if (vol != null && matchesDevice(context, targetId)) {
                val safeVol = vol.coerceIn(0, 100)
                Log.i(TAG, "CloudRelayPoller: setting volume=$safeVol for target: $targetId")
                MediaMonitor.setVolume(safeVol, context)
                runCatching { MqttManager.getInstance(context).publishAllStates() }
            }
            return
        }

        // 2.58. Remote Brightness: #brightness:<0-100>, #brightness:<targetId>:<0-100>
        if (trimmed.startsWith("#brightness:", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 3) parts[1].trim().ifEmpty { "all" } else "all"
            val bRaw = if (parts.size >= 3) parts[2].trim() else parts.getOrNull(1)?.trim()
            val pct = bRaw?.toIntOrNull()
            if (pct != null && matchesDevice(context, targetId)) {
                val safePct = pct.coerceIn(0, 100)
                Log.i(TAG, "CloudRelayPoller: setting brightness=$safePct for target: $targetId")
                try {
                    if (android.provider.Settings.System.canWrite(context)) {
                        android.provider.Settings.System.putInt(
                            context.contentResolver,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS,
                            ((safePct / 100f) * 255f).toInt().coerceIn(1, 255),
                        )
                    }
                } catch (_: Exception) {}
                context.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_SET_BRIGHTNESS)
                        .setPackage(context.packageName)
                        .putExtra("value", safePct)
                )
                runCatching { MqttManager.getInstance(context).publishAllStates() }
            }
            return
        }

        // 2.6. Remote Album Sync / Photo Refresh: #refresh or #sync
        if (trimmed.equals("#refresh", ignoreCase = true) || trimmed.equals("#sync", ignoreCase = true) ||
            trimmed.startsWith("#refresh:", ignoreCase = true) || trimmed.startsWith("#sync:", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 2) parts[1].trim() else "all"
            if (matchesDevice(context, targetId)) {
                Log.i(TAG, "CloudRelayPoller: forcing album sync for target: $targetId")
                val enabled = Albums.enabled(prefs)
                val doRefresh = {
                    for (u in enabled) {
                        try {
                            val album = PhotoSources.fetch(u)
                            if (album.slides.isNotEmpty()) {
                                AlbumCache.write(prefs, u, album.slides, album.title)
                                ImageLoader.prefetchToDisk(context, album.slides.map { it.id }, maxCount = 12)
                                Log.i(TAG, "CloudRelayPoller: synced ${album.slides.size} slides for: $u")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "CloudRelayPoller: refresh failed for $u", e)
                        }
                    }
                    context.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_REFRESH_ALBUMS)
                            .setPackage(context.packageName)
                    )
                }
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    executor.execute(doRefresh)
                } else {
                    doRefresh()
                }
            }
            return
        }

        // 2.7. Multi-Portal Synced Slideshow Toggle: #syncphotos:on or #syncphotos:off
        if (trimmed.startsWith("#syncphotos", ignoreCase = true)) {
            val parts = trimmed.split(":")
            val enable = parts.getOrNull(1)?.substringBefore("|")?.trim()?.lowercase(Locale.US)?.let {
                it == "on" || it == "true" || it == "1"
            } ?: true
            val ed = prefs.edit().putBoolean(ConfigReceiver.KEY_SYNC_PORTALS, enable)
            applySyncConfigParams(ed, trimmed)
            ed.apply()
            context.sendBroadcast(
                Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS)
                    .setPackage(context.packageName)
            )
            Log.i(TAG, "CloudRelayPoller: sync_slideshow_portals set to $enable")
            return
        }

        if (trimmed.startsWith("#syncconfig", ignoreCase = true)) {
            val ed = prefs.edit()
            applySyncConfigParams(ed, trimmed)
            ed.apply()
            context.sendBroadcast(
                Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS)
                    .setPackage(context.packageName)
            )
            Log.i(TAG, "CloudRelayPoller: applied #syncconfig")
            return
        }

        // 3. Remote Companion App Install: #install:spotify, #install:sonos[:targetId][|url], #install:apk:targetId|url
        parseCompanionInstallCommand(trimmed)?.let { req ->
            if (matchesDevice(context, req.targetId)) {
                Log.i(TAG, "CloudRelayPoller: initiating background ${req.appSlug} install for target: ${req.targetId}")
                when (req.appSlug) {
                    "spotify" -> CompanionAppInstaller.installSpotify(context, req.customUrl)
                    "sonos" -> CompanionAppInstaller.installSonos(context, req.customUrl)
                    else -> req.customUrl?.let { CompanionAppInstaller.installFromUrl(context, it) }
                }
                context.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                        .setPackage(context.packageName)
                        .putExtra("message", trimmed)
                        .putExtra("from_poller", true)
                )
            }
            return
        }

        // 4. Remote Sendspin Reconnect: #reconnect:sendspin or #sendspin
        if (trimmed.contains("#reconnect:sendspin", ignoreCase = true) ||
            trimmed.equals("#sendspin", ignoreCase = true) ||
            trimmed.startsWith("#sendspin:", ignoreCase = true)
        ) {
            val parts = trimmed.split(":")
            val targetId = if (parts.size >= 3) parts[2].trim()
            else if (parts.size == 2 && !parts[1].equals("sendspin", true)) parts[1].trim()
            else "all"
            if (matchesDevice(context, targetId)) {
                Log.i(TAG, "CloudRelayPoller: reconnecting built-in Sendspin for target: $targetId")
                SendspinManager.restart(context)
                context.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                        .setPackage(context.packageName)
                        .putExtra("message", trimmed)
                        .putExtra("from_poller", true)
                )
            }
            return
        }

        // 5. Remote Family Channel Switch: #channel:<name>, #setchannel:<name>, or #family:<name>
        val channelMatch = Regex("""#(?:channel|setchannel|family):([A-Za-z0-9_.-]+)""", RegexOption.IGNORE_CASE).find(trimmed)
        if (channelMatch != null) {
            val rawName = channelMatch.groupValues[1].trim()
            val clean = rawName.lowercase(Locale.US).replace(" ", "_")
            val finalChannel = if (clean.isEmpty()) ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL else clean
            prefs.edit().putString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, finalChannel).apply()
            Log.i(TAG, "CloudRelayPoller: family channel switched to: $finalChannel")
            context.sendBroadcast(
                Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                    .setPackage(context.packageName)
                    .putExtra("message", trimmed)
                    .putExtra("from_poller", true)
            )
            return
        }

        // 6. Remote Rename Command: #rename:<id>:<name> or #setname:<id>:<name> or #rename:<name>
        val renameMatch = Regex("""#(?:rename|setname):([A-Za-z0-9_.-]+):([^\n\r]+)""", RegexOption.IGNORE_CASE).find(trimmed)
            ?: Regex("""#(?:rename|setname):([^\n\r:]+)""", RegexOption.IGNORE_CASE).find(trimmed)
        if (renameMatch != null) {
            val hasTarget = renameMatch.groupValues.size > 2
            val targetId = if (hasTarget) renameMatch.groupValues[1].trim() else "all"
            val newName = if (hasTarget) renameMatch.groupValues[2].trim() else renameMatch.groupValues[1].trim()
            if (matchesDevice(context, targetId) && newName.isNotEmpty()) {
                prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_NICKNAME, newName).apply()
                Log.i(TAG, "CloudRelayPoller: device renamed to: $newName")
                context.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_SET_NICKNAME)
                        .setPackage(context.packageName)
                        .putExtra("nickname", newName)
                )
                context.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                        .setPackage(context.packageName)
                        .putExtra("message", trimmed)
                        .putExtra("from_poller", true)
                )
            }
            return
        }

        // 6.5. Remote Enable All Albums: #enableallalbums, #enableall, #enablealbums
        if (trimmed.equals("#enableallalbums", ignoreCase = true) ||
            trimmed.equals("#enableall", ignoreCase = true) ||
            trimmed.equals("#enablealbums", ignoreCase = true) ||
            trimmed.contains("#enableallalbums") ||
            trimmed.contains("#enableall")) {
            Albums.enableAll(prefs)
            val count = Albums.enabled(prefs).size
            Log.i(TAG, "CloudRelayPoller: enabled all $count configured albums")
            context.sendBroadcast(
                Intent(ConfigReceiver.ACTION_ENABLE_ALL_ALBUMS)
                    .setPackage(context.packageName)
            )
            context.sendBroadcast(
                Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                    .setPackage(context.packageName)
                    .putExtra("message", trimmed)
                    .putExtra("from_poller", true)
            )
            return
        }

        // 7. Remote Album Sync: #setalbum:<urls>, #addalbum:<urls>, or raw photos URLs
        val albumUrlRegex = Regex("""https?://(?:photos\.app\.goo\.gl/[^\s,"';|]+|photos\.google\.com/[^\s,"';|]+|share\.icloud\.com/photos/[^\s,"';|]+)""")
        val setAlbumMatch = Regex("""#(?:setalbum|replacealbum|setalbums):([^\r\n]+)""", RegexOption.IGNORE_CASE).find(trimmed)
        val addAlbumMatch = Regex("""#(?:addalbum|addalbums|album):([^\r\n]+)""", RegexOption.IGNORE_CASE).find(trimmed)
        val rawUrlMatch = albumUrlRegex.find(trimmed)

        if (setAlbumMatch != null || addAlbumMatch != null || (rawUrlMatch != null && !trimmed.contains("#showcase:"))) {
            val replace = setAlbumMatch != null || Albums.list(prefs).isEmpty()
            val targetText = setAlbumMatch?.groupValues?.get(1)
                ?: addAlbumMatch?.groupValues?.get(1)
                ?: if (!trimmed.contains("#showcase:")) trimmed else ""

            val extractedUrls = albumUrlRegex.findAll(targetText).map { it.value.trim() }.distinct().toList()

            if (extractedUrls.isNotEmpty()) {
                if (replace) {
                    Albums.setExclusive(prefs, extractedUrls)
                } else {
                    for (u in extractedUrls) {
                        Albums.add(prefs, u)
                        Albums.setEnabled(prefs, u, true)
                    }
                }
                Log.i(TAG, "CloudRelayPoller: saved ${extractedUrls.size} album URLs (exclusive=$replace)")

                // Download and cache photos to disk immediately in the background so they are
                // ready the instant the user re-opens the Frame app or screensaver activates
                val doFetchAndBroadcast = {
                    for (u in extractedUrls) {
                        try {
                            val album = PhotoSources.fetch(u)
                            if (album.slides.isNotEmpty()) {
                                AlbumCache.write(prefs, u, album.slides, album.title)
                                ImageLoader.prefetchToDisk(context, album.slides.map { it.id }, maxCount = 12)
                                Log.i(TAG, "CloudRelayPoller: background cached ${album.slides.size} slides for: $u")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "CloudRelayPoller: background album fetch failed for $u", e)
                        }
                    }

                    // If broadcast also included a note message, apply the note
                    var remainingText = trimmed
                    if (setAlbumMatch != null) remainingText = remainingText.replace(setAlbumMatch.value, "")
                    if (addAlbumMatch != null) remainingText = remainingText.replace(addAlbumMatch.value, "")
                    for (u in extractedUrls) remainingText = remainingText.replace(u, "")
                    remainingText = remainingText.replace("#setalbum:", "").replace("#addalbum:", "").trim()

                    if (remainingText.isNotEmpty()) {
                        prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, remainingText).apply()
                    }

                    context.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                            .setPackage(context.packageName)
                            .putExtra("message", trimmed)
                            .putExtra("from_poller", true)
                    )
                }
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    executor.execute(doFetchAndBroadcast)
                } else {
                    doFetchAndBroadcast()
                }
                return
            }
        }

        // 8. Announcement Note & Showcase Tags (persisted immediately even if Slideshow is closed)
        if (isControlCommandMessage(trimmed)) {
            Log.d(TAG, "CloudRelayPoller: ignoring non-display control command '$trimmed'")
            return
        }
        val parsed = ShowcaseCommandParser.parse(trimmed)
        val displayMsg = parsed.displayMessage
        val editor = prefs.edit()
        if (displayMsg.isNotBlank()) {
            editor.putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, displayMsg)
        } else {
            editor.remove(ConfigReceiver.KEY_CUSTOM_MESSAGE)
        }
        if (parsed.mode != null) {
            editor.putString(ConfigReceiver.KEY_SHOWCASE_MODE, parsed.mode)
            if (parsed.location != null) {
                editor.putString(ConfigReceiver.KEY_SHOWCASE_LOCATION, parsed.location)
            }
        }
        editor.apply()
        Log.i(TAG, "CloudRelayPoller: updated custom message='$displayMsg', showcase=${parsed.mode}/${parsed.location}")

        context.sendBroadcast(
            Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                .setPackage(context.packageName)
                .putExtra("message", trimmed)
                .putExtra("from_poller", true)
        )
    }

    internal fun isControlCommandMessage(rawMsg: String): Boolean {
        val lower = rawMsg.trim().lowercase(Locale.US)
        if (lower.isEmpty()) return false
        if (lower == "__clear__") return true
        return lower.startsWith("#install:") ||
            lower == "#update" || lower.startsWith("#update:") ||
            lower == "#ota" || lower.startsWith("#ota:") ||
            lower == "#ping" || lower.startsWith("#ping:") ||
            lower == "#status" || lower.startsWith("#status:") ||
            lower == "#refresh" || lower.startsWith("#refresh:") ||
            lower == "#sync" || lower.startsWith("#sync:") ||
            lower == "#syncphotos" || lower.startsWith("#syncphotos:") ||
            lower == "#syncconfig" || lower.startsWith("#syncconfig:") ||
            lower.startsWith("#syncconfig|") || lower.startsWith("#syncconfig&") || lower.startsWith("#syncconfig;") ||
            lower == "#reclaim" || lower.startsWith("#reclaim:") ||
            lower == "#sendspin" || lower.startsWith("#sendspin:") ||
            lower.startsWith("#reconnect:") ||
            lower.startsWith("#channel:") ||
            lower.startsWith("#setchannel:") ||
            lower.startsWith("#family:") ||
            lower.startsWith("#rename:") ||
            lower.startsWith("#setname:") ||
            lower == "#enableall" || lower == "#enableallalbums" || lower == "#enablealbums" ||
            lower == "#spotify" || lower.startsWith("#spotify:") ||
            lower == "#sonos" || lower.startsWith("#sonos:") ||
            lower == "#wake" || lower.startsWith("#wake:") ||
            lower == "#sleep" || lower.startsWith("#sleep:") ||
            lower.startsWith("#volume:") || lower.startsWith("#vol:") ||
            lower.startsWith("#brightness:")
    }

    data class CompanionInstallRequest(
        val appSlug: String,
        val targetId: String,
        val customUrl: String?,
    )

    internal fun parseCompanionInstallCommand(rawMsg: String): CompanionInstallRequest? {
        val trimmed = rawMsg.trim()
        val pipeIdx = trimmed.indexOf('|')
        val head = if (pipeIdx >= 0) trimmed.substring(0, pipeIdx).trim() else trimmed
        val customUrl = if (pipeIdx >= 0) trimmed.substring(pipeIdx + 1).trim().takeIf { it.isNotEmpty() } else null
        val lower = head.lowercase(Locale.US)

        if (lower.startsWith("#install:")) {
            val parts = head.split(":")
            val slug = parts.getOrNull(1)?.trim()?.lowercase(Locale.US) ?: return null
            if (slug !in setOf("spotify", "sonos", "apk", "url")) return null
            val target = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() } ?: "all"
            if ((slug == "apk" || slug == "url") && customUrl == null) return null
            return CompanionInstallRequest(appSlug = slug, targetId = target, customUrl = customUrl)
        }
        if (lower == "#spotify" || lower.startsWith("#spotify:")) {
            val parts = head.split(":")
            val target = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: "all"
            return CompanionInstallRequest(appSlug = "spotify", targetId = target, customUrl = customUrl)
        }
        if (lower == "#sonos" || lower.startsWith("#sonos:")) {
            val parts = head.split(":")
            val target = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: "all"
            return CompanionInstallRequest(appSlug = "sonos", targetId = target, customUrl = customUrl)
        }
        return null
    }

    data class SyncConfigParams(
        val delayMs: Long? = null,
        val showcaseMode: String? = null,
        val pairs: Boolean? = null,
    )

    @JvmStatic
    fun parseSyncConfigParams(raw: String): SyncConfigParams {
        var delayMs: Long? = null
        var showcaseMode: String? = null
        var pairs: Boolean? = null
        val segments = raw.split("|", "&", ";")
        for (seg in segments) {
            val idx = seg.indexOf('=')
            if (idx <= 0) continue
            val key = seg.substring(0, idx).trim().lowercase(Locale.US)
            val valStr = seg.substring(idx + 1).trim()
            when (key) {
                "delay", "delay_ms" -> delayMs = valStr.toLongOrNull()?.coerceIn(2000L, 300_000L)
                "mode", "showcase_mode" -> if (valStr.isNotEmpty()) showcaseMode = valStr
                "pairs" -> pairs = valStr.equals("true", ignoreCase = true) || valStr == "1" || valStr.equals("on", ignoreCase = true)
            }
        }
        return SyncConfigParams(delayMs, showcaseMode, pairs)
    }

    private fun applySyncConfigParams(ed: android.content.SharedPreferences.Editor, raw: String) {
        val params = parseSyncConfigParams(raw)
        params.delayMs?.let { ed.putLong(ConfigReceiver.KEY_DELAY_MS, it) }
        params.showcaseMode?.let { ed.putString(ConfigReceiver.KEY_SHOWCASE_MODE, it) }
        params.pairs?.let { ed.putBoolean(ConfigReceiver.KEY_PAIRS, it) }
    }

    fun matchesDevice(context: Context, targetId: String): Boolean {
        if (targetId.equals("all", ignoreCase = true)) return true
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val myShortId = ConfigReceiver.getDeviceShortId(context)
        val currentNickname = prefs.getString(ConfigReceiver.KEY_CUSTOM_NICKNAME, "")?.trim() ?: ""
        val currentDisplay = ConfigReceiver.getDeviceDisplayName(context)
        val currentCity = prefs.getString(ConfigReceiver.KEY_DEVICE_CITY, "")?.trim() ?: ""
        val devId = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ANDROID_ID
        ) ?: ""

        return targetId.equals(myShortId, ignoreCase = true) ||
                (devId.isNotEmpty() && devId.endsWith(targetId, ignoreCase = true)) ||
                (currentNickname.isNotEmpty() && currentNickname.contains(targetId, ignoreCase = true)) ||
                currentDisplay.contains(targetId, ignoreCase = true) ||
                (currentCity.isNotEmpty() && targetId.contains(currentCity, ignoreCase = true))
    }
}
