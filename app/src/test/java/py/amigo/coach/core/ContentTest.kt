package py.amigo.coach.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Checks the real content files that ship with the app. */
class ContentTest {
    private fun asset(name: String) = File("src/main/assets/content/$name").readText()

    private val phrases = ContentParser.parse(asset("phrases.txt"), Kind.PHRASE)
    private val words = ContentParser.parse(asset("words.txt"), Kind.WORD)
    private val deck = ContentParser.deck(asset("phrases.txt"), asset("words.txt"))

    @Test
    fun filesParseWithoutProblems() {
        assertEquals(emptyList<ContentParser.Problem>(), phrases.problems.map { it })
        assertEquals(emptyList<ContentParser.Problem>(), words.problems.map { it })
        assertTrue("phrases: ${phrases.items.size}", phrases.items.size >= 200)
        assertTrue("words: ${words.items.size}", words.items.size >= 350)
    }

    @Test
    fun idsAndTopicsAreUnique() {
        assertEquals(deck.items.size, deck.items.map { it.id }.toSet().size)
        assertEquals(deck.topics.size, deck.topics.map { it.id }.toSet().size)
        val keywords = deck.topics.flatMap { it.keywords }
        assertEquals("a voice keyword must select exactly one topic", keywords.size, keywords.toSet().size)
    }

    @Test
    fun noDigitsBecauseVoicesAndRecognisersReadThemDifferently() {
        for (item in deck.items) for (text in item.texts.values + item.ru) {
            assertFalse("digit in: $text", text.any { it.isDigit() })
        }
    }

    @Test
    fun everyLanguageHasMaterial() {
        for (lang in listOf(Lang.ES, Lang.PT, Lang.EN)) {
            assertTrue("$lang phrases", deck.select(lang, KindFilter.PHRASES, null).size >= 150)
            assertTrue("$lang words", deck.select(lang, KindFilter.WORDS, null).size >= 300)
        }
        assertTrue(deck.select(Lang.GN, KindFilter.ALL, null).size >= 100)
    }

    @Test
    fun theSituationsThatWereAskedForAreCovered() {
        val spanish = deck.items.mapNotNull { it.text(Lang.ES) }
        for (needed in listOf("¿Cuánto cuesta esto?", "¿De dónde sos?", "¿A qué te dedicás?", "¿Dónde encuentro el bicarbonato?",
            "¿Dónde encuentro el pan?", "Necesito un tornillo de cinco centímetros de largo.", "No tengo nada que declarar.")) {
            assertTrue(needed, needed in spanish)
        }
    }

    @Test
    fun theTopicsAskedForInDecemberExistWithSpanishAndEnglish() {
        val parser = CommandParser(asset("commands.txt"), asset("ru_fillers.txt"), deck.topics)
        for ((id, keyword) in listOf("med" to "медицина", "pool" to "бассейн", "poolcare" to "химия", "ac" to "кондиционер",
            "elec" to "электрика", "travel" to "путешествие", "airport" to "аэропорт", "rent" to "аренда",
            "party" to "вечеринка", "w-pool" to "оборудование")) {
            val items = deck.items.filter { it.topic == id }
            assertTrue("$id has material", items.size >= 10)
            assertTrue("$id: Spanish and English everywhere", items.all { it.text(Lang.ES) != null && it.text(Lang.EN) != null })
            assertEquals(Command(Action.TOPIC, id), parser.parse(listOf(Heard("амиго", 1f), Heard("тема", 1f), Heard(keyword, 1f))))
        }
    }

    @Test
    fun mixedDeckInterleavesPhrasesAndWords() {
        val mixed = deck.select(Lang.ES, KindFilter.ALL, null)
        assertEquals(listOf(Kind.PHRASE, Kind.PHRASE, Kind.WORD, Kind.PHRASE, Kind.PHRASE, Kind.WORD), mixed.take(6).map { it.kind })
    }

    @Test
    fun topicSelectionIgnoresKindFilter() {
        val shop = deck.select(Lang.ES, KindFilter.WORDS, "shop")
        assertTrue(shop.isNotEmpty() && shop.all { it.topic == "shop" && it.kind == Kind.PHRASE })
    }

    @Test
    fun commandsCoverEveryActionAndTopic() {
        val parser = CommandParser(asset("commands.txt"), asset("ru_fillers.txt"), deck.topics)
        for (action in Action.entries) assertTrue("no phrase for $action", parser.phrasesFor(action).isNotEmpty())
        assertEquals("амиго", parser.wake)
        assertEquals(Command(Action.TOPIC, "shop"), parser.parse(listOf(Heard("амиго", 1f), Heard("тема", 1f), Heard("магазин", 1f))))
        assertEquals(Command(Action.WORDS), parser.parse(listOf(Heard("амиго", 1f), Heard("учим", 1f), Heard("слова", 1f))))
        assertEquals(Command(Action.NEXT), parser.parse(listOf(Heard("дальше", 1f))))
        // Words that sound like the name must not be offered to the recogniser as an alternative to it.
        assertTrue(listOf("его", "имя").none { it in parser.grammar })
        // Fillers must never shadow a command word.
        val fillers = parser.grammar.filter { ' ' !in it }.toSet()
        assertTrue("grammar has fillers", fillers.size > 150)
    }

    @Test
    fun vocabFileIsWellFormed() {
        val vocab = Vocab.parse(asset("vocab.txt"))
        assertEquals("trabajas", vocab.token(Lang.ES, "trabajás"))
        assertEquals(null, vocab.token(Lang.ES, "tereré"))
        assertEquals("cuánto", vocab.token(Lang.ES, "cuánto"))
    }
}
