package py.amigo.coach.core

/** One recognised word with the recogniser's confidence (0..1). */
data class Heard(val word: String, val conf: Float)

enum class Strictness(val ruName: String, val ratio: Float, val minConf: Float) {
    EASY("мягко", 0.6f, 0.3f),
    NORMAL("обычно", 0.75f, 0.5f),
    STRICT("строго", 1f, 0.75f);

    companion object {
        fun byName(name: String?): Strictness = entries.firstOrNull { it.name == name } ?: NORMAL
    }
}

/**
 * Words of the recogniser's vocabulary differ from the words of real life: some Paraguayan forms
 * ("trabajás") are missing but have a twin that sounds the same ("trabajas"), and some words are
 * missing altogether ("tereré"). tools/vocab_check.py writes that knowledge to assets/content/vocab.txt.
 */
class Vocab(private val byLang: Map<Lang, Map<String, String?>>) {
    /** The word to put into the recogniser's grammar, or null when it cannot be recognised at all. */
    fun token(lang: Lang, word: String): String? {
        val map = byLang[lang] ?: return word
        return if (map.containsKey(word)) map[word] else word
    }

    companion object {
        val EMPTY = Vocab(emptyMap())

        /** Lines: "es<TAB>trabajás<TAB>trabajas" (use the twin) or "es<TAB>tereré<TAB>-" (cannot be heard). */
        fun parse(text: String): Vocab {
            val out = HashMap<Lang, HashMap<String, String?>>()
            text.lineSequence().forEach { raw ->
                val cells = raw.trim().split('\t')
                if (cells.size < 3 || raw.startsWith("#")) return@forEach
                val lang = Lang.entries.firstOrNull { it.code == cells[0] } ?: return@forEach
                out.getOrPut(lang) { HashMap() }[cells[1]] = cells[2].takeIf { it != "-" }
            }
            return Vocab(out)
        }
    }
}

/** A phrase prepared for checking. */
class Target(val words: List<String>, val tokens: List<String?>) {
    val checkable: Int = tokens.count { it != null }

    /** Checking makes sense only if the recogniser can hear at least half of the words. */
    val canCheck: Boolean = checkable > 0 && checkable * 2 >= words.size

    val grammarPhrase: String = tokens.filterNotNull().joinToString(" ")

    companion object {
        fun of(text: String, lang: Lang, vocab: Vocab): Target {
            val words = TextNorm.words(text)
            val tokens = if (lang.model == null) words.map { null } else words.map { vocab.token(lang, it) }
            return Target(words, tokens)
        }
    }
}

/**
 * [matched] of [total] words were heard; [score] is the same counted in letters, so that a missing
 * «bicarbonato» costs more than a swallowed «el».
 */
data class Eval(val matched: Int, val total: Int, val passed: Boolean, val missing: List<String>, val score: Float)

object Evaluator {
    /**
     * A word weighs as many letters as it has, up to [MAX_WEIGHT]. Counting words instead let «¿Dónde
     * encuentro el …?» pass without the one word that mattered: in a test over the whole course, phrases
     * with their longest word left out were accepted 58% of the time, and 5% with weights, while correct
     * answers were accepted just as often.
     */
    fun weight(word: String): Int = word.length.coerceIn(1, MAX_WEIGHT)

    /**
     * Expected and heard words are aligned in order (heaviest common subsequence). One or two words
     * must all be there; longer phrases pass when enough of their weight was heard.
     */
    fun evaluate(target: Target, heard: List<Heard>, strictness: Strictness): Eval {
        val idx = target.tokens.indices.filter { target.tokens[it] != null }
        val expected = idx.map { TextNorm.fold(target.tokens[it]!!) }
        val weights = expected.map { weight(it) }
        val got = heard.filter { it.word != UNK && it.conf >= strictness.minConf }.map { TextNorm.fold(it.word) }
        val n = expected.size
        val m = got.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            dp[i][j] = if (expected[i] == got[j]) dp[i + 1][j + 1] + weights[i] else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
        val missing = ArrayList<String>()
        var i = 0
        var j = 0
        while (i < n) {
            if (j < m && expected[i] == got[j] && dp[i][j] == dp[i + 1][j + 1] + weights[i]) { i++; j++ }
            else if (j < m && dp[i][j + 1] >= dp[i + 1][j]) j++
            else { missing.add(target.words[idx[i]]); i++ }
        }
        val total = weights.sum()
        val heardWeight = if (n == 0) 0 else dp[0][0]
        val score = if (total == 0) 0f else heardWeight.toFloat() / total
        val passed = n > 0 && if (n <= 2) missing.isEmpty() else score >= strictness.ratio - 1e-4f
        return Eval(n - missing.size, n, passed, missing, score)
    }

    const val UNK = "[unk]"
    const val MAX_WEIGHT = 8
}
