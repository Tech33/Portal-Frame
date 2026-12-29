package com.portalhacks.frame

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Calendar
import java.util.Random
import java.util.TimeZone

/**
 * Pure-JVM + Robolectric tests for cycle-based non-repeating slideshow rotation:
 * - Zero duplicates before full cycle exhaustion (shuffle, fresh_mix, sequential)
 * - Persistence across reload, recreate, ACTION_RELOAD_SETTINGS, and app restarts
 * - Album additions, removals, complete album swaps, and multi-album isolation
 * - Empty and single-photo album safety
 * - Back/Previous navigation not corrupting unseen-cycle state
 * - autoTick resuming cursor persistence after Previous navigation
 * - On This Day promotion not shifting already-shown slides across cursor
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class ShuffleCycleRotationTest {

    private fun prefs(): SharedPreferences =
        RuntimeEnvironment.getApplication()
            .getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
            .also { it.edit().clear().commit() }

    private fun slides(prefix: String, count: Int, baseTimeMs: Long = 1_700_000_000_000L): List<Slide> =
        (0 until count).map { i ->
            Slide("$prefix/p$i.jpg", null, timeMs = baseTimeMs + i * 86_400_000L)
        }

    // ---------------------------------------------------------------- ShuffleDeckStore (unit)

    @Test
    fun `shuffle mode visits every photo once with zero duplicates before repeating`() {
        val album = slides("https://example.com/a", 25)
        val deck1 = ShuffleDeckStore.reconcileDeck(
            persistedIds = emptyList(),
            persistedCursor = 0,
            currentSlides = album,
            random = Random(7L),
            shuffleNewItems = true,
        )
        assertEquals(25, deck1.ids.size)
        assertEquals(25, deck1.ids.toSet().size)
        assertEquals(0, deck1.cursor)

        // Exhaust entire cycle and verify wrap-around builds a fresh permutation without immediate repeat
        val lastId = deck1.ids.last()
        val deck2 = ShuffleDeckStore.reconcileDeck(
            persistedIds = deck1.ids,
            persistedCursor = deck1.ids.size,
            currentSlides = album,
            random = Random(99L),
            lastShownId = lastId,
            shuffleNewItems = true,
        )
        assertEquals(25, deck2.ids.size)
        assertEquals(25, deck2.ids.toSet().size)
        assertEquals(0, deck2.cursor)
        assertNotEquals("Fresh cycle must not immediately repeat last shown photo", lastId, deck2.ids.first())
    }

    @Test
    fun `sequential mode visits every photo in deterministic order and wraps cleanly to index 0`() {
        val album = slides("https://example.com/seq", 10)
        val deck1 = ShuffleDeckStore.reconcileDeck(
            persistedIds = emptyList(),
            persistedCursor = 0,
            currentSlides = album,
            shuffleNewItems = false,
            avoidLastShownRepeat = false,
        )
        assertEquals(album.map { it.id }, deck1.ids)
        assertEquals(0, deck1.cursor)

        // Restart mid-cycle after viewing 4 photos
        val deckMid = ShuffleDeckStore.reconcileDeck(
            persistedIds = deck1.ids,
            persistedCursor = 4,
            currentSlides = album,
            shuffleNewItems = false,
            avoidLastShownRepeat = false,
        )
        assertEquals(album.map { it.id }, deckMid.ids)
        assertEquals(4, deckMid.cursor)
        assertEquals(album.drop(4).map { it.id }, deckMid.remainingIds())

        // Exhaust cycle -> cleanly resets to index 0 in exact canonical order
        val deckWrap = ShuffleDeckStore.reconcileDeck(
            persistedIds = deck1.ids,
            persistedCursor = 10,
            currentSlides = album,
            lastShownId = album.last().id,
            shuffleNewItems = false,
            avoidLastShownRepeat = false,
        )
        assertEquals(album.map { it.id }, deckWrap.ids)
        assertEquals(0, deckWrap.cursor)
    }

    @Test
    fun `album additions keep unseen photos in current cycle without re-showing seen photos`() {
        val initial = slides("https://example.com/mut", 10)
        val deck1 = ShuffleDeckStore.reconcileDeck(
            persistedIds = emptyList(),
            persistedCursor = 0,
            currentSlides = initial,
            random = Random(11L),
            shuffleNewItems = true,
        )
        val shown = deck1.ids.take(4).toSet()
        val added = slides("https://example.com/new", 3)
        val updated = initial + added

        val reconciled = ShuffleDeckStore.reconcileDeck(
            persistedIds = deck1.ids,
            persistedCursor = 4,
            currentSlides = updated,
            random = Random(12L),
            shuffleNewItems = true,
        )
        val remaining = reconciled.remainingIds()
        assertEquals(6 + 3, remaining.size)
        assertEquals(9, remaining.toSet().size)
        assertTrue("No already-shown photo may re-enter remaining deck", remaining.none { it in shown })
        assertTrue("All newly added photos must appear in remaining cycle", added.all { it.id in remaining })
    }

    @Test
    fun `sequential album additions keep unseen photos ahead of cursor in deterministic order`() {
        val initial = slides("https://example.com/seqmut", 5)
        val deck1 = ShuffleDeckStore.reconcileDeck(
            persistedIds = emptyList(),
            persistedCursor = 0,
            currentSlides = initial,
            shuffleNewItems = false,
        )
        val added = slides("https://example.com/seqnew", 2)
        val updated = initial + added

        val reconciled = ShuffleDeckStore.reconcileDeck(
            persistedIds = deck1.ids,
            persistedCursor = 2,
            currentSlides = updated,
            shuffleNewItems = false,
        )
        assertEquals(2, reconciled.cursor)
        assertEquals(
            listOf(
                initial[2].id,
                initial[3].id,
                initial[4].id,
                added[0].id,
                added[1].id,
            ),
            reconciled.remainingIds(),
        )
    }

    @Test
    fun `album removals prune stale ids and preserve cursor alignment`() {
        val initial = slides("https://example.com/rm", 8)
        val deck1 = ShuffleDeckStore.reconcileDeck(
            persistedIds = emptyList(),
            persistedCursor = 0,
            currentSlides = initial,
            random = Random(21L),
            shuffleNewItems = true,
        )
        // Remove 1 already-shown photo (index 0) and 2 unseen photos (indices 5, 7)
        val removed = setOf(deck1.ids[0], deck1.ids[5], deck1.ids[7])
        val kept = initial.filterNot { it.id in removed }

        val reconciled = ShuffleDeckStore.reconcileDeck(
            persistedIds = deck1.ids,
            persistedCursor = 3,
            currentSlides = kept,
            random = Random(22L),
            shuffleNewItems = true,
        )
        assertEquals(2, reconciled.cursor) // 3 shown minus 1 removed shown = 2
        assertEquals(5, reconciled.ids.size)
        assertTrue("Removed IDs must be pruned", reconciled.ids.none { it in removed })
        assertEquals(3, reconciled.remainingIds().size)
    }

    @Test
    fun `complete album replacement starts a fresh full cycle`() {
        val albumA = slides("https://example.com/albumA", 6)
        val albumB = slides("https://example.com/albumB", 5)

        val deckA = ShuffleDeckStore.reconcileDeck(emptyList(), 0, albumA, random = Random(1L))
        val deckB = ShuffleDeckStore.reconcileDeck(
            persistedIds = deckA.ids,
            persistedCursor = 3,
            currentSlides = albumB,
            random = Random(2L),
        )
        assertEquals(0, deckB.cursor)
        assertEquals(albumB.map { it.id }.toSet(), deckB.ids.toSet())
    }

    @Test
    fun `empty and single-photo albums are handled safely`() {
        val empty = ShuffleDeckStore.reconcileDeck(
            persistedIds = listOf("old1"),
            persistedCursor = 1,
            currentSlides = emptyList(),
        )
        assertTrue(empty.ids.isEmpty())
        assertEquals(0, empty.cursor)

        val single = listOf(Slide("https://example.com/only.jpg", null))
        val d1 = ShuffleDeckStore.reconcileDeck(emptyList(), 0, single, lastShownId = single[0].id)
        assertEquals(listOf(single[0].id), d1.ids)
        assertEquals(0, d1.cursor)

        val d2 = ShuffleDeckStore.reconcileDeck(d1.ids, 1, single, lastShownId = single[0].id)
        assertEquals(listOf(single[0].id), d2.ids)
        assertEquals(0, d2.cursor)
    }

    @Test
    fun `removeId decrements cursor when removing a shown item and keeps cursor for unseen item`() {
        val state = ShuffleDeckStore.DeckState(listOf("a", "b", "c", "d"), cursor = 2, signature = "sig")
        val rmShown = ShuffleDeckStore.removeId(state, "a")
        assertEquals(listOf("b", "c", "d"), rmShown.ids)
        assertEquals(1, rmShown.cursor)

        val rmUnseen = ShuffleDeckStore.removeId(state, "d")
        assertEquals(listOf("a", "b", "c"), rmUnseen.ids)
        assertEquals(2, rmUnseen.cursor)
    }

    @Test
    fun `persisted deck keys isolate different albums and modes`() {
        val p = prefs()
        val keyA = ShuffleDeckStore.buildDeckKey("shuffle", listOf("https://photos.app.goo.gl/A"))
        val keyB = ShuffleDeckStore.buildDeckKey("shuffle", listOf("https://photos.app.goo.gl/B"))
        val keySeqA = ShuffleDeckStore.buildDeckKey("sequential", listOf("https://photos.app.goo.gl/A"))

        assertNotEquals(keyA, keyB)
        assertNotEquals(keyA, keySeqA)

        val stateA = ShuffleDeckStore.DeckState(listOf("a1", "a2", "a3"), 2, "sigA")
        val stateB = ShuffleDeckStore.DeckState(listOf("b1", "b2"), 1, "sigB")
        ShuffleDeckStore.saveDeck(p, keyA, stateA)
        ShuffleDeckStore.saveDeck(p, keyB, stateB)

        assertEquals(stateA, ShuffleDeckStore.loadDeck(p, keyA))
        assertEquals(stateB, ShuffleDeckStore.loadDeck(p, keyB))
    }

    @Test
    fun `albumSignature is order-independent and changes on membership mutation`() {
        val a = slides("https://example.com/sig", 4)
        assertEquals(ShuffleDeckStore.albumSignature(a), ShuffleDeckStore.albumSignature(a.reversed()))
        assertNotEquals(ShuffleDeckStore.albumSignature(a), ShuffleDeckStore.albumSignature(a.drop(1)))
    }

    // ---------------------------------------------------------------- SlideshowController (Robolectric)

    private fun newController(p: SharedPreferences): SlideshowController {
        val ctx = RuntimeEnvironment.getApplication()
        val root = android.widget.FrameLayout(ctx)
        return SlideshowController(ctx, root, ImageLoader(ctx))
    }

    @Suppress("UNCHECKED_CAST")
    private fun getItems(c: SlideshowController): List<Slide> {
        val f = SlideshowController::class.java.getDeclaredField("items")
        f.isAccessible = true
        return (f.get(c) as List<Slide>).toList()
    }

    private fun getIndex(c: SlideshowController): Int {
        val f = SlideshowController::class.java.getDeclaredField("index")
        f.isAccessible = true
        return f.getInt(c)
    }

    private fun setIndex(c: SlideshowController, idx: Int) {
        val f = SlideshowController::class.java.getDeclaredField("index")
        f.isAccessible = true
        f.setInt(c, idx)
    }

    private fun getIsNavigatingHistory(c: SlideshowController): Boolean {
        val f = SlideshowController::class.java.getDeclaredField("isNavigatingHistory")
        f.isAccessible = true
        return f.getBoolean(c)
    }

    private fun getActiveDeckKey(c: SlideshowController): String? {
        val f = SlideshowController::class.java.getDeclaredField("activeAlbumDeckKey")
        f.isAccessible = true
        return f.get(c) as String?
    }

    private fun invokeNoteShown(c: SlideshowController, i: Int, pairIdx: Int = -1) {
        val m = SlideshowController::class.java.getDeclaredMethod("noteShown", Int::class.java, Int::class.java)
        m.isAccessible = true
        m.invoke(c, i, pairIdx)
    }

    private fun invokeAutoTick(c: SlideshowController) {
        val f = SlideshowController::class.java.getDeclaredField("autoTick")
        f.isAccessible = true
        (f.get(c) as Runnable).run()
    }

    @Test
    fun `controller persists sequential cursor across recreation and ACTION_RELOAD_SETTINGS`() {
        val p = prefs()
        val albumUrl = "https://photos.app.goo.gl/SeqPersist1"
        Albums.add(p, albumUrl)
        Albums.setEnabled(p, albumUrl, true)
        p.edit()
            .putBoolean(ConfigReceiver.KEY_SHUFFLE, false)
            .putBoolean(ConfigReceiver.KEY_RECENT_FIRST, false)
            .putBoolean(ConfigReceiver.KEY_ON_THIS_DAY, false)
            .putBoolean(ConfigReceiver.KEY_SYNC_PORTALS, false)
            .commit()

        val album = slides("https://example.com/seqc", 6)
        val c1 = newController(p)
        c1.setItems(album)
        assertEquals(0, getIndex(c1))
        invokeNoteShown(c1, 0)
        invokeNoteShown(c1, 1)
        invokeNoteShown(c1, 2)

        val deckKey = getActiveDeckKey(c1)!!
        assertEquals(3, ShuffleDeckStore.loadDeck(p, deckKey).cursor)

        // Simulate reload settings -> cursor stays intact
        c1.reloadSettings()
        assertEquals(3, ShuffleDeckStore.loadDeck(p, deckKey).cursor)

        // Simulate activity recreation / process restart
        val c2 = newController(p)
        c2.setItems(album)
        assertEquals("Restart must resume at index 3 instead of resetting to 0", 3, getIndex(c2))
        assertEquals(album.map { it.id }, getItems(c2).map { it.id })
    }

    @Test
    fun `previous navigation at index 0 does not mark entire deck exhausted`() {
        val p = prefs()
        val albumUrl = "https://photos.app.goo.gl/PrevSafe1"
        Albums.add(p, albumUrl)
        Albums.setEnabled(p, albumUrl, true)
        p.edit()
            .putBoolean(ConfigReceiver.KEY_SHUFFLE, true)
            .putBoolean(ConfigReceiver.KEY_ON_THIS_DAY, false)
            .putBoolean(ConfigReceiver.KEY_SYNC_PORTALS, false)
            .commit()

        val album = slides("https://example.com/prev", 8)
        val c = newController(p)
        c.setItems(album)
        val deckKey = getActiveDeckKey(c)!!
        invokeNoteShown(c, 0)
        assertEquals(1, ShuffleDeckStore.loadDeck(p, deckKey).cursor)

        // Press Previous from index 0 (wraps visually to index 7)
        c.showPrevious()
        assertTrue("Previous wrap must set isNavigatingHistory=true", getIsNavigatingHistory(c))
        // Simulate load completing and calling noteShown(7)
        invokeNoteShown(c, 7)
        assertEquals(
            "Cursor must remain 1 instead of jumping to 8 (exhausted)",
            1,
            ShuffleDeckStore.loadDeck(p, deckKey).cursor,
        )
    }

    @Test
    fun `autoTick after showPrevious resumes cursor persistence properly`() {
        val p = prefs()
        val albumUrl = "https://photos.app.goo.gl/AutoTickAfterPrev"
        Albums.add(p, albumUrl)
        Albums.setEnabled(p, albumUrl, true)
        p.edit()
            .putBoolean(ConfigReceiver.KEY_SHUFFLE, false)
            .putBoolean(ConfigReceiver.KEY_RECENT_FIRST, false)
            .putBoolean(ConfigReceiver.KEY_ON_THIS_DAY, false)
            .putBoolean(ConfigReceiver.KEY_SYNC_PORTALS, false)
            .commit()

        val album = slides("https://example.com/atp", 6)
        val c = newController(p)
        c.setItems(album)
        val deckKey = getActiveDeckKey(c)!!
        invokeNoteShown(c, 0)
        setIndex(c, 1)
        invokeNoteShown(c, 1)
        assertEquals(2, ShuffleDeckStore.loadDeck(p, deckKey).cursor)

        // Go back once (sets isNavigatingHistory=true, pushes 1 to forwardHistory)
        c.showPrevious()
        setIndex(c, 0)
        invokeNoteShown(c, 0)
        assertTrue(getIsNavigatingHistory(c))

        // First autoTick walks forward through forwardHistory (index 1)
        invokeAutoTick(c)
        setIndex(c, 1)
        invokeNoteShown(c, 1)

        // Next autoTick exits history mode and advances to index 2 -> MUST persist cursor = 3
        invokeAutoTick(c)
        assertFalse("autoTick must clear isNavigatingHistory once forwardHistory is empty", getIsNavigatingHistory(c))
        setIndex(c, 2)
        invokeNoteShown(c, 2)
        assertEquals(3, ShuffleDeckStore.loadDeck(p, deckKey).cursor)
    }

    @Test
    fun `onThisDay does not shift already-shown slides back across cursor mid-cycle`() {
        val p = prefs()
        val albumUrl = "https://photos.app.goo.gl/OTD1"
        Albums.add(p, albumUrl)
        Albums.setEnabled(p, albumUrl, true)
        p.edit()
            .putBoolean(ConfigReceiver.KEY_SHUFFLE, true)
            .putBoolean(ConfigReceiver.KEY_ON_THIS_DAY, true)
            .putBoolean(ConfigReceiver.KEY_SYNC_PORTALS, false)
            .commit()

        val now = Calendar.getInstance()
        val memoryCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(Calendar.YEAR, now.get(Calendar.YEAR) - 2)
            set(Calendar.MONTH, now.get(Calendar.MONTH))
            set(Calendar.DAY_OF_MONTH, now.get(Calendar.DAY_OF_MONTH))
        }
        val album = (0 until 10).map { i ->
            val ts = if (i == 9) memoryCal.timeInMillis else 1_700_000_000_000L + i * 86_400_000L
            Slide("https://example.com/otd$i.jpg", null, timeMs = ts)
        }

        val c1 = newController(p)
        c1.setItems(album)
        val firstCycleOrder = getItems(c1).map { it.id }
        val shownBeforeRestart = firstCycleOrder.take(4).toSet()
        for (i in 0..3) invokeNoteShown(c1, i)

        // Recreate controller mid-cycle with onThisDay still enabled
        val c2 = newController(p)
        c2.setItems(album)
        assertEquals(4, getIndex(c2))
        assertEquals("Mid-cycle order must remain identical to persisted deck", firstCycleOrder, getItems(c2).map { it.id })
        val remaining = getItems(c2).drop(getIndex(c2)).map { it.id }
        assertTrue("Already-shown slides must not reappear after cursor", remaining.none { it in shownBeforeRestart })
    }

    @Test
    fun `hideCurrentPhoto removes snoozed id from persisted deck and adjusts cursor`() {
        val p = prefs()
        val albumUrl = "https://photos.app.goo.gl/HideDeck1"
        Albums.add(p, albumUrl)
        Albums.setEnabled(p, albumUrl, true)
        p.edit()
            .putBoolean(ConfigReceiver.KEY_SHUFFLE, false)
            .putBoolean(ConfigReceiver.KEY_RECENT_FIRST, false)
            .putBoolean(ConfigReceiver.KEY_ON_THIS_DAY, false)
            .putBoolean(ConfigReceiver.KEY_SYNC_PORTALS, false)
            .commit()

        val album = slides("https://example.com/hd", 5)
        val c = newController(p)
        c.setItems(album)
        val deckKey = getActiveDeckKey(c)!!
        invokeNoteShown(c, 0)
        setIndex(c, 1)
        invokeNoteShown(c, 1)
        assertEquals(2, ShuffleDeckStore.loadDeck(p, deckKey).cursor)

        val hidden = c.hideCurrentPhoto(durationDays = 30)
        assertEquals(album[1].id, hidden)
        val after = ShuffleDeckStore.loadDeck(p, deckKey)
        assertFalse(after.ids.contains(album[1].id))
        assertEquals(4, after.ids.size)
        assertEquals(1, after.cursor)
        assertEquals("Next displayed index must stay at 1 (no skipped slide)", 1, getIndex(c))
        assertEquals(album[2].id, getItems(c)[getIndex(c)].id)
    }
}
