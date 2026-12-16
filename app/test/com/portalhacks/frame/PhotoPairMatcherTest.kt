package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoPairMatcherTest {

    @Test
    fun `pairs two portrait photos on landscape screen`() {
        val items = listOf(
            Slide("p1", null, portrait = true),
            Slide("p2", null, portrait = true),
            Slide("l1", null, portrait = false),
        )
        assertEquals(1, PhotoPairMatcher.findPairIndex(items, 0, pairsEnabled = true, screenPortrait = false))
        assertEquals(-1, PhotoPairMatcher.findPairIndex(items, 2, pairsEnabled = true, screenPortrait = false))
        assertEquals(2, PhotoPairMatcher.nextStartIndex(0, items.size, isPair = true))
        assertEquals(0, PhotoPairMatcher.nextStartIndex(2, items.size, isPair = false))
    }

    @Test
    fun `does not pair when orientation matches screen or pairs disabled`() {
        val items = listOf(
            Slide("l1", null, portrait = false),
            Slide("l2", null, portrait = false),
        )
        assertEquals(-1, PhotoPairMatcher.findPairIndex(items, 0, pairsEnabled = true, screenPortrait = false))
        assertEquals(1, PhotoPairMatcher.findPairIndex(items, 0, pairsEnabled = true, screenPortrait = true))
        assertEquals(-1, PhotoPairMatcher.findPairIndex(items, 0, pairsEnabled = false, screenPortrait = true))
    }

    @Test
    fun `does not pair across end of list`() {
        val items = listOf(
            Slide("l1", null, portrait = false),
            Slide("p1", null, portrait = true),
        )
        assertEquals(-1, PhotoPairMatcher.findPairIndex(items, 1, pairsEnabled = true, screenPortrait = false))
    }
}
