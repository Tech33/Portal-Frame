package com.portalhacks.frame

import android.content.SharedPreferences
import org.json.JSONArray
import java.util.Random

/**
 * Persists a true Fisher-Yates no-repeat shuffle deck and playback cursor in [SharedPreferences]
 * so Standard Shuffle and Fresh Mix visit 100% of cached photos before repeating, even across
 * app restarts and 5-minute album refreshes.
 */
internal object ShuffleDeckStore {

    private const val KEY_PREFIX_IDS = "shuffle_deck_ids_"
    private const val KEY_PREFIX_CURSOR = "shuffle_deck_cursor_"

    data class DeckState(
        val ids: List<String>,
        val cursor: Int,
    ) {
        fun remainingIds(): List<String> =
            if (cursor >= ids.size) emptyList() else ids.subList(cursor.coerceAtLeast(0), ids.size)
    }

    /** In-place Fisher-Yates shuffle. */
    @JvmStatic
    fun <T> fisherYatesShuffle(list: MutableList<T>, random: Random = Random()) {
        for (i in list.size - 1 downTo 1) {
            val j = random.nextInt(i + 1)
            if (i != j) {
                val tmp = list[i]
                list[i] = list[j]
                list[j] = tmp
            }
        }
    }

    /**
     * Reconciles a persisted deck + cursor against [currentSlides].
     * - If there are unshown IDs remaining from [persistedCursor] onward that still exist in
     *   [currentSlides], preserves their exact order and inserts any newly added slides into
     *   the remaining portion.
     * - If the persisted deck is empty or exhausted, builds a fresh deck using [freshOrderProvider]
     *   (defaults to a Fisher-Yates shuffle of all [currentSlides] IDs), avoiding repeating
     *   [lastShownId] at index 0 when possible.
     */
    @JvmStatic
    fun reconcileDeck(
        persistedIds: List<String>,
        persistedCursor: Int,
        currentSlides: List<Slide>,
        random: Random = Random(),
        lastShownId: String? = null,
        freshOrderProvider: ((List<Slide>, Random) -> List<String>)? = null,
    ): DeckState {
        if (currentSlides.isEmpty()) return DeckState(emptyList(), 0)
        val currentIdSet = HashSet<String>(currentSlides.size * 2)
        for (s in currentSlides) currentIdSet.add(s.id)

        val safeCursor = persistedCursor.coerceIn(0, persistedIds.size)
        val seenInDeck = HashSet<String>(persistedIds.size * 2)
        val keptShown = ArrayList<String>(safeCursor)
        for (i in 0 until safeCursor) {
            val id = persistedIds[i]
            if (id in currentIdSet && seenInDeck.add(id)) {
                keptShown.add(id)
            }
        }
        val keptRemaining = ArrayList<String>((persistedIds.size - safeCursor).coerceAtLeast(0))
        for (i in safeCursor until persistedIds.size) {
            val id = persistedIds[i]
            if (id in currentIdSet && seenInDeck.add(id)) {
                keptRemaining.add(id)
            }
        }

        if (keptRemaining.isNotEmpty()) {
            val newIds = ArrayList<String>()
            for (s in currentSlides) {
                if (seenInDeck.add(s.id)) {
                    newIds.add(s.id)
                }
            }
            fisherYatesShuffle(newIds, random)
            for (newId in newIds) {
                val pos = if (keptRemaining.isEmpty()) 0 else random.nextInt(keptRemaining.size + 1)
                keptRemaining.add(pos, newId)
            }
            val merged = ArrayList<String>(keptShown.size + keptRemaining.size)
            merged.addAll(keptShown)
            merged.addAll(keptRemaining)
            return DeckState(merged, keptShown.size)
        }

        // Deck is empty or exhausted: generate a fresh full-album deck.
        val fresh = if (freshOrderProvider != null) {
            freshOrderProvider(currentSlides, random).toMutableList()
        } else {
            currentSlides.map { it.id }.distinct().toMutableList().also {
                fisherYatesShuffle(it, random)
            }
        }
        if (fresh.size > 1 && lastShownId != null && fresh[0] == lastShownId) {
            val swapIdx = 1 + random.nextInt(fresh.size - 1)
            val tmp = fresh[0]
            fresh[0] = fresh[swapIdx]
            fresh[swapIdx] = tmp
        }
        return DeckState(fresh, 0)
    }

    /** Orders [slides] to match [deckIds], appending any missing slides at the end. */
    @JvmStatic
    fun orderSlidesByDeck(slides: List<Slide>, deckIds: List<String>): List<Slide> {
        if (slides.isEmpty() || deckIds.isEmpty()) return slides
        val byId = LinkedHashMap<String, Slide>(slides.size * 2)
        for (s in slides) {
            byId.putIfAbsent(s.id, s)
        }
        val ordered = ArrayList<Slide>(slides.size)
        val used = HashSet<String>(slides.size * 2)
        for (id in deckIds) {
            val slide = byId[id]
            if (slide != null && used.add(id)) {
                ordered.add(slide)
            }
        }
        for (s in slides) {
            if (used.add(s.id)) {
                ordered.add(s)
            }
        }
        return ordered
    }

    fun loadDeck(prefs: SharedPreferences, deckName: String): DeckState {
        val raw = prefs.getString(KEY_PREFIX_IDS + deckName, null) ?: return DeckState(emptyList(), 0)
        val cursor = prefs.getInt(KEY_PREFIX_CURSOR + deckName, 0)
        val ids = try {
            val arr = JSONArray(raw)
            ArrayList<String>(arr.length()).apply {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "")
                    if (s.isNotEmpty()) add(s)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
        return DeckState(ids, cursor.coerceIn(0, ids.size))
    }

    fun saveDeck(prefs: SharedPreferences, deckName: String, state: DeckState) {
        val arr = JSONArray()
        for (id in state.ids) arr.put(id)
        prefs.edit()
            .putString(KEY_PREFIX_IDS + deckName, arr.toString())
            .putInt(KEY_PREFIX_CURSOR + deckName, state.cursor.coerceIn(0, state.ids.size))
            .apply()
    }

    fun saveCursor(prefs: SharedPreferences, deckName: String, cursor: Int) {
        prefs.edit()
            .putInt(KEY_PREFIX_CURSOR + deckName, cursor.coerceAtLeast(0))
            .apply()
    }
}
