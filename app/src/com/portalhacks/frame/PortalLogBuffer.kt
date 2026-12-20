package com.portalhacks.frame

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Thread-safe in-memory ring buffer storing the most recent in-app [PortalFrame] log lines
 * so the LAN Remote Overview dashboard (`GET /api/logs`) can inspect live events without ADB.
 */
internal object PortalLogBuffer {

    const val MAX_LINES = 150

    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("HH:mm:ss", Locale.US)
    }

    @JvmStatic
    fun append(message: String, timestampMs: Long = System.currentTimeMillis()) {
        val ts = timeFmt.get()!!.format(Date(timestampMs))
        val line = "$ts $message"
        synchronized(lock) {
            while (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
        }
    }

    @JvmStatic
    fun recentLines(limit: Int = MAX_LINES): List<String> {
        val safeLimit = limit.coerceIn(1, MAX_LINES)
        synchronized(lock) {
            if (buffer.isEmpty()) return emptyList()
            val all = buffer.toList()
            return if (all.size <= safeLimit) all else all.subList(all.size - safeLimit, all.size)
        }
    }

    @JvmStatic
    fun clear() {
        synchronized(lock) {
            buffer.clear()
        }
    }
}
