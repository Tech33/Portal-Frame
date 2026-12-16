package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncConfigAndShuffleTest {

    @Test
    fun `parseSyncConfigParams extracts delay, mode, and pairs from pipe params`() {
        val parsed = CloudRelayPoller.parseSyncConfigParams(
            "#setalbum:https://photos.app.goo.gl/abc|delay=15000|mode=fresh_mix|pairs=true"
        )
        assertEquals(15000L, parsed.delayMs)
        assertEquals("fresh_mix", parsed.showcaseMode)
        assertEquals(true, parsed.pairs)
    }

    @Test
    fun `computeSyncedPermutation is identical regardless of input album fetch order`() {
        val a = Slide("id_a", null)
        val b = Slide("id_b", null)
        val c = Slide("id_c", null)
        val d = Slide("id_d", null)

        val order1 = listOf(a, b, c, d)
        val order2 = listOf(d, b, a, c)

        val perm1 = SlideshowController.computeSyncedPermutation(order1, shuffle = true, epochDay = 20400L)
        val perm2 = SlideshowController.computeSyncedPermutation(order2, shuffle = true, epochDay = 20400L)

        assertEquals(perm1.map { it.id }, perm2.map { it.id })
    }
}
