package py.amigo.coach.core

enum class Action {
    NEXT, REPEAT, STOP, PAUSE, RESUME, TRANSLATE, SPELL, SLOWER, FASTER, KNOWN, HARD, HELP, STATS,
    PHRASES, WORDS, MIX, TOPIC, ALL_TOPICS, LANG_ES, LANG_PT, LANG_EN, LANG_GN;

    val lang: Lang?
        get() = when (this) {
            LANG_ES -> Lang.ES
            LANG_PT -> Lang.PT
            LANG_EN -> Lang.EN
            LANG_GN -> Lang.GN
            else -> null
        }

    /**
     * Commands about the phrase being practised work as a bare word: «дальше», «повтори», «пауза».
     * Everything that changes the lesson itself has to be addressed by name: «Амиго, учим слова».
     * A Spanish word now and then sounds like a Russian command (dale → «дальше», tengo → «тема»);
     * a wrong skip is cheap, a lesson that suddenly switches to Portuguese is not.
     */
    val bare: Boolean
        get() = this in BARE

    private companion object {
        val BARE = setOf(NEXT, REPEAT, TRANSLATE, SPELL, HARD, PAUSE, SLOWER, FASTER)
    }
}

data class Command(val action: Action, val topicId: String? = null)

/**
 * Russian voice commands. The phrases live in assets/content/commands.txt:
 *
 *     NEXT: дальше, следующая, пропусти
 *
 * The recogniser is limited to the command words plus a few hundred everyday "filler" words.
 * Without the fillers it squeezes any Spanish sentence into the nearest command; with them
 * foreign speech mostly dissolves into fillers.
 *
 * Measured on synthesised speech, every phrase and word of the course played to this recogniser:
 * a bare command is heard in about 9 of 10 cases and Spanish is mistaken for one in under 1 of 100;
 * with the name, 124 of 126 commands are understood and nothing foreign has ever passed.
 */
class CommandParser(commandsText: String, fillersText: String, topics: List<Topic>) {
    val wake: String
    private val phrases = LinkedHashMap<String, Command>()
    private val commandWords = HashSet<String>()

    /** JSON-ready list for the recogniser. */
    val grammar: List<String>
    private val longest: Int

    init {
        var wakeWord = "амиго"
        var topicWord = "тема"
        val raw = ArrayList<Pair<String, List<String>>>()
        commandsText.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#") || !t.contains(':')) return@forEach
            val key = t.substringBefore(':').trim().uppercase()
            val values = t.substringAfter(':').split(',').map { normalize(it) }.filter { it.isNotEmpty() }
            when (key) {
                "WAKE" -> values.firstOrNull()?.let { wakeWord = it }
                "TOPIC" -> values.firstOrNull()?.let { topicWord = it }
                else -> raw.add(key to values)
            }
        }
        wake = wakeWord
        for ((key, values) in raw) {
            val action = Action.entries.firstOrNull { it.name == key } ?: continue
            values.forEach { phrases.putIfAbsent(it, Command(action)) }
        }
        for (topic in topics) for (keyword in topic.keywords) {
            phrases.putIfAbsent(normalize("$topicWord $keyword"), Command(Action.TOPIC, topic.id))
        }
        phrases.keys.forEach { commandWords.addAll(it.split(' ')) }
        val fillers = TextNorm.words(fillersText.lineSequence().filterNot { it.trim().startsWith("#") }.joinToString(" "))
            .distinct().filter { it !in commandWords && it != wake }
        // The recogniser learns word order from these lines, so «амиго дальше» has to be spelled out:
        // otherwise the name in front of a command is heard as «они», «а имя» and the like.
        grammar = phrases.keys.toList() + wake + phrases.keys.map { "$wake $it" } + fillers + Evaluator.UNK
        longest = phrases.keys.maxOfOrNull { it.count { ch -> ch == ' ' } + 1 } ?: 1
    }

    /** All words the command recogniser must know; tools/vocab_check.py verifies them. */
    fun allWords(): Set<String> = commandWords + wake

    fun phrasesFor(action: Action): List<String> = phrases.filterValues { it.action == action }.keys.toList()

    /**
     * With the name in front, any command, and a couple of stray words around it are forgiven.
     * Without the name, only the [Action.bare] commands, and only when nothing else was heard.
     * [requireWake] is for the pause, where the app must ignore everything not addressed to it.
     */
    fun parse(heard: List<Heard>, requireWake: Boolean = false): Command? {
        val named = heard.any { it.word == wake && it.conf >= WAKE_CONF }
        if (!named && requireWake) return null
        val words = heard.filter { it.word != wake }
        val command = if (named) find(words, NAMED_CONF, NAMED_JUNK) else find(words, BARE_CONF, 0)
        return command?.takeIf { named || it.action.bare }
    }

    /** The longest command phrase said in one piece, with at most [maxJunk] other words around it. */
    private fun find(words: List<Heard>, minConf: Float, maxJunk: Int): Command? {
        for (n in minOf(longest, words.size) downTo maxOf(1, words.size - maxJunk)) {
            for (start in 0..words.size - n) {
                val run = words.subList(start, start + n)
                if (run.any { it.conf < minConf }) continue
                phrases[run.joinToString(" ") { it.word }]?.let { return it }
            }
        }
        return null
    }

    private fun normalize(phrase: String) = TextNorm.words(phrase).joinToString(" ")

    companion object {
        const val WAKE_CONF = 0.5f
        const val NAMED_CONF = 0.6f
        const val NAMED_JUNK = 2
        const val BARE_CONF = 0.7f
    }
}
