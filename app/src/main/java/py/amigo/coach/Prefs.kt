package py.amigo.coach

import android.content.Context
import py.amigo.coach.audio.MicMode
import py.amigo.coach.core.KindFilter
import py.amigo.coach.core.Lang
import py.amigo.coach.core.Progress
import py.amigo.coach.core.Strictness
import java.io.File

/** Settings and learning progress. Everything stays on the phone. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("amigo", Context.MODE_PRIVATE)
    private val dir = context.filesDir

    var lang: Lang
        get() = Lang.byCode(sp.getString("lang", null))
        set(v) = sp.edit().putString("lang", v.code).apply()

    var kind: KindFilter
        get() = KindFilter.byName(sp.getString("kind", null))
        set(v) = sp.edit().putString("kind", v.name).apply()

    /** Topic id, or null for "all topics". */
    var topic: String?
        get() = sp.getString("topic", null)
        set(v) = sp.edit().putString("topic", v).apply()

    /** Speed of the foreign voice: 1.0 is the voice's normal speed. */
    var rate: Float
        get() = sp.getFloat("rate", 0.85f)
        set(v) = sp.edit().putFloat("rate", v.coerceIn(RATE_MIN, RATE_MAX)).apply()

    var strictness: Strictness
        get() = Strictness.byName(sp.getString("strictness", null))
        set(v) = sp.edit().putString("strictness", v.name).apply()

    var mic: MicMode
        get() = MicMode.entries.firstOrNull { it.name == sp.getString("mic", null) } ?: MicMode.AUTO
        set(v) = sp.edit().putString("mic", v.name).apply()

    /** Start the lesson as soon as the app is opened — for "Окей Google, открой Амиго". */
    var autoStart: Boolean
        get() = sp.getBoolean("autoStart", true)
        set(v) = sp.edit().putBoolean("autoStart", v).apply()

    /** The long spoken introduction is given once. */
    var introduced: Boolean
        get() = sp.getBoolean("introduced", false)
        set(v) = sp.edit().putBoolean("introduced", v).apply()

    fun loadProgress(lang: Lang): Progress {
        val file = File(dir, "progress_${lang.code}.txt")
        return if (file.exists()) Progress.parse(file.readText()) else Progress()
    }

    fun saveProgress(lang: Lang, progress: Progress) {
        val file = File(dir, "progress_${lang.code}.txt")
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(progress.serialize())
        tmp.renameTo(file)
    }

    fun resetProgress(lang: Lang) {
        File(dir, "progress_${lang.code}.txt").delete()
    }

    companion object {
        const val RATE_MIN = 0.5f
        const val RATE_MAX = 1.2f
    }
}
