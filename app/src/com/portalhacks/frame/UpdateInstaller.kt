package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Downloads a signed release APK from GitHub and launches the system installer.
 * APK bytes are capped; optional SHA-256 verification uses the manifest hash.
 */
internal object UpdateInstaller {

    private const val TAG = "PortalFrame"
    private const val MAX_APK_BYTES = 80L * 1024 * 1024

    /** Optional seam for unit/Robolectric tests to stub HTTP APK downloads without network access. */
    @Volatile
    internal var connectionFactoryForTest: ((URL) -> HttpURLConnection)? = null

    sealed class Result {
        data class Ready(val file: File) : Result()
        data class Error(val message: String) : Result()
    }

    fun getApkFile(context: Context, manifest: UpdateChecker.UpdateManifest): File {
        val cacheDir = context.externalCacheDir ?: context.cacheDir
        return File(cacheDir, "frame-update-${manifest.versionName}.apk")
    }

    /** Returns cached APK if already downloaded and passes integrity check. */
    fun isCachedAndValid(context: Context, manifest: UpdateChecker.UpdateManifest): File? {
        val dest = getApkFile(context, manifest)
        if (!dest.isFile || dest.length() <= 0) {
            return null
        }
        val expected = manifest.sha256
        if (expected != null && expected.isNotEmpty()) {
            val actual = sha256Hex(dest)
            if (!actual.equals(expected, ignoreCase = true)) {
                dest.delete()
                return null
            }
        }
        val (sigMatch, _) = checkSignatureCompatibility(context, dest)
        if (!sigMatch) {
            dest.delete()
            return null
        }
        return dest
    }

    /**
     * Checks if the target APK's certificate signature is compatible with the installed app.
     * Prevents silent installation aborts due to INSTALL_FAILED_UPDATE_INCOMPATIBLE.
     */
    fun checkSignatureCompatibility(context: Context, apkFile: File): Pair<Boolean, String?> {
        try {
            val pm = context.packageManager
            val installedSignatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pi = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                pi.signingInfo?.apkContentsSigners?.map { sha256Hex(it.toByteArray()) }?.toSet()
            } else {
                @Suppress("DEPRECATION")
                val pi = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                pi.signatures?.map { sha256Hex(it.toByteArray()) }?.toSet()
            } ?: emptySet()

            val apkSignatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pi = pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
                pi?.signingInfo?.apkContentsSigners?.map { sha256Hex(it.toByteArray()) }?.toSet()
            } else {
                @Suppress("DEPRECATION")
                val pi = pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                pi?.signatures?.map { sha256Hex(it.toByteArray()) }?.toSet()
            } ?: emptySet()

            if (installedSignatures.isEmpty() || apkSignatures.isEmpty()) {
                return Pair(true, null)
            }

            val matches = installedSignatures.intersect(apkSignatures).isNotEmpty()
            if (!matches) {
                val msg = "Signature mismatch: Installed app was signed with a different certificate. A clean reinstall is required."
                Log.e(TAG, msg)
                return Pair(false, msg)
            }
            return Pair(true, null)
        } catch (e: Exception) {
            Log.w(TAG, "Signature pre-check exception: ${e.message}", e)
            return Pair(true, null)
        }
    }

    /**
     * Ensures minimum disk headroom before downloading or installing APK.
     * Automatically prunes image caches and deletes stale temporary updates.
     */
    fun ensureDiskHeadroom(context: Context, minRequiredBytes: Long = 250L * 1024 * 1024): Boolean {
        val cacheDir = context.cacheDir
        if (cacheDir.usableSpace < minRequiredBytes) {
            Log.w(TAG, "Low disk headroom (${cacheDir.usableSpace / 1024 / 1024}MB), purging old files...")
            try {
                ImageLoader(context).pruneDiskCacheIfNeeded()
                val ext = context.externalCacheDir ?: context.cacheDir
                ext.listFiles()?.forEach { f ->
                    if (f.name.endsWith(".tmp") || (f.name.startsWith("frame-update-") && f.name.endsWith(".apk"))) {
                        f.delete()
                    }
                }
            } catch (_: Exception) {}
        }
        return cacheDir.usableSpace >= (80L * 1024 * 1024)
    }

    /** Download [manifest.apkUrl] into [Context.cacheDir] with real-time progress callbacks. */
    fun download(
        context: Context,
        manifest: UpdateChecker.UpdateManifest,
        onProgress: ((percent: Int, downloadedMb: Float, totalMb: Float) -> Unit)? = null
    ): Result {
        val existing = isCachedAndValid(context, manifest)
        if (existing != null) {
            val szMb = existing.length() / (1024f * 1024f)
            onProgress?.invoke(100, szMb, szMb)
            return Result.Ready(existing)
        }

        if (!ensureDiskHeadroom(context)) {
            return Result.Error("Insufficient storage space. Please free up space on device.")
        }

        val url = manifest.apkUrl
        if (!url.startsWith("https://")) {
            return Result.Error("Refusing non-HTTPS download URL.")
        }
        val dest = getApkFile(context, manifest)
        dest.delete()
        var c: HttpURLConnection? = null
        try {
            c = connectionFactoryForTest?.invoke(URL(url)) ?: (URL(url).openConnection() as HttpURLConnection)
            c.instanceFollowRedirects = true
            c.connectTimeout = 20000
            c.readTimeout = 120000
            c.setRequestProperty("User-Agent", ImageLoader.UA)
            val code = c.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                return Result.Error("Download failed (HTTP $code).")
            }
            val contentLength = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                c.contentLengthLong
            } else {
                c.contentLength.toLong()
            }
            val totalMb = if (contentLength > 0) contentLength / (1024f * 1024f) else 0f

            val tmp = File(dest.absolutePath + ".tmp")
            val input = BufferedInputStream(c.inputStream)
            val out = FileOutputStream(tmp)
            val buf = ByteArray(16384)
            var total = 0L
            var n: Int
            var lastReportMs = 0L

            while (input.read(buf).also { n = it } != -1) {
                total += n
                if (total > MAX_APK_BYTES) {
                    out.close()
                    input.close()
                    tmp.delete()
                    return Result.Error("Download exceeded size limit.")
                }
                out.write(buf, 0, n)

                val now = System.currentTimeMillis()
                if (now - lastReportMs >= 200) {
                    lastReportMs = now
                    val downloadedMb = total / (1024f * 1024f)
                    val pct = if (contentLength > 0) ((total * 100) / contentLength).toInt().coerceIn(0, 99) else 0
                    onProgress?.invoke(pct, downloadedMb, totalMb)
                }
            }
            out.flush()
            out.close()
            input.close()
            if (!tmp.renameTo(dest)) {
                tmp.delete()
                return Result.Error("Couldn't save the downloaded APK.")
            }
            val expected = manifest.sha256
            if (expected != null && expected.isNotEmpty()) {
                val actual = sha256Hex(dest)
                if (!actual.equals(expected, ignoreCase = true)) {
                    dest.delete()
                    return Result.Error("Download failed integrity check.")
                }
            }
            val (sigMatch, sigError) = checkSignatureCompatibility(context, dest)
            if (!sigMatch) {
                dest.delete()
                return Result.Error(sigError ?: "Certificate signature mismatch.")
            }

            onProgress?.invoke(100, total / (1024f * 1024f), totalMb)
            return Result.Ready(dest)
        } catch (e: Exception) {
            Log.e(TAG, "APK download failed", e)
            dest.delete()
            return Result.Error("Download failed — check your connection.")
        } finally {
            c?.disconnect()
        }
    }

    /**
     * Launch the package installer for [apk]. On Android 8+ may send the user to
     * "Install unknown apps" settings first if Frame isn't allowed to install APKs.
     */
    fun promptInstall(context: Context, apk: File): Boolean {
        if (!apk.isFile) {
            return false
        }

        // 1. Pre-flight signature validation
        val (sigMatch, sigError) = checkSignatureCompatibility(context, apk)
        if (!sigMatch) {
            Log.e(TAG, "Refusing promptInstall: $sigError")
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, "⚠️ Update error: $sigError", Toast.LENGTH_LONG).show()
            }
            return false
        }

        // 2. Pre-flight disk space check
        ensureDiskHeadroom(context)

        // 3. Unknown apps permission check
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch app-specific unknown app sources setting, trying generic list", e)
                try {
                    val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                } catch (e2: Exception) {
                    Log.e(TAG, "Failed to launch unknown app sources list, trying security settings", e2)
                    try {
                        val intent = Intent(Settings.ACTION_SECURITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    } catch (e3: Exception) {
                        Log.e(TAG, "Failed to launch security settings", e3)
                    }
                }
            }
            return false
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apk,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    /**
     * Attempts silent root/shell installation first, falling back to zero-touch
     * accessibility-assisted package installation on the main thread.
     *
     * @return true if silent `pm install` succeeded immediately; false if UI prompt fallback was dispatched.
     */
    fun installSilentlyOrPrompt(
        context: Context,
        apk: File,
        onPromptResult: ((Boolean) -> Unit)? = null
    ): Boolean {
        val cmds = listOf(
            arrayOf("su", "-c", "pm install -r ${apk.absolutePath}"),
            arrayOf("pm", "install", "-r", "-d", apk.absolutePath)
        )
        for (cmd in cmds) {
            try {
                val p = Runtime.getRuntime().exec(cmd)
                if (p.waitFor() == 0) {
                    Log.i(TAG, "silent install succeeded via ${cmd.first()}")
                    return true
                }
            } catch (_: Exception) {}
        }

        if (!ScreenControl.isAccessibilityEnabled(context)) {
            Log.i(TAG, "Enabling PortalAccessibilityService for unattended install")
            ScreenControl.enableAccessibility(context)
        }
        PortalAccessibilityService.armAutoInstall()

        Handler(Looper.getMainLooper()).post {
            val launched = promptInstall(context, apk)
            onPromptResult?.invoke(launched)
        }
        return false
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        file.inputStream().use { input ->
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { b -> "%02x".format(b) }
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
