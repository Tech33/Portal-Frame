package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Manages over-the-air installation and background lifecycle of companion media apps
 * (Spotify Connect & Snapcast/Snapdroid for Music Assistant) on Meta Portal without USB/PC.
 */
object CompanionAppInstaller {

    private const val TAG = "CompanionAppInstaller"
    private const val KEY_SNAPCAST_AUTO_PROMPTED_VER = "snapcast_auto_prompted_ver_code"
    private const val DEFAULT_SNAPCAST_PORT = 1704
    private const val SNAPCAST_NSD_SERVICE_TYPE = "_snapcast._tcp."

    val SPOTIFY_PACKAGES = listOf(
        "com.facebook.aloha.spotifystandalone",
        "com.spotify.music",
        "com.spotify.tv.android",
        "com.spotify.lite"
    )

    const val OFFICIAL_SPOTIFY_RELEASE_URL =
        "https://github.com/Tech33/Portal-Frame/releases/latest/download/spotify.apk"

    const val SNAPCAST_PACKAGE = "de.badaix.snapcast"
    val SNAPCAST_PACKAGES = listOf(SNAPCAST_PACKAGE)

    const val OFFICIAL_SNAPCAST_RELEASE_URL =
        "https://github.com/Tech33/Portal-Frame/releases/latest/download/snapcast.apk"
    const val UPSTREAM_SNAPCAST_RELEASE_URL =
        "https://github.com/snapcast/snapdroid/releases/download/v0.29.0.2/Snapcast-signed-v0.29.0.2.apk"

    @Volatile private var snapcastAutoInstallInFlight = false
    @Volatile private var lastSnapcastStartMs = 0L

    private fun getInstalledPackage(context: Context, packages: List<String>): String? {
        val pm = context.packageManager
        for (pkg in packages) {
            try {
                pm.getPackageInfo(pkg, 0)
                return pkg
            } catch (_: PackageManager.NameNotFoundException) {}
        }
        return null
    }

    private fun launchPackage(context: Context, packages: List<String>, fallbackActivity: (String) -> String, label: String): Boolean {
        val pkg = getInstalledPackage(context, packages) ?: return false
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: Intent().apply {
                setClassName(pkg, fallbackActivity(pkg))
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed launching $label ($pkg)", e)
            false
        }
    }

    fun isSpotifyInstalled(context: Context): Boolean =
        getInstalledSpotifyPackage(context) != null

    fun getInstalledSpotifyPackage(context: Context): String? =
        getInstalledPackage(context, SPOTIFY_PACKAGES)

    fun launchSpotify(context: Context): Boolean =
        launchPackage(context, SPOTIFY_PACKAGES, { "$it.MainActivity" }, "Spotify")

    fun isSnapcastInstalled(context: Context): Boolean =
        getInstalledSnapcastPackage(context) != null

    fun getInstalledSnapcastPackage(context: Context): String? =
        getInstalledPackage(context, SNAPCAST_PACKAGES)

    fun launchSnapcast(context: Context): Boolean =
        launchPackage(context, SNAPCAST_PACKAGES, { "$it.MainActivity" }, "Snapcast")

    /**
     * Terminates background Spotify processes and stops active playback
     * when the media widget idle timeout expires, saving memory and battery on Portal Go.
     */
    fun killSpotify(context: Context) {
        try {
            try {
                MediaMonitor.activeController?.transportControls?.stop()
                MediaMonitor.activeController?.transportControls?.pause()
            } catch (e: Exception) {
                Log.d(TAG, "MediaController stop failed: ${e.message}")
            }

            for (pkg in SPOTIFY_PACKAGES) {
                try {
                    val stopDown = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                        setPackage(pkg)
                        putExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_STOP))
                    }
                    context.sendBroadcast(stopDown)
                    val stopUp = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                        setPackage(pkg)
                        putExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_STOP))
                    }
                    context.sendBroadcast(stopUp)
                } catch (_: Exception) {}
            }

            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            audioManager?.dispatchMediaKeyEvent(
                android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_STOP)
            )
            audioManager?.dispatchMediaKeyEvent(
                android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_STOP)
            )

            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            for (pkg in SPOTIFY_PACKAGES) {
                am?.killBackgroundProcesses(pkg)
            }

            for (pkg in SPOTIFY_PACKAGES) {
                try {
                    Runtime.getRuntime().exec(arrayOf("am", "force-stop", pkg))
                } catch (_: Exception) {}
            }
            Log.i(TAG, "Successfully terminated background Spotify processes")
        } catch (e: Exception) {
            Log.w(TAG, "Failed terminating Spotify background processes", e)
        }
    }

    /**
     * Parses a user-entered Snapcast/Music Assistant server host string (e.g. "192.168.1.50",
     * "192.168.1.50:1704", or "http://music.local:1704") into (host, port).
     */
    internal fun parseSnapcastEndpoint(raw: String, defaultPort: Int = DEFAULT_SNAPCAST_PORT): Pair<String, Int>? {
        var cleaned = raw.trim()
        if (cleaned.isEmpty()) return null
        cleaned = cleaned
            .removePrefix("http://")
            .removePrefix("https://")
            .removePrefix("snapcast://")
            .substringBefore('/')
            .trim()
        if (cleaned.isEmpty()) return null

        // Handle bracketed IPv6 ([::1]:1704) or host:port
        if (cleaned.startsWith("[")) {
            val endBracket = cleaned.indexOf(']')
            if (endBracket <= 1) return null
            val host = cleaned.substring(1, endBracket)
            val rest = cleaned.substring(endBracket + 1)
            val port = if (rest.startsWith(":")) {
                rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: defaultPort
            } else {
                defaultPort
            }
            return host to port
        }

        val lastColon = cleaned.lastIndexOf(':')
        if (lastColon > 0 && cleaned.indexOf(':') == lastColon) {
            val host = cleaned.substring(0, lastColon).trim()
            val port = cleaned.substring(lastColon + 1).trim().toIntOrNull()
            if (host.isNotEmpty() && port != null && port in 1..65535) {
                return host to port
            }
        }
        return cleaned to defaultPort
    }

    /**
     * Discovers a local Snapserver / Music Assistant Snapcast service via Android mDNS (NSD).
     */
    private fun discoverSnapserverEndpoint(context: Context, timeoutMs: Long = 4500L): Pair<String, Int>? {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
        val result = AtomicReference<Pair<String, Int>?>(null)
        val latch = CountDownLatch(1)

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                latch.countDown()
            }
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || result.get() != null) return
                @Suppress("DEPRECATION")
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {}
                    override fun onServiceResolved(resolved: NsdServiceInfo?) {
                        val hostAddr = resolved?.host?.hostAddress ?: return
                        val port = resolved.port.takeIf { it in 1..65535 } ?: DEFAULT_SNAPCAST_PORT
                        if (result.compareAndSet(null, hostAddr to port)) {
                            latch.countDown()
                        }
                    }
                })
            }
        }

        try {
            nsd.discoverServices(SNAPCAST_NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.d(TAG, "Snapcast mDNS discovery error: ${e.message}")
        } finally {
            try {
                nsd.stopServiceDiscovery(discoveryListener)
            } catch (_: Exception) {}
        }
        return result.get()
    }

    private fun whitelistBatteryOptimization(pkg: String) {
        try {
            Runtime.getRuntime().exec(arrayOf("dumpsys", "deviceidle", "whitelist", "+$pkg"))
        } catch (_: Exception) {}
    }

    /**
     * Starts Snapdroid's background SnapclientService for Music Assistant audio playback
     * when installed and auto-start is enabled.
     */
    fun startSnapcastIfEnabled(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (!force && !prefs.getBoolean(ConfigReceiver.KEY_SNAPCAST_AUTO_START, ConfigReceiver.DEFAULT_SNAPCAST_AUTO_START)) {
            return
        }
        if (!isSnapcastInstalled(appContext)) return

        val now = System.currentTimeMillis()
        if (!force && now - lastSnapcastStartMs < 15_000L) return
        lastSnapcastStartMs = now

        thread(name = "Snapcast-Starter") {
            whitelistBatteryOptimization(SNAPCAST_PACKAGE)

            // 1. Trigger Snapdroid's own BroadcastReceiver (uses its saved host/autostart settings if configured)
            try {
                val brIntent = Intent("de.badaix.snapcast.START_SERVICE").apply {
                    setClassName(SNAPCAST_PACKAGE, "de.badaix.snapcast.BroadcastReceiver")
                }
                appContext.sendBroadcast(brIntent)
            } catch (e: Exception) {
                Log.d(TAG, "Snapcast broadcast start failed: ${e.message}")
            }

            // 2. If host is configured in Frame or discoverable via _snapcast._tcp mDNS, start SnapclientService directly
            val configuredHost = prefs.getString(ConfigReceiver.KEY_SNAPCAST_HOST, ConfigReceiver.DEFAULT_SNAPCAST_HOST) ?: ""
            val endpoint = parseSnapcastEndpoint(configuredHost) ?: discoverSnapserverEndpoint(appContext)
            if (endpoint != null) {
                val (host, port) = endpoint
                try {
                    val svcIntent = Intent().apply {
                        setClassName(SNAPCAST_PACKAGE, "de.badaix.snapcast.SnapclientService")
                        action = "ACTION_START"
                        putExtra("EXTRA_HOST", host)
                        putExtra("EXTRA_PORT", port)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appContext.startForegroundService(svcIntent)
                    } else {
                        appContext.startService(svcIntent)
                    }
                    Log.i(TAG, "Started SnapclientService pointing at $host:$port")
                } catch (e: Exception) {
                    Log.w(TAG, "Could not start SnapclientService directly for $host:$port: ${e.message}")
                }
            }
        }
    }

    /**
     * Ensures Snapcast (Snapdroid) is automatically installed on new builds and running
     * in the background for Music Assistant playback.
     */
    fun ensureSnapcastInstalledAndRunning(context: Context) {
        val appContext = context.applicationContext
        if (isSnapcastInstalled(appContext)) {
            startSnapcastIfEnabled(appContext)
            return
        }

        val prefs = appContext.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(ConfigReceiver.KEY_SNAPCAST_AUTO_INSTALL, ConfigReceiver.DEFAULT_SNAPCAST_AUTO_INSTALL)) {
            return
        }

        val curVerCode = try {
            UpdateChecker.currentVersionCode(appContext)
        } catch (_: Exception) {
            1L
        }
        val promptedVer = prefs.getLong(KEY_SNAPCAST_AUTO_PROMPTED_VER, -1L)
        if (promptedVer >= curVerCode || snapcastAutoInstallInFlight) return

        snapcastAutoInstallInFlight = true
        thread(name = "Snapcast-AutoProvision") {
            try {
                // Let boot/slideshow settle briefly before pulling companion APK
                Thread.sleep(2500L)
                if (isSnapcastInstalled(appContext)) {
                    startSnapcastIfEnabled(appContext, force = true)
                    return@thread
                }
                installSnapcast(
                    context = appContext,
                    onInstallDispatched = {
                        prefs.edit().putLong(KEY_SNAPCAST_AUTO_PROMPTED_VER, curVerCode).apply()
                    },
                    onInstalled = {
                        startSnapcastIfEnabled(appContext, force = true)
                    }
                )
            } catch (_: InterruptedException) {
            } finally {
                // Keep in-flight guard up briefly if accessibility install is finishing asynchronously
                Handler(Looper.getMainLooper()).postDelayed({
                    snapcastAutoInstallInFlight = false
                }, 45_000L)
            }
        }
    }

    private fun openConnectionWithRedirects(initialUrl: String, maxRedirects: Int = 5): HttpURLConnection {
        var currentUrl = initialUrl
        var redirects = 0
        while (redirects < maxRedirects) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false // Manually handle cross-protocol/cross-host redirects (e.g. GitHub to AWS S3)
                setRequestProperty("User-Agent", "Portal-Frame")
            }
            val status = conn.responseCode
            if (status in 301..308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (!location.isNullOrBlank()) {
                    currentUrl = if (location.startsWith("http://") || location.startsWith("https://")) {
                        location
                    } else {
                        URL(URL(currentUrl), location).toString()
                    }
                    redirects++
                    continue
                }
            }
            return conn
        }
        throw Exception("Too many redirects ($redirects) from $initialUrl")
    }

    private fun installCompanionApk(
        context: Context,
        displayName: String,
        destFilename: String,
        defaultCandidateUrls: List<String>,
        fallbackUrl: String? = null,
        checkInstalled: ((Context) -> Boolean)? = null,
        onInstallDispatched: (() -> Unit)? = null,
        onInstalled: (() -> Unit)? = null,
        onStatus: (String) -> Unit = {}
    ) {
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        val candidateUrls = if (!fallbackUrl.isNullOrBlank()) {
            listOf(fallbackUrl)
        } else {
            defaultCandidateUrls
        }

        mainHandler.post { onStatus("Connecting to download server…") }

        thread(name = "${displayName}-Downloader") {
            var lastError: Exception? = null
            var success = false

            for (targetUrl in candidateUrls) {
                try {
                    val destFile = File(appContext.cacheDir, destFilename)
                    if (destFile.exists()) destFile.delete()

                    mainHandler.post { onStatus("Downloading $displayName for Meta Portal…") }

                    val conn = openConnectionWithRedirects(targetUrl)
                    if (conn.responseCode !in 200..299) {
                        val code = conn.responseCode
                        conn.disconnect()
                        throw Exception("HTTP error $code from $targetUrl")
                    }

                    val totalBytes = conn.contentLength
                    var downloadedBytes = 0L

                    conn.inputStream.use { input ->
                        FileOutputStream(destFile).use { output ->
                            val buffer = ByteArray(8192)
                            var bytesRead: Int
                            var lastReport = System.currentTimeMillis()

                            while (input.read(buffer).also { bytesRead = it } != -1) {
                                output.write(buffer, 0, bytesRead)
                                downloadedBytes += bytesRead
                                val now = System.currentTimeMillis()
                                if (now - lastReport > 500L && totalBytes > 0) {
                                    val pct = (downloadedBytes * 100 / totalBytes).toInt()
                                    mainHandler.post { onStatus("Downloading $displayName ($pct%)…") }
                                    lastReport = now
                                }
                            }
                        }
                    }
                    conn.disconnect()

                    if (destFile.length() < 100_000) {
                        throw Exception("Downloaded file too small (${destFile.length()} bytes)")
                    }

                    mainHandler.post { onStatus("Installing $displayName automatically…") }
                    onInstallDispatched?.invoke()

                    val silentOk = UpdateInstaller.installSilentlyOrPrompt(appContext, destFile) { launched ->
                        onStatus(
                            if (launched) "Installing $displayName in background…"
                            else "Permission needed: Allow installing unknown apps."
                        )
                    }

                    if (silentOk) {
                        mainHandler.post { onStatus("✓ $displayName installed") }
                        onInstalled?.invoke()
                    } else if (checkInstalled != null && onInstalled != null) {
                        // Poll briefly while Accessibility Service auto-confirms installation
                        for (attempt in 0 until 15) {
                            Thread.sleep(3000L)
                            if (checkInstalled(appContext)) {
                                mainHandler.post { onStatus("✓ $displayName installed") }
                                onInstalled.invoke()
                                break
                            }
                        }
                    }

                    success = true
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Failed downloading $displayName from $targetUrl: ${e.message}")
                    lastError = e
                }
            }

            if (!success) {
                Log.e(TAG, "All $displayName download URLs failed", lastError)
                mainHandler.post { onStatus("Installation failed: ${lastError?.message ?: "network error"}") }
            }
        }
    }

    fun installSpotify(
        context: Context,
        fallbackUrl: String? = null,
        onStatus: (String) -> Unit = {}
    ) {
        installCompanionApk(
            context = context,
            displayName = "Spotify",
            destFilename = "spotify_installer.apk",
            defaultCandidateUrls = listOf(
                OFFICIAL_SPOTIFY_RELEASE_URL,
                "https://raw.githubusercontent.com/Tech33/Portal-Frame/main/spotify.apk"
            ),
            fallbackUrl = fallbackUrl,
            onStatus = onStatus
        )
    }

    fun installSnapcast(
        context: Context,
        fallbackUrl: String? = null,
        onInstallDispatched: (() -> Unit)? = null,
        onInstalled: (() -> Unit)? = null,
        onStatus: (String) -> Unit = {}
    ) {
        installCompanionApk(
            context = context,
            displayName = "Snapcast",
            destFilename = "snapcast_installer.apk",
            defaultCandidateUrls = listOf(
                OFFICIAL_SNAPCAST_RELEASE_URL,
                UPSTREAM_SNAPCAST_RELEASE_URL
            ),
            fallbackUrl = fallbackUrl,
            checkInstalled = ::isSnapcastInstalled,
            onInstallDispatched = onInstallDispatched,
            onInstalled = {
                startSnapcastIfEnabled(context.applicationContext, force = true)
                onInstalled?.invoke()
            },
            onStatus = onStatus
        )
    }

    fun installFromUrl(
        context: Context,
        apkUrl: String,
        onStatus: (String) -> Unit = {}
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post { onStatus("Downloading custom APK…") }

        thread(name = "Custom-APK-Downloader") {
            try {
                val destFile = File(context.cacheDir, "custom_app.apk")
                if (destFile.exists()) destFile.delete()

                val conn = openConnectionWithRedirects(apkUrl)
                if (conn.responseCode !in 200..299) {
                    val code = conn.responseCode
                    conn.disconnect()
                    throw Exception("HTTP $code")
                }

                conn.inputStream.use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output)
                    }
                }

                mainHandler.post { onStatus("Installing app automatically…") }

                val silentOk = UpdateInstaller.installSilentlyOrPrompt(context, destFile) { launched ->
                    onStatus(if (launched) "Installing app in background…" else "Installation prompt opened.")
                }
                if (silentOk) {
                    mainHandler.post { onStatus("✓ App installed") }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed installing from URL: $apkUrl", e)
                mainHandler.post { onStatus("Install failed: ${e.message}") }
            }
        }
    }
}
