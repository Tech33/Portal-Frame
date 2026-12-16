package com.portalhacks.frame

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lightweight Music Assistant JSON-RPC WebSocket client for fetching
 * Favorites / Playlists without spinning up a Chromium WebView.
 */
object MaLibraryClient {
    private const val TAG = "MaLibraryClient"
    private const val CACHE_TTL_MS = 5 * 60_000L

    @Volatile
    private var cachedItems: List<SonosMonitor.BrowseItem> = emptyList()

    @Volatile
    private var cachedAtMs: Long = 0L

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    @JvmStatic
    fun getCachedFavorites(): List<SonosMonitor.BrowseItem> = cachedItems

    @JvmStatic
    fun toWebSocketUrl(maUrl: String?): String? {
        val clean = maUrl?.trim().orEmpty()
        if (clean.isEmpty()) return null
        val wsBase = when {
            clean.startsWith("https://", ignoreCase = true) -> "wss://" + clean.substring(8)
            clean.startsWith("http://", ignoreCase = true) -> "ws://" + clean.substring(7)
            clean.startsWith("ws://", ignoreCase = true) || clean.startsWith("wss://", ignoreCase = true) -> clean
            else -> "ws://$clean"
        }.trimEnd('/')
        return if (wsBase.endsWith("/ws")) wsBase else "$wsBase/ws"
    }

    @JvmStatic
    fun buildRpcRequest(messageId: String, command: String, args: Map<String, Any?> = emptyMap()): String {
        val argsObj = JSONObject()
        for ((k, v) in args) {
            argsObj.put(k, v)
        }
        return JSONObject()
            .put("message_id", messageId)
            .put("command", command)
            .put("args", argsObj)
            .toString()
    }

    @JvmStatic
    fun parseLibraryItemsResponse(json: String, kindLabel: String = "MA"): List<SonosMonitor.BrowseItem> {
        val items = mutableListOf<SonosMonitor.BrowseItem>()
        try {
            val root = JSONObject(json)
            val resultArr = root.optJSONArray("result")
                ?: root.optJSONObject("result")?.optJSONArray("items")
                ?: return emptyList()
            for (i in 0 until resultArr.length()) {
                val obj = resultArr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                val uri = obj.optString("uri", "").trim()
                if (name.isEmpty() || uri.isEmpty()) continue
                val image = obj.optJSONObject("metadata")?.optJSONArray("images")
                    ?.optJSONObject(0)?.optString("path", "") ?: ""
                items.add(
                    SonosMonitor.BrowseItem(
                        id = uri,
                        title = name,
                        subtitle = kindLabel,
                        uri = uri,
                        metaXml = "",
                        artUrl = image,
                        trackNumber = 0,
                    )
                )
            }
        } catch (_: Exception) {}
        return items
    }

    /**
     * Fetch favorite playlists and tracks from Music Assistant via WebSocket JSON-RPC.
     */
    fun fetchFavorites(maUrl: String?, forceRefresh: Boolean = false): List<SonosMonitor.BrowseItem> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedItems.isNotEmpty() && (now - cachedAtMs) < CACHE_TTL_MS) {
            return cachedItems
        }
        val wsUrl = toWebSocketUrl(maUrl) ?: return cachedItems
        val results = mutableListOf<SonosMonitor.BrowseItem>()
        val latch = CountDownLatch(2)

        val req = Request.Builder().url(wsUrl).build()
        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(buildRpcRequest("fav_playlists", "music/playlists/library_items", mapOf("favorite" to true, "limit" to 25)))
                webSocket.send(buildRpcRequest("fav_tracks", "music/tracks/library_items", mapOf("favorite" to true, "limit" to 25)))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    when (obj.optString("message_id")) {
                        "fav_playlists" -> {
                            results.addAll(parseLibraryItemsResponse(text, "MA Playlist"))
                            latch.countDown()
                        }
                        "fav_tracks" -> {
                            results.addAll(parseLibraryItemsResponse(text, "MA Favorite"))
                            latch.countDown()
                        }
                    }
                } catch (_: Exception) {}
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "MA WebSocket fetch failed: ${t.message}")
                while (latch.count > 0) latch.countDown()
            }
        })

        try {
            latch.await(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {}
        try { ws.close(1000, "done") } catch (_: Exception) {}

        if (results.isNotEmpty()) {
            cachedItems = results.distinctBy { it.uri }
            cachedAtMs = System.currentTimeMillis()
        }
        return cachedItems
    }

    /**
     * Trigger instant zero-WebView playback of an MA URI on the target player.
     */
    fun playMedia(maUrl: String?, uri: String, playerId: String? = null) {
        val wsUrl = toWebSocketUrl(maUrl) ?: return
        val latch = CountDownLatch(1)
        val req = Request.Builder().url(wsUrl).build()
        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val args = mutableMapOf<String, Any?>("media" to uri)
                if (!playerId.isNullOrBlank()) args["queue_id"] = playerId
                webSocket.send(buildRpcRequest("play_media", "player_queues/play_media", args))
                latch.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                latch.countDown()
            }
        })
        try { latch.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        try { ws.close(1000, "done") } catch (_: Exception) {}
    }
}
