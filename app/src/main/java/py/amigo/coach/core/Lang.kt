package py.amigo.coach.core

/** Language the user is learning. Russian is always the base (prompt) language. */
enum class Lang(
    val code: String,
    /** «испанский» — used in spoken Russian prompts and as a voice command. */
    val ruName: String,
    val title: String,
    /** Vosk model folder under assets/models, or null when no offline recognizer exists. */
    val model: String?,
    /** Preferred text-to-speech locales, best first. */
    val ttsTags: List<String>,
) {
    ES("es", "испанский", "Español 🇵🇾", "es",
        listOf("es-US", "es-MX", "es-AR", "es-PY", "es-CO", "es-CL", "es-PE", "es-UY", "es-419", "es-ES")),
    PT("pt", "португальский", "Português 🇧🇷", "pt", listOf("pt-BR", "pt-PT")),
    EN("en", "английский", "English", "en", listOf("en-US", "en-GB", "en-AU", "en-IN")),
    GN("gn", "гуарани", "Guaraní", null, emptyList());

    companion object {
        fun byCode(code: String?): Lang = entries.firstOrNull { it.code == code } ?: ES
        const val RU_MODEL = "ru"
        val RU_TTS = listOf("ru-RU")
    }
}

enum class Kind { PHRASE, WORD }

enum class KindFilter(val ruName: String) {
    PHRASES("фразы"), WORDS("слова"), ALL("всё вместе");

    fun accepts(kind: Kind) = when (this) {
        PHRASES -> kind == Kind.PHRASE
        WORDS -> kind == Kind.WORD
        ALL -> true
    }

    companion object {
        fun byName(name: String?): KindFilter = entries.firstOrNull { it.name == name } ?: PHRASES
    }
}

data class Topic(
    val id: String,
    val title: String,
    val kind: Kind,
    /** Russian words that select this topic by voice: «тема магазин». */
    val keywords: List<String>,
)

data class Item(
    val id: String,
    val kind: Kind,
    val topic: String,
    val ru: String,
    val texts: Map<Lang, String>,
) {
    fun text(lang: Lang): String? = texts[lang]
}

data class Deck(val topics: List<Topic>, val items: List<Item>) {
    fun topic(id: String?): Topic? = topics.firstOrNull { it.id == id }

    fun select(lang: Lang, kind: KindFilter, topicId: String?): List<Item> {
        val base = items.filter { it.texts.containsKey(lang) }
        if (topicId != null && topic(topicId) != null) return base.filter { it.topic == topicId }
        val phrases = base.filter { it.kind == Kind.PHRASE }
        val words = base.filter { it.kind == Kind.WORD }
        return when (kind) {
            KindFilter.PHRASES -> phrases
            KindFilter.WORDS -> words
            KindFilter.ALL -> interleave(phrases, words)
        }
    }

    /** Two phrases, then one word, keeping each list's own order. */
    private fun interleave(a: List<Item>, b: List<Item>): List<Item> {
        val out = ArrayList<Item>(a.size + b.size)
        var i = 0
        var j = 0
        while (i < a.size || j < b.size) {
            repeat(2) { if (i < a.size) out.add(a[i++]) }
            if (j < b.size) out.add(b[j++])
        }
        return out
    }
}
