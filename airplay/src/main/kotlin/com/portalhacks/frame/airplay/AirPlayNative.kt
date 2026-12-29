package com.portalhacks.frame.airplay

import android.util.Log

/**
 * Thin JNI wrapper around `libairplay_jni.so`.
 *
 * Gracefully degrades to a no-op if the native library is unavailable (e.g. JVM unit tests
 * or builds compiled without the NDK/CMake toolchain).
 */
object AirPlayNative {
    private const val TAG = "AirPlayNative"

    @Volatile
    var isLibraryLoaded: Boolean = false
        private set

    init {
        isLibraryLoaded = try {
            System.loadLibrary("airplay_jni")
            true
        } catch (t: UnsatisfiedLinkError) {
            Log.w(TAG, "libairplay_jni.so not loaded: ${t.message}")
            false
        } catch (t: Throwable) {
            Log.w(TAG, "Failed loading libairplay_jni.so: ${t.message}")
            false
        }
    }

    external fun nativeInit(deviceName: String, listener: Any): Long
    external fun nativeStart(handle: Long): Boolean
    external fun nativeStop(handle: Long)
    external fun nativeSetVolume(handle: Long, volume01: Float)
    external fun nativeSendCommand(handle: Long, command: String)
    external fun nativeRelease(handle: Long)
}
