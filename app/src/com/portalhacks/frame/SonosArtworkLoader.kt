package com.portalhacks.frame

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fast two-level (in-memory LRU + disk) artwork cache for the native Sonos Music Library.
 * Downsamples artwork to [MAX_ART_DIM_PX] so scrolling large grids on Portal Go stays smooth.
 */
object SonosArtworkLoader {

    private const val MAX_ART_DIM_PX = 320
    private const val MAX_MEM_BYTES = 16 * 1024 * 1024 // 16 MB
    private const val MAX_DISK_FILES = 240

    private val memCache = object : LruCache<String, Bitmap>(MAX_MEM_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val threadIdx = AtomicInteger(1)
    private val executor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "sonos-art-${threadIdx.getAndIncrement()}").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inFlight = ConcurrentHashMap<String, MutableList<(Bitmap?) -> Unit>>()

    @Volatile
    private var cacheDir: File? = null

    fun init(context: Context) {
        if (cacheDir == null) {
            cacheDir = File(context.applicationContext.cacheDir, "sonos_art").apply { mkdirs() }
        }
    }

    fun getCached(url: String): Bitmap? {
        if (url.isBlank()) return null
        return memCache.get(url)
    }

    fun load(context: Context, url: String, onLoaded: (Bitmap?) -> Unit) {
        if (url.isBlank()) {
            onLoaded(null)
            return
        }
        init(context)
        memCache.get(url)?.let {
            onLoaded(it)
            return
        }
        val callbacks = inFlight[url]
        if (callbacks != null) {
            synchronized(callbacks) {
                callbacks.add(onLoaded)
            }
            return
        }
        val list = mutableListOf(onLoaded)
        if (inFlight.putIfAbsent(url, list) != null) {
            inFlight[url]?.let { existing ->
                synchronized(existing) { existing.add(onLoaded) }
            }
            return
        }

        executor.execute {
            val bmp = loadSync(url)
            val waiters = inFlight.remove(url) ?: emptyList()
            mainHandler.post {
                synchronized(waiters) {
                    for (cb in waiters) cb(bmp)
                }
            }
        }
    }

    private fun loadSync(urlStr: String): Bitmap? {
        memCache.get(urlStr)?.let { return it }
        val file = diskFileForUrl(urlStr)
        if (file != null && file.exists() && file.length() > 0L) {
            decodeSampledBytes(file.readBytes(), MAX_ART_DIM_PX)?.let { bmp ->
                memCache.put(urlStr, bmp)
                return bmp
            }
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 3500
                instanceFollowRedirects = true
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return null
            val bmp = decodeSampledBytes(bytes, MAX_ART_DIM_PX) ?: return null
            memCache.put(urlStr, bmp)
            writeDiskCache(file, bytes)
            bmp
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun diskFileForUrl(url: String): File? {
        val dir = cacheDir ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return File(dir, "$hex.img")
    }

    private fun writeDiskCache(file: File?, bytes: ByteArray) {
        if (file == null) return
        try {
            FileOutputStream(file).use { it.write(bytes) }
            val dir = file.parentFile ?: return
            val files = dir.listFiles() ?: return
            if (files.size > MAX_DISK_FILES) {
                files.sortedBy { it.lastModified() }
                    .take(files.size - MAX_DISK_FILES)
                    .forEach { it.delete() }
            }
        } catch (_: Exception) {
        }
    }

    private fun decodeSampledBytes(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    fun clearMemory() {
        memCache.evictAll()
    }
}
