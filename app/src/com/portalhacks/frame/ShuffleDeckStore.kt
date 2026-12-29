package com.portalhacks.frame

import android.content.SharedPreferences
import org.json.JSONArray
import java.security.MessageDigest
import java.util.Random

/**
 * Persists a true Fisher-Yates no-repeat shuffle deck (or deterministic sequential cursor)
 * and playback position in [SharedPreferences] so every photo in the active album/playlist
 * is visited once per cycle before repeating — even across app restarts, activity recreation,
 * `ACTION_RELOAD_SETTINGS`, and 5-minute album refreshes.
 */
internal object ShuffleDeckStore {

    private const val KEY_PREFIX_IDS = "shuffle_deck_ids_"
    private const val KEY_PREFIX_CURSOR = "shuffle_deck_cursor_"
    private const val KEY_PREFIX_SIGNATURE = "shuffle_deck_sig_"

    data class DeckState(
        val ids: List<String>,
        val cursor: Int,
        val signature: String = "",
    ) {
        fun remainingIds(): List<String> =
            if (cursor >= ids.size) emptyList() else ids.subList(cursor.coerceAtLeast(0), ids.size)
    }

    /** Computes a stable, order-independent digest of the unique slide IDs in [slides]. */
    @JvmStatic
    fun albumSignature(slides: List<Slide>): String {
        if (slides.isEmpty()) return "empty"
        val sortedIds = slides.map { it.id }.distinct().sorted()
        val md = MessageDigest.getInstance("SHA-256")
        for (id in sortedIds) {
            md.update(id.toByteArray(Charsets.UTF_8))
            md.update(0)
        }
        val digest = md.digest()
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xFF
            if (b < 0x10) sb.append('0')
            sb.append(b.toString(16))
        }
        return sb.toString()
    }

    /** Builds a stable SharedPreferences key suffix scoped to mode + album set + showcase filter. */
    @JvmStatic
    fun buildDeckKey(
        mode: String,
        albumUrls: List<String>,
        showcaseMode: String = "all",
        showcaseLocation: String = "",
    ): String {
        val base = if (albumUrls.isEmpty()) {
            "bundled"
        } else {
            val normalized = albumUrls.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
            val md = MessageDigest.getInstance("SHA-256")
            for (u in normalized) {
                md.update(u.toByteArray(Charsets.UTF_8))
                md.update(0)
            }
            val normMode = showcaseMode.trim().lowercase()
            if (normMode.isNotEmpty() && normMode != "all") {
                md.update("|mode=".toByteArray(Charsets.UTF_8))
                md.update(normMode.toByteArray(Charsets.UTF_8))
                if (showcaseLocation.isNotBlank()) {
                    md.update("|loc=".toByteArray(Charsets.UTF_8))
                    md.update(showcaseLocation.trim().lowercase().toByteArray(Charsets.UTF_8))
                }
            }
            val digest = md.digest()
            buildString(12) {
                for (i in 0 until 6) {
                    val b = digest[i].toInt() and 0xFF
                    if (b < 0x10) append('0')
                    append(b.toString(16))
                }
            }
        }
        return "${mode}_$base"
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
     *   [currentSlides], preserves their exact order and keeps any newly added slides in the
     *   remaining portion (shuffled in when [shuffleNewItems] is true, or ordered canonically
     *   when false).
     * - If the persisted deck is empty, has zero overlap with [currentSlides], or is exhausted,
     *   builds a fresh deck using [freshOrderProvider] (defaults to a Fisher-Yates shuffle when
     *   [shuffleNewItems] is true, or the canonical order of [currentSlides] when false),
     *   avoiding repeating [lastShownId] at index 0 when [avoidLastShownRepeat] is true and
     *   there are at least 2 slides.
     */
    @JvmStatic
    @JvmOverloads
    fun reconcileDeck(
        persistedIds: List<String>,
        persistedCursor: Int,
        currentSlides: List<Slide>,
        random: Random = Random(),
        lastShownId: String? = null,
        freshOrderProvider: ((List<Slide>, Random) -> List<String>)? = null,
        shuffleNewItems: Boolean = true,
        avoidLastShownRepeat: Boolean = shuffleNewItems,
    ): DeckState {
        if (currentSlides.isEmpty()) return DeckState(emptyList(), 0, albumSignature(currentSlides))
        val sig = albumSignature(currentSlides)
        val currentIdSet = HashSet<String>(currentSlides.size * 2)
        val canonicalIds = ArrayList<String>(currentSlides.size)
        for (s in currentSlides) {
            if (currentIdSet.add(s.id)) {
                canonicalIds.add(s.id)
            }
        }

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
            for (id in canonicalIds) {
                if (seenInDeck.add(id)) {
                    newIds.add(id)
                }
            }
            if (shuffleNewItems) {
                fisherYatesShuffle(newIds, random)
                for (newId in newIds) {
                    val pos = if (keptRemaining.isEmpty()) 0 else random.nextInt(keptRemaining.size + 1)
                    keptRemaining.add(pos, newId)
                }
                val merged = ArrayList<String>(keptShown.size + keptRemaining.size)
                merged.addAll(keptShown)
                merged.addAll(keptRemaining)
                return DeckState(merged, keptShown.size, sig)
            } else {
                // Deterministic sequential mode: keep already-shown items behind the cursor and
                // keep all unseen items (including newly added ones) in canonical order ahead.
                val shownSet = HashSet<String>(keptShown)
                val orderedRemaining = ArrayList<String>(canonicalIds.size - shownSet.size)
                for (id in canonicalIds) {
                    if (id !in shownSet) orderedRemaining.add(id)
                }
                val merged = ArrayList<String>(keptShown.size + orderedRemaining.size)
                merged.addAll(keptShown)
                merged.addAll(orderedRemaining)
                return DeckState(merged, keptShown.size, sig)
            }
        }

        // Deck is empty, album completely changed, or cycle exhausted: build a fresh full-album deck.
        val fresh = if (freshOrderProvider != null) {
            freshOrderProvider(currentSlides, random).distinct().toMutableList().also { list ->
                val inFresh = HashSet(list)
                for (id in canonicalIds) {
                    if (inFresh.add(id)) list.add(id)
                }
            }
        } else if (shuffleNewItems) {
            canonicalIds.toMutableList().also {
                fisherYatesShuffle(it, random)
            }
        } else {
            canonicalIds.toMutableList()
        }
        if (avoidLastShownRepeat && fresh.size > 1 && lastShownId != null && fresh[0] == lastShownId) {
            val swapIdx = 1 + random.nextInt(fresh.size - 1)
            val tmp = fresh[0]
            fresh[0] = fresh[swapIdx]
            fresh[swapIdx] = tmp
        }
        return DeckState(fresh, 0, sig)
    }

    /** Removes [removedId] from [state], decrementing cursor if it lay before the cursor. */
    @JvmStatic
    fun removeId(state: DeckState, removedId: String): DeckState {
        if (state.ids.isEmpty()) return state
        val idx = state.ids.indexOf(removedId)
        if (idx < 0) return state
        val updated = state.ids.toMutableList()
        updated.removeAt(idx)
        val newCursor = if (idx < state.cursor) (state.cursor - 1).coerceAtLeast(0) else state.cursor.coerceAtMost(updated.size)
        return DeckState(updated, newCursor, state.signature)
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
        val sig = prefs.getString(KEY_PREFIX_SIGNATURE + deckName, "") ?: ""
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
        return DeckState(ids, cursor.coerceIn(0, ids.size), sig)
    }

    fun saveDeck(prefs: SharedPreferences, deckName: String, state: DeckState) {
        val arr = JSONArray()
        for (id in state.ids) arr.put(id)
        prefs.edit()
            .putString(KEY_PREFIX_IDS + deckName, arr.toString())
            .putInt(KEY_PREFIX_CURSOR + deckName, state.cursor.coerceIn(0, state.ids.size))
            .putString(KEY_PREFIX_SIGNATURE + deckName, state.signature)
            .apply()
    }

    fun saveCursor(prefs: SharedPreferences, deckName: String, cursor: Int) {
        prefs.edit()
            .putInt(KEY_PREFIX_CURSOR + deckName, cursor.coerceAtLeast(0))
            .apply()
    }

    fun clearDeck(prefs: SharedPreferences, deckName: String) {
        prefs.edit()
            .remove(KEY_PREFIX_IDS + deckName)
            .remove(KEY_PREFIX_CURSOR + deckName)
            .remove(KEY_PREFIX_SIGNATURE + deckName)
            .apply()
    }
}
