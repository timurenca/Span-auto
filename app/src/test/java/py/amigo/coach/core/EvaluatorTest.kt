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
    fun oneOrTwoWordsMustAllBeThere() {
        assertFalse(Evaluator.evaluate(target("Muchas gracias"), heard("gracias"), Strictness.NORMAL).passed)
        assertFalse(Evaluator.evaluate(target("Muchas gracias"), heard("gracias"), Strictness.EASY).passed)
        assertTrue(Evaluator.evaluate(target("Muchas gracias"), heard("muchas", "gracias"), Strictness.STRICT).passed)
    }

    @Test
    fun theKeyWordCannotBeLeftOut() {
        val eval = Evaluator.evaluate(target("¿De dónde sos?"), heard("de", "sos"), Strictness.NORMAL)
        assertFalse(eval.passed)
        assertEquals(listOf("dónde"), eval.missing)
        // Three words out of four used to be enough, whichever three.
        val soda = target("¿Dónde encuentro el bicarbonato?")
        assertFalse(Evaluator.evaluate(soda, heard("dónde", "encuentro", "el"), Strictness.NORMAL).passed)
        assertTrue(Evaluator.evaluate(soda, heard("dónde", "encuentro", "bicarbonato"), Strictness.NORMAL).passed)
    }

    @Test
    fun swallowedLittleWordsAreForgivenButNotInStrictMode() {
        val t = target("Hablá más despacio, por favor.")
        val h = heard("hablá", "despacio", "favor")
        assertTrue(Evaluator.evaluate(t, h, Strictness.NORMAL).passed)
        assertFalse(Evaluator.evaluate(t, h, Strictness.STRICT).passed)
        assertEquals(listOf("más", "por"), Evaluator.evaluate(t, h, Strictness.NORMAL).missing)
    }

    @Test
    fun easyModeLetsMoreThrough() {
        val t = target("No entiendo, ¿podés repetir?")
        val h = heard("no", "entiendo", "podés")
        assertFalse(Evaluator.evaluate(t, h, Strictness.NORMAL).passed)
        assertTrue(Evaluator.evaluate(t, h, Strictness.EASY).passed)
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
        val h = listOf(Heard("estoy", 1f), Heard("[unk]", 1f), Heard("muy", 1f), Heard("cansado", 0.2f))
        val eval = Evaluator.evaluate(t, h, Strictness.NORMAL)
        assertFalse(eval.passed)
        assertEquals(listOf("cansado"), eval.missing)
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
    fun scoreIsCountedInLettersAndLongWordsAreCapped() {
        assertEquals(listOf(1, 2, 5, 8, 8), listOf("y", "de", "donde", "encuentro", "destornillador").map { Evaluator.weight(it) })
        val eval = Evaluator.evaluate(target("Soy de Rusia"), heard("soy", "rusia"), Strictness.NORMAL)
        assertEquals(0.8f, eval.score, 0.001f)
        assertEquals(2, eval.matched)
        assertEquals(3, eval.total)
        assertEquals(0f, Evaluator.evaluate(target("Soy de Rusia"), emptyList(), Strictness.NORMAL).score, 0f)
    }

    @Test
    fun repeatedWordsAreMatchedOnce() {
        val t = target("No, no quiero nada")
        assertFalse(Evaluator.evaluate(t, heard("no", "nada"), Strictness.NORMAL).passed)
        assertTrue(Evaluator.evaluate(t, heard("no", "no", "quiero", "nada"), Strictness.STRICT).passed)
    }
}
