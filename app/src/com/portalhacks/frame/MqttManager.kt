package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/**
 * Pure Kotlin MQTT 3.1.1 Client with zero external dependencies.
 *
 * Automatically discovers Portal controls and sensors (Screen, Brightness, Volume, Battery,
 * Custom Messages, Photos/Showcases, OTA Version, Sendspin (Music Assistant), Now Playing, and Dashboard)
 * into Home Assistant with per-Portal topic isolation and MQTT Last Will availability.
 */
class MqttManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PortalFrame-MqttWorker").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val isRunning = AtomicBoolean(false)
    private var clientThread: Thread? = null
    private val writeLock = Any()
    private var socket: Socket? = null
    private var outStream: DataOutputStream? = null
    private var inStream: DataInputStream? = null
    private var packetId = 1
    private var sensorBridge: SensorBridge? = null
    private var soundMonitor: SoundMonitor? = null
    @Volatile private var lastArtIdentityHash: Int = 0
    @Volatile private var lastArtStateWasEmpty: Boolean = true

    private val sendspinStateListener = object : SendspinManager.StateListener {
        override fun onSendspinStateChanged(
            connected: Boolean,
            state: com.sendspin.protocol.ClientState,
            serverName: String,
        ) {
            if (!isRunning.get() || socket == null) return
            publishSendspinState(getPrefix(), connected, state.name, serverName)
        }
    }

    private val deviceId by lazy {
        val androidId = Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        if (!androidId.isNullOrEmpty()) "portal_$androidId" else "portal_frame"
    }

    private fun resolveDeviceName(): String =
        ConfigReceiver.getDeviceDisplayName(appContext)

    private val mediaListener = object : MediaMonitor.Listener {
        override fun onMediaStateChanged(state: MediaMonitor.State) {
            if (!isRunning.get() || socket == null) return
            publishMediaState(getPrefix(), state)
        }
    }

    companion object {
        private const val TAG = "PortalFrame-MQTT"

        @JvmStatic
        fun buildDisplayModeDiscoveryPayload(prefix: String, deviceId: String): JSONObject {
            return JSONObject()
                .put("name", "Display Mode")
                .put("unique_id", "${deviceId}_display_mode")
                .put("state_topic", "$prefix/display_mode/state")
                .put("command_topic", "$prefix/display_mode/set")
                .put("options", JSONArray(listOf("photos", "wallpaper", "clock_only", "sleep")))
                .put("icon", "mdi:monitor-dashboard")
        }

        @Volatile
        private var instance: MqttManager? = null

        fun getInstance(context: Context): MqttManager {
            return instance ?: synchronized(this) {
                instance ?: MqttManager(context).also { instance = it }
            }
        }

        fun startIfEnabled(context: Context) {
            val p = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            if (p.getBoolean(ConfigReceiver.KEY_MQTT_ENABLED, ConfigReceiver.DEFAULT_MQTT_ENABLED)) {
                getInstance(context).start()
            } else {
                getInstance(context).stop()
            }
        }

        /**
         * Resolves a collision-free MQTT topic prefix per Portal.
         * Leaves any explicit user-defined prefix intact, while scoping the generic
         * "portal" / empty default to `portal_<shortId>` so multi-Portal fleets don't collide.
         */
        internal fun resolveTopicPrefix(customPrefix: String?, shortId: String): String {
            val trimmed = customPrefix?.trim()?.trim('/') ?: ""
            if (trimmed.isNotEmpty() && !trimmed.equals(ConfigReceiver.DEFAULT_MQTT_TOPIC_PREFIX, ignoreCase = true)) {
                return trimmed
            }
            val cleanId = shortId.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9_-]"), "")
            return if (cleanId.isNotEmpty()) "portal_$cleanId" else "portal"
        }

        fun getEffectiveTopicPrefix(context: Context): String {
            val p = context.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            val raw = p.getString(ConfigReceiver.KEY_MQTT_TOPIC_PREFIX, "")
            val shortId = ConfigReceiver.getDeviceShortId(context)
            return resolveTopicPrefix(raw, shortId)
        }
    }

    private var screenStateReceiver: android.content.BroadcastReceiver? = null

    fun start() {
        if (isRunning.compareAndSet(false, true)) {
            registerScreenStateReceiver()
            MediaMonitor.addListener(mediaListener)
            SendspinManager.addStateListener(sendspinStateListener)
            MediaMonitor.externalActionCallback = { action, arg ->
                if (isRunning.get() && socket != null) {
                    val payload = if (arg != null) "$action:$arg" else action
                    publishState("${getPrefix()}/media/command", payload)
                }
            }
            clientThread = thread(name = "PortalFrame-MqttClient") { runClientLoop() }
        }
    }

    fun stop() {
        if (isRunning.compareAndSet(true, false)) {
            unregisterScreenStateReceiver()
            MediaMonitor.removeListener(mediaListener)
            SendspinManager.removeStateListener(sendspinStateListener)
            MediaMonitor.externalActionCallback = null
            try {
                val prefix = getPrefix()
                publishSync("$prefix/availability", "offline".toByteArray(StandardCharsets.UTF_8), retain = true)
            } catch (_: Exception) {}
            closeSocket()
            clientThread?.interrupt()
            clientThread = null
        }
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val prefix = getPrefix()
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON, ConfigReceiver.ACTION_WAKE -> {
                        publishState("$prefix/screen/state", "ON")
                    }
                    Intent.ACTION_SCREEN_OFF, ConfigReceiver.ACTION_SLEEP -> {
                        publishState("$prefix/screen/state", "OFF")
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(ConfigReceiver.ACTION_WAKE)
            addAction(ConfigReceiver.ACTION_SLEEP)
        }
        try {
            appContext.registerReceiver(receiver, filter)
            screenStateReceiver = receiver
        } catch (_: Exception) {}
    }

    private fun unregisterScreenStateReceiver() {
        screenStateReceiver?.let {
            try {
                appContext.unregisterReceiver(it)
            } catch (_: Exception) {}
            screenStateReceiver = null
        }
    }

    private fun closeSocket() {
        sensorBridge?.stop()
        sensorBridge = null
        soundMonitor?.stop()
        soundMonitor = null
        try {
            socket?.close()
        } catch (_: Exception) {}
        socket = null
        synchronized(writeLock) {
            outStream = null
        }
        inStream = null
    }

    private fun runClientLoop() {
        var backoffMs = 3000L
        while (isRunning.get()) {
            val host = prefs.getString(ConfigReceiver.KEY_MQTT_HOST, ConfigReceiver.DEFAULT_MQTT_HOST)?.trim() ?: ""
            val port = prefs.getInt(ConfigReceiver.KEY_MQTT_PORT, ConfigReceiver.DEFAULT_MQTT_PORT)
            val user = prefs.getString(ConfigReceiver.KEY_MQTT_USER, ConfigReceiver.DEFAULT_MQTT_USER)?.trim() ?: ""
            val pass = prefs.getString(ConfigReceiver.KEY_MQTT_PASS, ConfigReceiver.DEFAULT_MQTT_PASS)?.trim() ?: ""

            if (host.isEmpty()) {
                Log.i(TAG, "MQTT enabled but host is blank. Sleeping...")
                try { Thread.sleep(10000) } catch (_: InterruptedException) { break }
                continue
            }

            try {
                Log.i(TAG, "Connecting to MQTT broker $host:$port...")
                val s = if (port == 8883) {
                    SSLSocketFactory.getDefault().createSocket()
                } else {
                    Socket()
                }
                s.connect(InetSocketAddress(host, port), 10000)
                s.soTimeout = 60000 // 60s ping timeout
                socket = s

                val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                val inS = DataInputStream(BufferedInputStream(s.getInputStream()))
                synchronized(writeLock) {
                    outStream = out
                }
                inStream = inS

                val prefix = getPrefix()
                // Send CONNECT with retained Last Will so unexpected disconnects mark Portal offline in HA
                sendConnect(out, deviceId, user, pass, "$prefix/availability", "offline")

                // Read CONNACK
                inS.readUnsignedByte()
                readRemainingLength(inS)
                inS.readUnsignedByte()
                val retCode = inS.readUnsignedByte()

                if (retCode != 0) {
                    Log.w(TAG, "MQTT connection rejected with code $retCode")
                    closeSocket()
                    try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                    backoffMs = (backoffMs * 2).coerceAtMost(60000L)
                    continue
                }

                Log.i(TAG, "Connected to Home Assistant MQTT Broker ✓ (prefix=$prefix)")
                backoffMs = 3000L

                // 1. Publish LWT availability status as online
                publishSync("$prefix/availability", "online".toByteArray(StandardCharsets.UTF_8), retain = true)

                // 2. Publish HA Auto-Discovery
                publishAutoDiscovery()

                // 3. Subscribe to command topics
                subscribeToCommands()

                // 4. Publish initial states
                publishAllStates()

                // Enable accessibility service via WRITE_SECURE_SETTINGS
                ScreenControl.enableAccessibility(appContext)

                // Start hardware sensors bridge
                sensorBridge?.stop()
                sensorBridge = SensorBridge(appContext) { topic, payload, _ ->
                    publishState(topic, payload)
                }.also { it.start(prefix) }

                // Start ambient sound monitor (if RECORD_AUDIO granted)
                soundMonitor?.stop()
                soundMonitor = SoundMonitor(appContext) { level ->
                    publishState("$prefix/sound/state", level.toString())
                }.also { it.start() }

                // Start ping ticker
                val pingRunnable = object : Runnable {
                    override fun run() {
                        if (isRunning.get() && socket != null) {
                            sendPing()
                            mainHandler.postDelayed(this, 30000)
                        }
                    }
                }
                mainHandler.postDelayed(pingRunnable, 30000)

                // Read loop
                while (isRunning.get() && socket != null) {
                    val header = inS.readUnsignedByte()
                    val msgType = (header shr 4) and 0x0F
                    val qos = (header shr 1) and 0x03
                    val len = readRemainingLength(inS)
                    val payload = ByteArray(len)
                    inS.readFully(payload)

                    when (msgType) {
                        3 -> handlePublish(header, qos, payload) // PUBLISH
                        13 -> {} // PINGRESP
                        else -> {}
                    }
                }

            } catch (e: Exception) {
                if (!isRunning.get()) break
                Log.w(TAG, "MQTT error or disconnection: ${e.message}")
            } finally {
                closeSocket()
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    break
                }
                backoffMs = (backoffMs * 2).coerceAtMost(60000L)
            }
        }
    }

    private fun sendConnect(
        out: DataOutputStream,
        clientId: String,
        user: String,
        pass: String,
        willTopic: String,
        willMessage: String
    ) {
        val payload = ByteArrayOutputStream()
        val pOut = DataOutputStream(payload)

        // Protocol Name: "MQTT"
        pOut.writeUTF("MQTT")
        pOut.writeByte(4) // 3.1.1

        var flags = 0x02 or 0x04 or 0x20 // CleanSession | WillFlag | WillRetain
        if (user.isNotEmpty()) flags = flags or 0x80
        if (pass.isNotEmpty()) flags = flags or 0x40
        pOut.writeByte(flags)
        pOut.writeShort(60) // Keepalive 60s

        pOut.writeUTF(clientId)
        // MQTT 3.1.1 payload order: clientId, willTopic, willMessage, userName, password
        pOut.writeUTF(willTopic)
        pOut.writeUTF(willMessage)
        if (user.isNotEmpty()) pOut.writeUTF(user)
        if (pass.isNotEmpty()) pOut.writeUTF(pass)

        val body = payload.toByteArray()
        synchronized(writeLock) {
            out.writeByte(0x10) // CONNECT
            writeRemainingLength(out, body.size)
            out.write(body)
            out.flush()
        }
    }

    private fun sendPing() {
        try {
            synchronized(writeLock) {
                outStream?.let { out ->
                    out.writeByte(0xC0) // PINGREQ
                    out.writeByte(0x00)
                    out.flush()
                }
            }
        } catch (_: Exception) {}
    }

    private fun subscribeToCommands() {
        val prefix = getPrefix()
        val topic = "$prefix/#"

        val payload = ByteArrayOutputStream()
        val pOut = DataOutputStream(payload)
        pOut.writeShort(packetId++)
        pOut.writeUTF(topic)
        pOut.writeByte(0) // QoS 0

        val body = payload.toByteArray()
        synchronized(writeLock) {
            val out = outStream ?: return
            out.writeByte(0x82) // SUBSCRIBE
            writeRemainingLength(out, body.size)
            out.write(body)
            out.flush()
        }
        Log.i(TAG, "Subscribed to $topic")
    }

    private fun sendPubAck(packetId: Int) {
        try {
            synchronized(writeLock) {
                val out = outStream ?: return
                out.writeByte(0x40) // PUBACK
                out.writeByte(0x02) // Remaining length = 2
                out.writeShort(packetId)
                out.flush()
            }
        } catch (_: Exception) {}
    }

    private fun publishAutoDiscovery() {
        val prefix = getPrefix()
        val devInfo = JSONObject()
            .put("identifiers", JSONArray().put(deviceId))
            .put("name", resolveDeviceName())
            .put("model", "Meta Portal")
            .put("manufacturer", "Meta")
            .put("sw_version", UpdateChecker.currentVersionName(appContext))

        fun publishEntity(component: String, objectId: String, config: JSONObject) {
            config.put("unique_id", "${deviceId}_$objectId")
            config.put("availability_topic", "$prefix/availability")
            config.put("payload_available", "online")
            config.put("payload_not_available", "offline")
            config.put("device", devInfo)
            publishJson("homeassistant/$component/$deviceId/$objectId/config", config)
        }

        // 1. Screen Power Switch
        publishEntity(
            "switch", "screen",
            JSONObject()
                .put("name", "Screen")
                .put("state_topic", "$prefix/screen/state")
                .put("command_topic", "$prefix/screen/set")
                .put("payload_on", "ON")
                .put("payload_off", "OFF")
                .put("icon", "mdi:monitor")
        )

        // 2. Screen Brightness Light
        publishEntity(
            "light", "brightness",
            JSONObject()
                .put("name", "Brightness")
                .put("state_topic", "$prefix/screen/state")
                .put("command_topic", "$prefix/screen/set")
                .put("brightness_state_topic", "$prefix/brightness/state")
                .put("brightness_command_topic", "$prefix/brightness/set")
                .put("brightness_scale", 100)
                .put("icon", "mdi:brightness-6")
        )

        // 3. Speaker Volume Slider
        publishEntity(
            "number", "volume",
            JSONObject()
                .put("name", "Volume")
                .put("state_topic", "$prefix/volume/state")
                .put("command_topic", "$prefix/volume/set")
                .put("min", 0)
                .put("max", 100)
                .put("step", 1)
                .put("icon", "mdi:volume-high")
        )

        // 4. Battery Sensor
        publishEntity(
            "sensor", "battery",
            JSONObject()
                .put("name", "Battery")
                .put("state_topic", "$prefix/battery/state")
                .put("unit_of_measurement", "%")
                .put("device_class", "battery")
                .put("state_class", "measurement")
        )

        // 5. Custom Overlay Message Text Entity
        publishEntity(
            "text", "message",
            JSONObject()
                .put("name", "Banner Message")
                .put("state_topic", "$prefix/message/state")
                .put("command_topic", "$prefix/message/set")
                .put("icon", "mdi:message-badge")
        )

        // 6. Next / Previous Photo & Sync Albums Buttons
        publishEntity(
            "button", "next",
            JSONObject()
                .put("name", "Next Photo")
                .put("command_topic", "$prefix/next/set")
                .put("icon", "mdi:skip-next")
        )
        publishEntity(
            "button", "prev",
            JSONObject()
                .put("name", "Previous Photo")
                .put("command_topic", "$prefix/prev/set")
                .put("icon", "mdi:skip-previous")
        )
        publishEntity(
            "button", "sync_albums",
            JSONObject()
                .put("name", "Sync Photo Albums")
                .put("command_topic", "$prefix/albums/sync/set")
                .put("icon", "mdi:image-sync")
        )

        // 7. Embedded Dashboard Switch
        publishEntity(
            "switch", "dashboard",
            JSONObject()
                .put("name", "Home Assistant Dashboard")
                .put("state_topic", "$prefix/dashboard/state")
                .put("command_topic", "$prefix/dashboard/set")
                .put("payload_on", "ON")
                .put("payload_off", "OFF")
                .put("icon", "mdi:view-dashboard")
        )

        // 8. Doorbell Chime & Alert Tone Buttons
        publishEntity(
            "button", "doorbell",
            JSONObject()
                .put("name", "Doorbell Chime")
                .put("command_topic", "$prefix/doorbell/set")
                .put("icon", "mdi:bell-ring")
        )
        publishEntity(
            "button", "alert",
            JSONObject()
                .put("name", "Alert Tone")
                .put("command_topic", "$prefix/alert/set")
                .put("icon", "mdi:alert-circle-outline")
        )

        // 9. Hardware & Presence Sensors
        publishEntity(
            "sensor", "illuminance",
            JSONObject()
                .put("name", "Illuminance")
                .put("state_topic", "$prefix/illuminance/state")
                .put("unit_of_measurement", "lx")
                .put("device_class", "illuminance")
                .put("state_class", "measurement")
        )
        publishEntity(
            "sensor", "sound",
            JSONObject()
                .put("name", "Sound Level")
                .put("state_topic", "$prefix/sound/state")
                .put("unit_of_measurement", "%")
                .put("icon", "mdi:volume-source")
                .put("state_class", "measurement")
        )
        publishEntity(
            "sensor", "tap",
            JSONObject()
                .put("name", "Tap Gesture")
                .put("state_topic", "$prefix/tap/state")
                .put("icon", "mdi:gesture-tap")
        )

        // 10. Slideshow Controls (Transition, Showcase Mode, Media Capsule Opacity)
        publishEntity(
            "select", "transition",
            JSONObject()
                .put("name", "Photo Transition")
                .put("state_topic", "$prefix/transition/state")
                .put("command_topic", "$prefix/transition/set")
                .put("options", JSONArray(listOf("crossfade", "slide", "instant", "push")))
                .put("icon", "mdi:transition")
        )
        publishEntity(
            "select", "showcase",
            JSONObject()
                .put("name", "Photo Showcase")
                .put("state_topic", "$prefix/showcase/state")
                .put("command_topic", "$prefix/showcase/set")
                .put("options", JSONArray(listOf("fresh_mix", "all", "recently_added", "recent_trip", "last_7_days", "last_30_days")))
                .put("icon", "mdi:image-filter-frames")
        )
        publishEntity(
            "number", "media_opacity",
            JSONObject()
                .put("name", "Media Capsule Opacity")
                .put("state_topic", "$prefix/media/opacity/state")
                .put("command_topic", "$prefix/media/opacity/set")
                .put("min", 2)
                .put("max", 100)
                .put("step", 1)
                .put("unit_of_measurement", "%")
                .put("icon", "mdi:opacity")
        )

        // 11. Fleet App Version & OTA Check Button
        publishEntity(
            "sensor", "version",
            JSONObject()
                .put("name", "App Version")
                .put("state_topic", "$prefix/version/state")
                .put("icon", "mdi:tag-outline")
        )
        publishEntity(
            "button", "check_update",
            JSONObject()
                .put("name", "Check for App Update")
                .put("command_topic", "$prefix/update/set")
                .put("icon", "mdi:cellphone-arrow-down")
        )

        // 12. Sendspin (Music Assistant) & Now Playing Controls
        publishEntity(
            "binary_sensor", "sendspin_connected",
            JSONObject()
                .put("name", "Sendspin Connected")
                .put("state_topic", "$prefix/sendspin/connected/state")
                .put("json_attributes_topic", "$prefix/sendspin/attributes")
                .put("payload_on", "ON")
                .put("payload_off", "OFF")
                .put("icon", "mdi:speaker-wireless")
        )
        publishEntity(
            "switch", "sendspin_enabled",
            JSONObject()
                .put("name", "Sendspin Receiver")
                .put("state_topic", "$prefix/sendspin/enabled/state")
                .put("command_topic", "$prefix/sendspin/enabled/set")
                .put("payload_on", "ON")
                .put("payload_off", "OFF")
                .put("icon", "mdi:cast-audio")
        )
        publishEntity(
            "button", "restart_sendspin",
            JSONObject()
                .put("name", "Reconnect Sendspin")
                .put("command_topic", "$prefix/sendspin/restart/set")
                .put("icon", "mdi:speaker-multiple")
        )
        publishEntity(
            "sensor", "now_playing",
            JSONObject()
                .put("name", "Now Playing")
                .put("state_topic", "$prefix/now_playing/state")
                .put("json_attributes_topic", "$prefix/now_playing/attributes")
                .put("icon", "mdi:music-note")
        )
        publishEntity(
            "camera", "now_playing_art",
            JSONObject()
                .put("name", "Now Playing Artwork")
                .put("topic", "$prefix/now_playing/art")
                .put("icon", "mdi:album")
        )
        publishEntity(
            "button", "media_play_pause",
            JSONObject()
                .put("name", "Media Play Pause")
                .put("command_topic", "$prefix/media/play_pause/set")
                .put("icon", "mdi:play-pause")
        )
        publishEntity(
            "button", "media_next",
            JSONObject()
                .put("name", "Media Next Track")
                .put("command_topic", "$prefix/media/next/set")
                .put("icon", "mdi:skip-next-circle-outline")
        )
        publishEntity(
            "button", "media_prev",
            JSONObject()
                .put("name", "Media Previous Track")
                .put("command_topic", "$prefix/media/prev/set")
                .put("icon", "mdi:skip-previous-circle-outline")
        )
    }

    private fun handlePublish(header: Int, qos: Int, payload: ByteArray) {
        val pIn = DataInputStream(ByteArrayInputStream(payload))
        val topic = pIn.readUTF()
        if (qos > 0) {
            val packetId = pIn.readUnsignedShort()
            sendPubAck(packetId)
        }
        val topicUtf8Bytes = topic.toByteArray(StandardCharsets.UTF_8).size
        val prefixHeaderBytes = topicUtf8Bytes + 2 + (if (qos > 0) 2 else 0)
        val remaining = (payload.size - prefixHeaderBytes).coerceAtLeast(0)
        val msgBytes = ByteArray(remaining)
        pIn.readFully(msgBytes)
        val msg = String(msgBytes, StandardCharsets.UTF_8).trim()

        Log.d(TAG, "MQTT Rx [$topic]: $msg")
        val prefix = getPrefix()

        when (topic) {
            "$prefix/screen/set" -> {
                val turnOn = msg.equals("ON", ignoreCase = true) || msg == "1"
                if (turnOn) {
                    ScreenControl.wake(appContext)
                    appContext.sendBroadcast(Intent(ConfigReceiver.ACTION_WAKE).setPackage(appContext.packageName))
                    publishState("$prefix/screen/state", "ON")
                } else {
                    ScreenControl.sleep(appContext)
                    appContext.sendBroadcast(Intent(ConfigReceiver.ACTION_SLEEP).setPackage(appContext.packageName))
                    publishState("$prefix/screen/state", "OFF")
                }
            }
            "$prefix/doorbell/set" -> TonePlayer.play("doorbell")
            "$prefix/alert/set" -> TonePlayer.play("alert")
            "$prefix/brightness/set" -> {
                val b = msg.toIntOrNull()?.coerceIn(0, 100) ?: 50
                val rawVal = (b * 255 / 100).coerceIn(0, 255)
                try {
                    Settings.System.putInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS, rawVal)
                } catch (_: Exception) {}
                publishState("$prefix/brightness/state", b.toString())
            }
            "$prefix/volume/set" -> {
                val vol = msg.toIntOrNull()?.coerceIn(0, 100) ?: 50
                MediaMonitor.setVolume(vol, appContext)
                publishState("$prefix/volume/state", vol.toString())
            }
            "$prefix/message/set" -> {
                if (msg.isEmpty() || msg == "__CLEAR__") {
                    prefs.edit().remove(ConfigReceiver.KEY_CUSTOM_MESSAGE).apply()
                    appContext.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_CLEAR_MESSAGE).setPackage(appContext.packageName)
                    )
                    publishState("$prefix/message/state", "")
                } else {
                    prefs.edit().putString(ConfigReceiver.KEY_CUSTOM_MESSAGE, msg).apply()
                    appContext.sendBroadcast(
                        Intent(ConfigReceiver.ACTION_SET_MESSAGE)
                            .setPackage(appContext.packageName)
                            .putExtra("message", msg)
                    )
                    publishState("$prefix/message/state", msg)
                }
            }
            "$prefix/next/set" -> {
                appContext.sendBroadcast(Intent(ConfigReceiver.ACTION_NEXT_PHOTO).setPackage(appContext.packageName))
            }
            "$prefix/prev/set" -> {
                appContext.sendBroadcast(Intent(ConfigReceiver.ACTION_PREV_PHOTO).setPackage(appContext.packageName))
            }
            "$prefix/albums/sync/set" -> {
                appContext.sendBroadcast(Intent(ConfigReceiver.ACTION_REFRESH_ALBUMS).setPackage(appContext.packageName))
            }
            "$prefix/transition/set" -> {
                val t = msg.lowercase(Locale.US)
                prefs.edit().putString(ConfigReceiver.KEY_TRANSITION, t).apply()
                appContext.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_SET_TRANSITION).setPackage(appContext.packageName).putExtra(ConfigReceiver.KEY_TRANSITION, t)
                )
                publishState("$prefix/transition/state", t)
            }
            "$prefix/showcase/set" -> {
                val mode = msg.lowercase(Locale.US)
                prefs.edit().putString(ConfigReceiver.KEY_SHOWCASE_MODE, mode).apply()
                appContext.sendBroadcast(
                    Intent(ConfigReceiver.ACTION_SET_SHOWCASE).setPackage(appContext.packageName).putExtra("mode", mode)
                )
                publishState("$prefix/showcase/state", mode)
            }
            "$prefix/display_mode/set" -> {
                val mode = msg.lowercase(Locale.US)
                if (mode in listOf("photos", "wallpaper", "clock_only", "sleep")) {
                    prefs.edit().putString(ConfigReceiver.KEY_DISPLAY_MODE, mode).apply()
                    appContext.sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).setPackage(appContext.packageName))
                    publishState("$prefix/display_mode/state", mode)
                }
            }
            "$prefix/media/opacity/set" -> {
                val op = msg.toIntOrNull()?.coerceIn(2, 100) ?: ConfigReceiver.DEFAULT_NOW_PLAYING_OPACITY
                prefs.edit().putInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, op).apply()
                appContext.sendBroadcast(Intent(ConfigReceiver.ACTION_RELOAD_SETTINGS).setPackage(appContext.packageName))
                publishState("$prefix/media/opacity/state", op.toString())
            }
            "$prefix/dashboard/set" -> {
                val show = msg.equals("ON", ignoreCase = true) || msg == "1"
                appContext.sendBroadcast(
                    Intent(if (show) ConfigReceiver.ACTION_SHOW_DASHBOARD else ConfigReceiver.ACTION_SHOW_SLIDESHOW)
                        .setPackage(appContext.packageName)
                )
                publishState("$prefix/dashboard/state", if (show) "ON" else "OFF")
            }
            "$prefix/update/set" -> AutoUpdateWorker.triggerNow(appContext)
            "$prefix/sendspin/restart/set" -> SendspinManager.restart(appContext)
            "$prefix/sendspin/enabled/set" -> {
                val enable = msg.equals("ON", ignoreCase = true) || msg == "1" || msg.equals("true", ignoreCase = true)
                prefs.edit().putBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, enable).apply()
                SendspinManager.restart(appContext)
                publishSendspinState(
                    prefix,
                    SendspinManager.isConnected,
                    SendspinManager.currentClientState.name,
                    SendspinManager.connectedServerName,
                )
            }
            "$prefix/media/set" -> MediaMonitor.updateFromExternalJson(msg, appContext)
            "$prefix/media/play_pause/set" -> MediaMonitor.playPause(appContext)
            "$prefix/media/next/set" -> MediaMonitor.next(appContext)
            "$prefix/media/prev/set" -> MediaMonitor.prev(appContext)
        }
    }

    private fun publishSendspinState(prefix: String, connected: Boolean, stateName: String, serverName: String) {
        val enabled = prefs.getBoolean(ConfigReceiver.KEY_SENDSPIN_ENABLED, ConfigReceiver.DEFAULT_SENDSPIN_ENABLED)
        val configuredHost = prefs.getString(ConfigReceiver.KEY_SENDSPIN_HOST, ConfigReceiver.DEFAULT_SENDSPIN_HOST) ?: ""
        publishState("$prefix/sendspin/enabled/state", if (enabled) "ON" else "OFF")
        publishState("$prefix/sendspin/connected/state", if (connected) "ON" else "OFF")
        val attrs = JSONObject()
            .put("connected", connected)
            .put("enabled", enabled)
            .put("state", stateName)
            .put("server", serverName)
            .put("configuredHost", configuredHost)
        publishJson("$prefix/sendspin/attributes", attrs)
    }

    private fun encodeArtJpeg(bmp: android.graphics.Bitmap): ByteArray? = runCatching {
        if (bmp.isRecycled) return null
        val maxDim = 512
        val w = bmp.width
        val h = bmp.height
        val scaled = if (w > maxDim || h > maxDim) {
            val ratio = minOf(maxDim.toFloat() / w.coerceAtLeast(1), maxDim.toFloat() / h.coerceAtLeast(1))
            android.graphics.Bitmap.createScaledBitmap(
                bmp,
                (w * ratio).toInt().coerceAtLeast(1),
                (h * ratio).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bmp
        }
        val out = ByteArrayOutputStream()
        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, out)
        if (scaled !== bmp) scaled.recycle()
        out.toByteArray()
    }.getOrNull()

    private fun publishMediaState(prefix: String, state: MediaMonitor.State) {
        val summary = if (state.isPlaying && state.title.isNotEmpty()) {
            if (state.artist.isNotEmpty()) "${state.title} — ${state.artist}" else state.title
        } else {
            "Idle"
        }
        publishState("$prefix/now_playing/state", summary)
        val attrs = JSONObject()
            .put("isPlaying", state.isPlaying)
            .put("title", state.title)
            .put("artist", state.artist)
            .put("album", state.album)
            .put("source", state.source)
            .put("sub_label", state.subLabel)
            .put("group_label", state.groupLabel)
            .put("audio_quality", state.audioQuality)
            .put("deviceName", state.deviceName)
            .put("volume", state.volume)
            .put("queue_track_number", SonosMonitor.getActiveQueueTrackNumber())
            .put("recent_count", MediaMonitor.getRecentTracks().size)
            .put("last_diag", MediaDiagnostics.getLatestSummary())
            .put("hasArtwork", state.isPlaying && state.art != null)
        publishJson("$prefix/now_playing/attributes", attrs)
        val activeArt = if (state.isPlaying) state.art else null
        if (activeArt != null) {
            val hash = System.identityHashCode(activeArt)
            if (hash != lastArtIdentityHash || lastArtStateWasEmpty) {
                lastArtIdentityHash = hash
                lastArtStateWasEmpty = false
                executor.execute {
                    encodeArtJpeg(activeArt)?.let { bytes ->
                        runCatching { publishSync("$prefix/now_playing/art", bytes, retain = true) }
                    }
                }
            }
        } else if (!lastArtStateWasEmpty) {
            lastArtIdentityHash = 0
            lastArtStateWasEmpty = true
            publish("$prefix/now_playing/art", ByteArray(0), retain = true)
        }
        if (state.volume >= 0) {
            publishState("$prefix/volume/state", state.volume.toString())
        }
    }

    fun publishAllStates() {
        val prefix = getPrefix()

        // 1. Screen state
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isInteractive = pm?.isInteractive ?: true
        val isAsleep = ScreenControl.isAsleep || !isInteractive
        publishState("$prefix/screen/state", if (isAsleep) "OFF" else "ON")

        // 2. Brightness
        try {
            val raw = Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val pct = (raw * 100 / 255).coerceIn(0, 100)
            publishState("$prefix/brightness/state", pct.toString())
        } catch (_: Exception) {}

        // 3. Volume
        publishState("$prefix/volume/state", MediaMonitor.getStreamVolumePercent(appContext).toString())

        // 4. Custom Message
        val msg = prefs.getString(ConfigReceiver.KEY_CUSTOM_MESSAGE, "") ?: ""
        publishState("$prefix/message/state", msg)

        // 5. Dashboard, Transition, Showcase, & Media Opacity
        publishState("$prefix/dashboard/state", "OFF")
        publishState(
            "$prefix/transition/state",
            prefs.getString(ConfigReceiver.KEY_TRANSITION, ConfigReceiver.DEFAULT_TRANSITION) ?: ConfigReceiver.DEFAULT_TRANSITION
        )
        publishState(
            "$prefix/showcase/state",
            prefs.getString(ConfigReceiver.KEY_SHOWCASE_MODE, ConfigReceiver.DEFAULT_SHOWCASE_MODE) ?: ConfigReceiver.DEFAULT_SHOWCASE_MODE
        )
        publishState(
            "$prefix/media/opacity/state",
            prefs.getInt(ConfigReceiver.KEY_NOW_PLAYING_OPACITY, ConfigReceiver.DEFAULT_NOW_PLAYING_OPACITY).toString()
        )

        // 6. Battery %
        try {
            val batteryStatus = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) {
                val pct = (level * 100 / scale)
                publishState("$prefix/battery/state", pct.toString())
            }
        } catch (_: Exception) {}

        // 7. Installed Version, Sendspin, & Now Playing
        publishState("$prefix/version/state", UpdateChecker.currentVersionName(appContext))
        publishSendspinState(
            prefix,
            SendspinManager.isConnected,
            SendspinManager.currentClientState.name,
            SendspinManager.connectedServerName,
        )
        publishMediaState(prefix, MediaMonitor.currentState)
    }

    private fun publishJson(topic: String, json: JSONObject) {
        publish(topic, json.toString().toByteArray(StandardCharsets.UTF_8), retain = true)
    }

    private fun publishState(topic: String, state: String) {
        publish(topic, state.toByteArray(StandardCharsets.UTF_8), retain = true)
    }

    private fun publishSync(topic: String, payload: ByteArray, retain: Boolean = false) {
        synchronized(writeLock) {
            val out = outStream ?: return
            val buf = ByteArrayOutputStream()
            val pOut = DataOutputStream(buf)
            pOut.writeUTF(topic)
            pOut.write(payload)

            val body = buf.toByteArray()
            var header = 0x30 // PUBLISH QoS 0
            if (retain) header = header or 0x01
            out.writeByte(header)
            writeRemainingLength(out, body.size)
            out.write(body)
            out.flush()
        }
    }

    private fun publish(topic: String, payload: ByteArray, retain: Boolean = false) {
        executor.execute {
            try {
                publishSync(topic, payload, retain)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to publish topic $topic", e)
            }
        }
    }

    private fun getPrefix(): String =
        getEffectiveTopicPrefix(appContext)

    private fun writeRemainingLength(out: OutputStream, length: Int) {
        var len = length
        do {
            var digit = len % 128
            len /= 128
            if (len > 0) digit = digit or 0x80
            out.write(digit)
        } while (len > 0)
    }

    private fun readRemainingLength(inS: InputStream): Int {
        var multiplier = 1
        var value = 0
        var digit: Int
        do {
            digit = inS.read()
            if (digit == -1) throw java.io.EOFException()
            value += (digit and 127) * multiplier
            multiplier *= 128
        } while ((digit and 128) != 0)
        return value
    }
}
