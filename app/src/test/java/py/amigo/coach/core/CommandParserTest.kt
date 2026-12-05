package py.amigo.coach.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommandParserTest {
    private val topics = listOf(Topic("shop", "Магазин", Kind.PHRASE, listOf("магазин", "покупки")))
    private val parser = CommandParser(
        "WAKE: амиго\nTOPIC: тема\nNEXT: дальше, следующая\nREPEAT: ещё раз\nHARD: не знаю\nKNOWN: легко\nRESUME: продолжай\nLANG_PT: португальский",
        "они вы команды дом",
        topics,
    )

    private fun heard(vararg words: Pair<String, Float>) = words.map { Heard(it.first, it.second) }

    @Test
    fun commandsAboutTheCurrentPhraseNeedNoName() {
        assertEquals(Command(Action.NEXT), parser.parse(heard("дальше" to 1f)))
        assertEquals(Command(Action.REPEAT), parser.parse(heard("ещё" to 1f, "раз" to 1f)))
        assertEquals(Command(Action.HARD), parser.parse(heard("не" to 0.9f, "знаю" to 0.8f)))
    }

    @Test
    fun commandsThatChangeTheLessonNeedTheName() {
        assertNull(parser.parse(heard("португальский" to 1f)))
        assertNull(parser.parse(heard("легко" to 1f)))
        assertNull(parser.parse(heard("тема" to 1f, "покупки" to 1f)))
        assertEquals(Command(Action.LANG_PT), parser.parse(heard("амиго" to 1f, "португальский" to 0.9f)))
        assertEquals(Command(Action.KNOWN), parser.parse(heard("амиго" to 0.7f, "легко" to 1f)))
        assertEquals(Command(Action.TOPIC, "shop"), parser.parse(heard("амиго" to 1f, "тема" to 1f, "покупки" to 1f)))
        assertNull(parser.parse(heard("амиго" to 1f, "тема" to 1f)))
    }

    @Test
    fun onPauseOnlyWhatIsAddressedByNameCounts() {
        assertEquals(Command(Action.RESUME), parser.parse(heard("амиго" to 1f, "продолжай" to 1f), requireWake = true))
        assertNull(parser.parse(heard("продолжай" to 1f), requireWake = true))
        assertNull(parser.parse(heard("дальше" to 1f), requireWake = true))
        assertEquals(Command(Action.NEXT), parser.parse(heard("амиго" to 0.6f, "дальше" to 1f), requireWake = true))
        assertNull(parser.parse(heard("амиго" to 0.3f, "продолжай" to 1f), requireWake = true))
    }

    @Test
    fun withTheNameALittleNoiseIsForgiven() {
        assertEquals(Command(Action.NEXT), parser.parse(heard("они" to 0.5f, "амиго" to 1f, "дальше" to 1f, "вы" to 0.4f)))
        // What the recogniser really returned for «амиго, хватит»-like input: a stray command word in front.
        assertEquals(Command(Action.REPEAT), parser.parse(heard("не" to 0.67f, "амиго" to 1f, "ещё" to 1f, "раз" to 1f)))
        assertNull(parser.parse(heard("они" to 1f, "дом" to 1f, "амиго" to 1f, "дальше" to 1f, "вы" to 1f)))
    }

    @Test
    fun withoutTheNameTheCommandMustStandAlone() {
        // Spanish that dissolved into Russian words must not skip the card.
        assertNull(parser.parse(heard("дальше" to 0.87f, "дом" to 1f)))
        assertNull(parser.parse(heard("они" to 0.5f, "дальше" to 1f)))
        assertNull(parser.parse(heard("дом" to 1f, "они" to 1f)))
        assertNull(parser.parse(emptyList()))
    }

    @Test
    fun unsureCommandIsIgnored() {
        assertNull(parser.parse(heard("дальше" to 0.6f)))
        assertNull(parser.parse(heard("не" to 1f, "знаю" to 0.5f)))
        assertNull(parser.parse(heard("амиго" to 1f, "дальше" to 0.4f)))
    }

    @Test
    fun halfHeardNegationNeverBecomesItsOpposite() {
        // «не знаю» with the «не» lost must not turn into "I know this".
        assertNull(parser.parse(heard("знаю" to 1f)))
        assertNull(parser.parse(heard("амиго" to 1f, "знаю" to 1f)))
        assertEquals(Command(Action.HARD), parser.parse(heard("не" to 1f, "знаю" to 1f)))
    }

    @Test
    fun theLongestPhraseWins() {
        val p = CommandParser("SPELL: по словам\nWORDS: слова, учим слова", "они", emptyList())
        assertEquals(Command(Action.SPELL), p.parse(heard("по" to 1f, "словам" to 1f)))
        assertEquals(Command(Action.WORDS), p.parse(heard("амиго" to 1f, "учим" to 1f, "слова" to 1f)))
    }

    @Test
    fun grammarTeachesTheRecogniserTheNameInFrontOfEveryCommand() {
        assert("команды" in parser.grammar)
        assert("дальше" in parser.grammar)
        assert("амиго дальше" in parser.grammar)
        assert("амиго тема магазин" in parser.grammar)
        assertEquals(1, parser.grammar.count { it == "амиго" })
        assertEquals("[unk]", parser.grammar.last())
    }
}
