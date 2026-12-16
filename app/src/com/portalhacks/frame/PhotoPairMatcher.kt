package com.portalhacks.frame

/**
 * Pure Kotlin helper for 2-photo pairing in `pairs` mode.
 * Pairs two consecutive photos whose orientation is opposite the screen's
 * (portrait + portrait on landscape screens, landscape + landscape on portrait screens).
 */
object PhotoPairMatcher {

    @JvmStatic
    fun findPairIndex(
        items: List<Slide>,
        start: Int,
        pairsEnabled: Boolean,
        screenPortrait: Boolean,
    ): Int {
        if (!pairsEnabled || items.size < 2 || start < 0 || start >= items.size) {
            return -1
        }
        if (items[start].portrait == screenPortrait) {
            return -1 // already fills the screen on its own
        }
        val j = start + 1
        if (j >= items.size || items[j].portrait == screenPortrait) {
            return -1 // next can't pair (fills screen alone, or loop wrap)
        }
        return j
    }

    @JvmStatic
    fun nextStartIndex(start: Int, itemCount: Int, isPair: Boolean): Int {
        if (itemCount <= 0) return 0
        val n = start + if (isPair) 2 else 1
        return if (n >= itemCount) 0 else n
    }
}
