package py.amigo.coach.core

class CardState(var box: Int = 0, var due: Long = 0L, var seen: Int = 0, var pass: Int = 0, var fail: Int = 0)

/** What the learner already knows, per item id. Stored as plain lines: "id box due seen pass fail". */
class Progress {
    private val cards = HashMap<String, CardState>()

    fun peek(id: String): CardState? = cards[id]
    fun get(id: String): CardState = cards.getOrPut(id) { CardState() }
    fun clear() = cards.clear()

    fun serialize(): String = buildString {
        for ((id, s) in cards) append(id).append(' ').append(s.box).append(' ').append(s.due).append(' ')
            .append(s.seen).append(' ').append(s.pass).append(' ').append(s.fail).append('\n')
    }

    companion object {
        fun parse(text: String): Progress {
            val p = Progress()
            text.lineSequence().forEach { line ->
                val c = line.trim().split(' ')
                if (c.size < 6) return@forEach
                try {
                    p.cards[c[0]] = CardState(c[1].toInt(), c[2].toLong(), c[3].toInt(), c[4].toInt(), c[5].toInt())
                } catch (_: NumberFormatException) {
                }
            }
            return p
        }
    }
}

/** REPEAT: the learner hears the phrase and repeats it. RECALL: only Russian is given, the phrase must come from memory. */
enum class Stage { REPEAT, RECALL }

enum class Outcome { PASS, FAIL, SKIP, KNOWN, HARD }

data class Pick(val item: Item, val stage: Stage, val isNew: Boolean)

data class Stats(val total: Int, val learned: Int, val started: Int, val due: Int)

/**
 * Spaced repetition tuned for audio drills.
 *
 * A new item is repeated after the voice, comes back a few cards later as a recall question,
 * and then returns after 1, 3, 7, 16 and 35 days. A mistake brings it back within three cards.
 * Recalling from memory at growing intervals is what moves a phrase into long-term memory;
 * plain listening does not.
 */
class Scheduler(
    private val items: List<Item>,
    private val progress: Progress,
    private val now: () -> Long,
) {
    private class Queued(val id: String, val at: Int)

    private val byId = items.associateBy { it.id }
    private val queue = ArrayList<Queued>()
    private val skipped = HashSet<String>()
    private var step = 0
    private var sinceNew = NEW_EVERY
    private var lastId: String? = null

    fun next(): Pick? {
        if (items.isEmpty()) return null
        step++
        val t = now()
        val queued = queue.map { it.id }.toSet()

        val ready = queue.filter { it.at <= step && it.id != lastId }.minByOrNull { it.at }
        if (ready != null) {
            queue.remove(ready)
            return pick(byId.getValue(ready.id))
        }

        fun free(item: Item) = item.id !in queued && item.id !in skipped && item.id != lastId
        val allDue = items.filter { free(it) && (progress.peek(it.id)?.let { s -> s.box >= 1 && s.due <= t } ?: false) }
        val due = allDue.minByOrNull { progress.peek(it.id)?.due ?: 0L }
        val fresh = items.firstOrNull { free(it) && (progress.peek(it.id)?.box ?: 0) == 0 }
        // With a big pile of reviews waiting, new material comes in more slowly.
        val newEvery = if (allDue.size >= BACKLOG) NEW_EVERY * 2 else NEW_EVERY

        if (due != null && (fresh == null || sinceNew < newEvery)) {
            sinceNew++
            return pick(due)
        }
        if (fresh != null) {
            sinceNew = 1
            return pick(fresh)
        }

        // Nothing new and nothing due: bring a waiting card forward, otherwise practise the one seen longest ago.
        val others = items.filter { it.id != lastId }.ifEmpty { items }
        val waiting = queue.filter { q -> others.any { it.id == q.id } }.minByOrNull { it.at }
        if (waiting != null) {
            queue.remove(waiting)
            return pick(byId.getValue(waiting.id))
        }
        if (others.all { it.id in skipped }) skipped.clear()
        val extra = others.filter { it.id !in skipped }.minByOrNull { progress.peek(it.id)?.due ?: 0L } ?: return null
        queue.removeAll { it.id == extra.id }
        return pick(extra)
    }

    private fun pick(item: Item): Pick {
        lastId = item.id
        val state = progress.peek(item.id)
        val box = state?.box ?: 0
        return Pick(item, if (box >= 1) Stage.RECALL else Stage.REPEAT, isNew = state == null || state.seen == 0)
    }

    fun report(item: Item, outcome: Outcome) {
        val s = progress.get(item.id)
        val t = now()
        queue.removeAll { it.id == item.id }
        s.seen++
        when (outcome) {
            Outcome.PASS -> {
                s.pass++
                s.box = minOf(s.box + 1, INTERVALS.lastIndex)
                s.due = t + INTERVALS[s.box]
                if (s.box == 1) queue.add(Queued(item.id, step + RECALL_AFTER))
            }
            Outcome.FAIL -> {
                s.fail++
                s.box = if (s.box <= 1) 0 else s.box - 1
                s.due = t
                queue.add(Queued(item.id, step + RETRY_AFTER))
            }
            Outcome.HARD -> {
                s.fail++
                s.box = 0
                s.due = t
                queue.add(Queued(item.id, step + 2))
            }
            Outcome.KNOWN -> {
                s.box = maxOf(s.box, KNOWN_BOX)
                s.due = t + INTERVALS[s.box]
            }
            Outcome.SKIP -> skipped.add(item.id)
        }
    }

    fun stats(): Stats {
        val t = now()
        var learned = 0
        var started = 0
        var due = 0
        for (item in items) {
            val s = progress.peek(item.id) ?: continue
            if (s.box >= LEARNED_BOX) learned++ else if (s.seen > 0) started++
            if (s.box >= 1 && s.due <= t) due++
        }
        return Stats(items.size, learned, started, due)
    }

    companion object {
        private const val MIN = 60_000L
        private const val DAY = 24 * 60 * MIN
        val INTERVALS = longArrayOf(0, 10 * MIN, DAY, 3 * DAY, 7 * DAY, 16 * DAY, 35 * DAY)
        const val LEARNED_BOX = 2
        const val KNOWN_BOX = 4
        const val NEW_EVERY = 3
        const val BACKLOG = 15
        const val RECALL_AFTER = 5
        const val RETRY_AFTER = 3
    }
}
