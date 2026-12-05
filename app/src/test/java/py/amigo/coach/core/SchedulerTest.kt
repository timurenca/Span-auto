package py.amigo.coach.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SchedulerTest {
    private val day = 24 * 60 * 60 * 1000L
    private var clock = 1_000_000L
    private fun items(n: Int) = (1..n).map { Item("p$it", Kind.PHRASE, "t", "ru$it", mapOf(Lang.ES to "es$it")) }

    @Test
    fun newItemsComeInFileOrderFirstAsRepeat() {
        val s = Scheduler(items(10), Progress()) { clock }
        val first = s.next()!!
        assertEquals("p1", first.item.id)
        assertEquals(Stage.REPEAT, first.stage)
        assertTrue(first.isNew)
    }

    @Test
    fun passedItemReturnsSoonAsRecall() {
        val all = items(20)
        val s = Scheduler(all, Progress()) { clock }
        val seen = ArrayList<Pick>()
        repeat(8) {
            val p = s.next()!!
            seen.add(p)
            s.report(p.item, Outcome.PASS)
        }
        val again = seen.indexOfLast { it.item.id == "p1" }
        assertTrue("p1 should come back within the session: ${seen.map { it.item.id }}", again in 4..7)
        assertEquals(Stage.RECALL, seen[again].stage)
    }

    @Test
    fun failedItemComesBackWithinThreeCards() {
        val s = Scheduler(items(20), Progress()) { clock }
        val first = s.next()!!
        s.report(first.item, Outcome.FAIL)
        val ids = (1..4).map { s.next()!!.also { p -> if (p.item.id != first.item.id) s.report(p.item, Outcome.PASS) }.item.id }
        assertTrue("$ids", first.item.id in ids)
    }

    @Test
    fun neverTheSameCardTwiceInARow() {
        val s = Scheduler(items(3), Progress()) { clock }
        var last = ""
        repeat(40) {
            val p = s.next()!!
            assertNotEquals(last, p.item.id)
            last = p.item.id
            s.report(p.item, if (it % 3 == 0) Outcome.FAIL else Outcome.PASS)
        }
    }

    @Test
    fun learnedItemsReturnAfterGrowingIntervals() {
        val progress = Progress()
        val all = items(1)
        val s = Scheduler(all, progress) { clock }
        s.report(all[0], Outcome.PASS)      // box 1
        s.report(all[0], Outcome.PASS)      // box 2: due in a day
        assertEquals(2, progress.get("p1").box)
        assertEquals(clock + day, progress.get("p1").due)
        assertEquals(Stats(1, 1, 0, 0), s.stats())
        clock += day + 1
        assertEquals(1, s.stats().due)
        s.report(all[0], Outcome.PASS)      // box 3: three days
        assertEquals(clock + 3 * day, progress.get("p1").due)
    }

    @Test
    fun dueReviewsAreMixedWithNewItems() {
        val progress = Progress()
        val all = items(12)
        for (i in 0 until 6) progress.get(all[i].id).apply { box = 2; due = clock - 1; seen = 2 }
        val s = Scheduler(all, progress) { clock }
        val picks = (1..6).map { s.next()!!.also { p -> s.report(p.item, Outcome.PASS) } }
        assertTrue("some reviews", picks.count { !it.isNew } >= 3)
        assertTrue("some new", picks.count { it.isNew } >= 1)
    }

    @Test
    fun skippedItemDoesNotNagInThisSession() {
        val s = Scheduler(items(5), Progress()) { clock }
        val first = s.next()!!
        s.report(first.item, Outcome.SKIP)
        val ids = (1..4).map { s.next()!!.also { p -> s.report(p.item, Outcome.PASS) }.item.id }
        assertTrue("$ids", first.item.id !in ids)
    }

    @Test
    fun knownItemIsPutAwayForAWeek() {
        val progress = Progress()
        val all = items(2)
        val s = Scheduler(all, progress) { clock }
        s.report(all[0], Outcome.KNOWN)
        assertEquals(clock + 7 * day, progress.get("p1").due)
        assertEquals(1, s.stats().learned)
    }

    @Test
    fun deckNeverRunsDry() {
        val s = Scheduler(items(4), Progress()) { clock }
        repeat(60) { s.report(s.next()!!.item, Outcome.PASS) }
        assertEquals(null, Scheduler(emptyList(), Progress()) { clock }.next())
    }

    @Test
    fun progressSurvivesSaving() {
        val progress = Progress()
        progress.get("p1").apply { box = 3; due = 42; seen = 5; pass = 4; fail = 1 }
        val copy = Progress.parse(progress.serialize())
        assertEquals(3, copy.get("p1").box)
        assertEquals(42L, copy.get("p1").due)
        assertEquals(1, copy.get("p1").fail)
        assertEquals(0, Progress.parse("garbage\n\nx y z").serialize().length)
    }
}
