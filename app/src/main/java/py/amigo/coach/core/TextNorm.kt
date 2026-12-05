package py.amigo.coach.core

import java.text.Normalizer

object TextNorm {
    private val NOT_WORD = Regex("[^\\p{L}\\p{M}' ]+")
    private val MARKS = Regex("\\p{M}+")

    /** "¿Cuánto cuesta esto?" -> [cuánto, cuesta, esto]. Accents are kept: the recognizer's vocabulary has them. */
    fun words(text: String): List<String> =
        Normalizer.normalize(text, Normalizer.Form.NFC)
            .lowercase()
            .replace('’', '\'').replace('ʼ', '\'').replace('`', '\'')
            .replace(NOT_WORD, " ")
            .split(' ')
            .map { it.trim('\'') }
            .filter { it.isNotEmpty() }

    /** Accent-insensitive form used only for comparing words: "trabajás" == "trabajas". */
    fun fold(word: String): String =
        Normalizer.normalize(word.lowercase(), Normalizer.Form.NFD).replace(MARKS, "").replace("'", "")
}
