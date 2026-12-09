package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Manages over-the-air installation and lifecycle of external companion media apps
 * (Spotify Connect & custom APKs) on Meta Portal without USB/PC.
 */
object CompanionAppInstaller {

    private const val TAG = "CompanionAppInstaller"

    val SPOTIFY_PACKAGES = listOf(
        "com.facebook.aloha.spotifystandalone",
        "com.spotify.music",
        "com.spotify.tv.android",
        "com.spotify.lite"
    )

    val SONOS_PACKAGES = listOf(
        "com.sonos.acr2",
        "com.sonos.acr"
    )

    const val OFFICIAL_SPOTIFY_RELEASE_URL =
        "https://github.com/Tech33/Portal-Frame/releases/latest/download/spotify.apk"

    const val OFFICIAL_SONOS_RELEASE_URL =
        "https://github.com/Tech33/Portal-Frame/releases/latest/download/sonos.apk"

    fun isSpotifyInstalled(context: Context): Boolean =
        getInstalledSpotifyPackage(context) != null

    fun getInstalledSpotifyPackage(context: Context): String? =
        findInstalledPackage(context, SPOTIFY_PACKAGES)

    fun isSonosInstalled(context: Context): Boolean =
        getInstalledSonosPackage(context) != null

    fun getInstalledSonosPackage(context: Context): String? =
        findInstalledPackage(context, SONOS_PACKAGES)

    private fun findInstalledPackage(context: Context, candidates: List<String>): String? {
        val pm = context.packageManager
        for (pkg in candidates) {
            try {
                pm.getPackageInfo(pkg, 0)
                return pkg
            } catch (_: PackageManager.NameNotFoundException) {}
        }
        return null
    }

    fun launchSpotify(context: Context): Boolean {
        val pkg = getInstalledSpotifyPackage(context) ?: return false
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: Intent().apply {
                setClassName(pkg, "$pkg.MainActivity")
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed launching Spotify ($pkg)", e)
            false
        }
    }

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

    private fun openConnectionWithRedirects(initialUrl: String, maxRedirects: Int = 5): HttpURLConnection {
        var currentUrl = initialUrl
        var redirects = 0
        while (redirects < maxRedirects) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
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

    fun installSpotify(
        context: Context,
        fallbackUrl: String? = null,
        onStatus: (String) -> Unit = {}
    ) {
        val candidateUrls = if (!fallbackUrl.isNullOrBlank()) {
            listOf(fallbackUrl.trim())
        } else {
            listOf(
                OFFICIAL_SPOTIFY_RELEASE_URL,
                "https://raw.githubusercontent.com/Tech33/Portal-Frame/main/spotify.apk"
            )
        }
        downloadAndInstallApk(
            context = context,
            appName = "Spotify",
            cacheFileName = "spotify_installer.apk",
            candidateUrls = candidateUrls,
            onStatus = onStatus,
        )
    }

    fun installSonos(
        context: Context,
        fallbackUrl: String? = null,
        onStatus: (String) -> Unit = {}
    ) {
        val candidateUrls = if (!fallbackUrl.isNullOrBlank()) {
            listOf(fallbackUrl.trim())
        } else {
            listOf(
                OFFICIAL_SONOS_RELEASE_URL,
                "https://raw.githubusercontent.com/Tech33/Portal-Frame/main/sonos.apk"
            )
        }
        downloadAndInstallApk(
            context = context,
            appName = "Sonos",
            cacheFileName = "sonos_installer.apk",
            candidateUrls = candidateUrls,
            onStatus = onStatus,
        )
    }

    fun installFromUrl(
        context: Context,
        apkUrl: String,
        onStatus: (String) -> Unit = {}
    ) {
        downloadAndInstallApk(
            context = context,
            appName = "App",
            cacheFileName = "custom_app.apk",
            candidateUrls = listOf(apkUrl.trim()),
            onStatus = onStatus,
        )
    }

    private fun downloadAndInstallApk(
        context: Context,
        appName: String,
        cacheFileName: String,
        candidateUrls: List<String>,
        onStatus: (String) -> Unit,
    ) {
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post { onStatus("Connecting to download server…") }

        thread(name = "$appName-Downloader") {
            var lastError: Exception? = null
            var success = false

            for (targetUrl in candidateUrls) {
                try {
                    val destFile = File(appContext.cacheDir, cacheFileName)
                    if (destFile.exists()) destFile.delete()

                    mainHandler.post { onStatus("Downloading $appName APK…") }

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
                                    mainHandler.post { onStatus("Downloading $appName ($pct%)…") }
                                    lastReport = now
                                }
                            }
                        }
                    }
                    conn.disconnect()

                    if (destFile.length() < 100_000) {
                        throw Exception("Downloaded file too small (${destFile.length()} bytes)")
                    }

                    mainHandler.post { onStatus("Installing $appName automatically…") }

                    val silentOk = UpdateInstaller.installSilentlyOrPrompt(appContext, destFile) { launched ->
                        onStatus(
                            if (launched) "Installing $appName in background…"
                            else "Permission needed: Allow installing unknown apps."
                        )
                    }
                    if (silentOk) {
                        mainHandler.post { onStatus("✓ $appName installed") }
                    }
                    success = true
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Failed downloading $appName from $targetUrl: ${e.message}")
                    lastError = e
                }
            }

            if (!success) {
                Log.e(TAG, "All $appName download URLs failed", lastError)
                mainHandler.post { onStatus("$appName install failed: ${lastError?.message ?: "network error"}") }
            }
        }
    }
}
