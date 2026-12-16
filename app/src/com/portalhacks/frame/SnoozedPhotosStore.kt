package com.portalhacks.frame

import android.content.Context
import org.json.JSONObject

/**
 * Lightweight store for hidden/snoozed photo IDs (`photoId -> expiryEpochMs`).
 * Persisted as a compact JSON map in SharedPreferences ("portalframe" -> "snoozed_photos").
 */
object SnoozedPhotosStore {
    private const val PREF_NAME = "portalframe"
    private const val KEY_SNOOZED = "snoozed_photos"
    const val DEFAULT_SNOOZE_MS = 30L * 86_400_000L // 30 days

    @JvmStatic
    fun snooze(ctx: Context, photoId: String, durationMs: Long = DEFAULT_SNOOZE_MS, nowMs: Long = System.currentTimeMillis()) {
        if (photoId.isBlank()) return
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val map = parseMap(prefs.getString(KEY_SNOOZED, null), nowMs)
        val expiry = if (durationMs <= 0L) Long.MAX_VALUE else nowMs + durationMs
        map[photoId] = expiry
        prefs.edit().putString(KEY_SNOOZED, serializeMap(map)).apply()
    }

    @JvmStatic
    fun isSnoozed(ctx: Context, photoId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (photoId.isBlank()) return false
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val map = parseMap(prefs.getString(KEY_SNOOZED, null), nowMs)
        val expiry = map[photoId] ?: return false
        return expiry > nowMs
    }

    @JvmStatic
    fun filterUnsnoozed(ctx: Context, slides: List<Slide>, nowMs: Long = System.currentTimeMillis()): List<Slide> {
        if (slides.isEmpty()) return slides
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SNOOZED, null)
        if (raw.isNullOrBlank()) return slides
        val map = parseMap(raw, nowMs)
        if (map.isEmpty()) return slides
        return filterUnsnoozed(slides, map, nowMs)
    }

    @JvmStatic
    fun filterUnsnoozed(slides: List<Slide>, snoozedMap: Map<String, Long>, nowMs: Long = System.currentTimeMillis()): List<Slide> {
        if (slides.isEmpty() || snoozedMap.isEmpty()) return slides
        return slides.filter { slide ->
            val expiry = snoozedMap[slide.id]
            expiry == null || expiry <= nowMs
        }
    }

    @JvmStatic
    fun parseMap(json: String?, nowMs: Long = System.currentTimeMillis()): MutableMap<String, Long> {
        val result = LinkedHashMap<String, Long>()
        if (json.isNullOrBlank()) return result
        try {
            val obj = JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optLong(k, 0L)
                if (v > nowMs) {
                    result[k] = v
                }
            }
        } catch (_: Exception) {}
        return result
    }

    @JvmStatic
    fun serializeMap(map: Map<String, Long>): String {
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(k, v)
        }
        return obj.toString()
    }
}
