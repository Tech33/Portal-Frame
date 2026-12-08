package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoUpdateWorkerTest {

    @Test
    fun compactTelemetryFitsKeyValueHttpCeilingAcrossLongAndUnicodeInputs() {
        val aesKey = CryptoUtils.deriveAesKey("portalframe_family")
        val longName = "Living Room Grandma Frame 🖼️✨ Very Long Display Name"
        val longCity = "San Francisco Bay Area 🌍"
        val longDetail = "Downloading v1.6.51 failed: java.net.SocketTimeoutException while fetching https://github.com/saurabh-dublin/Portal-Frame/releases/download/v1.6.51/PortalFrame-release.apk"

        val encoded = AutoUpdateWorker.encodeCompactTelemetry(
            shortId = "A1B2C3D4E5F6",
            name = longName,
            city = longCity,
            version = "1.6.51",
            state = "error",
            progress = 0,
            battery = 87,
            charging = true,
            timestampMs = 1_796_762_200_123L,
            message = longDetail
        )

        val utf8Bytes = encoded.toByteArray(Charsets.UTF_8).size
        assertTrue(
            "Expected UTF-8 payload <= ${AutoUpdateWorker.MAX_TELEMETRY_PLAINTEXT_BYTES} bytes, got $utf8Bytes",
            utf8Bytes <= AutoUpdateWorker.MAX_TELEMETRY_PLAINTEXT_BYTES
        )

        val encHex = CryptoUtils.encrypt(encoded, aesKey)
        assertTrue("Expected encrypted hex <= 192 chars, got ${encHex.length}", encHex.length in 1..192)

        val dec = CryptoUtils.decrypt(encHex, aesKey)
        assertEquals(encoded, dec)

        val parsed = AutoUpdateWorker.parseCompactTelemetry(dec!!)
        assertNotNull(parsed)
        assertEquals("A1B2C3D4E5F6", parsed!!.shortId)
        assertEquals("error", parsed.state)
        assertEquals(87, parsed.battery)
        assertTrue(parsed.charging)
        assertEquals(1_796_762_200_000L, parsed.timestampMs)
    }

    @Test
    fun compactTelemetryRoundTripsAllStatesAndSanitizesDelimiters() {
        val aesKey = CryptoUtils.deriveAesKey("test_channel")
        val states = listOf(
            "idle",
            "waking",
            "up_to_date",
            "downloading",
            "verifying",
            "installing",
            "success",
            "error"
        )

        for ((idx, state) in states.withIndex()) {
            val encoded = AutoUpdateWorker.encodeCompactTelemetry(
                shortId = "p$idx",
                name = "Den|Frame\n1",
                city = "Dublin",
                version = "1.6.51",
                state = state,
                progress = (idx * 14).coerceAtMost(100),
                battery = if (idx == 0) -1 else 64,
                charging = idx % 2 == 0,
                timestampMs = 1_796_762_300_000L,
                message = "Step|$state\nok"
            )
            assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= AutoUpdateWorker.MAX_TELEMETRY_PLAINTEXT_BYTES)

            val encHex = CryptoUtils.encrypt(encoded, aesKey)
            assertTrue(encHex.length <= 192)
            val parsed = AutoUpdateWorker.parseCompactTelemetry(CryptoUtils.decrypt(encHex, aesKey)!!)
            assertNotNull("Failed to parse state $state", parsed)
            assertEquals(state, parsed!!.state)
            assertEquals("p$idx", parsed.shortId)
            assertEquals("Den/Frame 1", parsed.name)
            assertEquals("Dublin", parsed.city)
            assertEquals("1.6.51", parsed.version)
            assertEquals((idx * 14).coerceAtMost(100), parsed.progress)
            if (idx == 0) {
                assertEquals(-1, parsed.battery)
                assertFalse(parsed.charging)
            } else {
                assertEquals(64, parsed.battery)
                assertEquals(idx % 2 == 0, parsed.charging)
            }
            assertEquals("Step/$state ok", parsed.message)
        }
    }

    @Test
    fun parseCompactTelemetryRejectsMalformedOrUnknownState() {
        assertNull(AutoUpdateWorker.parseCompactTelemetry(""))
        assertNull(AutoUpdateWorker.parseCompactTelemetry("{\"state\":\"idle\"}"))
        assertNull(AutoUpdateWorker.parseCompactTelemetry("T|id|name|city|1.0|Z|50|90+|1700000000|bad"))
        assertNull(AutoUpdateWorker.parseCompactTelemetry("T|too|few|fields"))
    }
}
