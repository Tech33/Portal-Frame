package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.PixelCopy
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.math.BigInteger
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * High-performance local HTTP server running inside Portal-Frame (default port 8080).
 *
 * Provides:
 * 1. `GET /slideshow` or `GET /`: A standalone, responsive HTML5 Apple-styled photo slideshow
 *    with flip clock, weather, memory timeline captions, and smooth transitions for portal-ha-bridge
 *    and Home Assistant Webpage cards.
 * 2. `GET /api/slides`: JSON endpoint delivering the cached slide list from Google Photos & iCloud albums.
 * 3. `GET /api/photo?id=...`: Streams local cached image bytes directly to WebViews.
 * 4. `GET /api/status`: JSON server diagnostics and album counts.
 * 5. `GET /add` & `POST /add`: Phone QR-code pairing and album addition form.
 */
class AlbumServer(
    private val context: Context,
    val port: Int = DEFAULT_PORT,
    private var onUrlReceived: ((String) -> Boolean)? = null,
) {

    private var serverSocket: ServerSocket? = null
    private var clientPool: ExecutorService? = null
    @Volatile
    var isRunning = false
        private set
    private val cacheDir = File(context.cacheDir, "photos")

    fun actualPort(): Int = serverSocket?.localPort ?: port

    fun setOnUrlReceived(callback: ((String) -> Boolean)?) {
        this.onUrlReceived = callback
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        clientPool = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "AlbumClientWorker").apply { priority = Thread.NORM_PRIORITY }
        }
        thread(name = "AlbumServerThread") {
            try {
                serverSocket = ServerSocket(port)
                Log.i(TAG, "Local AlbumServer listening on http://127.0.0.1:$port")
                while (isRunning) {
                    val socket = serverSocket?.accept() ?: break
                    clientPool?.execute {
                        handleClient(socket)
                    }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    Log.e(TAG, "Server socket error on port $port", e)
                }
            }
        }
    }

    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        try {
            clientPool?.shutdownNow()
        } catch (_: Exception) {}
        clientPool = null
        Log.i(TAG, "Local AlbumServer stopped")
    }

    private fun readHttpLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (baos.size() == 0) return null
                break
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            baos.write(b)
        }
        val bytes = baos.toByteArray()
        val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
        return String(bytes, 0, len, Charsets.ISO_8859_1)
    }

    private fun readBodyString(input: InputStream, contentLength: Int): String {
        val len = contentLength.coerceIn(0, 256 * 1024)
        if (len <= 0) return ""
        val buf = ByteArray(len)
        var total = 0
        while (total < len) {
            val n = input.read(buf, total, len - total)
            if (n == -1) break
            total += n
        }
        return String(buf, 0, total, Charsets.UTF_8)
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10_000 // 10-second read timeout prevents hanging worker threads in 24/7 uptime
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val line = readHttpLine(input) ?: return

            // Parse request line: e.g. "GET /slideshow HTTP/1.1"
            val parts = line.split(" ")
            if (parts.size < 2) return

            val method = parts[0].uppercase()
            var rawPath = parts[1]
            var queryString = ""
            if (rawPath.contains("?")) {
                val qIndex = rawPath.indexOf("?")
                queryString = rawPath.substring(qIndex + 1)
                rawPath = rawPath.substring(0, qIndex)
            }

            // Read headers
            var contentLength = 0
            while (true) {
                val headerLine = readHttpLine(input) ?: break
                if (headerLine.isEmpty()) break
                if (headerLine.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = headerLine.substring(15).trim().toIntOrNull() ?: 0
                }
            }

            val prefs = context.getSharedPreferences("portalframe", Context.MODE_PRIVATE)

            when {
                method == "OPTIONS" -> {
                    val headers = "HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, POST, PUT, OPTIONS\r\nAccess-Control-Allow-Headers: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(headers.toByteArray(Charsets.UTF_8))
                    socket.getOutputStream().flush()
                }

                // LAN Remote Overview Dashboard
                method == "GET" && rawPath == "/" -> {
                    val html = loadRemoteOverviewHtml(context)
                    sendNoStoreResponse(socket, 200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                }

                // HTML5 Apple-styled slideshow endpoint
                method == "GET" && (rawPath == "/slideshow" || rawPath == "/frame") -> {
                    val html = getSlideshowHtml(prefs)
                    sendResponse(socket, 200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                }

                // Live window screenshot via PixelCopy (API 26+)
                method == "GET" && rawPath == "/api/screenshot" -> {
                    val download = parseQueryParam(queryString, "download") == "1"
                    val jpeg = captureActiveWindowJpeg(context)
                    if (jpeg == null) {
                        val err = """{"error":"Screen is off or no active window available"}""".toByteArray(Charsets.UTF_8)
                        sendNoStoreResponse(socket, 503, "Service Unavailable", "application/json; charset=utf-8", err)
                    } else {
                        val filename = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                            .format(java.util.Date())
                        val extraHeaders = if (download) {
                            "Content-Disposition: attachment; filename=\"portal-frame-$filename.jpg\"\r\n"
                        } else ""
                        sendNoStoreResponse(socket, 200, "OK", "image/jpeg", jpeg, extraHeaders)
                    }
                }

                // In-memory live PortalFrame logs (last 150 lines)
                method == "GET" && rawPath == "/api/logs" -> {
                    val lines = PortalLogBuffer.recentLines(PortalLogBuffer.MAX_LINES)
                    val arr = JSONArray()
                    for (line in lines) arr.put(line)
                    val json = JSONObject().put("logs", arr).put("count", lines.size)
                    sendNoStoreResponse(socket, 200, "OK", "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
                }

                // Unified Remote Overview command endpoint
                method == "POST" && rawPath.startsWith("/api/command/") -> {
                    val action = parseCommandAction(rawPath)
                    val bodyStr = readBodyString(input, contentLength)
                    val (ok, detail) = dispatchCommand(context, prefs, action, bodyStr)
                    if (ok) {
                        val resp = JSONObject().put("status", "ok").put("action", action ?: "").put("detail", detail)
                        sendNoStoreResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                    } else {
                        val err = JSONObject().put("error", detail)
                        sendNoStoreResponse(socket, 400, "Bad Request", "application/json; charset=utf-8", err.toString().toByteArray(Charsets.UTF_8))
                    }
                }

                // 1-Tap redirect to Web Remote Dashboard (remote.html) with auto-credentials
                method == "GET" && (rawPath == "/remote" || rawPath == "/dashboard" || rawPath == "/remote.html" || rawPath == "/message.html" || rawPath == "/control") -> {
                    val host = socket.localAddress?.hostAddress?.takeIf { !isLoopbackHost(it) }
                    val dest = buildCloudRemoteUrl(context, prefs, localIp = host, port = port)
                    val resp = "HTTP/1.1 302 Found\r\nLocation: $dest\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    socket.getOutputStream().flush()
                }

                // JSON list of active slides
                method == "GET" && rawPath == "/api/slides" -> {
                    val json = getSlidesJson(prefs)
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
                }

                // Cached photo image stream
                method == "GET" && rawPath == "/api/photo" -> {
                    val id = parseQueryParam(queryString, "id") ?: parseQueryParam(queryString, "url")
                    if (!id.isNullOrEmpty()) {
                        serveCachedPhoto(socket, id)
                    } else {
                        sendResponse(socket, 400, "Bad Request", "text/plain", "Missing id".toByteArray())
                    }
                }

                // Message banner web form
                method == "GET" && rawPath == "/message" -> {
                    val currentMsg = prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "") ?: ""
                    sendResponse(socket, 200, "OK", "text/html; charset=utf-8", getMessageHtml(currentMsg).toByteArray(Charsets.UTF_8))
                }

                // Submit or clear custom message banner
                method == "POST" && (rawPath == "/message" || rawPath == "/api/message") -> {
                    val bodyStr = readBodyString(input, contentLength)
                    val msg = parseFormParam(bodyStr, "message") ?: parseJsonMessage(bodyStr) ?: ""
                    val sanitized = sanitizeHtml(msg.trim().take(200))
                    prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, sanitized).apply()
                    context.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                            .setPackage(context.packageName)
                            .putExtra("message", sanitized)
                    )
                    MqttManager.getInstance(context).publishAllStates()
                    if (rawPath == "/api/message" || queryString.contains("format=json")) {
                        val receipt = JSONObject()
                            .put("status", "success")
                            .put("message", sanitized)
                            .put("deviceId", ConfigReceiver.getDeviceShortId(context))
                            .put("name", ConfigReceiver.getDeviceDisplayName(context))
                            .put("receivedAt", System.currentTimeMillis())
                        sendResponse(socket, 200, "Success", "application/json; charset=utf-8", receipt.toString().toByteArray(Charsets.UTF_8))
                    } else {
                        sendResponse(socket, 200, "Success", "text/html; charset=utf-8", getMessageSuccessHtml(sanitized).toByteArray(Charsets.UTF_8))
                    }
                }

                method == "POST" && (rawPath == "/api/message/clear" || rawPath == "/message/clear") -> {
                    prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_CLEAR_MESSAGE))
                    MqttManager.getInstance(context).publishAllStates()
                    sendResponse(socket, 200, "Success", "application/json; charset=utf-8", "{\"status\":\"cleared\"}".toByteArray(Charsets.UTF_8))
                }

                // Save clock/date transform config from webview drag & pinch
                method == "POST" && rawPath == "/api/config" -> {
                    val bodyStr = readBodyString(input, contentLength)
                    try {
                        val json = JSONObject(bodyStr)
                        val editor = prefs.edit()
                        if (json.has("clock_dx")) editor.putFloat(ConfigReceiver.KEY_CLOCK_DX, json.getDouble("clock_dx").toFloat().coerceIn(-1.0f, 1.0f))
                        if (json.has("clock_dy")) editor.putFloat(ConfigReceiver.KEY_CLOCK_DY, json.getDouble("clock_dy").toFloat().coerceIn(-1.0f, 1.0f))
                        if (json.has("clock_scale")) editor.putFloat(ConfigReceiver.KEY_CLOCK_SCALE, json.getDouble("clock_scale").toFloat().coerceIn(0.5f, 3.0f))
                        if (json.has("clock_only_dx")) editor.putFloat(ConfigReceiver.KEY_CLOCK_ONLY_DX, json.getDouble("clock_only_dx").toFloat().coerceIn(-1.0f, 1.0f))
                        if (json.has("clock_only_dy")) editor.putFloat(ConfigReceiver.KEY_CLOCK_ONLY_DY, json.getDouble("clock_only_dy").toFloat().coerceIn(-1.0f, 1.0f))
                        if (json.has("clock_only_scale")) editor.putFloat(ConfigReceiver.KEY_CLOCK_ONLY_SCALE, json.getDouble("clock_only_scale").toFloat().coerceIn(0.5f, 3.0f))
                        if (json.has("transition")) {
                            val t = json.getString("transition").trim().lowercase(java.util.Locale.US)
                            editor.putString(ConfigReceiver.KEY_TRANSITION, t)
                            context.sendBroadcast(Intent(ConfigReceiver.ACTION_SET_TRANSITION).setPackage(context.packageName).putExtra(ConfigReceiver.KEY_TRANSITION, t))
                        }
                        if (json.has("now_playing_opacity")) {
                            val op = json.getInt("now_playing_opacity").coerceIn(2, 100)
                            editor.putInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, op)
                            context.sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).setPackage(context.packageName))
                        }
                        if (json.has("now_playing_blur")) {
                            val bl = json.getInt("now_playing_blur").coerceIn(0, 40)
                            editor.putInt(ConfigReceiver.KEY_NOW_PLAYING_BLUR, bl)
                            context.sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).setPackage(context.packageName))
                        }
                        if (json.has("default_media_stage_mode")) {
                            val mode = json.getString("default_media_stage_mode").trim().uppercase(java.util.Locale.US)
                            if (mode == "PILL" || mode == "HALF_SPLIT" || mode == "FULL") {
                                editor.putString(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, mode)
                                context.sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).setPackage(context.packageName))
                            } else {
                                sendResponse(socket, 400, "Bad Request", "application/json", "{\"error\":\"invalid default_media_stage_mode\"}".toByteArray(Charsets.UTF_8))
                                return
                            }
                        }
                        editor.apply()
                        sendResponse(socket, 200, "OK", "application/json", "{\"status\":\"saved\"}".toByteArray(Charsets.UTF_8))
                    } catch (e: Exception) {
                        sendResponse(socket, 400, "Bad Request", "text/plain", e.message?.toByteArray() ?: "Error".toByteArray())
                    }
                }

                // Server status & diagnostics
                method == "GET" && rawPath == "/api/status" -> {
                    val status = buildStatusJson(context, prefs, port)
                    sendNoStoreResponse(socket, 200, "OK", "application/json; charset=utf-8", status.toString().toByteArray(Charsets.UTF_8))
                }

                // Fleet Status: auto-detected city, hardware ID, nickname, presence, media
                method == "GET" && (rawPath == "/api/fleet/status" || rawPath == "/fleet/status") -> {
                    val enabledAlbums = Albums.enabled(prefs)
                    val mediaState = MediaMonitor.currentState
                    val mediaObj = JSONObject()
                        .put("isPlaying", mediaState.isPlaying)
                        .put("title", mediaState.title)
                        .put("artist", mediaState.artist)
                        .put("album", mediaState.album)
                        .put("source", mediaState.source)
                        .put("audioQuality", mediaState.audioQuality)
                        .put("deviceName", mediaState.deviceName)
                        .put("volume", if (mediaState.volume >= 0) mediaState.volume else MediaMonitor.getStreamVolumePercent(context))
                        .put("hasArt", mediaState.art != null)

                    val cachedCity = prefs.getString(ConfigReceiver.KEY_DEVICE_CITY, "") ?: ""
                    val cachedCountry = prefs.getString(ConfigReceiver.KEY_DEVICE_COUNTRY, "") ?: ""
                    val city = if (cachedCity.isNotEmpty()) cachedCity else (GeoLocator.resolveLocation(context)?.city ?: "")
                    val country = if (cachedCountry.isNotEmpty()) cachedCountry else (prefs.getString(ConfigReceiver.KEY_DEVICE_COUNTRY, "") ?: "")

                    val status = JSONObject()
                        .put("status", "ok")
                        .put("deviceId", ConfigReceiver.getDeviceShortId(context))
                        .put("name", ConfigReceiver.getDeviceDisplayName(context))
                        .put("nickname", prefs.getString(ConfigReceiver.KEY_CUSTOM_NICKNAME, "") ?: "")
                        .put("city", city)
                        .put("country", country)
                        .put("version", UpdateChecker.currentVersionName(context))
                        .put("albumsCount", enabledAlbums.size)
                        .put("presenceEnabled", prefs.getBoolean(ConfigReceiver.KEY_PRESENCE_ENABLED, ConfigReceiver.DEFAULT_PRESENCE_ENABLED))
                        .put("presenceTimeoutMin", prefs.getInt(ConfigReceiver.KEY_PRESENCE_TIMEOUT_MIN, ConfigReceiver.DEFAULT_PRESENCE_TIMEOUT_MIN))
                        .put("airplayEnabled", prefs.getBoolean(ConfigReceiver.KEY_AIRPLAY_ENABLED, ConfigReceiver.DEFAULT_AIRPLAY_ENABLED))
                        .put("customMessage", prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "") ?: "")
                        .put("media", mediaObj)
                        .put("spotifyInstalled", CompanionAppInstaller.isSpotifyInstalled(context))
                        .put("sendspinConnected", SendspinManager.isConnected)
                        .put("sendspinServer", SendspinManager.connectedServerName)
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", status.toString().toByteArray(Charsets.UTF_8))
                }

                // Dedicated Remote Update trigger endpoint
                (method == "POST" || method == "GET") && (rawPath == "/api/update" || rawPath == "/update") -> {
                    AutoUpdateWorker.triggerNow(context)
                    val resp = JSONObject().put("status", "updating").put("message", "Update triggered")
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Currently playing media art stream
                method == "GET" && (rawPath == "/api/media/art" || rawPath == "/media/art") -> {
                    val art = MediaMonitor.currentState.art
                    if (art != null) {
                        val baos = ByteArrayOutputStream()
                        art.compress(Bitmap.CompressFormat.JPEG, 90, baos)
                        val bytes = baos.toByteArray()
                        val headers = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Connection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(headers.toByteArray(Charsets.UTF_8))
                            write(bytes)
                            flush()
                        }
                    } else {
                        val bytes = "No art available".toByteArray()
                        val headers = "HTTP/1.1 404 Not Found\r\n" +
                            "Content-Type: text/plain\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n" +
                            "Connection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(headers.toByteArray(Charsets.UTF_8))
                            write(bytes)
                            flush()
                        }
                    }
                }

                // Dedicated Now Playing status endpoint
                method == "GET" && (rawPath == "/api/media/status" || rawPath == "/media/status") -> {
                    val mediaState = MediaMonitor.currentState
                    val vol = if (mediaState.volume >= 0) mediaState.volume else MediaMonitor.getStreamVolumePercent(context)
                    val mediaObj = JSONObject()
                        .put("isPlaying", mediaState.isPlaying)
                        .put("title", mediaState.title)
                        .put("track", mediaState.title)
                        .put("artist", mediaState.artist)
                        .put("album", mediaState.album)
                        .put("source", mediaState.source)
                        .put("audioQuality", mediaState.audioQuality)
                        .put("deviceName", mediaState.deviceName)
                        .put("volume", vol)
                        .put("hasArt", mediaState.art != null)
                        .put("artUrl", if (mediaState.art != null) "/api/media/art" else "")
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", mediaObj.toString().toByteArray(Charsets.UTF_8))
                }

                // Live playback, Sonos, AirPlay & Cover Flow diagnostics JSON
                method == "GET" && (rawPath == "/api/media/diagnostics" || rawPath == "/media/diagnostics") -> {
                    val diagJson = MediaDiagnostics.buildDiagnosticsJson().toString()
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", diagJson.toByteArray(Charsets.UTF_8))
                }

                // Live interactive Media & Cover Flow Diagnostics Inspector webpage
                method == "GET" && (rawPath == "/diagnostics" || rawPath == "/debug") -> {
                    val deviceName = ConfigReceiver.getDeviceDisplayName(context)
                    sendResponse(socket, 200, "OK", "text/html; charset=utf-8", getMediaDiagnosticsHtml(deviceName).toByteArray(Charsets.UTF_8))
                }

                // Clear stuck media state remotely
                (method == "POST" || method == "GET") && (rawPath == "/api/media/clear" || rawPath == "/media/clear") -> {
                    MediaMonitor.clear()
                    val resp = JSONObject().put("status", "cleared")
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Trigger immediate Sonos UPnP poll & queue refresh
                (method == "POST" || method == "GET") && (rawPath == "/api/sonos/repoll" || rawPath == "/sonos/repoll") -> {
                    SonosMonitor.forcePollNow()
                    val resp = JSONObject().put("status", "ok").put("message", "Sonos repoll scheduled")
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Volume control endpoint (GET query or POST body)
                (method == "POST" || method == "GET") && (rawPath == "/api/media/volume" || rawPath == "/media/volume") -> {
                    if (method == "POST") {
                        val bodyStr = readBodyString(input, contentLength)
                        val volStr = parseFormParam(bodyStr, "volume") ?: parseJsonField(bodyStr, "volume") ?: parseQueryParam(queryString, "volume")
                        val vol = volStr?.toIntOrNull()
                        if (vol != null) {
                            MediaMonitor.setVolume(vol.coerceIn(0, 100), context)
                        }
                    } else if (queryString.isNotEmpty()) {
                        val volStr = parseQueryParam(queryString, "volume")
                        val vol = volStr?.toIntOrNull()
                        if (vol != null) {
                            MediaMonitor.setVolume(vol.coerceIn(0, 100), context)
                        }
                    }
                    val currentVol = if (MediaMonitor.currentState.volume >= 0) MediaMonitor.currentState.volume else MediaMonitor.getStreamVolumePercent(context)
                    val resp = JSONObject().put("status", "ok").put("volume", currentVol)
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Remote Spotify / Companion App Installation
                (method == "POST" || method == "GET") && (rawPath == "/api/apps/spotify/install" || rawPath == "/api/apps/install") -> {
                    val url = parseQueryParam(queryString, "url")
                    CompanionAppInstaller.installSpotify(context, url)
                    val resp = JSONObject().put("status", "ok").put("message", "Spotify installation initiated in background")
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Remote Sonos APK Installation
                (method == "POST" || method == "GET") && rawPath == "/api/apps/sonos/install" -> {
                    val url = parseQueryParam(queryString, "url")
                    CompanionAppInstaller.installSonos(context, url)
                    val resp = JSONObject().put("status", "ok").put("message", "Sonos installation initiated in background")
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Remote Sendspin (Music Assistant) Reconnect
                (method == "POST" || method == "GET") && (rawPath == "/api/sendspin/restart" || rawPath == "/api/sendspin/reconnect") -> {
                    SendspinManager.restart(context)
                    val resp = JSONObject().put("status", "ok").put("message", "Sendspin reconnect triggered")
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Companion Apps Status
                method == "GET" && (rawPath == "/api/apps/status" || rawPath == "/api/apps/list") -> {
                    val resp = JSONObject()
                        .put("spotifyInstalled", CompanionAppInstaller.isSpotifyInstalled(context))
                        .put("spotifyPackage", CompanionAppInstaller.getInstalledSpotifyPackage(context) ?: "")
                        .put("sonosInstalled", CompanionAppInstaller.isSonosInstalled(context))
                        .put("sonosPackage", CompanionAppInstaller.getInstalledSonosPackage(context) ?: "")
                        .put("sendspinConnected", SendspinManager.isConnected)
                        .put("sendspinServer", SendspinManager.connectedServerName)
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Remote Binary APK Upload and Auto-Install
                (method == "POST" || method == "PUT") && (rawPath == "/api/apps/upload" || rawPath == "/apps/upload") -> {
                    val rawFilename = parseQueryParam(queryString, "filename")?.takeIf { it.isNotBlank() }
                        ?: parseQueryParam(queryString, "name")?.takeIf { it.isNotBlank() }
                        ?: "sideload_${System.currentTimeMillis()}.apk"
                    val safeName = rawFilename.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    val destFile = File(context.externalCacheDir ?: context.cacheDir, safeName)
                    if (destFile.exists()) destFile.delete()

                    var remaining = contentLength.toLong()
                    var totalRead = 0L
                    try {
                        FileOutputStream(destFile).use { fos ->
                            val buf = ByteArray(65536)
                            if (remaining > 0) {
                                while (remaining > 0) {
                                    val toRead = remaining.coerceAtMost(buf.size.toLong()).toInt()
                                    val n = input.read(buf, 0, toRead)
                                    if (n == -1) break
                                    fos.write(buf, 0, n)
                                    remaining -= n
                                    totalRead += n
                                }
                            } else {
                                while (true) {
                                    val n = input.read(buf)
                                    if (n == -1) break
                                    fos.write(buf, 0, n)
                                    totalRead += n
                                }
                            }
                            fos.flush()
                        }

                        if (totalRead > 0 && destFile.length() > 0) {
                            val pm = context.packageManager
                            val pi = pm.getPackageArchiveInfo(destFile.absolutePath, 0)
                            val pkgName = pi?.packageName ?: "custom.app"
                            val appVersion = pi?.versionName ?: ""

                            ScreenControl.enableAccessibility(context)
                            PortalAccessibilityService.armAutoInstall()
                            val launched = UpdateInstaller.promptInstall(context, destFile)

                            val resp = JSONObject()
                                .put("status", "ok")
                                .put("filename", safeName)
                                .put("package", pkgName)
                                .put("version", appVersion)
                                .put("bytes", totalRead)
                                .put("launched", launched)
                                .put("message", "APK uploaded successfully. Installer triggered on Portal.")
                            sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                        } else {
                            sendResponse(socket, 400, "Bad Request", "application/json; charset=utf-8", "{\"status\":\"error\",\"message\":\"Empty file uploaded\"}".toByteArray(Charsets.UTF_8))
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error uploading APK", e)
                        sendResponse(socket, 500, "Internal Error", "application/json; charset=utf-8", "{\"status\":\"error\",\"message\":\"${e.message}\"}".toByteArray(Charsets.UTF_8))
                    }
                }

                // Remote Rename from remote.html
                method == "POST" && (rawPath == "/api/fleet/rename" || rawPath == "/fleet/rename") -> {
                    val bodyStr = readBodyString(input, contentLength)
                    val newName = parseFormParam(bodyStr, "name") ?: parseJsonField(bodyStr, "name") ?: ""
                    if (newName.isNotEmpty()) {
                        prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_NICKNAME, newName.trim()).apply()
                        context.sendBroadcast(Intent(ConfigReceiver.ACTION_SET_NICKNAME).putExtra("nickname", newName.trim()))
                    }
                    val resp = JSONObject()
                        .put("status", "saved")
                        .put("name", ConfigReceiver.getDeviceDisplayName(context))
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Receive Now Playing metadata pushed from Home Assistant / Music Assistant
                method == "POST" && (rawPath == "/api/media/update" || rawPath == "/media/update") -> {
                    val bodyStr = readBodyString(input, contentLength)
                    val ok = MediaMonitor.updateFromExternalJson(bodyStr, context)
                    if (ok) {
                        val resp = JSONObject().put("status", "ok")
                        sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                    } else {
                        sendResponse(socket, 400, "Bad Request", "application/json; charset=utf-8", "{\"error\":\"Invalid JSON payload\"}".toByteArray(Charsets.UTF_8))
                    }
                }

                // Remote Media Control (Play/Pause, Next, Prev, Launch)
                method == "POST" && (rawPath == "/api/media/control" || rawPath == "/media/control") -> {
                    val bodyStr = readBodyString(input, contentLength)
                    val action = parseFormParam(bodyStr, "action") ?: parseJsonField(bodyStr, "action") ?: "play_pause"
                    when (action.lowercase(java.util.Locale.US)) {
                        "play", "pause", "play_pause" -> MediaMonitor.playPause(context)
                        "next" -> MediaMonitor.next(context)
                        "prev", "previous" -> MediaMonitor.prev(context)
                        "launch", "open" -> MediaMonitor.launchApp(context)
                    }
                    val resp = JSONObject().put("status", "ok").put("action", action)
                    sendResponse(socket, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                }

                // Standalone APK Upload and Companion Apps Installer Webpage
                method == "GET" && (rawPath == "/upload" || rawPath == "/apk") -> {
                    val deviceName = ConfigReceiver.getDeviceDisplayName(context)
                    val isSpotify = CompanionAppInstaller.isSpotifyInstalled(context)
                    sendResponse(socket, 200, "OK", "text/html; charset=utf-8", getUploadApkHtml(deviceName, isSpotify).toByteArray(Charsets.UTF_8))
                }

                // Form to add album via QR code
                method == "GET" && rawPath == "/add" -> {
                    sendResponse(socket, 200, "OK", "text/html; charset=utf-8", getAddAlbumHtml().toByteArray(Charsets.UTF_8))
                }

                // Submit new album URL
                method == "POST" && (rawPath == "/add" || rawPath == "/api/add") -> {
                    val bodyStr = readBodyString(input, contentLength)
                    val url = parseFormUrl(bodyStr)
                    val mode = parseFormParam(bodyStr, "mode") ?: "overwrite"
                    val overwrite = mode.equals("overwrite", ignoreCase = true) || mode.equals("replace", ignoreCase = true)
                    if (url != null && handleNewAlbumUrl(prefs, url, overwrite)) {
                        sendResponse(socket, 200, "Success", "text/html; charset=utf-8", getSuccessHtml().toByteArray(Charsets.UTF_8))
                    } else {
                        sendResponse(socket, 400, "Bad Request", "text/html; charset=utf-8", getErrorHtml().toByteArray(Charsets.UTF_8))
                    }
                }

                // Re-enable all albums via API
                (method == "POST" || method == "GET") && (rawPath == "/api/albums/enable_all" || rawPath == "/api/enable_all_albums") -> {
                    Albums.enableAll(prefs)
                    context.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_ENABLE_ALL_ALBUMS)
                            .setPackage(context.packageName)
                    )
                    val enabledCount = Albums.enabled(prefs).size
                    val json = """{"status":"ok","enabled_albums":$enabledCount}"""
                    sendResponse(socket, 200, "OK", "application/json", json.toByteArray(Charsets.UTF_8))
                }

                method == "POST" && rawPath == "/api/reclaim" -> {
                    val reclaimed = ScreensaverGuardService.reclaimNow(context)
                    sendResponse(socket, 200, "OK", "application/json", """{"status":"ok","reclaimed":$reclaimed}""".toByteArray(Charsets.UTF_8))
                }

                method == "POST" && rawPath == "/api/display_mode" -> {
                    val bodyStr = readBodyString(input, contentLength)
                    val reqObj = try { org.json.JSONObject(bodyStr) } catch (_: Exception) { org.json.JSONObject() }
                    val mode = reqObj.optString("mode", "").trim().lowercase(java.util.Locale.US)
                    if (mode !in listOf("photos", "wallpaper", "clock_only", "sleep")) {
                        sendResponse(socket, 400, "Bad Request", "application/json", """{"error":"invalid mode"}""".toByteArray(Charsets.UTF_8))
                    } else {
                        prefs.edit().putString(ConfigReceiver.KEY_DISPLAY_MODE, mode).apply()
                        context.sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).setPackage(context.packageName))
                        val respJson = """{"status":"ok","mode":"$mode"}"""
                        sendResponse(socket, 200, "OK", "application/json", respJson.toByteArray(Charsets.UTF_8))
                    }
                }

                method == "GET" && rawPath == "/api/debug/logs" -> {
                    val pkgInfo = try {
                        context.packageManager.getPackageInfo(context.packageName, 0)
                    } catch (_: Exception) { null }
                    val versionName = pkgInfo?.versionName ?: "unknown"
                    @Suppress("DEPRECATION")
                    val versionCode = pkgInfo?.versionCode ?: 0
                    val pid = android.os.Process.myPid()
                    val uptimeMs = if (PortalFrameApplication.processStartElapsedMs > 0L) {
                        android.os.SystemClock.elapsedRealtime() - PortalFrameApplication.processStartElapsedMs
                    } else 0L
                    val lastCrash = readLastCrash(context)
                    val logcat = readAppLogcat(pid)
                    val jsonBytes = buildDebugLogsJson(pid, versionName, versionCode, uptimeMs, lastCrash, logcat)
                        .toString().toByteArray(Charsets.UTF_8)
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${jsonBytes.size}\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    socket.getOutputStream().apply {
                        write(headers.toByteArray(Charsets.UTF_8))
                        write(jsonBytes)
                        flush()
                    }
                }

                method == "POST" && rawPath == "/api/debug/clear_crash" -> {
                    val cleared = clearLastCrash(context)
                    val jsonBytes = """{"status":"ok","cleared":$cleared}""".toByteArray(Charsets.UTF_8)
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${jsonBytes.size}\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    socket.getOutputStream().apply {
                        write(headers.toByteArray(Charsets.UTF_8))
                        write(jsonBytes)
                        flush()
                    }
                }

                method == "POST" && rawPath == "/api/photo/hide" -> {
                    val bodyStr = readBodyString(input, contentLength)
                    val reqObj = try { org.json.JSONObject(bodyStr) } catch (_: Exception) { org.json.JSONObject() }
                    val photoId = reqObj.optString("photoId", "").trim()
                    val days = reqObj.optInt("days", 30)
                    if (photoId.isEmpty()) {
                        sendResponse(socket, 400, "Bad Request", "application/json", """{"error":"photoId required"}""".toByteArray(Charsets.UTF_8))
                    } else {
                        val durationMs = if (days <= 0) 0L else days.toLong() * 86_400_000L
                        SnoozedPhotosStore.snooze(context, photoId, durationMs)
                        val respJson = """{"status":"ok","photoId":${org.json.JSONObject.quote(photoId)},"days":$days}"""
                        sendResponse(socket, 200, "OK", "application/json", respJson.toByteArray(Charsets.UTF_8))
                    }
                }

                else -> {
                    sendResponse(socket, 404, "Not Found", "text/plain", "Not Found".toByteArray())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling client request", e)
        } finally {
            try {
                socket.close()
            } catch (ignored: Exception) {}
        }
    }

    private fun handleNewAlbumUrl(prefs: SharedPreferences, url: String, overwrite: Boolean = false): Boolean {
        val listener = onUrlReceived
        if (listener != null) {
            return listener.invoke(url)
        }
        if (PhotoSources.matches(url)) {
            if (overwrite) {
                Albums.setExclusive(prefs, listOf(url))
                Log.i(TAG, "Album set exclusive (overwrite) via local web form: $url")
            } else {
                Albums.addAndEnable(context, url)
                Log.i(TAG, "Album added (append) via local web form: $url")
            }
            context.sendBroadcast(
                Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                    .setPackage(context.packageName)
                    .putExtra("message", if (overwrite) "#setalbum:$url" else "#addalbum:$url")
            )
            return true
        }
        return false
    }

    private fun serveCachedPhoto(socket: Socket, id: String) {
        val file = File(cacheDir, md5(id) + ".img")
        if (file.exists() && file.length() > 0) {
            val out = socket.getOutputStream()
            val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: ${file.length()}\r\n" +
                    "Cache-Control: public, max-age=86400\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n\r\n"
            out.write(headers.toByteArray(Charsets.UTF_8))
            FileInputStream(file).use { fis ->
                val buffer = ByteArray(16384)
                var bytesRead: Int
                while (fis.read(buffer).also { bytesRead = it } != -1) {
                    out.write(buffer, 0, bytesRead)
                }
            }
            out.flush()
        } else {
            // Redirect to remote image if not yet downloaded to local disk
            if (id.startsWith("http://") || id.startsWith("https://")) {
                val out = socket.getOutputStream()
                val headers = "HTTP/1.1 302 Found\r\n" +
                        "Location: $id\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(Charsets.UTF_8))
                out.flush()
            } else {
                sendResponse(socket, 404, "Not Found", "text/plain", "Image not found".toByteArray())
            }
        }
    }

    private fun getSlidesJson(prefs: SharedPreferences): String {
        val enabledAlbums = Albums.enabled(prefs)
        val buckets = ArrayList<List<Slide>>(enabledAlbums.size)
        for (url in enabledAlbums) {
            buckets.add(AlbumCache.read(prefs, url) ?: emptyList())
        }

        val playback = prefs.getString(
            ConfigReceiver.KEY_ALBUM_PLAYBACK,
            ConfigReceiver.DEFAULT_ALBUM_PLAYBACK
        ) ?: ConfigReceiver.DEFAULT_ALBUM_PLAYBACK

        val slides = when (playback) {
            "album_priority" -> buckets.flatten()
            else -> interleaveSlides(buckets)
        }

        val arr = JSONArray()
        for (s in slides) {
            val obj = JSONObject()
                .put("id", s.id)
                .put("caption", Slide.sanitizeCaption(s.caption) ?: "")
                .put("timeMs", s.timeMs)
                .put("portrait", s.portrait)
                .put("photoUrl", "/api/photo?id=" + java.net.URLEncoder.encode(s.id, "UTF-8"))
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun interleaveSlides(buckets: List<List<Slide>>): List<Slide> {
        val nonNull = buckets.filter { it.isNotEmpty() }
        if (nonNull.isEmpty()) return emptyList()
        val total = nonNull.sumOf { it.size }
        val out = ArrayList<Slide>(total)
        val iters = nonNull.map { it.iterator() }
        while (out.size < total) {
            for (it in iters) {
                if (it.hasNext()) out.add(it.next())
            }
        }
        return out
    }

    private fun parseQueryParam(queryString: String, key: String): String? {
        if (queryString.isEmpty()) return null
        val pairs = queryString.split("&")
        for (pair in pairs) {
            val parts = pair.split("=")
            if (parts.size == 2 && parts[0] == key) {
                return try {
                    URLDecoder.decode(parts[1], "UTF-8")
                } catch (_: Exception) {
                    parts[1]
                }
            }
        }
        return null
    }

    private fun parseFormUrl(body: String): String? {
        val pairs = body.split("&")
        for (pair in pairs) {
            val parts = pair.split("=")
            if (parts.size == 2 && parts[0] == "url") {
                return try {
                    URLDecoder.decode(parts[1], "UTF-8")
                } catch (_: Exception) {
                    null
                }
            }
        }
        return null
    }

    private fun sendResponse(socket: Socket, statusCode: Int, statusText: String, contentType: String, content: ByteArray) {
        val out: OutputStream = socket.getOutputStream()
        val headers = "HTTP/1.1 $statusCode $statusText\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${content.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, PUT, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: *\r\n" +
                "Connection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(content)
        out.flush()
    }

    private fun md5(s: String): String {
        val md = MessageDigest.getInstance("MD5")
        val digest = md.digest(s.toByteArray(Charsets.UTF_8))
        return String.format("%032x", BigInteger(1, digest))
    }

    private fun getSlideshowHtml(prefs: SharedPreferences): String {
        val delaySec = (prefs.getLong(ConfigReceiver.KEY_DELAY_MS, ConfigReceiver.DEFAULT_DELAY_MS) / 1000).coerceAtLeast(3)
        val fadeMs = prefs.getLong(ConfigReceiver.KEY_FADE_MS, ConfigReceiver.DEFAULT_FADE_MS).coerceIn(400L, 3000L)
        val fadeSec = fadeMs / 1000f
        val transitionMode = prefs.getString(ConfigReceiver.KEY_TRANSITION, ConfigReceiver.DEFAULT_TRANSITION) ?: "slide"
        val kenBurns = prefs.getBoolean(ConfigReceiver.KEY_KEN_BURNS, ConfigReceiver.DEFAULT_KEN_BURNS)
        val zoomFill = prefs.getBoolean(ConfigReceiver.KEY_ZOOM_FILL, ConfigReceiver.DEFAULT_ZOOM_FILL)
        val showPairs = prefs.getBoolean(ConfigReceiver.KEY_PAIRS, ConfigReceiver.DEFAULT_PAIRS)
        val showClock = prefs.getBoolean(ConfigReceiver.KEY_CLOCK, ConfigReceiver.DEFAULT_CLOCK)
        val clock24h = prefs.getBoolean(ConfigReceiver.KEY_CLOCK_24H, ConfigReceiver.DEFAULT_CLOCK_24H)
        val showCaptions = prefs.getBoolean(ConfigReceiver.KEY_CAPTIONS, ConfigReceiver.DEFAULT_CAPTIONS)
        val weatherFahrenheit = prefs.getBoolean(ConfigReceiver.KEY_WEATHER_FAHRENHEIT, ConfigReceiver.DEFAULT_WEATHER_FAHRENHEIT)

        val clockDx = prefs.getFloat(ConfigReceiver.KEY_CLOCK_DX, ConfigReceiver.DEFAULT_CLOCK_DX)
        val clockDy = prefs.getFloat(ConfigReceiver.KEY_CLOCK_DY, ConfigReceiver.DEFAULT_CLOCK_DY)
        val clockScale = prefs.getFloat(ConfigReceiver.KEY_CLOCK_SCALE, ConfigReceiver.DEFAULT_CLOCK_SCALE)

        val dateDx = prefs.getFloat(ConfigReceiver.KEY_DATE_DX, ConfigReceiver.DEFAULT_DATE_DX)
        val dateDy = prefs.getFloat(ConfigReceiver.KEY_DATE_DY, ConfigReceiver.DEFAULT_DATE_DY)
        val dateScale = prefs.getFloat(ConfigReceiver.KEY_DATE_SCALE, ConfigReceiver.DEFAULT_DATE_SCALE)

        val clockOnlyDx = prefs.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_DX, ConfigReceiver.DEFAULT_CLOCK_ONLY_DX)
        val clockOnlyDy = prefs.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_DY, ConfigReceiver.DEFAULT_CLOCK_ONLY_DY)
        val clockOnlyScale = prefs.getFloat(ConfigReceiver.KEY_CLOCK_ONLY_SCALE, ConfigReceiver.DEFAULT_CLOCK_ONLY_SCALE)

        val nightClock = prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, ConfigReceiver.DEFAULT_NIGHT_CLOCK) &&
            !ConfigReceiver.isNightClockSuppressed(prefs)
        val nightStartMin = prefs.getInt(ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN, ConfigReceiver.DEFAULT_NIGHT_CLOCK_START_MIN)
        val nightEndMin = prefs.getInt(ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN, ConfigReceiver.DEFAULT_NIGHT_CLOCK_END_MIN)
        val nightWarmth = prefs.getBoolean(ConfigReceiver.KEY_NIGHT, ConfigReceiver.DEFAULT_NIGHT)

        return """
<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
  <title>Portal Frame Slideshow</title>
  <style>
    * { box-sizing: border-box; margin: 0; padding: 0; user-select: none; -webkit-user-select: none; }
    html, body {
      padding-top: max(16px, env(safe-area-inset-top));
      width: 100%; height: 100%; overflow: hidden;
      background-color: #000000;
      font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", "SF Pro Text", "Helvetica Neue", Inter, Arial, sans-serif;
      color: #FFFFFF;
    }
    #stage {
      position: relative; width: 100%; height: 100%; overflow: hidden; background: #000000;
    }
    
    .slide-layer {
      position: absolute; top: 0; left: 0; width: 100%; height: 100%;
      will-change: transform, opacity;
      display: flex; align-items: center; justify-content: center;
      opacity: 0; z-index: 1;
      ${if (transitionMode == "slide") {
            "transition: transform ${fadeSec}s cubic-bezier(0.22, 1, 0.36, 1), opacity ${fadeSec}s ease;"
        } else {
            "transition: opacity ${fadeSec}s ease-in-out, transform ${fadeSec}s ease-in-out;"
        }}
    }
    
    .slide-layer.active {
      opacity: 1; z-index: 2;
      transform: translate3d(0, 0, 0) scale(1);
    }
    
    .slide-layer.incoming {
      ${if (transitionMode == "slide") "transform: translate3d(100%, 0, 0);" else if (transitionMode == "fade_zoom") "transform: scale(1.06);" else "transform: translate3d(0, 0, 0);"}
      opacity: 0;
    }
    
    .slide-layer.outgoing {
      ${if (transitionMode == "slide") "transform: translate3d(-30%, 0, 0);" else if (transitionMode == "fade_zoom") "transform: scale(0.96);" else "transform: translate3d(0, 0, 0);"}
      opacity: 0; z-index: 1;
    }

    /* Blurred Background Fill Layer */
    .photo-container {
      position: relative; width: 100%; height: 100%; overflow: hidden;
      display: flex; align-items: center; justify-content: center;
    }
    
    .bg-blur {
      position: absolute; top: -10%; left: -10%; width: 120%; height: 120%;
      background-size: cover; background-position: center;
      filter: blur(44px) brightness(0.55) saturate(1.3);
      transform: scale(1.12);
      z-index: 1;
      ${if (kenBurns) "animation: kenBurnsBg 26s ease-in-out alternate infinite;" else ""}
    }
    
    .scrim {
      position: absolute; top: 0; left: 0; width: 100%; height: 100%;
      background: rgba(0, 0, 0, 0.28);
      z-index: 2;
    }
    
    .fg-photo {
      position: absolute; top: 0; left: 0; width: 100%; height: 100%;
      object-fit: ${if (zoomFill) "cover" else "contain"};
      z-index: 3;
      filter: drop-shadow(0 14px 40px rgba(0,0,0,0.65));
      ${if (kenBurns) "animation: kenBurnsFg 24s ease-in-out alternate infinite;" else ""}
    }
    
    /* Smart Dual-Photo Pairing */
    .photo-pair-container {
      display: flex; width: 100%; height: 100%; gap: 16px; padding: 20px;
      justify-content: center; align-items: center; z-index: 3;
      position: relative;
    }
    .photo-pair-item {
      flex: 1; height: 100%; object-fit: contain; border-radius: 14px;
      filter: drop-shadow(0 12px 36px rgba(0,0,0,0.6));
    }
    
    @keyframes kenBurnsFg {
      0% { transform: scale(1.0) translate(0, 0); }
      50% { transform: scale(1.06) translate(-1.2%, -1%); }
      100% { transform: scale(1.03) translate(1%, 1.2%); }
    }
    
    @keyframes kenBurnsBg {
      0% { transform: scale(1.12) translate(0, 0); }
      50% { transform: scale(1.18) translate(1.5%, 1%); }
      100% { transform: scale(1.14) translate(-1%, -1.2%); }
    }

    /* Ambient Overlay Widgets */
    #clock-widget {
      position: absolute; bottom: 32px; left: 36px; z-index: 10;
      display: ${if (showClock) "flex" else "none"}; flex-direction: column;
      text-shadow: 0 3px 20px rgba(0,0,0,0.85);
      transform: translate(${clockDx * 100}vw, ${clockDy * 100}vh) scale(${clockScale});
      transform-origin: bottom left;
      touch-action: none;
      cursor: grab;
    }
    
    #clock-time {
      font-size: 68px; font-weight: 300; letter-spacing: -1.5px; line-height: 1;
      font-variant-numeric: tabular-nums;
    }
    
    #clock-date {
      font-size: 20px; font-weight: 400; opacity: 0.92; margin-top: 6px; letter-spacing: 0.2px;
      transform: translate(${dateDx * 100}vw, ${dateDy * 100}vh) scale(${dateScale});
      transform-origin: bottom left;
    }

    #memory-badge {
      position: absolute; top: 32px; left: 36px; z-index: 10;
      display: ${if (showCaptions) "flex" else "none"}; align-items: center; gap: 8px;
      padding: 9px 18px; border-radius: 22px;
      background: rgba(0, 0, 0, 0.45); backdrop-filter: blur(24px); -webkit-backdrop-filter: blur(24px);
      border: 1px solid rgba(255, 255, 255, 0.16);
      font-size: 15px; font-weight: 500; letter-spacing: 0.3px;
      text-shadow: 0 1px 4px rgba(0,0,0,0.8);
      opacity: 0; transition: opacity 0.8s ease-in-out;
    }
    #memory-badge.visible { opacity: 1; }

    /* Scheduled Full-Screen Night Clock */
    #night-clock-view {
      position: absolute; top: 0; left: 0; width: 100%; height: 100%;
      background-color: #000000; z-index: 50;
      display: none; align-items: center; justify-content: center;
      text-align: center;
      opacity: 0; transition: opacity 1.2s ease-in-out;
    }
    #night-clock-view.active { display: flex; opacity: 1; }
    
    #night-clock-box {
      display: flex; flex-direction: column; align-items: center; justify-content: center;
      color: ${if (nightWarmth) "#FFB340" else "#FFFFFF"};
      text-shadow: 0 4px 30px ${if (nightWarmth) "rgba(255,179,64,0.35)" else "rgba(255,255,255,0.25)"};
      transform: translate(${clockOnlyDx * 100}vw, ${clockOnlyDy * 100}vh) scale(${clockOnlyScale});
      transform-origin: center center;
    }
    #night-clock-time {
      font-size: 130px; font-weight: 300; letter-spacing: -3px; line-height: 1;
      font-variant-numeric: tabular-nums;
    }
    #night-clock-date {
      font-size: 24px; font-weight: 400; opacity: 0.85; margin-top: 14px; letter-spacing: 0.3px;
    }
    
    #night-exit-btn {
      position: absolute; top: 32px; right: 36px; z-index: 60;
      background: rgba(255, 255, 255, 0.15); backdrop-filter: blur(20px); -webkit-backdrop-filter: blur(20px);
      border: 1px solid rgba(255, 255, 255, 0.25);
      color: #FFFFFF; font-size: 16px; font-weight: 500;
      padding: 10px 24px; border-radius: 20px; cursor: pointer;
      outline: none;
    }

    #empty-state {
      position: absolute; top: 0; left: 0; width: 100%; height: 100%;
      display: flex; flex-direction: column; align-items: center; justify-content: center;
      z-index: 5; text-align: center; padding: 24px;
    }

    /* Apple Dynamic Island Now Playing Overlay */
    #now-playing-pill {
      position: absolute; top: 26px; left: 50%;
      transform: translateX(-50%) scale(0.92);
      background: rgba(22, 22, 26, 0.76);
      backdrop-filter: blur(28px) saturate(190%);
      -webkit-backdrop-filter: blur(28px) saturate(190%);
      border: 1px solid rgba(255, 255, 255, 0.18);
      border-radius: 36px;
      padding: 6px 18px 6px 8px;
      display: none; align-items: center; gap: 12px;
      box-shadow: 0 14px 40px rgba(0, 0, 0, 0.6), 0 0 0 1px rgba(0,0,0,0.3);
      z-index: 25; opacity: 0;
      transition: opacity 0.4s ease, transform 0.4s cubic-bezier(0.18, 0.89, 0.32, 1.28);
    }
    #now-playing-pill.visible {
      display: flex; opacity: 1; transform: translateX(-50%) scale(1);
    }
    .np-art {
      width: 44px; height: 44px; border-radius: 50%; object-fit: cover;
      box-shadow: 0 4px 14px rgba(0,0,0,0.6);
      animation: spinVinyl 16s linear infinite;
    }
    @keyframes spinVinyl {
      from { transform: rotate(0deg); }
      to { transform: rotate(360deg); }
    }
    .np-info {
      display: flex; flex-direction: column; max-width: 200px;
    }
    .np-title {
      font-size: 14px; font-weight: 700; color: #FFFFFF;
      white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
    }
    .np-artist-row {
      display: flex; align-items: center; gap: 5px; margin-top: 2px;
    }
    .np-source-badge {
      background: #1DB954; color: #000000; font-size: 9px; font-weight: 800;
      padding: 1px 5px; border-radius: 5px; text-transform: uppercase;
      letter-spacing: 0.4px;
    }
    .np-artist {
      font-size: 11.5px; color: #A1A1A6;
      white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
      max-width: 140px;
    }
    .np-eq {
      display: flex; align-items: flex-end; gap: 2.5px; height: 16px; margin: 0 2px;
    }
    .np-eq-bar {
      width: 3px; background: #1DB954; border-radius: 2px;
      animation: bounce 1.1s ease-in-out infinite alternate;
    }
    .np-eq-bar:nth-child(1) { height: 50%; animation-delay: 0.1s; }
    .np-eq-bar:nth-child(2) { height: 95%; animation-delay: 0.3s; }
    .np-eq-bar:nth-child(3) { height: 40%; animation-delay: 0.2s; }
    @keyframes bounce {
      0% { height: 25%; }
      100% { height: 100%; }
    }
    .np-controls {
      display: flex; align-items: center; gap: 6px;
    }
    .np-btn {
      width: 32px; height: 32px; border-radius: 50%;
      background: rgba(255, 255, 255, 0.1); border: none; color: #FFFFFF;
      font-size: 13px; display: flex; align-items: center; justify-content: center;
      cursor: pointer; transition: background 0.15s, transform 0.1s;
    }
    .np-btn:hover { background: rgba(255, 255, 255, 0.22); }
    .np-btn:active { transform: scale(0.92); }
    #empty-state h1 { font-size: 28px; margin-bottom: 12px; font-weight: 600; }
    #empty-state p { font-size: 16px; opacity: 0.7; max-width: 440px; line-height: 1.5; }
    #empty-state a {
      margin-top: 20px; display: inline-block; padding: 12px 24px;
      background: #007AFF; color: #FFF; border-radius: 10px;
      text-decoration: none; font-weight: 600; font-size: 15px;
    }
  </style>
</head>
<body>
  <div id="stage">
    <div id="layer-a" class="slide-layer active"></div>
    <div id="layer-b" class="slide-layer incoming"></div>

    <div id="now-playing-pill">
      <img id="np-art" class="np-art" src="" alt="art">
      <div class="np-info">
        <span id="np-title" class="np-title"></span>
        <div class="np-artist-row">
          <span id="np-source" class="np-source-badge">SPOTIFY</span>
          <span id="np-artist" class="np-artist"></span>
        </div>
      </div>
      <div class="np-eq"><div class="np-eq-bar"></div><div class="np-eq-bar"></div><div class="np-eq-bar"></div></div>
      <div class="np-controls">
        <button class="np-btn" onclick="controlMedia('prev')">⏮</button>
        <button id="np-play-btn" class="np-btn" onclick="controlMedia('play_pause')">⏸</button>
        <button class="np-btn" onclick="controlMedia('next')">⏭</button>
      </div>
    </div>

    <div id="memory-badge">
      <span id="badge-icon">✨</span>
      <span id="badge-text">Moments</span>
    </div>

    <div id="clock-widget">
      <div id="clock-time">12:00</div>
      <div id="clock-date">Wednesday, September 2</div>
    </div>

    <!-- Full-Screen Night Clock -->
    <div id="night-clock-view">
      <div id="night-clock-box">
        <div id="night-clock-time">12:00 AM</div>
        <div id="night-clock-date">Wednesday, September 2</div>
      </div>
      <button id="night-exit-btn">Exit</button>
    </div>

    <div id="empty-state" style="display: none;">
      <h1>Portal Frame</h1>
      <p>No photos found in your shared albums yet. Add an album from your phone to start the slideshow.</p>
      <a href="/add" target="_blank">Add Album</a>
    </div>
  </div>

  <script>
    const CONFIG = {
      delaySec: $delaySec,
      fadeSec: $fadeSec,
      transitionMode: "$transitionMode",
      showPairs: $showPairs,
      zoomFill: $zoomFill,
      clock24h: $clock24h,
      showCaptions: $showCaptions,
      weatherFahrenheit: $weatherFahrenheit,
      nightClock: $nightClock,
      nightStartMin: $nightStartMin,
      nightEndMin: $nightEndMin
    };

    let slides = [];
    let currentIndex = 0;
    let currentLayer = 'a';
    let slideTimer = null;
    let nightExitUntilMs = 0;
    let weatherString = "";

    // Clock and Date updates
    function updateClock() {
      const now = new Date();
      let hours = now.getHours();
      const minutes = String(now.getMinutes()).padStart(2, '0');
      let timeStr = "";
      let nightTimeStr = "";
      if (CONFIG.clock24h) {
        timeStr = String(hours).padStart(2, '0') + ":" + minutes;
        nightTimeStr = timeStr;
      } else {
        const ampm = hours >= 12 ? ' PM' : ' AM';
        const displayHours = hours % 12 || 12;
        timeStr = displayHours + ":" + minutes;
        nightTimeStr = displayHours + ":" + minutes + " " + ampm;
      }
      document.getElementById('clock-time').textContent = timeStr;
      document.getElementById('night-clock-time').textContent = nightTimeStr;

      const options = { weekday: 'short', month: 'short', day: 'numeric' };
      const dateText = now.toLocaleDateString(undefined, options);
      const fullDateLine = weatherString ? (dateText + "   " + weatherString) : dateText;
      document.getElementById('clock-date').textContent = fullDateLine;
      document.getElementById('night-clock-date').textContent = fullDateLine;

      checkNightClock(now);
    }
    setInterval(updateClock, 1000);
    updateClock();

    function isMinuteInRange(minute, start, end) {
      if (start === end) return true;
      return start < end ? (minute >= start && minute < end) : (minute >= start || minute < end);
    }

    function checkNightClock(now) {
      if (!CONFIG.nightClock) return;
      const minute = now.getHours() * 60 + now.getMinutes();
      const inNightRange = isMinuteInRange(minute, CONFIG.nightStartMin, CONFIG.nightEndMin);
      const isExited = Date.now() < nightExitUntilMs;
      
      const nightView = document.getElementById('night-clock-view');
      const clockWidget = document.getElementById('clock-widget');
      const memoryBadge = document.getElementById('memory-badge');

      if (inNightRange && !isExited) {
        if (!nightView.classList.contains('active')) {
          nightView.classList.add('active');
          clockWidget.style.display = 'none';
          memoryBadge.style.display = 'none';
        }
      } else {
        if (nightView.classList.contains('active')) {
          nightView.classList.remove('active');
          clockWidget.style.display = CONFIG.showClock ? 'flex' : 'none';
          memoryBadge.style.display = CONFIG.showCaptions ? 'flex' : 'none';
        }
      }
    }

    document.getElementById('night-exit-btn').addEventListener('click', (e) => {
      e.stopPropagation();
      nightExitUntilMs = Date.now() + 5 * 60 * 1000; // 5 minute snooze
      document.getElementById('night-clock-view').classList.remove('active');
      document.getElementById('clock-widget').style.display = 'flex';
      nextSlide();
    });

    // Format Relative Memory Badges
    function formatRelativeDate(timeMs) {
      if (!timeMs || timeMs <= 0) return "";
      const now = Date.now();
      const diffDays = Math.round((now - timeMs) / (1000 * 60 * 60 * 24));
      if (diffDays <= 1) return "Today";
      if (diffDays === 2) return "Yesterday";
      if (diffDays < 7) return diffDays + " days ago";
      if (diffDays < 14) return "1 week ago";
      if (diffDays < 30) return Math.round(diffDays / 7) + " weeks ago";
      if (diffDays < 60) return "1 month ago";
      if (diffDays < 365) return Math.round(diffDays / 30) + " months ago";
      const years = Math.round(diffDays / 365);
      return years === 1 ? "1 year ago today ✨" : years + " years ago today ✨";
    }

    // Render Slide with Blurred Background Fill
    function showSlide(index) {
      if (!slides || slides.length === 0) return;
      const slide = slides[index % slides.length];
      const targetLayerId = currentLayer === 'a' ? 'layer-b' : 'layer-a';
      const prevLayerId = currentLayer === 'a' ? 'layer-a' : 'layer-b';

      const targetEl = document.getElementById(targetLayerId);
      const prevEl = document.getElementById(prevLayerId);

      targetEl.innerHTML = '';
      
      const photoUrl = slide.photoUrl || slide.id;
      
      const container = document.createElement('div');
      container.className = 'photo-container';

      if (!CONFIG.zoomFill) {
        const bgBlur = document.createElement('div');
        bgBlur.className = 'bg-blur';
        bgBlur.style.backgroundImage = 'url("' + photoUrl + '")';
        container.appendChild(bgBlur);

        const scrim = document.createElement('div');
        scrim.className = 'scrim';
        container.appendChild(scrim);
      }

      const fgPhoto = document.createElement('img');
      fgPhoto.className = 'fg-photo';
      fgPhoto.src = photoUrl;
      container.appendChild(fgPhoto);

      targetEl.appendChild(container);

      targetEl.className = 'slide-layer incoming';
      // Force reflow for smooth animation
      void targetEl.offsetWidth;

      targetEl.className = 'slide-layer active';
      prevEl.className = 'slide-layer outgoing';
      currentLayer = currentLayer === 'a' ? 'b' : 'a';

      // Update Memory Timeline Badge
      const badge = document.getElementById('memory-badge');
      const badgeText = document.getElementById('badge-text');
      const relTime = formatRelativeDate(slide.timeMs);
      const caption = slide.caption || relTime;
      if (CONFIG.showCaptions && caption) {
        badgeText.textContent = caption;
        badge.className = 'visible';
      } else {
        badge.className = '';
      }

      // Preload next 2 images
      const next1 = (index + 1) % slides.length;
      const next2 = (index + 2) % slides.length;
      if (slides[next1]) { new Image().src = slides[next1].photoUrl || slides[next1].id; }
      if (slides[next2]) { new Image().src = slides[next2].photoUrl || slides[next2].id; }
    }

    function nextSlide() {
      if (slides.length === 0) return;
      currentIndex = (currentIndex + 1) % slides.length;
      showSlide(currentIndex);
    }

    async function fetchSlides() {
      try {
        const res = await fetch('/api/slides');
        if (res.ok) {
          const data = await res.json();
          if (Array.isArray(data) && data.length > 0) {
            slides = data;
            document.getElementById('empty-state').style.display = 'none';
            if (!slideTimer) {
              showSlide(0);
              slideTimer = setInterval(nextSlide, CONFIG.delaySec * 1000);
            }
          } else {
            if (slides.length === 0) {
              document.getElementById('empty-state').style.display = 'flex';
            }
          }
        }
      } catch (e) {
        console.error("Failed to fetch slides", e);
      }
    }

    fetchSlides();
    setInterval(fetchSlides, 60000);

    // Interactive Drag & Pinch Clock Resizing
    (function enableClockGestures() {
      const widget = document.getElementById('clock-widget');
      let isDragging = false;
      let startX = 0, startY = 0;
      let curDx = ${clockDx}, curDy = ${clockDy}, curScale = ${clockScale};
      let initialDist = 0;

      widget.addEventListener('touchstart', (e) => {
        if (e.touches.length === 1) {
          isDragging = true;
          startX = e.touches[0].clientX - (curDx * window.innerWidth);
          startY = e.touches[0].clientY - (curDy * window.innerHeight);
        } else if (e.touches.length === 2) {
          isDragging = false;
          initialDist = Math.hypot(
            e.touches[0].clientX - e.touches[1].clientX,
            e.touches[0].clientY - e.touches[1].clientY
          );
        }
      });

      widget.addEventListener('touchmove', (e) => {
        if (isDragging && e.touches.length === 1) {
          curDx = (e.touches[0].clientX - startX) / window.innerWidth;
          curDy = (e.touches[0].clientY - startY) / window.innerHeight;
          widget.style.transform = 'translate(' + (curDx * 100) + 'vw, ' + (curDy * 100) + 'vh) scale(' + curScale + ')';
        } else if (e.touches.length === 2 && initialDist > 0) {
          const newDist = Math.hypot(
            e.touches[0].clientX - e.touches[1].clientX,
            e.touches[0].clientY - e.touches[1].clientY
          );
          curScale = Math.max(0.6, Math.min(2.5, curScale * (newDist / initialDist)));
          initialDist = newDist;
          widget.style.transform = 'translate(' + (curDx * 100) + 'vw, ' + (curDy * 100) + 'vh) scale(' + curScale + ')';
        }
      });

      widget.addEventListener('touchend', () => {
        isDragging = false;
        fetch('/api/config', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ clock_dx: curDx, clock_dy: curDy, clock_scale: curScale })
        }).catch(() => {});
      });
    })();

    // Now Playing Media Controller and Live Polling
    async function controlMedia(action) {
      try {
        await fetch('/api/media/control', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ action: action })
        });
        setTimeout(pollNowPlaying, 300);
      } catch (e) {
        console.error("Media control failed", e);
      }
    }

    async function pollNowPlaying() {
      try {
        const res = await fetch('/api/media/status');
        if (res.ok) {
          const data = await res.json();
          const pill = document.getElementById('now-playing-pill');
          if (data && data.isPlaying && data.track) {
            document.getElementById('np-title').textContent = data.track || "Playing";
            document.getElementById('np-artist').textContent = data.artist || "";
            const sourceEl = document.getElementById('np-source');
            const sourceName = (data.source || "Spotify").toUpperCase();
            sourceEl.textContent = sourceName;
            if (sourceName.indexOf('AIRPLAY') >= 0) {
              sourceEl.style.background = '#007AFF';
              sourceEl.style.color = '#FFFFFF';
            } else {
              sourceEl.style.background = '#1DB954';
              sourceEl.style.color = '#000000';
            }
            const artEl = document.getElementById('np-art');
            if (data.artUrl) {
              const newSrc = data.artUrl + (data.artUrl.indexOf('?') >= 0 ? '&' : '?') + 't=' + encodeURIComponent(data.track);
              if (artEl.dataset.track !== data.track) {
                artEl.src = newSrc;
                artEl.dataset.track = data.track;
              }
              artEl.style.display = 'block';
            } else {
              artEl.style.display = 'none';
            }
            document.getElementById('np-play-btn').textContent = data.isPlaying ? '⏸' : '▶';
            pill.classList.add('visible');
          } else {
            pill.classList.remove('visible');
          }
        }
      } catch (e) {
        // Silently ignore temporary fetch errors
      }
    }
    setInterval(pollNowPlaying, 3000);
    pollNowPlaying();

    // Tap anywhere to advance slide
    document.body.addEventListener('click', (e) => {
      if (e.target.tagName === 'A' || e.target.id === 'night-exit-btn' || e.target.closest('#clock-widget') || e.target.closest('#now-playing-pill')) return;
      nextSlide();
      clearInterval(slideTimer);
      slideTimer = setInterval(nextSlide, CONFIG.delaySec * 1000);
    });
  </script>
</body>
</html>
        """.trimIndent()
    }

    private fun parseFormParam(body: String, key: String): String? {
        val pairs = body.split("&")
        for (pair in pairs) {
            val parts = pair.split("=")
            if (parts.size == 2 && parts[0] == key) {
                return try {
                    URLDecoder.decode(parts[1], "UTF-8")
                } catch (_: Exception) {
                    null
                }
            }
        }
        return null
    }

    private fun parseJsonMessage(body: String): String? {
        return try {
            val json = JSONObject(body)
            if (json.has("message")) json.getString("message") else null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseJsonField(body: String, field: String): String? {
        return try {
            val json = JSONObject(body)
            if (json.has(field) && !json.isNull(field)) json.optString(field) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeHtml(s: String): String {
        return s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#x27;")
    }

    private fun getAddAlbumHtml(): String {
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
              <title>Add Album to Frame</title>
              <style>
                * { box-sizing: border-box; margin: 0; padding: 0; }
                body {
                  font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", "Segoe UI", Roboto, sans-serif;
                  background-color: #0E0E10;
                  color: #FFFFFF;
                  padding: 24px;
                  display: flex;
                  flex-direction: column;
                  align-items: center;
                  justify-content: center;
                  min-height: 100vh;
                }
                .card {
                  background-color: #1C1C1E;
                  border-radius: 20px;
                  padding: 32px 24px;
                  width: 100%;
                  max-width: 440px;
                  box-shadow: 0 16px 36px rgba(0,0,0,0.5);
                  border: 1px solid rgba(255,255,255,0.1);
                }
                h1 {
                  font-size: 22px;
                  margin-bottom: 8px;
                  font-weight: 700;
                  text-align: center;
                }
                p {
                  font-size: 14px;
                  color: #8E8E93;
                  margin-bottom: 24px;
                  text-align: center;
                  line-height: 1.5;
                }
                label {
                  display: block;
                  font-size: 13px;
                  color: #A1A1A6;
                  margin-bottom: 8px;
                  font-weight: 600;
                }
                input[type="text"] {
                  width: 100%;
                  padding: 16px;
                  border: 1px solid #38383A;
                  background-color: #2C2C2E;
                  color: #FFFFFF;
                  border-radius: 12px;
                  font-size: 15px;
                  margin-bottom: 12px;
                  outline: none;
                  transition: border-color 0.2s;
                }
                input[type="text"]:focus {
                  border-color: #007AFF;
                }
                .btn-row {
                  display: flex;
                  gap: 10px;
                  margin-bottom: 16px;
                }
                .btn-secondary {
                  flex: 1;
                  padding: 12px;
                  background-color: #2C2C2E;
                  color: #FFFFFF;
                  border: 1px solid #38383A;
                  border-radius: 10px;
                  font-size: 14px;
                  font-weight: 600;
                  cursor: pointer;
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  gap: 6px;
                }
                .btn-primary {
                  width: 100%;
                  padding: 16px;
                  background-color: #007AFF;
                  color: #FFFFFF;
                  border: none;
                  border-radius: 12px;
                  font-size: 16px;
                  font-weight: 600;
                  cursor: pointer;
                  box-shadow: 0 4px 14px rgba(0,122,255,0.4);
                }
                .footer {
                  margin-top: 24px;
                  font-size: 12px;
                  color: #636366;
                  text-align: center;
                }
              </style>
            </head>
            <body>
              <div class="card">
                <h1>Add Shared Album</h1>
                <p>Paste the shared album link from Google Photos or iCloud to display it on your Portal.</p>
                <form method="POST" action="/add">
                  <label for="url">Album Link</label>
                  <input type="text" id="url" name="url" placeholder="https://photos.app.goo.gl/..." required autocomplete="off" autofocus>
                  <div class="btn-row">
                    <button type="button" class="btn-secondary" onclick="pasteClipboard()">📋 Paste</button>
                    <button type="button" class="btn-secondary" onclick="clearField()">✕ Clear</button>
                  </div>
                  <div style="margin: 14px 0 18px 0; display: flex; flex-direction: column; gap: 8px; text-align: left;">
                    <label style="display: flex; align-items: center; gap: 8px; font-size: 13px; text-transform: none; color: #FFF; cursor: pointer; margin: 0;">
                      <input type="radio" name="mode" value="overwrite" checked style="accent-color: #007AFF;">
                      <span>Overwrite (plays new album, disables previous without deleting)</span>
                    </label>
                    <label style="display: flex; align-items: center; gap: 8px; font-size: 13px; text-transform: none; color: #FFF; cursor: pointer; margin: 0;">
                      <input type="radio" name="mode" value="append" style="accent-color: #007AFF;">
                      <span>Append (adds to existing albums)</span>
                    </label>
                  </div>
                  <button type="submit" class="btn-primary">Add to Frame</button>
                </form>
              </div>
              <div class="footer">Meta Portal Frame</div>

              <script>
                async function pasteClipboard() {
                  try {
                    const text = await navigator.clipboard.readText();
                    if (text) { document.getElementById('url').value = text; }
                  } catch (_) {}
                }
                function clearField() {
                  document.getElementById('url').value = '';
                  document.getElementById('url').focus();
                }
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun getMessageHtml(currentMsg: String): String {
        val safeCurrent = sanitizeHtml(currentMsg)
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
              <title>Post Announcement to Frame</title>
              <style>
                * { box-sizing: border-box; margin: 0; padding: 0; }
                body {
                  font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", "Segoe UI", Roboto, sans-serif;
                  background-color: #0E0E10;
                  color: #FFFFFF;
                  padding: 24px;
                  display: flex;
                  flex-direction: column;
                  align-items: center;
                  justify-content: center;
                  min-height: 100vh;
                }
                .card {
                  background-color: #1C1C1E;
                  border-radius: 20px;
                  padding: 32px 24px;
                  width: 100%;
                  max-width: 440px;
                  box-shadow: 0 16px 36px rgba(0,0,0,0.5);
                  border: 1px solid rgba(255,255,255,0.1);
                }
                h1 {
                  font-size: 22px;
                  margin-bottom: 8px;
                  font-weight: 700;
                  text-align: center;
                }
                p {
                  font-size: 14px;
                  color: #8E8E93;
                  margin-bottom: 20px;
                  text-align: center;
                  line-height: 1.5;
                }
                .active-box {
                  background: rgba(0, 122, 255, 0.15);
                  border: 1px solid rgba(0, 122, 255, 0.35);
                  border-radius: 12px;
                  padding: 12px 16px;
                  margin-bottom: 20px;
                  font-size: 14px;
                  color: #64D2FF;
                  text-align: center;
                }
                label {
                  display: block;
                  font-size: 13px;
                  color: #A1A1A6;
                  margin-bottom: 8px;
                  font-weight: 600;
                }
                textarea {
                  width: 100%;
                  padding: 14px;
                  border: 1px solid #38383A;
                  background-color: #2C2C2E;
                  color: #FFFFFF;
                  border-radius: 12px;
                  font-size: 15px;
                  min-height: 90px;
                  margin-bottom: 12px;
                  outline: none;
                  resize: none;
                  font-family: inherit;
                }
                textarea:focus {
                  border-color: #007AFF;
                }
                .emoji-bar {
                  display: flex;
                  gap: 8px;
                  margin-bottom: 16px;
                  overflow-x: auto;
                  padding-bottom: 4px;
                }
                .emoji-btn {
                  padding: 6px 12px;
                  background: #2C2C2E;
                  border: 1px solid #38383A;
                  border-radius: 20px;
                  font-size: 16px;
                  cursor: pointer;
                }
                .btn-row {
                  display: flex;
                  gap: 10px;
                  margin-top: 6px;
                }
                .btn-primary {
                  flex: 2;
                  padding: 16px;
                  background-color: #007AFF;
                  color: #FFFFFF;
                  border: none;
                  border-radius: 12px;
                  font-size: 16px;
                  font-weight: 600;
                  cursor: pointer;
                  box-shadow: 0 4px 14px rgba(0,122,255,0.4);
                }
                .btn-clear {
                  flex: 1;
                  padding: 16px;
                  background-color: #FF3B30;
                  color: #FFFFFF;
                  border: none;
                  border-radius: 12px;
                  font-size: 15px;
                  font-weight: 600;
                  cursor: pointer;
                }
                .footer {
                  margin-top: 24px;
                  font-size: 12px;
                  color: #636366;
                  text-align: center;
                }
              </style>
            </head>
            <body>
              <div class="card">
                <h1>Post Announcement</h1>
                <p>Display a custom banner on the Portal Frame (e.g. birthdays, welcome notes, or celebrations).</p>
                ${if (safeCurrent.isNotEmpty()) "<div class=\"active-box\"><strong>Currently active:</strong><br>$safeCurrent</div>" else ""}
                <form method="POST" action="/message">
                  <label for="message">Banner Message</label>
                  <textarea id="message" name="message" placeholder="🎉 Happy 30th Birthday Sarah! 🎂" required autofocus></textarea>
                  <div class="emoji-bar">
                    <button type="button" class="emoji-btn" onclick="addEmoji('🎉')">🎉</button>
                    <button type="button" class="emoji-btn" onclick="addEmoji('🎂')">🎂</button>
                    <button type="button" class="emoji-btn" onclick="addEmoji('❤️')">❤️</button>
                    <button type="button" class="emoji-btn" onclick="addEmoji('✨')">✨</button>
                    <button type="button" class="emoji-btn" onclick="addEmoji('🏡')">🏡</button>
                    <button type="button" class="emoji-btn" onclick="addEmoji('⭐')">⭐</button>
                  </div>
                  <div class="btn-row">
                    <button type="submit" class="btn-primary">Post Banner</button>
                    <button type="button" class="btn-clear" onclick="clearMessage()">✕ Clear</button>
                  </div>
                </form>
              </div>
              <div class="footer">Meta Portal Frame</div>

              <script>
                function addEmoji(e) {
                  const ta = document.getElementById('message');
                  ta.value += e;
                  ta.focus();
                }
                async function clearMessage() {
                  try {
                    await fetch('/api/message/clear', { method: 'POST' });
                    window.location.reload();
                  } catch (_) {}
                }
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun getMessageSuccessHtml(msg: String): String {
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>Message Posted</title>
              <style>
                body {
                  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                  background-color: #0E0E10;
                  color: #E0E0E0;
                  padding: 24px;
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  min-height: 100vh;
                  box-sizing: border-box;
                }
                .card {
                  background-color: #1C1C1E;
                  border-radius: 20px;
                  padding: 40px 24px;
                  width: 100%;
                  max-width: 400px;
                  box-shadow: 0 16px 36px rgba(0,0,0,0.5);
                  border: 1px solid rgba(255,255,255,0.1);
                  text-align: center;
                }
                .icon { font-size: 48px; color: #34C759; margin-bottom: 16px; }
                h1 { font-size: 22px; margin-bottom: 8px; color: #FFFFFF; font-weight: 700; }
                p { font-size: 15px; color: #8E8E93; line-height: 1.5; margin-bottom: 20px; }
                a { display: inline-block; padding: 12px 24px; background: #007AFF; color: #FFF; border-radius: 10px; text-decoration: none; font-weight: 600; }
              </style>
            </head>
            <body>
              <div class="card">
                <div class="icon">✓</div>
                <h1>Banner Posted!</h1>
                <p>Your message is now floating live on the Portal Frame:</p>
                <p style="color: #FFFFFF; font-weight: 600;">"$msg"</p>
                <a href="/message">Back</a>
              </div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun getUploadApkHtml(deviceName: String, isSpotifyInstalled: Boolean): String {
        val safeName = sanitizeHtml(deviceName)
        return """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="UTF-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
              <title>App Installer - $safeName</title>
              <style>
                * { box-sizing: border-box; margin: 0; padding: 0; }
                body {
                  font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
                  background-color: #0A0A0C;
                  color: #FFFFFF;
                  min-height: 100vh;
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  padding: 16px;
                  -webkit-tap-highlight-color: transparent;
                }
                .card {
                  background-color: #1C1C1E;
                  border: 1px solid rgba(255, 255, 255, 0.12);
                  border-radius: 28px;
                  padding: 28px 24px;
                  width: 100%;
                  max-width: 420px;
                  box-shadow: 0 20px 48px rgba(0, 0, 0, 0.7);
                  text-align: center;
                }
                .header {
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  gap: 10px;
                  margin-bottom: 6px;
                }
                .badge {
                  background: rgba(48, 209, 88, 0.15);
                  border: 1px solid rgba(48, 209, 88, 0.3);
                  color: #30D158;
                  font-size: 11px;
                  font-weight: 700;
                  padding: 4px 10px;
                  border-radius: 20px;
                  display: inline-block;
                  margin-bottom: 14px;
                }
                h1 {
                  font-size: 20px;
                  font-weight: 700;
                  margin-bottom: 4px;
                  color: #FFFFFF;
                }
                .subtitle {
                  font-size: 13px;
                  color: #8E8E93;
                  margin-bottom: 24px;
                  line-height: 1.4;
                }
                .section {
                  background: rgba(255, 255, 255, 0.04);
                  border: 1px solid rgba(255, 255, 255, 0.08);
                  border-radius: 18px;
                  padding: 18px;
                  margin-bottom: 16px;
                  text-align: left;
                }
                .section-title {
                  font-size: 14px;
                  font-weight: 700;
                  margin-bottom: 4px;
                  display: flex;
                  align-items: center;
                  gap: 8px;
                }
                .section-desc {
                  font-size: 12px;
                  color: #A1A1A6;
                  margin-bottom: 14px;
                  line-height: 1.4;
                }
                .btn-spotify {
                  width: 100%;
                  height: 48px;
                  background: #1DB954;
                  border: none;
                  border-radius: 14px;
                  color: #000000;
                  font-size: 15px;
                  font-weight: 700;
                  cursor: pointer;
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  gap: 8px;
                  box-shadow: 0 4px 16px rgba(29, 185, 84, 0.3);
                  transition: transform 0.1s, opacity 0.2s;
                }
                .btn-spotify:active { transform: scale(0.98); }
                .btn-spotify:disabled { opacity: 0.5; cursor: not-allowed; }
                .file-drop {
                  border: 2px dashed rgba(255, 255, 255, 0.2);
                  border-radius: 14px;
                  padding: 20px 14px;
                  text-align: center;
                  cursor: pointer;
                  background: rgba(0, 0, 0, 0.2);
                  transition: border-color 0.2s, background 0.2s;
                }
                .file-drop:hover {
                  border-color: #0A84FF;
                  background: rgba(10, 132, 255, 0.05);
                }
                .file-drop-icon { font-size: 28px; margin-bottom: 6px; }
                .file-drop-text { font-size: 13px; font-weight: 600; color: #E5E5EA; }
                .file-drop-sub { font-size: 11px; color: #8E8E93; margin-top: 2px; }
                .progress-box {
                  margin-top: 12px;
                  display: none;
                }
                .progress-track {
                  background: rgba(255, 255, 255, 0.1);
                  border-radius: 6px;
                  height: 8px;
                  overflow: hidden;
                  margin-bottom: 6px;
                }
                .progress-fill {
                  background: #30D158;
                  height: 100%;
                  width: 0%;
                  transition: width 0.2s;
                }
                .progress-text {
                  font-size: 12px;
                  color: #A1A1A6;
                  display: flex;
                  justify-content: space-between;
                }
                .status-msg {
                  font-size: 13px;
                  margin-top: 10px;
                  padding: 8px 12px;
                  border-radius: 10px;
                  display: none;
                  font-weight: 600;
                }
                .status-msg.success {
                  display: block;
                  background: rgba(48, 209, 88, 0.15);
                  color: #30D158;
                  border: 1px solid rgba(48, 209, 88, 0.3);
                }
                .status-msg.error {
                  display: block;
                  background: rgba(255, 69, 58, 0.15);
                  color: #FF453A;
                  border: 1px solid rgba(255, 69, 58, 0.3);
                }
                .status-msg.info {
                  display: block;
                  background: rgba(10, 132, 255, 0.15);
                  color: #0A84FF;
                  border: 1px solid rgba(10, 132, 255, 0.3);
                }
                .links-footer {
                  margin-top: 20px;
                  font-size: 12px;
                  display: flex;
                  justify-content: center;
                  gap: 16px;
                }
                .links-footer a {
                  color: #8E8E93;
                  text-decoration: none;
                }
                .links-footer a:hover { color: #FFFFFF; }
              </style>
            </head>
            <body>
              <div class="card">
                <div class="header">
                  <h1>$safeName</h1>
                </div>
                <div class="badge">● Local Wi-Fi Connected</div>
                <p class="subtitle">Install apps wirelessly on your Meta Portal without any USB cable or PC.</p>

                <!-- Section 1: 1-Click Spotify -->
                <div class="section">
                  <div class="section-title">
                    <span>🎵</span> Spotify Connect
                  </div>
                  <p class="section-desc">Installs the official Meta Portal Spotify standalone player. Stream music directly from your phone via Spotify Connect.</p>
                  <button id="spotify-btn" class="btn-spotify" onclick="installSpotify()">
                    <span>⚡</span> ${if (isSpotifyInstalled) "Reinstall / Update Spotify" else "1-Click Install Spotify"}
                  </button>
                  <div id="spotify-status" class="status-msg"></div>
                </div>

                <!-- Section 2: Direct Upload Any APK -->
                <div class="section">
                  <div class="section-title">
                    <span>📤</span> Sideload Custom APK
                  </div>
                  <p class="section-desc">Upload any Android APK (e.g. SmartTube, YouTube Music, VLC). It will be auto-installed on the Portal.</p>
                  <input type="file" id="apk-file-input" accept=".apk" style="display:none;" onchange="handleFileSelect(this)">
                  <div class="file-drop" onclick="document.getElementById('apk-file-input').click()">
                    <div class="file-drop-icon">📦</div>
                    <div class="file-drop-text">Tap to select APK file</div>
                    <div class="file-drop-sub">Direct local upload (No size limits)</div>
                  </div>

                  <div id="upload-progress-box" class="progress-box">
                    <div class="progress-track">
                      <div id="upload-progress-fill" class="progress-fill"></div>
                    </div>
                    <div class="progress-text">
                      <span id="upload-progress-status">Uploading...</span>
                      <span id="upload-progress-pct">0%</span>
                    </div>
                  </div>

                  <div id="upload-status" class="status-msg"></div>
                </div>

                <div class="links-footer">
                  <a href="/">Slideshow</a>
                  <a href="/message">Send Note</a>
                  <a href="/add">Add Photos</a>
                </div>
              </div>

              <script>
                async function installSpotify() {
                  const btn = document.getElementById('spotify-btn');
                  const status = document.getElementById('spotify-status');
                  btn.disabled = true;
                  btn.innerText = 'Connecting to download server…';
                  status.className = 'status-msg info';
                  status.innerText = 'Downloading Spotify APK on Portal…';

                  try {
                    const res = await fetch('/api/apps/spotify/install', { method: 'POST' });
                    const data = await res.json();
                    if (data.status === 'ok') {
                      status.className = 'status-msg success';
                      status.innerText = '✓ Download & Auto-install started! Check Portal screen in ~10s.';
                      btn.innerText = '✓ Install Initiated';
                    } else {
                      throw new Error(data.message || 'Unknown error');
                    }
                  } catch (e) {
                    status.className = 'status-msg error';
                    status.innerText = 'Failed: ' + e.message;
                    btn.disabled = false;
                    btn.innerText = '⚡ 1-Click Install Spotify';
                  }
                }

                function handleFileSelect(input) {
                  if (!input.files || !input.files[0]) return;
                  const file = input.files[0];
                  if (!file.name.toLowerCase().endsWith('.apk')) {
                    alert('Please select an .apk file');
                    return;
                  }
                  uploadApkFile(file);
                }

                function uploadApkFile(file) {
                  const progressBox = document.getElementById('upload-progress-box');
                  const fill = document.getElementById('upload-progress-fill');
                  const statusText = document.getElementById('upload-progress-status');
                  const pctText = document.getElementById('upload-progress-pct');
                  const status = document.getElementById('upload-status');

                  progressBox.style.display = 'block';
                  status.style.display = 'none';
                  fill.style.width = '0%';
                  pctText.innerText = '0%';
                  statusText.innerText = 'Uploading ' + file.name + '...';

                  const xhr = new XMLHttpRequest();
                  xhr.open('POST', '/api/apps/upload?filename=' + encodeURIComponent(file.name));

                  xhr.upload.onprogress = (e) => {
                    if (e.lengthComputable) {
                      const pct = Math.round((e.loaded / e.total) * 100);
                      fill.style.width = pct + '%';
                      pctText.innerText = pct + '%';
                      const mbLoaded = (e.loaded / (1024 * 1024)).toFixed(1);
                      const mbTotal = (e.total / (1024 * 1024)).toFixed(1);
                      statusText.innerText = mbLoaded + ' MB / ' + mbTotal + ' MB (' + pct + '%)';
                    }
                  };

                  xhr.onload = () => {
                    if (xhr.status >= 200 && xhr.status < 300) {
                      fill.style.width = '100%';
                      pctText.innerText = '100%';
                      status.className = 'status-msg success';
                      status.innerText = '✓ Uploaded! Installing ' + file.name + ' automatically on Portal…';
                    } else {
                      status.className = 'status-msg error';
                      status.innerText = 'Upload failed (HTTP ' + xhr.status + ')';
                    }
                  };

                  xhr.onerror = () => {
                    status.className = 'status-msg error';
                    status.innerText = 'Network error during upload.';
                  };

                  xhr.send(file);
                }
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun getSuccessHtml(): String {
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>Success</title>
              <style>
                body {
                  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                  background-color: #121212;
                  color: #E0E0E0;
                  margin: 0;
                  padding: 24px;
                  display: flex;
                  flex-direction: column;
                  align-items: center;
                  justify-content: center;
                  min-height: 100vh;
                  box-sizing: border-box;
                }
                .card {
                  background-color: #1E1E1E;
                  border-radius: 16px;
                  padding: 40px 24px;
                  width: 100%;
                  max-width: 400px;
                  box-shadow: 0 8px 24px rgba(0,0,0,0.4);
                  box-sizing: border-box;
                  border: 1px solid #2C2C2C;
                  text-align: center;
                }
                .icon {
                  font-size: 48px;
                  color: #4CAF50;
                  margin-bottom: 16px;
                }
                h1 {
                  font-size: 22px;
                  margin: 0 0 8px 0;
                  color: #FFFFFF;
                  font-weight: 600;
                }
                p {
                  font-size: 14px;
                  color: #A0A0A0;
                  margin: 0;
                  line-height: 1.5;
                }
              </style>
            </head>
            <body>
              <div class="card">
                <div class="icon">✓</div>
                <h1>Album Added Successfully!</h1>
                <p>Your Portal has been updated and will start displaying this album shortly. You can now close this tab.</p>
              </div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun getErrorHtml(): String {
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>Invalid Link</title>
              <style>
                body {
                  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                  background-color: #121212;
                  color: #E0E0E0;
                  margin: 0;
                  padding: 24px;
                  display: flex;
                  flex-direction: column;
                  align-items: center;
                  justify-content: center;
                  min-height: 100vh;
                  box-sizing: border-box;
                }
                .card {
                  background-color: #1E1E1E;
                  border-radius: 16px;
                  padding: 40px 24px;
                  width: 100%;
                  max-width: 400px;
                  box-shadow: 0 8px 24px rgba(0,0,0,0.4);
                  box-sizing: border-box;
                  border: 1px solid #2C2C2C;
                  text-align: center;
                }
                .icon {
                  font-size: 48px;
                  color: #F44336;
                  margin-bottom: 16px;
                }
                h1 {
                  font-size: 22px;
                  margin: 0 0 8px 0;
                  color: #FFFFFF;
                  font-weight: 600;
                }
                p {
                  font-size: 14px;
                  color: #A0A0A0;
                  margin: 0 0 20px 0;
                  line-height: 1.5;
                }
                a {
                  display: inline-block;
                  padding: 10px 20px;
                  background-color: #333;
                  color: #fff;
                  text-decoration: none;
                  border-radius: 8px;
                  font-weight: 600;
                  font-size: 14px;
                }
              </style>
            </head>
            <body>
              <div class="card">
                <div class="icon">✗</div>
                <h1>Invalid Link</h1>
                <p>That link doesn't look like a valid Google Photos or iCloud shared album link. Please check the URL and try again.</p>
                <a href="/">Go Back</a>
              </div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun getMediaDiagnosticsHtml(deviceName: String): String {
        val safeName = deviceName.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <title>$safeName · Media &amp; Cover Flow Diagnostics</title>
              <style>
                :root { color-scheme: dark; }
                body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; margin: 0; padding: 20px; background: #0c0e13; color: #f3f5f9; }
                .wrap { max-width: 1080px; margin: 0 auto; }
                .top { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; justify-content: space-between; margin-bottom: 18px; }
                h1 { font-size: 20px; margin: 0; font-weight: 700; }
                .btns { display: flex; gap: 8px; flex-wrap: wrap; }
                button { background: #1e2430; color: #fff; border: 1px solid #30394a; border-radius: 10px; padding: 8px 14px; font-weight: 600; cursor: pointer; }
                button.primary { background: #ff9f43; color: #111; border-color: #ff9f43; }
                button.danger { background: #412026; border-color: #7c3540; color: #ff9aa2; }
                .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: 14px; margin-bottom: 16px; }
                .card { background: #151922; border: 1px solid #262d3b; border-radius: 14px; padding: 14px 16px; }
                .card h2 { font-size: 13px; text-transform: uppercase; letter-spacing: .06em; color: #8d97ab; margin: 0 0 10px; }
                .kv { display: grid; grid-template-columns: 140px 1fr; gap: 4px 10px; font-size: 13px; }
                .k { color: #8d97ab; }
                .v { font-family: ui-monospace, SFMono-Regular, monospace; word-break: break-all; }
                table { width: 100%; border-collapse: collapse; font-size: 12px; font-family: ui-monospace, SFMono-Regular, monospace; }
                th, td { text-align: left; padding: 6px 8px; border-bottom: 1px solid #222836; }
                th { color: #8d97ab; font-weight: 600; }
                .pill { display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 11px; background: #222938; }
                .pill.on { background: #1c3a2a; color: #6ee7b7; }
                .pill.off { background: #3b2025; color: #fda4af; }
              </style>
            </head>
            <body>
              <div class="wrap">
                <div class="top">
                  <div>
                    <h1>$safeName · Live Media &amp; Cover Flow Diagnostics</h1>
                    <div id="sub" style="font-size:12px;color:#8d97ab;margin-top:4px;">Polling /api/media/diagnostics every 2s…</div>
                  </div>
                  <div class="btns">
                    <button class="primary" onclick="postAction('/api/sonos/repoll')">Force Sonos Poll</button>
                    <button class="danger" onclick="postAction('/api/media/clear')">Clear Stuck Media</button>
                    <button onclick="copySnapshot()">Copy JSON</button>
                  </div>
                </div>
                <div class="grid">
                  <div class="card"><h2>Active MediaMonitor State</h2><div id="mediaKv" class="kv"></div></div>
                  <div class="card"><h2>Sonos Coordinator &amp; Group</h2><div id="sonosKv" class="kv"></div></div>
                  <div class="card"><h2>Cover Flow &amp; Counters</h2><div id="cfKv" class="kv"></div></div>
                </div>
                <div class="card" style="margin-bottom:14px;">
                  <h2>Discovered Sonos Speakers</h2>
                  <table><thead><tr><th>Room</th><th>IP</th><th>Role</th><th>State</th><th>Vol</th><th>Q#</th><th>Title / URI</th></tr></thead><tbody id="spkBody"></tbody></table>
                </div>
                <div class="card">
                  <h2>Recent Arbitration &amp; Playback Trace (Newest First)</h2>
                  <table><thead><tr><th>Seq</th><th>Time</th><th>Component</th><th>Action</th><th>Detail</th></tr></thead><tbody id="evBody"></tbody></table>
                </div>
              </div>
              <script>
                let latestData = null;
                function esc(s) { return String(s ?? '').replace(/[&<>]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;'}[c])); }
                function kvHtml(rows) {
                  return rows.map(([k,v]) => '<div class="k">' + esc(k) + '</div><div class="v">' + esc(v) + '</div>').join('');
                }
                async function postAction(path) {
                  await fetch(path, { method: 'POST' });
                  setTimeout(refresh, 250);
                }
                function copySnapshot() {
                  if (!latestData) return;
                  navigator.clipboard?.writeText(JSON.stringify(latestData, null, 2));
                }
                async function refresh() {
                  try {
                    const r = await fetch('/api/media/diagnostics', { cache: 'no-store' });
                    const d = await r.json();
                    latestData = d;
                    const m = d.mediaState || {}, s = d.sonos || {}, ss = d.sendspin || {}, cf = d.coverFlow || {}, c = d.counters || {};
                    document.getElementById('sub').textContent = 'Updated ' + new Date().toLocaleTimeString() + ' · Sendspin: ' + (ss.state || '-') + (ss.host ? ' (' + ss.host + ')' : '') + (d.lastDeferReason ? ' · Defer: ' + d.lastDeferReason : '');
                    document.getElementById('mediaKv').innerHTML = kvHtml([
                      ['Playing', m.isPlaying],
                      ['Source / Sub', (m.source || '-') + ' / ' + (m.subLabel || '-')],
                      ['Title', m.title || '-'],
                      ['Artist', m.artist || '-'],
                      ['Quality', m.audioQuality || '-'],
                      ['Origin', m.origin || '-'],
                      ['Controller', (m.activeControllerPkg || 'none') + ' (' + m.activeControllerState + ')'],
                      ['Volume', m.volume + '%'],
                      ['TrackURI', m.trackUri || '-']
                    ]);
                    document.getElementById('sonosKv').innerHTML = kvHtml([
                      ['Active IP', s.activeSpeakerIp || '-'],
                      ['Group', s.groupLabel || '-'],
                      ['Was Playing', s.wasPlayingSonos],
                      ['Stopped Streak', s.stoppedPollStreak],
                      ['Group Muted', s.groupMuted],
                      ['Queue Track #', s.queueTrackNumber]
                    ]);
                    const w = cf.visibleWings || {};
                    document.getElementById('cfKv').innerHTML = kvHtml([
                      ['Allow Right', cf.allowRightQueue],
                      ['Epoch / Loading', (cf.epoch || 0) + ' / ' + !!cf.loading + ' (retries=' + (cf.retries || 0) + ')'],
                      ['Right Queue', (cf.nextTitles || []).join(' | ') || '(empty)'],
                      ['Wings L/R', 'L[' + [w.left1,w.left2,w.left3].map(x=>x?1:0).join(',') + '] R[' + [w.right1,w.right2,w.right3].map(x=>x?1:0).join(',') + ']'],
                      ['Polls / Defers', (c.sonosPolls || 0) + ' / ' + (c.sonosDefers || 0)],
                      ['Q Fetch / Err', (c.sonosQueueFetches || 0) + ' / ' + (c.sonosQueueErrors || 0)],
                      ['CF Drops', c.coverFlowStaleDrops || 0]
                    ]);
                    document.getElementById('spkBody').innerHTML = (s.speakers || []).map(sp =>
                      '<tr><td>' + esc(sp.roomName) + '</td><td>' + esc(sp.ip) + '</td><td>' + (sp.isCoordinator ? 'Coord' : 'Joined') +
                      '</td><td><span class="pill ' + (sp.isPlaying ? 'on' : 'off') + '">' + (sp.isPlaying ? 'PLAYING' : 'IDLE') + '</span></td><td>' +
                      sp.volume + '%</td><td>' + sp.queueTrackNumber + '</td><td>' + esc(sp.title || '-') + ' <span style="color:#8d97ab">' + esc(sp.trackUri) + '</span></td></tr>'
                    ).join('');
                    document.getElementById('evBody').innerHTML = (d.events || []).slice(0, 50).map(ev =>
                      '<tr><td>' + ev.seq + '</td><td>' + esc(ev.time) + '</td><td>' + esc(ev.component) + '</td><td>' + esc(ev.action) + '</td><td>' + esc(ev.detail) + '</td></tr>'
                    ).join('');
                  } catch (e) {
                    document.getElementById('sub').textContent = 'Poll error: ' + e;
                  }
                }
                refresh();
                setInterval(refresh, 2000);
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    companion object {
        @JvmStatic
        fun redactSensitiveText(raw: String): String {
            return raw
                .replace(Regex("(?i)(bearer\\s+)[^\\s,;\"']+"), "$1[REDACTED]")
                .replace(Regex("(?i)(password|pass|token|secret|authorization)[=:\\s]+[^\\s,;\"']+"), "$1=[REDACTED]")
        }

        @JvmStatic
        fun readLastCrash(context: Context): String? {
            val f = File(context.filesDir, "last_crash.txt")
            return if (f.exists() && f.length() > 0L) redactSensitiveText(f.readText().take(16 * 1024)) else null
        }

        @JvmStatic
        fun clearLastCrash(context: Context): Boolean {
            val f = File(context.filesDir, "last_crash.txt")
            return if (f.exists()) f.delete() else false
        }

        @JvmStatic
        fun readAppLogcat(pid: Int): String {
            val cmds = listOf(
                arrayOf("logcat", "-d", "-v", "time", "--pid=$pid"),
                arrayOf("logcat", "-d", "-t", "150", "-v", "time"),
            )
            for (cmd in cmds) {
                try {
                    val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
                    val lines = proc.inputStream.bufferedReader().readLines()
                    proc.waitFor()
                    if (lines.isNotEmpty()) {
                        return redactSensitiveText(lines.takeLast(150).joinToString("\n"))
                    }
                } catch (_: Exception) {}
            }
            return ""
        }

        @JvmStatic
        fun buildDebugLogsJson(
            pid: Int,
            versionName: String,
            versionCode: Int,
            uptimeMs: Long,
            lastCrash: String?,
            logcat: String,
        ): org.json.JSONObject {
            return org.json.JSONObject()
                .put("pid", pid)
                .put("versionName", versionName)
                .put("versionCode", versionCode)
                .put("uptimeMs", uptimeMs)
                .put("lastCrash", lastCrash ?: org.json.JSONObject.NULL)
                .put("logcat", logcat)
        }
        private fun sendNoStoreResponse(
            socket: Socket,
            code: Int,
            statusText: String,
            contentType: String,
            body: ByteArray,
            extraHeaders: String = "",
        ) {
            val out = socket.getOutputStream()
            val headers = "HTTP/1.1 $code $statusText\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                extraHeaders +
                "Connection: close\r\n\r\n"
            out.write(headers.toByteArray(Charsets.UTF_8))
            out.write(body)
            out.flush()
        }

        private fun loadRemoteOverviewHtml(context: Context): String {
            return try {
                context.assets.open("web/remote_overview.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Exception) {
                "<!DOCTYPE html><html><body style=\"background:#0b0e14;color:#eef2f7;font-family:sans-serif;padding:24px\">" +
                    "<h2>Portal-Frame Remote Overview</h2><p>Dashboard asset missing; API endpoints remain active.</p>" +
                    "</body></html>"
            }
        }

        private fun captureActiveWindowJpeg(context: Context): ByteArray? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isInteractive) return null
            val activity = PortalFrameApplication.currentActivity() ?: return null
            val window = activity.window ?: return null
            val decor = window.decorView
            val w = decor.width
            val h = decor.height
            if (w <= 0 || h <= 0) return null

            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val latch = java.util.concurrent.CountDownLatch(1)
            var copyResult = PixelCopy.ERROR_UNKNOWN
            val ht = HandlerThread("PixelCopyThread").apply { start() }
            try {
                PixelCopy.request(window, bmp, { result ->
                    copyResult = result
                    latch.countDown()
                }, Handler(ht.looper))
                latch.await(2500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                bmp.recycle()
                return null
            } finally {
                ht.quitSafely()
            }
            if (copyResult != PixelCopy.SUCCESS) {
                bmp.recycle()
                return null
            }
            return try {
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                out.toByteArray()
            } finally {
                bmp.recycle()
            }
        }

        const val DEFAULT_PORT = 8080
        private const val TAG = "PortalFrameServer"

        @JvmStatic
        fun isLoopbackHost(host: String): Boolean {
            val lower = host.trim().lowercase(java.util.Locale.US)
            return lower.isEmpty() || lower.startsWith("127.") || lower == "localhost" || lower == "::1" || lower == "[::1]"
        }

        @JvmStatic
        fun buildLanRemoteUrl(localIp: String?, port: Int = DEFAULT_PORT): String? {
            val cleanIp = localIp?.trim()?.takeIf { !isLoopbackHost(it) } ?: return null
            return "http://$cleanIp:$port/"
        }

        @JvmStatic
        fun buildCloudRemoteUrl(
            context: Context,
            prefs: SharedPreferences,
            localIp: String? = null,
            port: Int = DEFAULT_PORT,
        ): String {
            val channel = prefs.getString(
                ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL,
                ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL,
            )?.trim()?.ifEmpty { ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL }
                ?: ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
            val aesKey = CryptoUtils.deriveAesKey(channel)
            val shortId = ConfigReceiver.getDeviceShortId(context)
            val displayName = ConfigReceiver.getDeviceDisplayName(context)
            val encodedName = runCatching { java.net.URLEncoder.encode(displayName, "UTF-8") }.getOrDefault(displayName)
            val hostParam = localIp?.trim()?.takeIf { !isLoopbackHost(it) }
                ?.let { "&host=$it:$port" } ?: ""
            val version = UpdateChecker.currentVersionName(context)
            return "https://raw.githack.com/Tech33/Portal-Frame/main/remote.html?channel=$channel&key=$aesKey&id=$shortId&name=$encodedName$hostParam&v=$version"
        }

        @JvmStatic
        fun resolvePrimaryRemoteQrUrl(
            context: Context,
            prefs: SharedPreferences,
            localIp: String?,
            preferInternet: Boolean = false,
            port: Int = DEFAULT_PORT,
        ): Pair<String, Boolean> {
            val lanUrl = buildLanRemoteUrl(localIp, port)
            val cloudUrl = buildCloudRemoteUrl(context, prefs, localIp = localIp, port = port)
            return if (!preferInternet && lanUrl != null) {
                lanUrl to false
            } else {
                cloudUrl to true
            }
        }

        @JvmStatic
        fun parseCommandAction(rawPath: String): String? {
            if (!rawPath.startsWith("/api/command/")) return null
            val action = rawPath.removePrefix("/api/command/").trim('/').lowercase(java.util.Locale.US)
            return action.ifEmpty { null }
        }

        @JvmStatic
        fun dispatchCommand(
            context: Context,
            prefs: SharedPreferences,
            action: String?,
            bodyStr: String = "",
        ): Pair<Boolean, String> {
            val act = action?.trim()?.lowercase(java.util.Locale.US) ?: return false to "missing command"
            when (act) {
                "next" -> {
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_NEXT_PHOTO).setPackage(context.packageName))
                    return true to "next"
                }
                "prev", "previous" -> {
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_PREV_PHOTO).setPackage(context.packageName))
                    return true to "prev"
                }
                "pause_toggle" -> {
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_PAUSE_TOGGLE).setPackage(context.packageName))
                    return true to "pause_toggle"
                }
                "snooze_current" -> {
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_SNOOZE_CURRENT).setPackage(context.packageName))
                    return true to "snooze_current"
                }
                "refresh_album" -> {
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_REFRESH_ALBUMS).setPackage(context.packageName))
                    return true to "refresh_album"
                }
                "media_play_pause" -> {
                    MediaMonitor.playPause(context)
                    return true to "media_play_pause"
                }
                "media_next" -> {
                    MediaMonitor.next(context)
                    return true to "media_next"
                }
                "media_prev" -> {
                    MediaMonitor.prev(context)
                    return true to "media_prev"
                }
                "brightness" -> {
                    val v = parseIntValue(bodyStr) ?: return false to "value 0..100 required"
                    val pct = v.coerceIn(0, 100)
                    try {
                        if (Settings.System.canWrite(context)) {
                            Settings.System.putInt(
                                context.contentResolver,
                                Settings.System.SCREEN_BRIGHTNESS,
                                ((pct / 100f) * 255f).toInt().coerceIn(1, 255),
                            )
                        }
                    } catch (_: Exception) {}
                    context.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_SET_BRIGHTNESS)
                            .setPackage(context.packageName)
                            .putExtra("value", pct),
                    )
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "brightness=$pct"
                }
                "volume" -> {
                    val v = parseIntValue(bodyStr) ?: return false to "value 0..100 required"
                    val pct = v.coerceIn(0, 100)
                    MediaMonitor.setVolume(pct, context)
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "volume=$pct"
                }
                "screen_on", "wake" -> {
                    ScreenControl.wake(context)
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_WAKE).setPackage(context.packageName))
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "screen_on"
                }
                "screen_off", "sleep" -> {
                    ScreenControl.sleep(context)
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_SLEEP).setPackage(context.packageName))
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "screen_off"
                }
                "doorbell" -> {
                    runCatching { TonePlayer.play("doorbell") }
                    return true to "doorbell"
                }
                "alert" -> {
                    runCatching { TonePlayer.play("alert") }
                    return true to "alert"
                }
                "display_mode" -> {
                    val mode = (parseStringValue(bodyStr, "value") ?: parseStringValue(bodyStr, "mode"))
                        ?.trim()?.lowercase(java.util.Locale.US)
                    if (mode == null || mode !in listOf("photos", "wallpaper", "clock_only", "sleep")) {
                        return false to "valid mode required (photos, wallpaper, clock_only, sleep)"
                    }
                    prefs.edit().putString(ConfigReceiver.KEY_DISPLAY_MODE, mode).apply()
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).setPackage(context.packageName))
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "display_mode=$mode"
                }
                "transition" -> {
                    val t = (parseStringValue(bodyStr, "value") ?: parseStringValue(bodyStr, "transition"))
                        ?.trim()?.lowercase(java.util.Locale.US)
                    if (t == null || t !in listOf("crossfade", "slide", "instant", "push")) {
                        return false to "valid transition required (crossfade, slide, instant, push)"
                    }
                    prefs.edit().putString(ConfigReceiver.KEY_TRANSITION, t).apply()
                    context.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_SET_TRANSITION)
                            .setPackage(context.packageName)
                            .putExtra(ConfigReceiver.KEY_TRANSITION, t),
                    )
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "transition=$t"
                }
                "showcase" -> {
                    val mode = (parseStringValue(bodyStr, "value") ?: parseStringValue(bodyStr, "mode"))
                        ?.trim()?.lowercase(java.util.Locale.US)
                    val allowed = listOf("fresh_mix", "all", "recently_added", "recent_trip", "last_7_days", "last_30_days")
                    if (mode == null || mode !in allowed) {
                        return false to "valid showcase mode required"
                    }
                    prefs.edit().putString(ConfigReceiver.KEY_SHOWCASE_MODE, mode).apply()
                    context.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_SET_SHOWCASE)
                            .setPackage(context.packageName)
                            .putExtra("mode", mode),
                    )
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "showcase=$mode"
                }
                "media_opacity" -> {
                    val v = parseIntValue(bodyStr) ?: return false to "value 2..100 required"
                    val op = v.coerceIn(2, 100)
                    prefs.edit().putInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, op).apply()
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).setPackage(context.packageName))
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "media_opacity=$op"
                }
                "dashboard" -> {
                    val show = parseBooleanValue(bodyStr) ?: return false to "boolean value required"
                    context.sendBroadcast(
                        Intent(if (show) ConfigReceiver.ACTION_SHOW_DASHBOARD else ConfigReceiver.ACTION_SHOW_SLIDESHOW)
                            .setPackage(context.packageName),
                    )
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "dashboard=${if (show) "on" else "off"}"
                }
                "message" -> {
                    val raw = parseStringValue(bodyStr, "message") ?: parseStringValue(bodyStr, "value") ?: ""
                    val msg = raw.trim().take(200)
                    if (msg.isEmpty() || msg == "__CLEAR__") {
                        prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
                        context.sendBroadcast(Intent(ConfigReceiver.ACTION_CLEAR_MESSAGE).setPackage(context.packageName))
                        runCatching { MqttManager.getInstance(context).publishAllStates() }
                        return true to "message_cleared"
                    }
                    prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, msg).apply()
                    context.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                            .setPackage(context.packageName)
                            .putExtra("message", msg),
                    )
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "message_set"
                }
                "clear_message" -> {
                    prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_CLEAR_MESSAGE).setPackage(context.packageName))
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "message_cleared"
                }
                "sendspin_enabled" -> {
                    val enable = parseBooleanValue(bodyStr) ?: return false to "boolean value required"
                    prefs.edit().putBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, enable).apply()
                    runCatching { SendspinManager.restart(context) }
                    runCatching { MqttManager.getInstance(context).publishAllStates() }
                    return true to "sendspin_enabled=$enable"
                }
                "sendspin_restart" -> {
                    runCatching { SendspinManager.restart(context) }
                    return true to "sendspin_restart"
                }
                "restart_airplay", "airplay_restart" -> {
                    val result = AirPlayManager.restartAirPlay(context, reason = "remote_http")
                    return when (result) {
                        AirPlayManager.RestartResult.STARTED,
                        AirPlayManager.RestartResult.COALESCED_IN_FLIGHT ->
                            true to "restart_airplay:${result.name.lowercase(java.util.Locale.US)}"
                        AirPlayManager.RestartResult.COOLDOWN -> false to "cooldown"
                        AirPlayManager.RestartResult.DISABLED -> false to "airplay disabled"
                        AirPlayManager.RestartResult.SKIPPED_NO_CONTEXT -> false to "no context"
                    }
                }
                "check_update" -> {
                    runCatching { AutoUpdateWorker.triggerNow(context) }
                    return true to "check_update"
                }
                "channel" -> {
                    val raw = (parseStringValue(bodyStr, "value") ?: parseStringValue(bodyStr, "channel"))?.trim() ?: ""
                    val clean = raw.lowercase(java.util.Locale.US).replace(" ", "_")
                    if (clean.isEmpty() || !clean.matches(Regex("^[a-z0-9_.-]+$"))) {
                        return false to "valid channel name required"
                    }
                    prefs.edit().putString(ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL, clean).apply()
                    context.sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).setPackage(context.packageName))
                    return true to "channel=$clean"
                }
                "rename" -> {
                    val newName = (parseStringValue(bodyStr, "value") ?: parseStringValue(bodyStr, "name"))?.trim() ?: ""
                    if (newName.isEmpty()) {
                        return false to "name required"
                    }
                    prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_NICKNAME, newName).apply()
                    context.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_SET_NICKNAME)
                            .setPackage(context.packageName)
                            .putExtra("nickname", newName),
                    )
                    return true to "rename=$newName"
                }
                "reclaim" -> {
                    val reclaimed = runCatching { ScreensaverGuardService.reclaimNow(context) }.getOrDefault(false)
                    return true to "reclaim=$reclaimed"
                }
                else -> return false to "unknown command: $act"
            }
        }

        internal fun parseIntValue(bodyStr: String): Int? {
            if (bodyStr.isBlank()) return null
            return try {
                val obj = JSONObject(bodyStr)
                if (obj.has("value")) obj.getInt("value") else null
            } catch (_: Exception) {
                Regex("""(?:^|&)value=(-?\d+)""").find(bodyStr.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
        }

        internal fun parseStringValue(bodyStr: String, key: String = "value"): String? {
            if (bodyStr.isBlank()) return null
            return try {
                val obj = JSONObject(bodyStr)
                if (obj.has(key) && !obj.isNull(key)) obj.getString(key) else null
            } catch (_: Exception) {
                Regex("""(?:^|&)${Regex.escape(key)}=([^&]*)""").find(bodyStr.trim())
                    ?.groupValues?.getOrNull(1)
                    ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            }
        }

        internal fun parseBooleanValue(bodyStr: String, key: String = "value"): Boolean? {
            val raw = bodyStr.trim()
            if (raw.isEmpty()) return null
            try {
                val obj = JSONObject(raw)
                if (!obj.has(key)) return null
                return when (val v = obj.get(key)) {
                    is Boolean -> v
                    is Number -> v.toInt() != 0
                    is String -> parseBooleanToken(v)
                    else -> null
                }
            } catch (_: Exception) {
                val token = Regex("""(?:^|&)${Regex.escape(key)}=([^&]*)""").find(raw)?.groupValues?.getOrNull(1)
                    ?: return null
                return parseBooleanToken(token)
            }
        }

        private fun parseBooleanToken(token: String): Boolean? = when (token.trim().lowercase(java.util.Locale.US)) {
            "true", "1", "on", "yes" -> true
            "false", "0", "off", "no" -> false
            else -> null
        }

        @JvmStatic
        fun buildStatusJson(context: Context, prefs: SharedPreferences, port: Int = DEFAULT_PORT): JSONObject {
            val enabledAlbums = Albums.enabled(prefs)
            val version = UpdateChecker.currentVersionName(context)
            val uptimeMs = if (PortalFrameApplication.processStartElapsedMs > 0L) {
                SystemClock.elapsedRealtime() - PortalFrameApplication.processStartElapsedMs
            } else 0L

            val batIntent = try {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            } catch (_: Exception) { null }
            val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            val batStatus = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = batStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
                batStatus == BatteryManager.BATTERY_STATUS_FULL

            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val isInteractive = pm?.isInteractive ?: true
            val isAsleep = ScreenControl.isAsleep || !isInteractive
            val screenOn = !isAsleep
            val rawBright = try {
                Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 200)
            } catch (_: Exception) { 200 }
            val brightnessPct = ((rawBright.coerceIn(0, 255) / 255f) * 100f).toInt()
            val volumePct = MediaMonitor.getStreamVolumePercent(context)
            val wifiIp = getLocalIpAddress() ?: ""

            val snap = SlideshowController.liveSnapshot
            var firstAlbumTitle = ""
            var totalCached = 0
            var latestUpdatedMs = 0L
            for (url in enabledAlbums) {
                if (firstAlbumTitle.isEmpty()) {
                    firstAlbumTitle = AlbumCache.title(prefs, url) ?: ""
                }
                val list = AlbumCache.read(prefs, url)
                if (list != null) totalCached += list.size
                val upd = AlbumCache.lastUpdatedMs(url)
                if (upd > latestUpdatedMs) latestUpdatedMs = upd
            }

            val mediaState = MediaMonitor.currentState
            val mediaActiveState = when {
                mediaState.isPlaying -> "playing"
                mediaState.title.isNotEmpty() || mediaState.source.isNotEmpty() -> "paused"
                else -> "idle"
            }

            val deviceObj = JSONObject()
                .put("batteryPct", batteryPct)
                .put("charging", charging)
                .put("wifiIp", wifiIp)
                .put("screenOn", screenOn)
                .put("isAsleep", isAsleep)
                .put("brightness", brightnessPct)
                .put("volume", if (mediaState.volume >= 0) mediaState.volume else volumePct)
                .put("version", version)
                .put("uptimeMs", uptimeMs)

            val slideshowObj = JSONObject()
                .put("index", snap.index)
                .put("total", snap.total)
                .put("date", snap.date)
                .put("bucket", snap.bucket)
                .put("albumTitle", firstAlbumTitle)
                .put("cachedCount", totalCached)
                .put("lastUpdatedMs", latestUpdatedMs)
                .put("paused", snap.paused)

            val mediaObj = JSONObject()
                .put("state", mediaActiveState)
                .put("source", mediaState.source)
                .put("title", mediaState.title)
                .put("artist", mediaState.artist)
                .put("album", mediaState.album)
                .put("speaker", mediaState.deviceName)
                .put("hasArt", mediaState.art != null)

            val sendspinObj = JSONObject()
                .put("enabled", prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, ConfigReceiver.DEFAULT_SENDSPIN_ENABLED))
                .put("connected", SendspinManager.isConnected)
                .put("server", SendspinManager.connectedServerName)

            val familyChannel = prefs.getString(
                ConfigReceiver.KEY_ANNOUNCEMENT_CHANNEL,
                ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL,
            )?.trim()?.ifEmpty { ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL }
                ?: ConfigReceiver.DEFAULT_ANNOUNCEMENT_CHANNEL
            val shortId = ConfigReceiver.getDeviceShortId(context)
            val displayName = ConfigReceiver.getDeviceDisplayName(context)
            val inviteUrl = buildCloudRemoteUrl(context, prefs, localIp = null, port = port)
            val familyObj = JSONObject()
                .put("channel", familyChannel)
                .put("inviteUrl", inviteUrl)
                .put("deviceId", shortId)
                .put("deviceName", displayName)
                .put("nickname", prefs.getString(ConfigReceiver.KEY_CUSTOM_NICKNAME, "") ?: "")

            return JSONObject()
                .put("status", "ok")
                .put("version", version)
                .put("port", port)
                .put("haBridgeMode", prefs.getBoolean(ConfigReceiver.KEY_HA_BRIDGE_MODE, ConfigReceiver.DEFAULT_HA_BRIDGE_MODE))
                .put("mqttEnabled", prefs.getBoolean(ConfigReceiver.KEY_MQTT_ENABLED, ConfigReceiver.DEFAULT_MQTT_ENABLED))
                .put("displayMode", prefs.getString(ConfigReceiver.KEY_DISPLAY_MODE, "photos") ?: "photos")
                .put("transition", prefs.getString(ConfigReceiver.KEY_TRANSITION, ConfigReceiver.DEFAULT_TRANSITION) ?: ConfigReceiver.DEFAULT_TRANSITION)
                .put("showcase", prefs.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ConfigReceiver.DEFAULT_SHOWCASE_MODE) ?: ConfigReceiver.DEFAULT_SHOWCASE_MODE)
                .put("mediaOpacity", prefs.getInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, ConfigReceiver.DEFAULT_NOW_PLAYING_OPACITY))
                .put("customMessage", prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "") ?: "")
                .put("defaultMediaStageMode", prefs.getString(ConfigReceiver.KEY_DEFAULT_MEDIA_STAGE_MODE, ConfigReceiver.DEFAULT_MEDIA_STAGE_MODE) ?: ConfigReceiver.DEFAULT_MEDIA_STAGE_MODE)
                .put("albumsCount", enabledAlbums.size)
                .put("slideshowUrl", "http://127.0.0.1:$port/slideshow")
                .put("device", deviceObj)
                .put("slideshow", slideshowObj)
                .put("media", mediaObj)
                .put("sendspin", sendspinObj)
                .put("family", familyObj)
        }

        private fun getLocalIpAddress(): String? {
            try {
                val ifaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return null
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (iface.isLoopback || !iface.isUp) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress
                        }
                    }
                }
            } catch (_: Exception) {}
            return null
        }

        @Volatile
        private var instance: AlbumServer? = null

        @JvmStatic
        @Synchronized
        fun startServer(context: Context, port: Int = DEFAULT_PORT): AlbumServer {
            val existing = instance
            if (existing != null && existing.isRunning) {
                return existing
            }
            val server = AlbumServer(context.applicationContext, port)
            AlbumCache.setContext(context.applicationContext)
            server.start()
            instance = server
            GeoLocator.resolveLocationAsync(context.applicationContext)
            return server
        }

        @JvmStatic
        @Synchronized
        fun stopServer() {
            instance?.stop()
            instance = null
        }

        @JvmStatic
        fun get(): AlbumServer? = instance
    }
}
