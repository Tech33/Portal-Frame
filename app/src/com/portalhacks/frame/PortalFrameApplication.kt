package com.portalhacks.frame

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.lang.ref.WeakReference
import kotlin.system.exitProcess

/**
 * Custom Application class for Portal-Frame.
 * Implements a 24/7 crash recovery watchdog ensuring that any unhandled exception
 * logs diagnostics and automatically revives the slideshow within 1.5s, preventing
 * the kiosk from getting stuck on the Meta Portal home screen during long runs (200+ days).
 */
class PortalFrameApplication : Application() {

    companion object {
        @Volatile
        var processStartElapsedMs: Long = 0L
            private set

        @Volatile
        private var resumedActivityRef: WeakReference<Activity>? = null

        @JvmStatic
        fun currentActivity(): Activity? {
            val act = resumedActivityRef?.get() ?: return null
            return if (act.isFinishing || act.isDestroyed) null else act
        }
    }

    override fun onCreate() {
        super.onCreate()
        processStartElapsedMs = SystemClock.elapsedRealtime()
        DiagLogger.init(this)
        AlbumCache.setContext(this)
        ScreensaverGuardService.startIfEnabled(this)
        ScreensaverGuardService.scheduleWatchdog(this)
        setupCrashWatchdog()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {
                resumedActivityRef = WeakReference(activity)
            }
            override fun onActivityPaused(activity: Activity) {
                if (resumedActivityRef?.get() === activity) {
                    resumedActivityRef = null
                }
            }
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                if (resumedActivityRef?.get() === activity) {
                    resumedActivityRef = null
                }
            }
        })
    }

    private fun setupCrashWatchdog() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                Log.e("PortalFrameWatchdog", "Uncaught exception on ${thread.name} — auto-recovering", throwable)
                try {
                    val logFile = File(filesDir, "last_crash.txt")
                    val text = "Time: ${System.currentTimeMillis()}\nThread: ${thread.name}\n${Log.getStackTraceString(throwable)}"
                    logFile.writeText(text.take(16 * 1024))
                } catch (_: Exception) {}

                val restartIntent = Intent(this, SlideshowComposeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                val pendingIntent = android.app.PendingIntent.getActivity(
                    this,
                    999,
                    restartIntent,
                    android.app.PendingIntent.FLAG_ONE_SHOT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                val alarmMgr = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
                alarmMgr?.set(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 1500L,
                    pendingIntent
                )
            } catch (e: Exception) {
                Log.e("PortalFrameWatchdog", "Failed to schedule relaunch", e)
            } finally {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }
}
