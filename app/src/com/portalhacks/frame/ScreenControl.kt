package com.portalhacks.frame

import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.util.Log

/**
 * Coordinates physical screen power state, hardware sleep/wake actions, and auto-enabling
 * of [PortalAccessibilityService] using granted WRITE_SECURE_SETTINGS.
 */
object ScreenControl {
    private const val TAG = "ScreenControl"

    const val MIN_SYSTEM_BRIGHTNESS = 10
    const val MIN_VISIBLE_BRIGHTNESS = 0.08f
    const val MIN_NIGHT_CLOCK_BRIGHTNESS = 0.02f
    const val DEFAULT_NIGHT_CLOCK_BRIGHTNESS = 0.03f
    const val DEFAULT_NIGHT_CLOCK_BRIGHTNESS_PCT = 3
    const val SAFE_DEFAULT_BRIGHTNESS = 0.5f

    @Volatile
    var isAsleep: Boolean = false

    @Volatile
    var isExplicitSleep: Boolean = false

    @Volatile
    var lastSleepAtMs: Long = 0L

    fun markAsleep(
        elapsedNowMs: Long = android.os.SystemClock.elapsedRealtime(),
        explicit: Boolean = false,
    ) {
        isAsleep = true
        if (explicit) {
            isExplicitSleep = true
        }
        lastSleepAtMs = elapsedNowMs
    }

    fun markAwake() {
        isAsleep = false
        isExplicitSleep = false
        lastSleepAtMs = 0L
    }

    /**
     * Resolves a guaranteed-visible window brightness override in (0f, 1f].
     * On Meta Portal Go, BRIGHTNESS_OVERRIDE_NONE can fall back to an internal 0 brightness
     * after Dozing, leaving the screen pitch black.
     */
    @JvmStatic
    fun resolveWakeBrightness(
        configuredPct: Int? = null,
        systemBrightness: Int = -1,
    ): Float {
        if (configuredPct != null && configuredPct in 1..100) {
            return (configuredPct / 100f).coerceIn(MIN_VISIBLE_BRIGHTNESS, 1f)
        }
        return if (systemBrightness in MIN_SYSTEM_BRIGHTNESS..255) {
            (systemBrightness / 255f).coerceIn(MIN_VISIBLE_BRIGHTNESS, 1f)
        } else {
            SAFE_DEFAULT_BRIGHTNESS
        }
    }

    /**
     * Resolves the window [android.view.WindowManager.LayoutParams.screenBrightness] value.
     * Unless an explicit user override in 1..100 is configured, returns
     * [android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE] (`-1f`) so Android
     * inherits the system brightness from the Meta Portal Launcher.
     */
    @JvmStatic
    fun resolveWindowBrightness(configuredPct: Int?): Float {
        return if (configuredPct != null && configuredPct in 1..100) {
            (configuredPct / 100f).coerceIn(0.01f, 1f)
        } else {
            android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    /**
     * Resolves a safe low window brightness override for Night Clock mode.
     * Always clamped to at least [MIN_NIGHT_CLOCK_BRIGHTNESS] (`0.02f`) so it stays
     * safely above the `0f..0.01f` resume-blackout floor on Meta Portal Go.
     */
    @JvmStatic
    fun resolveNightClockBrightness(configuredPct: Int? = DEFAULT_NIGHT_CLOCK_BRIGHTNESS_PCT): Float {
        return if (configuredPct != null && configuredPct in 1..100) {
            (configuredPct / 100f).coerceIn(MIN_NIGHT_CLOCK_BRIGHTNESS, 1f)
        } else {
            DEFAULT_NIGHT_CLOCK_BRIGHTNESS
        }
    }

    /**
     * Resolves the scoped window brightness for the current screen mode.
     * Night Clock applies [resolveNightClockBrightness]; all other modes restore
     * [resolveWindowBrightness] (`BRIGHTNESS_OVERRIDE_NONE` when unset).
     */
    @JvmStatic
    fun resolveScopedBrightness(
        isNightClockMode: Boolean,
        normalConfiguredPct: Int?,
        nightConfiguredPct: Int? = DEFAULT_NIGHT_CLOCK_BRIGHTNESS_PCT,
    ): Float {
        return if (isNightClockMode) {
            resolveNightClockBrightness(nightConfiguredPct)
        } else {
            resolveWindowBrightness(normalConfiguredPct)
        }
    }

    /**
     * Reads [Settings.System.SCREEN_BRIGHTNESS] safely and returns a non-zero window brightness.
     */
    @JvmStatic
    fun readSafeWakeBrightness(context: Context, configuredPct: Int? = null): Float {
        val sysBrightness = try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        } catch (_: Exception) {
            -1
        }
        return resolveWakeBrightness(configuredPct = configuredPct, systemBrightness = sysBrightness)
    }

    /**
     * Adjusts window brightness during [SlideshowComposeActivity.onResume].
     * Preserves [android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE] (`-1f`) so
     * Android keeps inheriting the system brightness; only replaces explicit low values in
     * `0f..0.01f` with [readSafeWakeBrightness].
     */
    @JvmStatic
    fun resolveResumeBrightness(
        currentBrightness: Float,
        context: Context,
        configuredPct: Int? = null,
    ): Float {
        return if (currentBrightness in 0f..0.01f) {
            readSafeWakeBrightness(context, configuredPct = configuredPct)
        } else {
            currentBrightness
        }
    }

    /**
     * Wakes the display hardware using a PowerManager WakeLock.
     */
    fun wake(context: Context) {
        markAwake()
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val wl = pm?.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "com.portalhacks.frame:wake"
            )
            wl?.acquire(1500L)
            Log.i(TAG, "wake: WakeLock acquired, screen turned ON")
        } catch (e: Exception) {
            Log.w(TAG, "wake: failed to acquire WakeLock", e)
        }

        try {
            val intent = android.content.Intent(context, SlideshowComposeActivity::class.java).apply {
                addFlags(
                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
                putExtra("action", "wake")
            }
            context.startActivity(intent)
            Log.i(TAG, "wake: brought SlideshowComposeActivity to foreground")
        } catch (e: Exception) {
            Log.w(TAG, "wake: failed to launch SlideshowComposeActivity", e)
        }
    }

    /**
     * Puts the physical screen to sleep by triggering GLOBAL_ACTION_LOCK_SCREEN
     * via [PortalAccessibilityService].
     */
    fun sleep(context: Context): Boolean {
        markAsleep(explicit = true)
        val svc = PortalAccessibilityService.instance
        return if (svc != null) {
            val res = svc.lockScreen()
            Log.i(TAG, "sleep: lockScreen executed -> $res")
            res
        } else {
            Log.w(TAG, "sleep: PortalAccessibilityService not active; attempting self-enable")
            enableAccessibility(context)
            false
        }
    }

    /**
     * Checks whether the device display is currently interactive (screen powered on).
     */
    fun isInteractive(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isInteractive == true
    }

    /**
     * Checks whether the existing "Scheduled full-screen night clock" window is active.
     */
    @JvmStatic
    @JvmOverloads
    fun isNightClockActive(
        context: Context,
        nowMinute: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val prefs = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        if (ConfigReceiver.isNightClockSuppressed(prefs, nowMs)) {
            return false
        }
        if (!prefs.getBoolean(ConfigReceiver.KEY_NIGHT_CLOCK, ConfigReceiver.DEFAULT_NIGHT_CLOCK)) {
            return false
        }
        val start = prefs.getInt(
            ConfigReceiver.KEY_NIGHT_CLOCK_START_MIN,
            ConfigReceiver.DEFAULT_NIGHT_CLOCK_START_MIN,
        )
        val end = prefs.getInt(
            ConfigReceiver.KEY_NIGHT_CLOCK_END_MIN,
            ConfigReceiver.DEFAULT_NIGHT_CLOCK_END_MIN,
        )
        val minute = nowMinute ?: run {
            val now = java.util.Calendar.getInstance()
            now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE)
        }
        return if (start <= end) {
            minute in start until end
        } else {
            minute >= start || minute < end
        }
    }

    /**
     * Checks if PortalAccessibilityService is listed in secure settings.
     */
    fun isAccessibilityEnabled(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val target = "${context.packageName}/${PortalAccessibilityService::class.java.name}"
        val targetShort = "${context.packageName}/.PortalAccessibilityService"
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(flat)
        for (component in splitter) {
            if (component.equals(target, ignoreCase = true) || component.equals(targetShort, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    /**
     * Self-enables [PortalAccessibilityService] using WRITE_SECURE_SETTINGS.
     * Portal-Frame is already granted this permission via ADB during setup.
     */
    fun enableAccessibility(context: Context): Boolean {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.d(TAG, "enableAccessibility: WRITE_SECURE_SETTINGS not granted")
            return false
        }
        return try {
            val target = "${context.packageName}/${PortalAccessibilityService::class.java.name}"
            val current = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            if (!current.contains(target) && !current.contains("${context.packageName}/.PortalAccessibilityService")) {
                val updated = if (current.isEmpty()) target else "$current:$target"
                Settings.Secure.putString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    updated
                )
                Log.i(TAG, "enableAccessibility: added service to ENABLED_ACCESSIBILITY_SERVICES")
            }
            Settings.Secure.putInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                1
            )
            Log.i(TAG, "enableAccessibility: ACCESSIBILITY_ENABLED set to 1")
            true
        } catch (e: Exception) {
            Log.w(TAG, "enableAccessibility: failed to write secure settings", e)
            false
        }
    }

    /**
     * Checks if [PortalMediaNotificationListener] is authorized in enabled_notification_listeners.
     */
    fun isNotificationListenerEnabled(context: Context): Boolean {
        val target = android.content.ComponentName(context, PortalMediaNotificationListener::class.java).flattenToString()
        val current = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: ""
        return current.contains(target) || current.contains("${context.packageName}/.PortalMediaNotificationListener")
    }

    /**
     * Self-enables [PortalMediaNotificationListener] using WRITE_SECURE_SETTINGS without requiring ADB command.
     */
    fun enableNotificationListener(context: Context): Boolean {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.d(TAG, "enableNotificationListener: WRITE_SECURE_SETTINGS not granted")
            return false
        }
        return try {
            val target = android.content.ComponentName(context, PortalMediaNotificationListener::class.java).flattenToString()
            val current = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: ""
            if (!current.contains(target) && !current.contains("${context.packageName}/.PortalMediaNotificationListener")) {
                val updated = if (current.isEmpty()) target else "$current:$target"
                Settings.Secure.putString(
                    context.contentResolver,
                    "enabled_notification_listeners",
                    updated
                )
                Log.i(TAG, "enableNotificationListener: added service to enabled_notification_listeners")
            }
            val enabledNow = isNotificationListenerEnabled(context)
            if (!enabledNow) {
                PortalAccessibilityService.armNotificationAccessEnabler(context)
            } else {
                kickstartNotificationListener(context)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "enableNotificationListener: failed to write secure settings; falling back to accessibility auto-enabler", e)
            PortalAccessibilityService.armNotificationAccessEnabler(context)
            false
        }
    }

    /**
     * Rebinds and toggles [PortalMediaNotificationListener] so Android system binds to it
     * immediately without needing a full device reboot.
     */
    fun kickstartNotificationListener(context: Context) {
        try {
            val comp = android.content.ComponentName(context, PortalMediaNotificationListener::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                try {
                    android.service.notification.NotificationListenerService.requestRebind(comp)
                } catch (e: Exception) {
                    Log.w(TAG, "requestRebind failed, falling back to component toggle", e)
                }
            }
            val pm = context.packageManager
            pm.setComponentEnabledSetting(
                comp,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
            pm.setComponentEnabledSetting(
                comp,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                try {
                    android.service.notification.NotificationListenerService.requestRebind(comp)
                } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed kickstarting notification listener", e)
        }
    }
}
