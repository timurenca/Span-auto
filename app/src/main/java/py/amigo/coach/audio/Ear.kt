package py.amigo.coach.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.SystemClock
import py.amigo.coach.AmigoLog
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import py.amigo.coach.core.Evaluator
import py.amigo.coach.core.Heard
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext

/**
 * Offline speech recognition (Vosk). Two recognisers listen to the same microphone at once:
 * one knows only the phrase being practised, the other only the Russian commands — so the learner
 * can answer in Spanish or say «дальше» without pressing anything.
 */
class Ear(context: Context) {
    class Request(
        /** Model folder name and the words the answer may consist of; null when the answer is not graded. */
        val targetModel: String?,
        val targetGrammar: List<String>?,
        val commandGrammar: List<String>?,
        /** Give up when nobody starts speaking within this time. */
        val startTimeoutMs: Long,
        val maxMs: Long,
        /** Silence that ends the answer. Long enough for a learner to think between words. */
        val silenceMs: Long,
        /** Called after each recognised chunk; return true to stop listening at once. */
        val done: (target: List<Heard>, command: List<Heard>) -> Boolean,
    )

    class Result(val target: List<Heard>, val command: List<Heard>, val spoke: Boolean, val micOk: Boolean)

    private val app = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "amigo-ear") }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val models = HashMap<String, Model>()
    private var commandRecognizer: Recognizer? = null
    private var commandKey: List<String>? = null
    @Volatile private var record: AudioRecord? = null
    private val buffer = ShortArray(CHUNK)

    fun isLoaded(name: String): Boolean = synchronized(models) { models.containsKey(name) }

    /** Unpacks (first time only) and loads a model. Takes a few seconds. */
    suspend fun load(name: String) = withContext(dispatcher) {
        if (isLoaded(name)) return@withContext
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        val dir = ModelStore.ensure(app, name)
        val model = Model(dir.absolutePath)
        synchronized(models) { models[name] = model }
    }

    /** Frees every model except the ones named. */
    suspend fun keepOnly(names: Set<String>) = withContext(dispatcher) {
        val drop = synchronized(models) { models.keys.filter { it !in names } }
        for (name in drop) {
            if (name == COMMAND_MODEL) continue
            synchronized(models) { models.remove(name) }?.close()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun openMic(source: Int): Boolean = withContext(dispatcher) {
        closeMicNow()
        try {
            val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, SAMPLE_RATE * 2))
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                AmigoLog.w("microphone (source $source) did not initialise")
                rec.release()
                return@withContext false
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                AmigoLog.w("microphone (source $source) did not start recording")
                rec.release()
                return@withContext false
            }
            record = rec
            true
        } catch (e: RuntimeException) {
            AmigoLog.w("cannot open the microphone (source $source)", e)
            false
        }
    }

    val micOpen: Boolean get() = record != null

    suspend fun closeMic() = withContext(dispatcher) { closeMicNow() }

    private fun closeMicNow() {
        record?.let {
            try { it.stop() } catch (_: RuntimeException) {}
            it.release()
        }
        record = null
    }

    suspend fun listen(request: Request): Result = withContext(dispatcher) {
        val rec = record ?: return@withContext Result(emptyList(), emptyList(), spoke = false, micOk = false)
        val targetRec = if (request.targetModel != null && request.targetGrammar != null) {
            val model = synchronized(models) { models[request.targetModel] }
            // A recogniser that cannot be built must cost one ungraded answer, not the whole lesson.
            model?.let {
                try {
                    Recognizer(it, SAMPLE_RATE.toFloat(), json(request.targetGrammar)).apply { setWords(true) }
                } catch (e: Exception) {
                    AmigoLog.w("cannot build the answer recogniser", e)
                    null
                }
            }
        } else null
        val commandRec = request.commandGrammar?.let { commandRecognizer(it) }
        val target = ArrayList<Heard>()
        val command = ArrayList<Heard>()
        var spoke = false
        var micOk = true
        try {
            // Drop what the microphone picked up while the app itself was speaking.
            while (rec.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING) > 0) Unit
            val start = SystemClock.elapsedRealtime()
            var lastActivity = start
            var lastTarget = ""
            var lastCommand = ""
            var filled = 0
            var lastData = start
            while (true) {
                coroutineContext.ensureActive()
                // Non-blocking, so that "stop" is obeyed even when the microphone has stalled.
                val got = rec.read(buffer, filled, buffer.size - filled, AudioRecord.READ_NON_BLOCKING)
                val now = SystemClock.elapsedRealtime()
                if (got < 0 || now - lastData > STALL_MS) {
                    AmigoLog.w(if (got < 0) "microphone read failed: $got" else "microphone gave no sound for ${now - lastData} ms")
                    micOk = false
                    break
                }
                if (got > 0) lastData = now
                filled += got
                if (filled < buffer.size) {
                    if (got == 0) Thread.sleep(15)
                    continue
                }
                val n = filled
                filled = 0
                var chunk = false
                if (targetRec != null) {
                    if (targetRec.acceptWaveForm(buffer, n)) {
                        val words = parse(targetRec.result)
                        lastTarget = ""
                        if (words.isNotEmpty()) { target += words; chunk = true; spoke = true; lastActivity = now }
                    } else {
                        val partial = partial(targetRec.partialResult)
                        if (partial != lastTarget) {
                            lastTarget = partial
                            if (partial.isNotEmpty()) { spoke = true; lastActivity = now }
                        }
                    }
                }
                if (commandRec != null) {
                    if (commandRec.acceptWaveForm(buffer, n)) {
                        val words = parse(commandRec.result)
                        lastCommand = ""
                        if (words.isNotEmpty()) { command += words; chunk = true; spoke = true; lastActivity = now }
                    } else {
                        val partial = partial(commandRec.partialResult)
                        if (partial != lastCommand) {
                            lastCommand = partial
                            if (partial.isNotEmpty()) { spoke = true; lastActivity = now }
                        }
                    }
                }
                if (chunk && request.done(target, command)) break
                if (!spoke && now - start > request.startTimeoutMs) break
                if (spoke && now - lastActivity > request.silenceMs) break
                if (now - start > request.maxMs) break
            }
            targetRec?.let { target += parse(it.finalResult) }
            commandRec?.let { command += parse(it.finalResult) }
        } finally {
            targetRec?.close()
        }
        Result(target, command, spoke || target.isNotEmpty() || command.isNotEmpty(), micOk)
    }

    private fun commandRecognizer(grammar: List<String>): Recognizer? {
        val model = synchronized(models) { models[COMMAND_MODEL] } ?: return null
        val existing = commandRecognizer
        if (existing != null && commandKey == grammar) {
            existing.reset()
            return existing
        }
        existing?.close()
        commandRecognizer = null
        commandKey = null
        return try {
            Recognizer(model, SAMPLE_RATE.toFloat(), json(grammar)).apply { setWords(true) }.also {
                commandRecognizer = it
                commandKey = grammar
            }
        } catch (e: Exception) {
            AmigoLog.w("cannot build the command recogniser", e)
            null
        }
    }

    private fun json(words: List<String>): String = JSONArray(words).toString()

    private fun parse(result: String): List<Heard> = try {
        val array = JSONObject(result).optJSONArray("result") ?: return emptyList()
        List(array.length()) { i ->
            val o = array.getJSONObject(i)
            Heard(o.getString("word"), o.optDouble("conf", 1.0).toFloat())
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun partial(result: String): String = try {
        JSONObject(result).optString("partial").trim()
    } catch (e: Exception) {
        ""
    }

    fun close() {
        executor.execute {
            closeMicNow()
            commandRecognizer?.close()
            commandRecognizer = null
            synchronized(models) {
                models.values.forEach { it.close() }
                models.clear()
            }
        }
        executor.shutdown()
    }

    companion object {
        const val COMMAND_MODEL = "ru"
        const val SAMPLE_RATE = 16000
        private const val STALL_MS = 3_000L
        private const val CHUNK = SAMPLE_RATE / 10
        @Suppress("unused") private const val UNK = Evaluator.UNK
    }
}
