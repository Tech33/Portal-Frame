package com.portalhacks.frame

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * Helpers for owning the system screensaver ("dream") slot.
 *
 * On Portal / Portal+ the Aloha launcher rewrites `screensaver_components` back to its
 * own HomeDreamService whenever HomeActivity is (re)created — e.g. on a screen rotation —
 * silently undoing the user's choice of Frame. There is no dream-priority API, so the
 * only way to make the choice stick is to write it back ourselves whenever it changes.
 *
 * Writing secure settings needs WRITE_SECURE_SETTINGS, a privileged permission that
 * cannot be granted from the UI. Grant it once over ADB:
 *
 *   adb shell pm grant com.portalhacks.frame android.permission.WRITE_SECURE_SETTINGS
 *
 * With that grant in place, [ScreensaverGuardService] re-asserts Frame as the dream
 * whenever the setting is changed away from us. Without it, [claim] is a no-op and the
 * UI falls back to the system Screen-saver picker (which the launcher can still reset).
 */
object Screensaver {
    const val COMPONENT = "com.portalhacks.frame/.FrameDreamService"
    private const val ENABLED = "screensaver_enabled"
    private const val COMPONENTS = "screensaver_components"
    private const val TAG = "PortalFrame"

    /** True if Frame is the enabled system screensaver. */
    fun isOurs(ctx: Context): Boolean = try {
        val enabled = Settings.Secure.getInt(ctx.contentResolver, ENABLED, 0) == 1
        val comp = Settings.Secure.getString(ctx.contentResolver, COMPONENTS)
        val onDock = Settings.Secure.getInt(ctx.contentResolver, "screensaver_activate_on_dock", 0) == 1
        val onSleep = Settings.Secure.getInt(ctx.contentResolver, "screensaver_activate_on_sleep", 0) == 0
        enabled && comp != null && comp.contains(ctx.packageName) && onDock && onSleep
    } catch (_: Exception) {
        false
    }

    /** True if we hold WRITE_SECURE_SETTINGS (granted once over ADB). */
    fun canWrite(ctx: Context): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Make Frame the screensaver. Returns true if applied. No-op returning false
     * without WRITE_SECURE_SETTINGS — callers fall back to the system picker.
     */
    fun claim(ctx: Context): Boolean {
        if (!canWrite(ctx)) return false
        val prefs = ctx.getSharedPreferences("portalframe", Context.MODE_PRIVATE)
        if (prefs.getBoolean(ConfigReceiver.KEY_HA_BRIDGE_MODE, ConfigReceiver.DEFAULT_HA_BRIDGE_MODE)) {
            // In Home Assistant / Bridge Mode, portal-ha-bridge manages the screensaver slot.
            return false
        }
        return try {
            Settings.Secure.putString(ctx.contentResolver, COMPONENTS, COMPONENT)
            Settings.Secure.putInt(ctx.contentResolver, ENABLED, 1)
            Settings.Secure.putInt(ctx.contentResolver, "screensaver_activate_on_dock", 1)
            // Crucial: 0 ensures the device can actually sleep when power off / sleep is requested
            Settings.Secure.putInt(ctx.contentResolver, "screensaver_activate_on_sleep", 0)
            true
        } catch (e: Exception) {
            Log.w(TAG, "screensaver claim failed", e)
            false
        }
    }
}

/**
 * Foreground service that keeps Frame as the screensaver. It registers a
 * [ContentObserver] on `screensaver_components`; whenever the launcher (or anything)
 * points the dream slot elsewhere, it writes Frame back. START_STICKY plus a
 * BOOT_COMPLETED start ([BootReceiver]) keep it running across kills and reboots.
 *
 * Only meaningful with WRITE_SECURE_SETTINGS granted (see [Screensaver]); started
 * only when the user has opted in via [ConfigReceiver.KEY_GUARD].
 */
class ScreensaverGuardService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var observer: ContentObserver? = null
    private var screenStateReceiver: android.content.BroadcastReceiver? = null

    private val checkRunnable = object : Runnable {
        override fun run() {
            val ctx = this@ScreensaverGuardService
            if (ScreenControl.isInteractive(ctx) && ScreenControl.isAsleep) {
                val elapsed = if (ScreenControl.lastSleepAtMs > 0L) {
                    android.os.SystemClock.elapsedRealtime() - ScreenControl.lastSleepAtMs
                } else {
                    Long.MAX_VALUE
                }
                if (elapsed > FrameDreamService.DREAM_SLEEP_GRACE_MS) {
                    ScreenControl.markAwake()
                }
            }
            val prefs = ctx.getSharedPreferences("portalframe", Context.MODE_PRIVATE)
            val haMode = prefs.getBoolean(ConfigReceiver.KEY_HA_BRIDGE_MODE, ConfigReceiver.DEFAULT_HA_BRIDGE_MODE)
            if (!haMode && !Screensaver.isOurs(ctx)) {
                if (Screensaver.claim(ctx)) {
                    Log.i(TAG, "guard periodic: reclaimed screensaver settings")
                }
            }
            SendspinManager.ensureConnected(ctx)
            AirPlayManager.ensureRunning(ctx)
            handler.postDelayed(this, 60000)
        }
    }

    private val idleReclaimRunnable = object : Runnable {
        override fun run() {
            tickIdleReclaimWatchdog(this@ScreensaverGuardService)
            handler.postDelayed(this, IDLE_RECLAIM_POLL_MS)
        }
    }

    private val cloudPollRunnable = object : Runnable {
        override fun run() {
            CloudRelayPoller.poll(this@ScreensaverGuardService)
            AutoUpdateWorker.postHeartbeat(this@ScreensaverGuardService)
            handler.postDelayed(this, 12000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buildNotification())

        // Always ensure local AlbumServer is listening for Kiosk / Home Assistant / QR requests
        AlbumServer.startServer(this)
        SendspinManager.startIfEnabled(this)
        AirPlayManager.startIfEnabled(this)

        // Keep 24/7 Cloud Relay Poller active so albums & messages are never lost when app is closed
        handler.post(cloudPollRunnable)

        val prefs = getSharedPreferences("portalframe", Context.MODE_PRIVATE)
        val haMode = prefs.getBoolean(ConfigReceiver.KEY_HA_BRIDGE_MODE, ConfigReceiver.DEFAULT_HA_BRIDGE_MODE)

        val obs = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                val ctx = this@ScreensaverGuardService
                val isHa = getSharedPreferences("portalframe", Context.MODE_PRIVATE)
                    .getBoolean(ConfigReceiver.KEY_HA_BRIDGE_MODE, ConfigReceiver.DEFAULT_HA_BRIDGE_MODE)
                if (!isHa && !Screensaver.isOurs(ctx) && Screensaver.claim(ctx)) {
                    Log.i(TAG, "guard: reclaimed the screensaver slot")
                }
            }
        }
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("screensaver_components"), false, obs
        )
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("screensaver_enabled"), false, obs
        )
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("screensaver_activate_on_dock"), false, obs
        )
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("screensaver_activate_on_sleep"), false, obs
        )
        observer = obs

        // Claim immediately if not in HA Bridge mode
        if (!haMode) {
            Screensaver.claim(this)
        }

        // Keep ScreenControl.isAsleep accurate even while SlideshowComposeActivity is closed,
        // so FrameDreamService never refuses launcher/button starts after waking on Home.
        if (ScreenControl.isInteractive(this)) {
            ScreenControl.markAwake()
        }
        val screenReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        ScreenControl.markAwake()
                        handler.removeCallbacks(idleReclaimRunnable)
                        handler.postDelayed(idleReclaimRunnable, IDLE_RECLAIM_POLL_MS)
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        ScreenControl.markAsleep()
                        handler.removeCallbacks(idleReclaimRunnable)
                    }
                }
            }
        }
        try {
            registerReceiver(screenReceiver, android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_OFF)
            })
            screenStateReceiver = screenReceiver
        } catch (_: Exception) {}

        // Auto-enable accessibility & media notification services if WRITE_SECURE_SETTINGS is present
        ScreenControl.enableAccessibility(this)
        ScreenControl.enableNotificationListener(this)

        // Start periodic check loop & idle auto-reclaim watchdog
        handler.post(checkRunnable)
        handler.postDelayed(idleReclaimRunnable, IDLE_RECLAIM_POLL_MS)

        // Schedule periodic alarm tick & WorkManager watchdog
        scheduleAlarm(this)
        scheduleWatchdog(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AlbumServer.startServer(this)
        SendspinManager.ensureConnected(this)
        AirPlayManager.ensureRunning(this)
        ScreenControl.enableAccessibility(this)
        ScreenControl.enableNotificationListener(this)
        val prefs = getSharedPreferences("portalframe", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(ConfigReceiver.KEY_HA_BRIDGE_MODE, ConfigReceiver.DEFAULT_HA_BRIDGE_MODE)) {
            Screensaver.claim(this)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        observer?.let { contentResolver.unregisterContentObserver(it) }
        screenStateReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
            screenStateReceiver = null
        }
        handler.removeCallbacks(checkRunnable)
        handler.removeCallbacks(idleReclaimRunnable)
        handler.removeCallbacks(cloudPollRunnable)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(CHANNEL) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL, "Screensaver", NotificationManager.IMPORTANCE_MIN,
                    ).apply { description = "Keeps Frame set as the Portal screensaver." },
                )
            }
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Frame screensaver active")
            .setContentText("Keeping Frame as your Portal screensaver.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "PortalFrame"
        private const val CHANNEL = "screensaver_guard"
        private const val NOTIF_ID = 42
        const val IDLE_RECLAIM_POLL_MS = 5_000L

        /**
         * Single watchdog tick that drives [IdleReclaimCoordinator.shouldAutoReclaim].
         * Skips reclaim during explicit sleep (e.g. HA/MQTT sleep command), active calls,
         * active yield windows, or when [SlideshowComposeActivity] is already resumed.
         */
        @JvmStatic
        @JvmOverloads
        fun tickIdleReclaimWatchdog(
            ctx: Context,
            nowMs: Long = System.currentTimeMillis(),
            audioModeOverride: Int? = null,
            foregroundPackageOverride: String? = null,
            isInteractiveOverride: Boolean? = null,
            isMusicActiveOverride: Boolean? = null,
            isAirPlayActiveOverride: Boolean? = null,
            isSendspinActiveOverride: Boolean? = null,
            lastUserInteractionMsOverride: Long? = null,
        ): Boolean {
            val isInteractive = isInteractiveOverride ?: ScreenControl.isInteractive(ctx)
            if (!isInteractive) {
                return false
            }
            if (ScreenControl.isAsleep) {
                return false
            }
            val audioMode = audioModeOverride ?: try {
                (ctx.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.mode
                    ?: android.media.AudioManager.MODE_NORMAL
            } catch (_: Exception) {
                android.media.AudioManager.MODE_NORMAL
            }
            val foregroundPackage = foregroundPackageOverride ?: try {
                PortalAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
            } catch (_: Exception) {
                null
            }
            if (IdleReclaimCoordinator.isSlideshowResumed &&
                IdleReclaimCoordinator.isCallActive(audioMode, foregroundPackage)
            ) {
                Log.i(
                    TAG,
                    "IdleReclaim watchdog detected active call while slideshow resumed (fg=${foregroundPackage ?: "unknown"}, audioMode=$audioMode); yielding"
                )
                IdleReclaimCoordinator.onCallStateObserved(audioMode, foregroundPackage, nowMs)
                IdleReclaimCoordinator.requestCallYield()
                return false
            }
            IdleReclaimCoordinator.onCallStateObserved(audioMode, foregroundPackage, nowMs)
            val nightClockActive = ScreenControl.isNightClockActive(ctx)
            if (nightClockActive) {
                return false
            }
            val idleThresholdMs = IdleReclaimCoordinator.readPostCallIdleDelayMs(ctx)
            if (idleThresholdMs == IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS) {
                IdleReclaimCoordinator.cancelPendingIdleReset()
                return false
            }
            val isMusicActive = isMusicActiveOverride ?: try {
                (ctx.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.isMusicActive == true
            } catch (_: Exception) {
                false
            }
            val isAirPlayActive = isAirPlayActiveOverride ?: (AirPlayManager.isPlaying || AirPlayManager.isConnected)
            val isSendspinActive = isSendspinActiveOverride ?: SendspinManager.isActivelyPlaying
            val isExternalAudioPlaying = IdleReclaimCoordinator.isExternalMediaPlaying(
                isMusicActive = isMusicActive,
                isAirPlayActive = isAirPlayActive,
                isSendspinActive = isSendspinActive,
            )
            val foregroundAppIdleTimeoutMs = IdleReclaimCoordinator.readForegroundAppIdleTimeoutMs(ctx)
            val lastUserInteractionMs = lastUserInteractionMsOverride ?: IdleReclaimCoordinator.lastUserInteractionMs
            val idleMs = IdleReclaimCoordinator.launcherIdleMs(nowMs)
            if (!IdleReclaimCoordinator.shouldAutoReclaim(
                    nowMs = nowMs,
                    launcherIdleMs = idleMs,
                    audioMode = audioMode,
                    foregroundPackage = foregroundPackage,
                    idleThresholdMs = idleThresholdMs,
                    isInteractive = isInteractive,
                    isScreenAsleep = ScreenControl.isAsleep,
                    isNightClockActive = nightClockActive,
                    foregroundAppIdleTimeoutMs = foregroundAppIdleTimeoutMs,
                    isExternalAudioPlaying = isExternalAudioPlaying,
                    lastUserInteractionMs = lastUserInteractionMs,
                )
            ) {
                return false
            }
            Log.i(
                TAG,
                "IdleReclaim watchdog firing (idle=${idleMs}ms, fg=${foregroundPackage ?: "unknown"}, audioMode=$audioMode)"
            )
            return IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs)
        }

        /** Start the guard immediately (caller has just opted in / claimed). */
        fun start(ctx: Context) {
            val intent = Intent(ctx, ScreensaverGuardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        /** Start the guard only if the user opted in. */
        fun startIfEnabled(ctx: Context) {
            val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)

            if (!prefs.getBoolean(ConfigReceiver.KEY_GUARD, true)) return
            start(ctx)
        }

        /** Stop the guard (the launcher may then reclaim the dream slot). */
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ScreensaverGuardService::class.java))
            cancelAlarm(ctx)
        }

        /**
         * Explicit remote/API reclaim: clears any stuck yield/hold window,
         * re-asserts FrameDreamService if not in HA Bridge mode, and launches
         * SlideshowComposeActivity while still respecting isCallActive(...).
         */
        @JvmStatic
        fun reclaimNow(ctx: Context): Boolean {
            IdleReclaimCoordinator.clearYieldWindow()
            val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(ConfigReceiver.KEY_HA_BRIDGE_MODE, ConfigReceiver.DEFAULT_HA_BRIDGE_MODE)) {
                Screensaver.claim(ctx)
            }
            return IdleReclaimCoordinator.reclaimSlideshow(ctx, force = true)
        }

        fun scheduleAlarm(ctx: Context) {
            try {
                val alarmMgr = ctx.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
                val alarmIntent = Intent(ctx, BootReceiver::class.java).apply {
                    action = "com.portalhacks.frame.ACTION_GUARD_TICK"
                }
                val pendingIntent = android.app.PendingIntent.getBroadcast(
                    ctx, 0, alarmIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                alarmMgr.setInexactRepeating(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    android.os.SystemClock.elapsedRealtime() + 15 * 60 * 1000,
                    15 * 60 * 1000,
                    pendingIntent
                )
            } catch (e: Exception) {
                Log.w(TAG, "failed to schedule alarm", e)
            }
        }

        @JvmStatic
        fun scheduleWatchdog(ctx: Context) {
            try {
                val request = androidx.work.PeriodicWorkRequestBuilder<GuardWatchdogWorker>(
                    15, java.util.concurrent.TimeUnit.MINUTES
                ).build()
                androidx.work.WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                    "screensaver_guard_watchdog",
                    androidx.work.ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            } catch (e: Exception) {
                Log.w(TAG, "failed to schedule WorkManager watchdog", e)
            }
        }

        fun cancelAlarm(ctx: Context) {
            try {
                val alarmMgr = ctx.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
                val alarmIntent = Intent(ctx, BootReceiver::class.java).apply {
                    action = "com.portalhacks.frame.ACTION_GUARD_TICK"
                }
                val pendingIntent = android.app.PendingIntent.getBroadcast(
                    ctx, 0, alarmIntent,
                    android.app.PendingIntent.FLAG_NO_CREATE or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                if (pendingIntent != null) {
                    alarmMgr.cancel(pendingIntent)
                    pendingIntent.cancel()
                }
            } catch (e: Exception) {
                Log.w(TAG, "failed to cancel alarm", e)
            }
        }
    }
}

class GuardWatchdogWorker(
    appContext: Context,
    workerParams: androidx.work.WorkerParameters
) : androidx.work.Worker(appContext, workerParams) {

    @Suppress("DEPRECATION")
    private fun isGuardServiceRunning(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            am?.getRunningServices(Int.MAX_VALUE)?.any {
                it.service.className == ScreensaverGuardService::class.java.name
            } == true
        } catch (_: Exception) {
            false
        }
    }

    override fun doWork(): Result {
        if (!isGuardServiceRunning(applicationContext)) {
            ScreensaverGuardService.startIfEnabled(applicationContext)
        }
        return Result.success()
    }
}
