package py.amigo.coach.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvaluatorTest {
    private val vocab = Vocab.parse("es\ttrabajás\ttrabajas\nes\ttereré\t-\nes\tchipa\t-\n")
    private fun heard(vararg words: String) = words.map { Heard(it, 1f) }
    private fun target(text: String) = Target.of(text, Lang.ES, vocab)

    @Test
    fun wordsKeepAccentsAndLosePunctuation() {
        assertEquals(listOf("cuánto", "cuesta", "esto"), TextNorm.words("¿Cuánto cuesta esto?"))
        assertEquals(listOf("i", "don't", "know"), TextNorm.words("I don’t know."))
        assertEquals(listOf("mba'éichapa"), TextNorm.words("Mba'éichapa?"))
        assertEquals(listOf("segunda", "feira"), TextNorm.words("segunda-feira"))
        assertEquals("trabajas", TextNorm.fold("trabajás"))
    }

    @Test
    fun exactAnswerPasses() {
        val eval = Evaluator.evaluate(target("¿Cuánto cuesta esto?"), heard("cuánto", "cuesta", "esto"), Strictness.NORMAL)
        assertTrue(eval.passed)
        assertEquals(3, eval.matched)
    }

    @Test
    fun shortPhraseNeedsEveryWord() {
        val eval = Evaluator.evaluate(target("¿De dónde sos?"), heard("de", "sos"), Strictness.NORMAL)
        assertFalse(eval.passed)
        assertEquals(listOf("dónde"), eval.missing)
    }

    @Test
    fun longPhraseForgivesOneWordButNotInStrictMode() {
        val t = target("No entiendo, ¿podés repetir?")
        val h = heard("no", "entiendo", "podés")
        assertTrue(Evaluator.evaluate(t, h, Strictness.NORMAL).passed)
        assertFalse(Evaluator.evaluate(t, h, Strictness.STRICT).passed)
    }

    @Test
    fun wordOrderMatters() {
        val eval = Evaluator.evaluate(target("Soy de Rusia"), heard("rusia", "de", "soy"), Strictness.NORMAL)
        assertFalse(eval.passed)
        assertEquals(1, eval.matched)
    }

    @Test
    fun lowConfidenceAndUnknownWordsDoNotCount() {
        val t = target("Estoy muy cansado")
        val h = listOf(Heard("estoy", 1f), Heard("[unk]", 1f), Heard("muy", 0.2f), Heard("cansado", 1f))
        assertFalse(Evaluator.evaluate(t, h, Strictness.NORMAL).passed)
    }

    @Test
    fun paraguayanFormIsHeardThroughItsTwin() {
        val t = target("¿En qué trabajás?")
        assertEquals("en qué trabajas", t.grammarPhrase)
        assertTrue(Evaluator.evaluate(t, heard("en", "qué", "trabajas"), Strictness.NORMAL).passed)
    }

    @Test
    fun wordsTheRecogniserCannotHearAreNotGraded() {
        val t = target("Vamos a tomar tereré.")
        assertEquals(3, t.checkable)
        assertTrue(Evaluator.evaluate(t, heard("vamos", "a", "tomar"), Strictness.NORMAL).passed)
        assertFalse(target("chipa").canCheck)
        assertFalse(Target.of("Mba'éichapa?", Lang.GN, vocab).canCheck)
    }

    @Test
    fun extraWordsLikeTheLearnersNameAreFine() {
        assertTrue(Evaluator.evaluate(target("Me llamo"), heard("me", "llamo", "[unk]"), Strictness.NORMAL).passed)
    }

    @Test
    fun requiredWordCounts() {
        assertEquals(listOf(1, 2, 3, 3, 4, 5, 6, 6), (1..8).map { Evaluator.required(it, Strictness.NORMAL) })
        assertEquals(listOf(1, 2, 2, 3, 3, 4), (1..6).map { Evaluator.required(it, Strictness.EASY) })
    }
}
