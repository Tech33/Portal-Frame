package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MqttManagerTest {

    @Test
    fun resolveTopicPrefixIsolatesDefaultAndBlankPrefixesPerPortal() {
        assertEquals("portal_8f2a", MqttManager.resolveTopicPrefix(null, "8F2A"))
        assertEquals("portal_8f2a", MqttManager.resolveTopicPrefix("", "8F2A"))
        assertEquals("portal_8f2a", MqttManager.resolveTopicPrefix("portal", "8F2A"))
        assertEquals("portal_8f2a", MqttManager.resolveTopicPrefix("PORTAL/", "8f2a"))
        assertEquals("kitchen_frame", MqttManager.resolveTopicPrefix("/kitchen_frame/", "8F2A"))
    }

    @Test
    fun applyExternalMediaBridgesMusicAssistantPlaybackAndClearsOnStop() {
        MediaMonitor.applyExternalMedia(
            isPlaying = true,
            title = "Clair de Lune",
            artist = "Debussy",
            album = "Piano Works",
            source = "Music Assistant",
            deviceName = "Dublin Portal",
            volume = 65
        )
        assertTrue(MediaMonitor.currentState.isPlaying)
        assertEquals("Clair de Lune", MediaMonitor.currentState.title)
        assertEquals("Debussy", MediaMonitor.currentState.artist)
        assertEquals("Piano Works", MediaMonitor.currentState.album)
        assertEquals("Music Assistant", MediaMonitor.currentState.source)
        assertEquals("", MediaMonitor.currentState.packageName)
        assertEquals("Dublin Portal", MediaMonitor.currentState.deviceName)
        assertEquals(65, MediaMonitor.currentState.volume)
        assertEquals(
            MediaMonitor.PlaybackOrigin.SENDSPIN,
            MediaMonitor.classifySource(MediaMonitor.currentState.source, MediaMonitor.currentState.packageName)
        )

        // Special non-JSON clear/idle payloads clear state cleanly
        assertTrue(MediaMonitor.updateFromExternalJson("clear"))
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals("", MediaMonitor.currentState.title)

        MediaMonitor.applyExternalMedia(isPlaying = true, title = "Track 2", source = "Music Assistant")
        assertTrue(MediaMonitor.currentState.isPlaying)
        MediaMonitor.applyExternalMedia(isPlaying = false, title = "")
        assertFalse(MediaMonitor.currentState.isPlaying)
        assertEquals("", MediaMonitor.currentState.title)
    }

    @Test
    fun sendspinStopClearsStaleNowPlayingAndNotifiesStateListeners() {
        assertEquals("Disabled", SendspinManager.formatStatusSummary(false, com.sendspin.protocol.ClientState.STREAMING, "MA"))
        assertEquals("Streaming • MA", SendspinManager.formatStatusSummary(true, com.sendspin.protocol.ClientState.STREAMING, "MA"))
        assertEquals("Connected", SendspinManager.formatStatusSummary(true, com.sendspin.protocol.ClientState.CLOCK_SYNCING, ""))
        assertEquals("Reconnecting…", SendspinManager.formatStatusSummary(true, com.sendspin.protocol.ClientState.ERROR, "MA"))

        MediaMonitor.update(
            isPlaying = true,
            title = "Nocturne",
            artist = "Chopin",
            source = "Sendspin",
            packageName = "com.portalhacks.frame",
        )
        assertTrue(MediaMonitor.currentState.isPlaying)

        var notified = 0
        val listener = object : SendspinManager.StateListener {
            override fun onSendspinStateChanged(
                connected: Boolean,
                state: com.sendspin.protocol.ClientState,
                serverName: String,
            ) {
                notified++
                assertFalse(connected)
            }
        }
        SendspinManager.addStateListener(listener)
        try {
            SendspinManager.stop()
            assertTrue(notified >= 2)
            assertFalse(MediaMonitor.currentState.isPlaying)
            assertEquals("", MediaMonitor.currentState.title)
        } finally {
            SendspinManager.removeStateListener(listener)
            MediaMonitor.clear()
        }
    }
}
