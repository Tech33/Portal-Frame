package com.portalhacks.frame.airplay

/**
 * Abstract control surface implemented by [AirPlayService] (via its local binder)
 * and test fakes so `:app` unit tests can run on the JVM without JNI or Android IPC.
 */
interface AirPlayController {
    val isRunning: Boolean
    val deviceName: String
    val isConnected: Boolean
    val senderName: String?

    fun startAdvertising(deviceName: String): Boolean
    fun stopAdvertising()
    fun registerListener(listener: AirPlayListener)
    fun unregisterListener(listener: AirPlayListener)
    fun sendCommand(command: String)
    fun setVolume(volume01: Float)
}
