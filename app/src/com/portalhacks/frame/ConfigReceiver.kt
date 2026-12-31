package com.portalhacks.frame

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Lets shared albums (Google Photos or iCloud) be managed over ADB without rebuilding:
 *
 *   # add an album (repeat to add several)
 *   adb shell am broadcast -n com.portalhacks.frame/.ConfigReceiver \
 *       --es url "https://photos.app.goo.gl/XXXXXXXX"
 *   adb shell am broadcast -n com.portalhacks.frame/.ConfigReceiver \
 *       --es url "https://www.icloud.com/sharedalbum/#XXXXXXXX"
 *
 *   # remove one album / clear all (revert to bundled samples)
 *   adb shell am broadcast -n com.portalhacks.frame/.ConfigReceiver --es remove_url "https://…"
 *   adb shell am broadcast -n com.portalhacks.frame/.ConfigReceiver --es url ""
 */
class ConfigReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent?) {
        if (intent == null) {
            return
        }
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val action = intent.action
        if (action == ACTION_ENABLE_ALL_ALBUMS || intent.hasExtra("enable_all_albums") || intent.hasExtra("enable_all")) {
            Albums.enableAll(prefs)
            Log.i("PortalFrame", "All albums enabled via broadcast")
            ctx.sendBroadcast(
                Intent(ACTION_ENABLE_ALL_ALBUMS).setPackage(ctx.packageName)
            )
            return
        }
        if (action == ACTION_CLEAR_MESSAGE) {
            prefs.edit().remove(KEY_CUSTOM_MESSAGE).apply()
            Log.i("PortalFrame", "Custom message cleared via broadcast")
            return
        }
        if (action == ACTION_SET_MESSAGE) {
            if (!intent.getBooleanExtra("from_poller", false)) {
                val msg = intent.getStringExtra("message") ?: ""
                if (msg.isNotEmpty()) {
                    CloudRelayPoller.dispatchCommand(ctx, msg)
                }
            }
            return
        }

        // This receiver is exported (so albums can be managed over ADB), which means any
        // installed app could broadcast to it. `url` adds a recognised shared-album link
        // (empty clears ALL albums); `remove_url` removes one. Unrecognised links are
        // ignored so a hostile broadcast can't point the frame at an arbitrary URL.
        var albumsChanged = false
        if (intent.hasExtra("url")) {
            val url = intent.getStringExtra("url")?.trim() ?: ""
            when {
                url.isEmpty() -> {
                    Albums.clear(prefs)
                    albumsChanged = true
                    Log.i("PortalFrame", "albums cleared")
                }
                isAlbumUrl(url) -> if (Albums.add(prefs, url)) {
                    albumsChanged = true
                    Log.i("PortalFrame", "album added: '$url'")
                }
                else -> Log.w("PortalFrame", "ignoring unrecognised album_url")
            }
        }
        if (intent.hasExtra("remove_url")) {
            val url = intent.getStringExtra("remove_url")?.trim() ?: ""
            if (url.isNotEmpty()) {
                Albums.remove(prefs, url)
                albumsChanged = true
                Log.i("PortalFrame", "album removed: '$url'")
            }
        }
        for (pair in arrayOf("enable_url" to true, "disable_url" to false)) {
            if (intent.hasExtra(pair.first)) {
                val url = intent.getStringExtra(pair.first)?.trim() ?: ""
                if (url.isNotEmpty()) {
                    Albums.setEnabled(prefs, url, pair.second)
                    albumsChanged = true
                    Log.i("PortalFrame", "album ${if (pair.second) "resumed" else "stopped"}: '$url'")
                }
            }
        }
        if (albumsChanged) {
            Albums.broadcastReload(ctx)
        }

        // Toggle the screensaver guard over ADB (keeps Frame as the dream even when the
        // launcher reclaims the slot on rotation). Needs WRITE_SECURE_SETTINGS granted:
        //   adb shell am broadcast -n com.portalhacks.frame/.ConfigReceiver --ez guard true
        if (intent.hasExtra("guard")) {
            val on = intent.getBooleanExtra("guard", true)
            prefs.edit().putBoolean(KEY_GUARD, on).apply()
            if (on) {
                Screensaver.claim(ctx)
                ScreensaverGuardService.start(ctx)
                Log.i("PortalFrame", "screensaver guard enabled")
            } else {
                ScreensaverGuardService.stop(ctx)
                Log.i("PortalFrame", "screensaver guard disabled")
            }
        }

        val ed = prefs.edit()
        var any = false
        for (e in BOOL_EXTRAS) {
            if (intent.hasExtra(e[0])) {
                val value = intent.getBooleanExtra(e[0], true)
                ed.putBoolean(e[1], value)
                Log.i("PortalFrame", "${e[1]} set to: $value")
                any = true
            }
        }
        for (key in arrayOf(KEY_CHIME_START_MIN, KEY_CHIME_END_MIN)) {
            if (intent.hasExtra(key)) {
                val value = intent.getIntExtra(key, -1)
                if (value >= 0) {
                    ed.putInt(key, value)
                    Log.i("PortalFrame", "$key set to: $value")
                    any = true
                }
            }
        }
        if (intent.hasExtra("channel") || intent.hasExtra("family") || intent.hasExtra(KEY_ANNOUNCEMENT_CHANNEL)) {
            val ch = (intent.getStringExtra("channel") ?: intent.getStringExtra("family") ?: intent.getStringExtra(KEY_ANNOUNCEMENT_CHANNEL))
                ?.trim()?.lowercase(java.util.Locale.US)?.replace(" ", "_") ?: ""
            if (ch.isNotEmpty()) {
                ed.putString(KEY_ANNOUNCEMENT_CHANNEL, ch)
                Log.i("PortalFrame", "announcement_channel set to: $ch")
                any = true
            }
        }
        if (intent.hasExtra("nickname") || intent.hasExtra(KEY_CUSTOM_NICKNAME)) {
            val nick = (intent.getStringExtra("nickname") ?: intent.getStringExtra(KEY_CUSTOM_NICKNAME))?.trim() ?: ""
            ed.putString(KEY_CUSTOM_NICKNAME, nick)
            Log.i("PortalFrame", "custom_nickname set to: $nick")
            any = true
        }
        if (intent.hasExtra(KEY_PRESENCE_TIMEOUT_MIN)) {
            val to = intent.getIntExtra(KEY_PRESENCE_TIMEOUT_MIN, DEFAULT_PRESENCE_TIMEOUT_MIN)
            ed.putInt(KEY_PRESENCE_TIMEOUT_MIN, to)
            Log.i("PortalFrame", "presence_timeout_min set to: $to")
            any = true
        }
        if (intent.hasExtra(KEY_FOREGROUND_APP_IDLE_TIMEOUT_MS)) {
            val to = intent.getLongExtra(KEY_FOREGROUND_APP_IDLE_TIMEOUT_MS, DEFAULT_FOREGROUND_APP_IDLE_TIMEOUT_MS)
            ed.putLong(KEY_FOREGROUND_APP_IDLE_TIMEOUT_MS, to)
            Log.i("PortalFrame", "foreground_app_idle_timeout_ms set to: $to")
            any = true
        }
        if (intent.hasExtra(KEY_DIAG_UPLOAD_URL)) {
            val url = intent.getStringExtra(KEY_DIAG_UPLOAD_URL)?.trim() ?: ""
            if (url.isEmpty() || DiagLogger.isValidUploadUrl(url)) {
                ed.putString(KEY_DIAG_UPLOAD_URL, url)
                Log.i("PortalFrame", "diag_upload_url updated (set=${url.isNotEmpty()})")
                any = true
            } else {
                Log.w("PortalFrame", "ignoring non-HTTPS diag_upload_url")
            }
        }
        if (intent.hasExtra(KEY_TRANSITION) || intent.hasExtra("transition")) {
            val trans = (intent.getStringExtra(KEY_TRANSITION) ?: intent.getStringExtra("transition"))?.trim()?.lowercase(java.util.Locale.US)
            if (!trans.isNullOrEmpty()) {
                ed.putString(KEY_TRANSITION, trans)
                Log.i("PortalFrame", "transition set to: $trans")
                any = true
                ctx.sendBroadcast(Intent(ACTION_SET_TRANSITION).setPackage(ctx.packageName).putExtra(KEY_TRANSITION, trans))
            }
        }
        if (intent.hasExtra(KEY_NOW_PLAYING_OPACITY) || intent.hasExtra("now_playing_opacity") || intent.hasExtra("opacity")) {
            val op = intent.getIntExtra(KEY_NOW_PLAYING_OPACITY, intent.getIntExtra("now_playing_opacity", intent.getIntExtra("opacity", -1)))
            if (op in 2..100) {
                ed.putInt(KEY_NOW_PLAYING_OPACITY, op)
                Log.i("PortalFrame", "now_playing_opacity set to: $op")
                any = true
                ctx.sendBroadcast(Intent(ACTION_RELOAD_SETTINGS).setPackage(ctx.packageName))
            }
        }
        if (intent.hasExtra(KEY_NOW_PLAYING_BLUR) || intent.hasExtra("now_playing_blur") || intent.hasExtra("blur")) {
            val bl = intent.getIntExtra(KEY_NOW_PLAYING_BLUR, intent.getIntExtra("now_playing_blur", intent.getIntExtra("blur", -1)))
            if (bl in 0..40) {
                ed.putInt(KEY_NOW_PLAYING_BLUR, bl)
                Log.i("PortalFrame", "now_playing_blur set to: $bl")
                any = true
                ctx.sendBroadcast(Intent(ACTION_RELOAD_SETTINGS).setPackage(ctx.packageName))
            }
        }
        if (intent.hasExtra(KEY_DEFAULT_MEDIA_STAGE_MODE) || intent.hasExtra("default_media_stage_mode")) {
            val rawMode = (intent.getStringExtra(KEY_DEFAULT_MEDIA_STAGE_MODE)
                ?: intent.getStringExtra("default_media_stage_mode"))
                ?.trim()?.uppercase(java.util.Locale.US)
            if (rawMode == "PILL" || rawMode == "HALF_SPLIT" || rawMode == "FULL") {
                ed.putString(KEY_DEFAULT_MEDIA_STAGE_MODE, rawMode)
                Log.i("PortalFrame", "default_media_stage_mode set to: $rawMode")
                any = true
                ctx.sendBroadcast(Intent(ACTION_RELOAD_SETTINGS).setPackage(ctx.packageName))
            }
        }
        if (intent.hasExtra(KEY_MA_URL) || intent.hasExtra("ma_url")) {
            val url = (intent.getStringExtra(KEY_MA_URL) ?: intent.getStringExtra("ma_url"))?.trim() ?: ""
            ed.putString(KEY_MA_URL, url)
            Log.i("PortalFrame", "ma_url set to: $url")
            any = true
        }
        if (intent.hasExtra(KEY_SENDSPIN_MANUAL_HOST) ||
            intent.hasExtra(KEY_SENDSPIN_HOST) ||
            intent.hasExtra("sendspin_server_host")
        ) {
            val host = (
                intent.getStringExtra(KEY_SENDSPIN_MANUAL_HOST)
                    ?: intent.getStringExtra(KEY_SENDSPIN_HOST)
                    ?: intent.getStringExtra("sendspin_server_host")
                )?.trim() ?: ""
            ed.putString(KEY_SENDSPIN_MANUAL_HOST, host)
            ed.putString(KEY_SENDSPIN_HOST, host)
            ed.putString(KEY_SENDSPIN_LAST_STATUS, DEFAULT_SENDSPIN_LAST_STATUS)
            Log.i("PortalFrame", "sendspin_manual_host set to: $host")
            any = true
        }
        if (intent.getBooleanExtra("get_night_clock_suppressed_until_ms", false) ||
            action == ACTION_GET_NIGHT_CLOCK_SUPPRESSION
        ) {
            val nowMs = System.currentTimeMillis()
            val untilMs = getNightClockSuppressedUntilMs(ctx, nowMs)
            val remaining = formatNightClockSuppressionRemaining(untilMs, nowMs) ?: "none"
            val summary = "night_clock_suppressed_until_ms=$untilMs suppressed=${untilMs > nowMs} remaining=$remaining"
            Log.i("PortalFrame", summary)
            resultData = summary
            return
        }
        if (intent.hasExtra(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS)) {
            val raw = when {
                intent.extras?.get(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS) is Long ->
                    intent.getLongExtra(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L)
                intent.extras?.get(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS) is Int ->
                    intent.getIntExtra(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0).toLong()
                intent.extras?.get(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS) is String ->
                    intent.getStringExtra(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS)?.trim()?.toLongOrNull() ?: 0L
                else -> 0L
            }.coerceAtLeast(0L)
            ed.putLong(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, raw)
            Log.i("PortalFrame", "$KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS set to: $raw")
            any = true
            ctx.sendBroadcast(Intent(ACTION_RELOAD_SETTINGS).setPackage(ctx.packageName))
        }
        if (intent.hasExtra(KEY_NIGHT_CLOCK_BRIGHTNESS)) {
            val pct = when {
                intent.extras?.get(KEY_NIGHT_CLOCK_BRIGHTNESS) is Int ->
                    intent.getIntExtra(KEY_NIGHT_CLOCK_BRIGHTNESS, DEFAULT_NIGHT_CLOCK_BRIGHTNESS_PCT)
                intent.extras?.get(KEY_NIGHT_CLOCK_BRIGHTNESS) is String ->
                    intent.getStringExtra(KEY_NIGHT_CLOCK_BRIGHTNESS)?.trim()?.toIntOrNull()
                        ?: DEFAULT_NIGHT_CLOCK_BRIGHTNESS_PCT
                else -> DEFAULT_NIGHT_CLOCK_BRIGHTNESS_PCT
            }.coerceIn(2, 100)
            ed.putInt(KEY_NIGHT_CLOCK_BRIGHTNESS, pct)
            Log.i("PortalFrame", "$KEY_NIGHT_CLOCK_BRIGHTNESS set to: $pct")
            any = true
            ctx.sendBroadcast(Intent(ACTION_RELOAD_SETTINGS).setPackage(ctx.packageName))
        }
        if (intent.hasExtra(KEY_NIGHT_CLOCK_PALETTE)) {
            val raw = intent.getStringExtra(KEY_NIGHT_CLOCK_PALETTE)?.trim()?.lowercase(java.util.Locale.US)
            if (raw == "auto") {
                ed.putBoolean(KEY_NIGHT_CLOCK_PALETTE_AUTO, true)
                ed.putString(KEY_NIGHT_CLOCK_PALETTE, DEFAULT_NIGHT_CLOCK_PALETTE)
                Log.i("PortalFrame", "$KEY_NIGHT_CLOCK_PALETTE set to auto cycle")
                any = true
                ctx.sendBroadcast(Intent(ACTION_RELOAD_SETTINGS).setPackage(ctx.packageName))
            } else if (raw == "default" || raw == "amber" || raw == "red") {
                ed.putBoolean(KEY_NIGHT_CLOCK_PALETTE_AUTO, false)
                ed.putString(KEY_NIGHT_CLOCK_PALETTE, raw)
                Log.i("PortalFrame", "$KEY_NIGHT_CLOCK_PALETTE set to: $raw (manual)")
                any = true
                ctx.sendBroadcast(Intent(ACTION_RELOAD_SETTINGS).setPackage(ctx.packageName))
            }
        }
        if (intent.hasExtra(KEY_NIGHT_CLOCK_DIM_ALPHA)) {
            val alpha = when {
                intent.extras?.get(KEY_NIGHT_CLOCK_DIM_ALPHA) is Float ->
                    intent.getFloatExtra(KEY_NIGHT_CLOCK_DIM_ALPHA, DEFAULT_NIGHT_CLOCK_DIM_ALPHA)
                intent.extras?.get(KEY_NIGHT_CLOCK_DIM_ALPHA) is String ->
                    intent.getStringExtra(KEY_NIGHT_CLOCK_DIM_ALPHA)?.trim()?.toFloatOrNull()
                        ?: DEFAULT_NIGHT_CLOCK_DIM_ALPHA
                else -> DEFAULT_NIGHT_CLOCK_DIM_ALPHA
            }.coerceIn(0.2f, 1.0f)
            ed.putFloat(KEY_NIGHT_CLOCK_DIM_ALPHA, alpha)
            Log.i("PortalFrame", "$KEY_NIGHT_CLOCK_DIM_ALPHA set to: $alpha")
            any = true
            ctx.sendBroadcast(Intent(ACTION_RELOAD_SETTINGS).setPackage(ctx.packageName))
        }
        var reloadAfterApply = false
        if (intent.hasExtra(KEY_DELAY_MS) || intent.hasExtra("delay")) {
            val raw = when {
                intent.extras?.get(KEY_DELAY_MS) is Long -> intent.getLongExtra(KEY_DELAY_MS, DEFAULT_DELAY_MS)
                intent.extras?.get(KEY_DELAY_MS) is Int -> intent.getIntExtra(KEY_DELAY_MS, DEFAULT_DELAY_MS.toInt()).toLong()
                intent.extras?.get(KEY_DELAY_MS) is String -> intent.getStringExtra(KEY_DELAY_MS)?.trim()?.toLongOrNull() ?: DEFAULT_DELAY_MS
                intent.extras?.get("delay") is Long -> intent.getLongExtra("delay", DEFAULT_DELAY_MS)
                intent.extras?.get("delay") is Int -> intent.getIntExtra("delay", DEFAULT_DELAY_MS.toInt()).toLong()
                intent.extras?.get("delay") is String -> intent.getStringExtra("delay")?.trim()?.toLongOrNull() ?: DEFAULT_DELAY_MS
                else -> DEFAULT_DELAY_MS
            }
            val clamped = clampDelayMs(raw)
            ed.putLong(KEY_DELAY_MS, clamped)
            Log.i("PortalFrame", "$KEY_DELAY_MS set to: $clamped (raw=$raw)")
            any = true
            reloadAfterApply = true
        }
        if (intent.getBooleanExtra("restart_airplay", false)) {
            val result = AirPlayManager.restartAirPlay(ctx, reason = "adb")
            Log.i("PortalFrame", "restart_airplay requested -> $result")
        }
        if (any) {
            ed.apply()
        }
        if (reloadAfterApply) {
            ctx.sendBroadcast(Intent(ACTION_RELOAD_SETTINGS).setPackage(ctx.packageName))
        }
    }

    companion object {
        const val PREFS = "portalframe"
        const val KEY_ALBUM = "album_url" // legacy single album (migrated into KEY_ALBUMS)
        const val KEY_ALBUMS = "album_urls" // JSON array of configured album URLs
        const val KEY_ALBUMS_DISABLED = "album_urls_disabled" // JSON array of stopped album URLs
        const val KEY_GUARD = "screensaver_guard" // boolean: keep re-asserting Frame as the dream
        const val KEY_ALBUM_PLAYBACK = "album_playback" // string: shuffled merge or album priority

        // Slideshow settings (written by PhotosActivity, read by SlideshowController).
        const val KEY_DELAY_MS = "delay_ms"     // ms each photo is held
        const val KEY_SHUFFLE = "shuffle"       // boolean: random order
        const val KEY_SYNC_PORTALS = "sync_slideshow_portals" // boolean: wall-clock sync across Portals
        const val KEY_FADE_MS = "fade_ms"       // ms auto crossfade duration
        const val KEY_TRANSITION = "transition" // string: slideshow transition mode
        const val KEY_PAIRS = "pairs"           // boolean: pair two photos to fill the screen
        const val KEY_KEN_BURNS = "ken_burns"   // boolean: cinematic pan/zoom
        const val KEY_KEN_BURNS_SCALE = "ken_burns_scale" // float: pan/zoom intensity (0.3 .. 2.0)
        const val KEY_ANNOUNCEMENT_CHANNEL = "announcement_channel" // string: broadcast channel ID
        const val KEY_CLOCK = "clock"           // boolean: clock + weather overlay
        const val KEY_CLOCK_FLIP = "clock_flip" // boolean: show full-screen web flip clock
        const val KEY_WEATHER_FAHRENHEIT = "weather_fahrenheit" // boolean: weather temp unit
        const val KEY_CLOCK_24H = "clock_24h"   // boolean: explicit 24-hour clock mode
        const val KEY_CLOCK_LOW_LIGHT = "clock_low_light" // boolean: clock-only in low light
        const val KEY_NIGHT_CLOCK = "night_clock" // boolean: show full-screen clock on schedule
        const val KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS = "night_clock_suppressed_until_ms" // Long epoch ms
        const val NIGHT_CLOCK_SUPPRESSION_DURATION_MS = 24L * 60L * 60L * 1000L
        const val ACTION_GET_NIGHT_CLOCK_SUPPRESSION = "com.portalhacks.frame.GET_NIGHT_CLOCK_SUPPRESSION"
        const val KEY_BATTERY = "battery"       // boolean: show battery percentage widget
        const val KEY_CHIME = "chime"           // boolean: hourly chime active
        const val KEY_CHIME_START_MIN = "chime_start_min" // start minutes after midnight
        const val KEY_CHIME_END_MIN = "chime_end_min"     // end minutes after midnight
        const val KEY_NIGHT_CLOCK_START_MIN = "night_clock_start_min" // minutes after midnight
        const val KEY_NIGHT_CLOCK_END_MIN = "night_clock_end_min" // minutes after midnight
        const val KEY_NIGHT_CLOCK_BRIGHTNESS = "night_clock_brightness" // int 2..100 (% override in Night Clock mode)
        const val KEY_NIGHT_CLOCK_PALETTE = "night_clock_palette" // "default" | "amber" | "red"
        const val KEY_NIGHT_CLOCK_PALETTE_AUTO = "night_clock_palette_auto" // boolean: Day=default, Evening=amber, Night=red
        const val KEY_NIGHT_CLOCK_DIM_ALPHA = "night_clock_dim_alpha" // float 0.2..1.0 content alpha in Night Clock mode
        const val DEFAULT_NIGHT_CLOCK_BRIGHTNESS_PCT = 3
        const val DEFAULT_NIGHT_CLOCK_PALETTE = "default"
        const val DEFAULT_NIGHT_CLOCK_PALETTE_AUTO = true
        const val DEFAULT_NIGHT_CLOCK_DIM_ALPHA = 1.0f
        const val KEY_NIGHT = "night"           // boolean: warm night dimming
        const val KEY_ON_THIS_DAY = "on_this_day" // boolean: surface memories
        const val KEY_CAPTIONS = "captions"     // boolean: photo date captions
        const val KEY_FACE = "face_framing"     // boolean: face-aware Ken Burns target
        const val KEY_AMBIENT = "ambient_color" // boolean: per-photo color glow
        const val KEY_ENHANCE = "auto_enhance"  // boolean: on-device auto-levels + vibrance
        const val KEY_ZOOM_FILL = "zoom_fill"   // boolean: zoom-crop SINGLE photos to fill (vs whole
                                                // photo over a blurred fill). Pairs always fill.
        const val KEY_BLUR_RADIUS = "blur_radius" // int: background fill blur radius (1..8)
        const val KEY_RECENT_FIRST = "recent_first" // boolean: sort slideshow newest photos first
        const val KEY_LOCK_CLOCK_POSITION = "lock_clock_position"
        const val DEFAULT_LOCK_CLOCK_POSITION = false
        const val KEY_QUIET_HOURS_ENABLED = "quiet_hours_enabled"
        const val DEFAULT_QUIET_HOURS_ENABLED = false
        const val KEY_QUIET_HOURS_START_MIN = "quiet_hours_start_min"
        const val DEFAULT_QUIET_HOURS_START_MIN = 9 * 60 // 09:00
        const val KEY_QUIET_HOURS_END_MIN = "quiet_hours_end_min"
        const val DEFAULT_QUIET_HOURS_END_MIN = 17 * 60 + 30 // 17:30
        const val KEY_QUIET_HOURS_MODE = "quiet_hours_mode" // "clock_only" or "sleep"
        const val DEFAULT_QUIET_HOURS_MODE = "clock_only"
        const val KEY_DISPLAY_MODE = "display_mode" // "photos", "clock_only", "sleep"
        const val DEFAULT_DISPLAY_MODE = "photos"
        const val KEY_SHOWCASE_MODE = "showcase_mode" // string: "fresh_mix", "all", "recent_trip", "recently_added", "last_7_days", "last_30_days", "location", "date_range"
        const val DEFAULT_SHOWCASE_MODE = "fresh_mix"
        const val KEY_SHOWCASE_LOCATION = "showcase_location" // string: filter location/city query or date string
        const val DEFAULT_SHOWCASE_LOCATION = ""
        const val KEY_SHOWCASE_DATE = "showcase_date" // string: target date e.g. "2024-06-14"
        const val KEY_NOW_PLAYING_BLUR = "now_playing_blur" // int: 0..40
        const val DEFAULT_NOW_PLAYING_BLUR = 24
        // Clock widget transform (set by long-press-drag/pinch on the screensaver). dx/dy are the
        // translation from the default bottom-left anchor as a fraction of screen W/H; scale is a
        // size multiplier. Floats.
        const val KEY_CLOCK_DX = "clock_dx"
        const val KEY_CLOCK_DY = "clock_dy"
        const val KEY_CLOCK_SCALE = "clock_scale"
        // Date/weather overlay transform (similar to clock: dx/dy as fractions, scale as multiplier).
        const val KEY_DATE_DX = "date_dx"
        const val KEY_DATE_DY = "date_dy"
        const val KEY_DATE_SCALE = "date_scale"
        const val KEY_CLOCK_ONLY_DX = "clock_only_dx"
        const val KEY_CLOCK_ONLY_DY = "clock_only_dy"
        const val KEY_CLOCK_ONLY_SCALE = "clock_only_scale"
        const val KEY_UPDATE_AUTO_CHECK = "update_auto_check" // check GitHub on Settings open
        const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
        const val KEY_FONT_SCALE = "font_scale" // float multiplier for universal text sizing (1.0f, 1.15f, 1.30f, 1.50f)
        const val KEY_HA_BRIDGE_MODE = "ha_bridge_mode" // Home Assistant & portal-ha-bridge web kiosk mode

        // Fleet, Presence, Media & AirPlay Keys
        const val KEY_DEVICE_CITY = "device_city"
        const val KEY_DEVICE_COUNTRY = "device_country"
        const val KEY_CUSTOM_NICKNAME = "custom_nickname"
        const val KEY_PRESENCE_ENABLED = "presence_enabled"
        const val KEY_PRESENCE_TIMEOUT_MIN = "presence_timeout_min"
        const val KEY_AIRPLAY_ENABLED = "airplay_enabled"
        const val KEY_AIRPLAY_NAME = "airplay_name"
        const val KEY_NOW_PLAYING_ENABLED = "now_playing_enabled"
        const val KEY_NOW_PLAYING_STYLE = "now_playing_style" // "capsule", "glass_card"
        const val STYLE_CAPSULE = "capsule"
        const val STYLE_GLASS_CARD = "glass_card"
        const val KEY_NOW_PLAYING_OPACITY = "now_playing_opacity" // int: 2..100%
        const val KEY_MEDIA_WIDGET_SCALE = "media_widget_scale"
        const val KEY_MEDIA_WIDGET_IDLE_TIMEOUT = "media_widget_idle_timeout" // Long: ms (15000, 30000, 60000, 300000, -1L for Never)
        const val KEY_POST_CALL_IDLE_RESET_MS = "post_call_idle_reset_ms" // Long: ms (45000..300000, -1L for Never)
        const val DEFAULT_POST_CALL_IDLE_RESET_MS = 120_000L
        const val POST_CALL_IDLE_NEVER_MS = -1L
        const val KEY_FOREGROUND_APP_IDLE_TIMEOUT_MS = "foreground_app_idle_timeout_ms" // Long: ms (default 5 min, -1L for Never)
        const val DEFAULT_FOREGROUND_APP_IDLE_TIMEOUT_MS = 300_000L
        const val KEY_DIAG_LOGGING_ENABLED = "diag_logging_enabled" // Boolean: rolling local diagnostics logger
        const val KEY_DIAG_UPLOAD_URL = "diag_upload_url" // String: optional HTTPS POST batch endpoint
        const val EXTRA_OPEN_FULL_NOW_PLAYING = "open_full_now_playing"
        const val KEY_MEDIA_WIDGET_SHOW_VISUALIZER = "media_widget_show_visualizer"
        const val KEY_DEFAULT_MEDIA_STAGE_MODE = "default_media_stage_mode" // "PILL", "HALF_SPLIT", "FULL"

        // MQTT and Embedded Home Assistant keys
        const val KEY_MQTT_ENABLED = "mqtt_enabled"
        const val KEY_MQTT_HOST = "mqtt_host"
        const val KEY_MQTT_PORT = "mqtt_port"
        const val KEY_MQTT_USER = "mqtt_user"
        const val KEY_MQTT_PASS = "mqtt_pass"
        const val KEY_MQTT_TOPIC_PREFIX = "mqtt_topic_prefix"

        const val KEY_CUSTOM_MESSAGE = "custom_overlay_message"
        const val KEY_HA_EMBEDDED = "ha_embedded"
        const val KEY_HA_URL = "ha_url"
        const val KEY_HA_IDLE_TIMEOUT_SEC = "ha_idle_timeout_sec"
        const val KEY_HA_BUTTON = "ha_button"
        const val KEY_SPOTIFY_SHORTCUT = "spotify_shortcut_button"
        const val KEY_MA_SHORTCUT = "ma_shortcut_button"
        const val KEY_SONOS_SHORTCUT = "sonos_shortcut_button"
        const val KEY_MA_URL = "ma_url"
        const val KEY_SENDSPIN_ENABLED = "sendspin_enabled"
        const val KEY_SENDSPIN_HOST = "sendspin_server_host"
        const val KEY_SENDSPIN_MANUAL_HOST = "sendspin_manual_host"
        const val KEY_SENDSPIN_LAST_STATUS = "sendspin_last_status"

        // Broadcast Intent Actions
        const val ACTION_ENABLE_ALL_ALBUMS = "com.portalhacks.frame.ENABLE_ALL_ALBUMS"
        const val ACTION_SHOW_DASHBOARD = "com.portalhacks.frame.SHOW_DASHBOARD"
        const val ACTION_SHOW_MUSIC_ASSISTANT = "com.portalhacks.frame.SHOW_MUSIC_ASSISTANT"
        const val ACTION_SHOW_SONOS = "com.portalhacks.frame.SHOW_SONOS"
        const val ACTION_SHOW_SLIDESHOW = "com.portalhacks.frame.SHOW_SLIDESHOW"
        const val ACTION_NEXT_PHOTO = "com.portalhacks.frame.NEXT_PHOTO"
        const val ACTION_PREV_PHOTO = "com.portalhacks.frame.PREV_PHOTO"
        const val ACTION_SET_MESSAGE = "com.portalhacks.frame.SET_MESSAGE"
        const val ACTION_CLEAR_MESSAGE = "com.portalhacks.frame.CLEAR_MESSAGE"
        const val ACTION_WAKE = "com.portalhacks.frame.WAKE"
        const val ACTION_SLEEP = "com.portalhacks.frame.SLEEP"
        const val ACTION_SET_SHOWCASE = "com.portalhacks.frame.SET_SHOWCASE"
        const val ACTION_SET_TRANSITION = "com.portalhacks.frame.SET_TRANSITION"
        const val ACTION_SET_NICKNAME = "com.portalhacks.frame.SET_NICKNAME"
        const val ACTION_SET_PRESENCE = "com.portalhacks.frame.SET_PRESENCE"
        const val ACTION_MEDIA_PLAY_PAUSE = "com.portalhacks.frame.MEDIA_PLAY_PAUSE"
        const val ACTION_MEDIA_NEXT = "com.portalhacks.frame.MEDIA_NEXT"
        const val ACTION_MEDIA_PREV = "com.portalhacks.frame.MEDIA_PREV"
        const val ACTION_RELOAD_SETTINGS = "com.portalhacks.frame.RELOAD_SETTINGS"
        const val ACTION_REFRESH_ALBUMS = "com.portalhacks.frame.REFRESH_ALBUMS"
        const val ACTION_PAUSE_TOGGLE = "com.portalhacks.frame.PAUSE_TOGGLE"
        const val ACTION_SNOOZE_CURRENT = "com.portalhacks.frame.SNOOZE_CURRENT"
        const val ACTION_SET_BRIGHTNESS = "com.portalhacks.frame.SET_BRIGHTNESS"
        const val KEY_REMOTE_OVERVIEW_ENABLED = "remote_overview_enabled"
        const val DEFAULT_REMOTE_OVERVIEW_ENABLED = true

        /** Stable URL — always serves the latest release's version.json asset. */
        const val UPDATE_MANIFEST_URL =
            "https://github.com/Tech33/Portal-Frame/releases/latest/download/version.json"
        const val DEFAULT_CHIME = false
        const val DEFAULT_CHIME_START_MIN = 8 * 60
        const val DEFAULT_CHIME_END_MIN = 22 * 60
        const val DEFAULT_DELAY_MS = 6000L
        const val MIN_DELAY_MS = 2_000L
        const val MAX_DELAY_MS = 86_400_000L
        const val DEFAULT_FADE_MS = 1200L

        @JvmStatic
        fun clampDelayMs(rawMs: Long): Long = rawMs.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)

        @JvmStatic
        fun resolveDelayMs(prefs: android.content.SharedPreferences): Long =
            clampDelayMs(prefs.getLong(KEY_DELAY_MS, DEFAULT_DELAY_MS))

        const val DEFAULT_TRANSITION = "slide"
        const val DEFAULT_ALBUM_PLAYBACK = "shuffled_merge"

        const val DEFAULT_PAIRS = true
        const val DEFAULT_KEN_BURNS = true
        const val DEFAULT_KEN_BURNS_SCALE = 1.0f
        const val DEFAULT_ANNOUNCEMENT_CHANNEL = "portal_broadcast"
        const val DEFAULT_CLOCK = true
        const val DEFAULT_CLOCK_FLIP = false
        const val DEFAULT_WEATHER_FAHRENHEIT = false
        const val DEFAULT_CLOCK_24H = false
        const val DEFAULT_CLOCK_LOW_LIGHT = false
        const val DEFAULT_NIGHT_CLOCK = false
        const val DEFAULT_BATTERY = true
        const val DEFAULT_NIGHT_CLOCK_START_MIN = 22 * 60
        const val DEFAULT_NIGHT_CLOCK_END_MIN = 7 * 60
        const val DEFAULT_NIGHT = true
        const val DEFAULT_ON_THIS_DAY = true
        const val DEFAULT_CAPTIONS = true
        const val DEFAULT_FACE = true
        const val DEFAULT_AMBIENT = true
        const val DEFAULT_ENHANCE = false
        const val DEFAULT_ZOOM_FILL = false // default: whole photo over a blurred fill (no zoom)
        const val DEFAULT_BLUR_RADIUS = 3
        const val DEFAULT_RECENT_FIRST = true
        const val DEFAULT_CLOCK_DX = 0f
        const val DEFAULT_CLOCK_DY = 0f
        const val DEFAULT_CLOCK_SCALE = 1.15f
        const val DEFAULT_DATE_DX = 0f
        const val DEFAULT_DATE_DY = 0f
        const val DEFAULT_DATE_SCALE = 1f
        const val DEFAULT_CLOCK_ONLY_DX = 0f
        const val DEFAULT_CLOCK_ONLY_DY = 0f
        const val DEFAULT_CLOCK_ONLY_SCALE = 1f
        const val DEFAULT_UPDATE_AUTO_CHECK = true
        const val DEFAULT_FONT_SCALE = 1.30f
        const val DEFAULT_HA_BRIDGE_MODE = false

        const val DEFAULT_MQTT_ENABLED = false
        const val DEFAULT_MQTT_HOST = ""
        const val DEFAULT_MQTT_PORT = 1883
        const val DEFAULT_MQTT_USER = ""
        const val DEFAULT_MQTT_PASS = ""
        const val DEFAULT_MQTT_TOPIC_PREFIX = "portal"

        const val DEFAULT_CUSTOM_MESSAGE = ""
        const val DEFAULT_HA_EMBEDDED = false
        const val DEFAULT_HA_URL = ""
        const val DEFAULT_HA_IDLE_TIMEOUT_SEC = 60
        const val DEFAULT_HA_BUTTON = true
        const val DEFAULT_SPOTIFY_SHORTCUT = true
        const val DEFAULT_MA_SHORTCUT = true
        const val DEFAULT_SONOS_SHORTCUT = true
        const val SONOS_WEB_URL = "https://play.sonos.com/en-us/web-app"
        const val DEFAULT_MA_URL = ""
        const val DEFAULT_SENDSPIN_ENABLED = true
        const val DEFAULT_SENDSPIN_HOST = ""
        const val DEFAULT_SENDSPIN_MANUAL_HOST = ""
        const val DEFAULT_SENDSPIN_LAST_STATUS = ""

        const val DEFAULT_PRESENCE_ENABLED = false
        const val DEFAULT_PRESENCE_TIMEOUT_MIN = 10
        const val DEFAULT_AIRPLAY_ENABLED = true
        const val DEFAULT_AIRPLAY_NAME = ""
        const val DEFAULT_NOW_PLAYING_ENABLED = true
        const val DEFAULT_NOW_PLAYING_STYLE = "capsule"
        const val DEFAULT_NOW_PLAYING_OPACITY = 72
        const val DEFAULT_MEDIA_WIDGET_SCALE = 1.50f
        const val MIN_MEDIA_WIDGET_SCALE = 0.6f
        const val MAX_MEDIA_WIDGET_SCALE = 1.6f
        const val DEFAULT_MEDIA_WIDGET_IDLE_TIMEOUT = 15_000L // 15 seconds default
        const val DEFAULT_MEDIA_WIDGET_SHOW_VISUALIZER = true
        const val DEFAULT_MEDIA_STAGE_MODE = "HALF_SPLIT"
        const val DEFAULT_SYNC_PORTALS = false

        // ADB-settable boolean extras (extra name -> pref key) for quick testing
        private val BOOL_EXTRAS = arrayOf(
            arrayOf("shuffle", KEY_SHUFFLE), arrayOf("sync_slideshow_portals", KEY_SYNC_PORTALS), arrayOf("pairs", KEY_PAIRS), arrayOf("ken_burns", KEY_KEN_BURNS),
            arrayOf("clock", KEY_CLOCK), arrayOf("weather_fahrenheit", KEY_WEATHER_FAHRENHEIT),
            arrayOf("clock_low_light", KEY_CLOCK_LOW_LIGHT), arrayOf("night_clock", KEY_NIGHT_CLOCK),
            arrayOf("night", KEY_NIGHT), arrayOf("on_this_day", KEY_ON_THIS_DAY),
            arrayOf("captions", KEY_CAPTIONS), arrayOf("face_framing", KEY_FACE), arrayOf("ambient_color", KEY_AMBIENT),
            arrayOf("auto_enhance", KEY_ENHANCE), arrayOf("zoom_fill", KEY_ZOOM_FILL),
            arrayOf("battery", KEY_BATTERY),
            arrayOf("chime", KEY_CHIME),
            arrayOf("clock_24h", KEY_CLOCK_24H),
            arrayOf("recent_first", KEY_RECENT_FIRST),
            arrayOf("ha_bridge_mode", KEY_HA_BRIDGE_MODE),
            arrayOf("mqtt_enabled", KEY_MQTT_ENABLED),
            arrayOf("ha_embedded", KEY_HA_EMBEDDED),
            arrayOf("ha_button", KEY_HA_BUTTON),
            arrayOf("spotify_shortcut_button", KEY_SPOTIFY_SHORTCUT),
            arrayOf("ma_shortcut_button", KEY_MA_SHORTCUT),
            arrayOf("sonos_shortcut_button", KEY_SONOS_SHORTCUT),
            arrayOf("sendspin_enabled", KEY_SENDSPIN_ENABLED),
            arrayOf("presence_enabled", KEY_PRESENCE_ENABLED),
            arrayOf("airplay_enabled", KEY_AIRPLAY_ENABLED),
            arrayOf("now_playing_enabled", KEY_NOW_PLAYING_ENABLED),
            arrayOf("diag_logging_enabled", KEY_DIAG_LOGGING_ENABLED),
        )

        /** True for a recognised shared-album HTTPS link (Google Photos or iCloud). */
        fun isAlbumUrl(s: String?): Boolean = PhotoSources.matches(s)

        /**
         * Resolves the human-readable display name for this Portal.
         * Priority:
         * 1. Custom remote nickname set by user (e.g. "Mom's Kitchen Portal")
         * 2. Auto IP geolocation city + hardware ID (e.g. "Portal (London - 8F2A)")
         * 3. Hardware ID fallback (e.g. "Portal (8F2A)")
         */
        fun getDeviceDisplayName(ctx: Context): String {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val custom = prefs.getString(KEY_CUSTOM_NICKNAME, "")?.trim() ?: ""
            if (custom.isNotEmpty()) return custom

            val city = prefs.getString(KEY_DEVICE_CITY, "")?.trim() ?: ""
            val devId = android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "PORTAL"
            val shortId = if (devId.length >= 4) devId.takeLast(4).uppercase(java.util.Locale.US) else devId.uppercase(java.util.Locale.US)

            return if (city.isNotEmpty()) "Portal ($city - $shortId)" else "Portal ($shortId)"
        }

        fun getDeviceShortId(ctx: Context): String {
            val devId = android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "PORTAL"
            return if (devId.length >= 4) devId.takeLast(4).uppercase(java.util.Locale.US) else devId.uppercase(java.util.Locale.US)
        }

        fun getAirPlayDeviceName(ctx: Context): String {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val custom = prefs.getString(KEY_AIRPLAY_NAME, DEFAULT_AIRPLAY_NAME)?.trim().orEmpty()
            return custom.ifEmpty { getDeviceDisplayName(ctx) }
        }

        fun getSendspinManualHost(ctx: Context): String {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return prefs.getString(KEY_SENDSPIN_MANUAL_HOST, DEFAULT_SENDSPIN_MANUAL_HOST)
                ?.trim()
                .orEmpty()
                .ifEmpty {
                    prefs.getString(KEY_SENDSPIN_HOST, DEFAULT_SENDSPIN_HOST)?.trim().orEmpty()
                }
        }

        /**
         * Returns true while the 24-hour "Disable Night" hold is active (`suppressedUntilMs > nowMs`).
         * Automatically clears expired values (`1..nowMs`) back to `0L` so night clock mode
         * resumes cleanly after 24 hours.
         */
        @JvmStatic
        @JvmOverloads
        fun isNightClockSuppressed(
            ctx: Context,
            nowMs: Long = System.currentTimeMillis(),
        ): Boolean {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return isNightClockSuppressed(prefs, nowMs)
        }

        @JvmStatic
        @JvmOverloads
        fun isNightClockSuppressed(
            prefs: android.content.SharedPreferences,
            nowMs: Long = System.currentTimeMillis(),
        ): Boolean {
            val suppressedUntilMs = prefs.getLong(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L)
            if (suppressedUntilMs in 1L..nowMs) {
                prefs.edit().putLong(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L).apply()
                return false
            }
            return suppressedUntilMs > nowMs
        }

        @JvmStatic
        @JvmOverloads
        fun getNightClockSuppressedUntilMs(
            ctx: Context,
            nowMs: Long = System.currentTimeMillis(),
        ): Long {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return if (isNightClockSuppressed(prefs, nowMs)) {
                prefs.getLong(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L)
            } else {
                0L
            }
        }

        /**
         * Cycles the night clock suppression hold synchronously using `.commit()`.
         * - Inactive / expired (`<= 0ms` remaining): `1h`
         * - `> 0ms` and `<= 1h`: `4h`
         * - `<= 4h`: `8h`
         * - `<= 8h`: `16h`
         * - `<= 16h`: `24h`
         * - `> 16h`: `0L` (off / re-enabled)
         */
        @JvmStatic
        @JvmOverloads
        fun cycleNightClockSuppression(
            ctx: Context,
            nowMs: Long = System.currentTimeMillis(),
        ): Long {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return cycleNightClockSuppression(prefs, nowMs)
        }

        @JvmStatic
        @JvmOverloads
        fun cycleNightClockSuppression(
            prefs: android.content.SharedPreferences,
            nowMs: Long = System.currentTimeMillis(),
        ): Long {
            val hourMs = 60L * 60L * 1000L
            val suppressedUntilMs = prefs.getLong(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, 0L)
            val remainingMs = suppressedUntilMs - nowMs
            val nextDurationHours = when {
                remainingMs <= 0L -> 1L
                remainingMs <= 1L * hourMs -> 4L
                remainingMs <= 4L * hourMs -> 8L
                remainingMs <= 8L * hourMs -> 16L
                remainingMs <= 16L * hourMs -> 24L
                else -> 0L
            }
            val newUntilMs = if (nextDurationHours > 0L) {
                nowMs + nextDurationHours * hourMs
            } else {
                0L
            }
            prefs.edit().putLong(KEY_NIGHT_CLOCK_SUPPRESSED_UNTIL_MS, newUntilMs).commit()
            return newUntilMs
        }

        /**
         * Formats the remaining suppression duration as a short label (e.g. `"23h left"`, `"45m left"`).
         */
        @JvmStatic
        @JvmOverloads
        fun formatNightClockSuppressionRemaining(
            suppressedUntilMs: Long,
            nowMs: Long = System.currentTimeMillis(),
        ): String? {
            val remainingMs = suppressedUntilMs - nowMs
            if (remainingMs <= 0L) return null
            if (remainingMs < 60_000L) return "<1m left"
            val totalMinutes = (remainingMs + 59_999L) / 60_000L
            val hours = totalMinutes / 60L
            val mins = totalMinutes % 60L
            return when {
                hours >= 1L -> "${hours}h left"
                else -> "${mins}m left"
            }
        }
    }
}
