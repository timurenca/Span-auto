package py.amigo.coach.core

import java.util.zip.CRC32

/**
 * Content files are plain text, one item per line:
 *
 *     @ topic-id | Название темы | голосовое слово, ещё слово
 *     русский | español | português | english | guaraní
 *
 * A line starting with "@" opens a topic; the lines after it belong to that topic.
 * Empty cells mean "no translation in this language". Lines starting with "#" are comments.
 */
object ContentParser {
    private val COLUMNS = listOf(Lang.ES, Lang.PT, Lang.EN, Lang.GN)

    data class Problem(val line: Int, val message: String)

    class Result(val topics: List<Topic>, val items: List<Item>, val problems: List<Problem>)

    fun parse(text: String, kind: Kind): Result {
        val topics = ArrayList<Topic>()
        val items = ArrayList<Item>()
        val problems = ArrayList<Problem>()
        val seen = HashSet<String>()
        var topic: Topic? = null
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim().removePrefix("﻿")
            val n = index + 1
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val cells = line.removePrefix("@").split('|').map { it.trim() }
            if (line.startsWith("@")) {
                if (cells.size < 2 || cells[0].isEmpty() || cells[1].isEmpty()) {
                    problems.add(Problem(n, "topic line needs: @ id | title | keywords"))
                    return@forEachIndexed
                }
                val keywords = cells.getOrNull(2).orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                topic = Topic(cells[0], cells[1], kind, keywords).also { topics.add(it) }
                return@forEachIndexed
            }
            val current = topic
            if (current == null) {
                problems.add(Problem(n, "item before the first @ topic line"))
                return@forEachIndexed
            }
            val ru = cells[0]
            val texts = LinkedHashMap<Lang, String>()
            COLUMNS.forEachIndexed { i, lang ->
                val cell = cells.getOrNull(i + 1).orEmpty()
                if (cell.isNotEmpty()) texts[lang] = cell
            }
            if (ru.isEmpty() || texts.isEmpty()) {
                problems.add(Problem(n, "item needs Russian text and at least one translation"))
                return@forEachIndexed
            }
            val id = itemId(kind, ru)
            if (!seen.add(id)) {
                problems.add(Problem(n, "duplicate Russian text: $ru"))
                return@forEachIndexed
            }
            items.add(Item(id, kind, current.id, ru, texts))
        }
        return Result(topics, items, problems)
    }

    fun deck(phrases: String, words: String): Deck {
        val p = parse(phrases, Kind.PHRASE)
        val w = parse(words, Kind.WORD)
        return Deck(p.topics + w.topics, p.items + w.items)
    }

    /** Stable id, also used by tools/ to name audio files: CRC32 of "p|русский текст". */
    fun itemId(kind: Kind, ru: String): String {
        val crc = CRC32()
        crc.update(((if (kind == Kind.PHRASE) "p|" else "w|") + ru).toByteArray(Charsets.UTF_8))
        return (if (kind == Kind.PHRASE) "p" else "w") + java.lang.Long.toHexString(crc.value).padStart(8, '0')
    }
}
