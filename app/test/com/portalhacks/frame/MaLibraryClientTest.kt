package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaLibraryClientTest {

    @Test
    fun `toWebSocketUrl converts http and https to ws and wss`() {
        assertEquals("ws://192.168.1.50:8095/ws", MaLibraryClient.toWebSocketUrl("http://192.168.1.50:8095/"))
        assertEquals("wss://ma.example.com/ws", MaLibraryClient.toWebSocketUrl("https://ma.example.com"))
        assertEquals("ws://192.168.1.50:8095/ws", MaLibraryClient.toWebSocketUrl("ws://192.168.1.50:8095/ws"))
        assertNull(MaLibraryClient.toWebSocketUrl(""))
    }

    @Test
    fun `buildRpcRequest formats valid JSON-RPC payload`() {
        val json = MaLibraryClient.buildRpcRequest(
            "fav_playlists",
            "music/playlists/library_items",
            mapOf("favorite" to true, "limit" to 25),
        )
        assertTrue(json.contains("\"message_id\":\"fav_playlists\""))
        assertTrue(json.contains("\"command\":\"music/playlists/library_items\""))
        assertTrue(json.contains("\"favorite\":true"))
        assertTrue(json.contains("\"limit\":25"))
    }

    @Test
    fun `parseLibraryItemsResponse extracts BrowseItems from MA result array`() {
        val sample = """
            {
              "message_id": "fav_playlists",
              "result": [
                {
                  "name": "Morning Chill",
                  "uri": "library://playlist/1",
                  "metadata": { "images": [ { "path": "https://example.com/art.jpg" } ] }
                }
              ]
            }
        """.trimIndent()
        val items = MaLibraryClient.parseLibraryItemsResponse(sample, "MA Playlist")
        assertEquals(1, items.size)
        assertEquals("Morning Chill", items[0].title)
        assertEquals("library://playlist/1", items[0].uri)
        assertEquals("https://example.com/art.jpg", items[0].artUrl)
        assertEquals("MA Playlist", items[0].subtitle)
    }
}
