package py.amigo.coach.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import py.amigo.coach.AmigoLog
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/** Short signals: hands are busy and eyes are on the road, so every state has its own sound. */
enum class Tone(val notes: List<Pair<Double, Int>>) {
    START(listOf(523.0 to 90, 659.0 to 90, 784.0 to 140)),
    LISTEN(listOf(880.0 to 110)),
    OK(listOf(660.0 to 90, 990.0 to 150)),
    FAIL(listOf(300.0 to 200)),
    PAUSE(listOf(520.0 to 110, 390.0 to 170)),
}

enum class VoiceState { OFFLINE, NEEDS_NETWORK, NOT_INSTALLED, MISSING }

/** Text-to-speech through the phone's own engine, which works offline once the voices are downloaded. */
class Speaker(context: Context) {
    private val app = context.applicationContext
    private var tts: TextToSpeech? = null
    private val waiting = ConcurrentHashMap<String, CancellableContinuation<Boolean>>()
    private var counter = 0
    private val initLock = Mutex()

    private enum class Spoken { YES, NO, ENGINE_DOWN }

    var attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    var engineName: String = ""
        private set

    suspend fun init(): Boolean = initLock.withLock {
        val ok = connect()
        if (ok && voiceCache == null) refreshVoices()
        ok
    }

    private suspend fun connect(): Boolean = withContext(Dispatchers.Main) {
        if (tts != null) return@withContext true
        val engines = app.packageManager
            .queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
            .map { it.serviceInfo.packageName }
        // Google's engine has the widest choice of downloadable voices; otherwise use the phone's default.
        val preferred = GOOGLE_TTS.takeIf { it in engines }
        var created: TextToSpeech? = null
        val ok = withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine { cont ->
                created = TextToSpeech(app, { status ->
                    if (cont.isActive) cont.resume(status == TextToSpeech.SUCCESS)
                }, preferred)
            }
        } ?: false
        val engine = created
        if (!ok || engine == null) {
            engine?.shutdown()
            return@withContext false
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) = finish(id, true)
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) = finish(id, false)
            override fun onError(id: String?, code: Int) = finish(id, false)
            override fun onStop(id: String?, interrupted: Boolean) = finish(id, false)
        })
        engineName = preferred ?: engine.defaultEngine.orEmpty()
        tts = engine
        true
    }

    private fun finish(id: String?, ok: Boolean) {
        val cont = waiting.remove(id ?: return) ?: return
        if (cont.isActive) cont.resume(ok)
    }

    /**
     * Asking the engine for its voices is a slow call (about 0.4 s on a Redmi), and it used to be made
     * before every utterance on the main thread: pauses in the dialogue and a frozen screen. The list is
     * now read once and refreshed only when the screen comes back (new voices may have been installed).
     */
    @Volatile private var voiceCache: List<Voice>? = null
    private var currentVoice: Voice? = null

    private fun voices(engine: TextToSpeech): List<Voice> = voiceCache ?: loadVoices(engine).also { voiceCache = it }

    private fun loadVoices(engine: TextToSpeech): List<Voice> = try {
        engine.voices?.toList().orEmpty()
    } catch (e: RuntimeException) {
        emptyList()
    }

    /** Re-reads the list of voices, off the main thread. */
    suspend fun refreshVoices() {
        val engine = tts ?: return
        val fresh = withContext(Dispatchers.IO) { loadVoices(engine) }
        voiceCache = fresh
        currentVoice = null
    }

    private fun pickVoice(engine: TextToSpeech, tags: List<String>): Voice? {
        val locales = tags.map { Locale.forLanguageTag(it) }
        val language = locales.first().language
        val iso3 = try { locales.first().isO3Language } catch (e: Exception) { language }
        fun rank(voice: Voice): Int {
            val i = locales.indexOfFirst { it.country.equals(voice.locale.country, true) || iso3Country(it) == voice.locale.country }
            return if (i < 0) tags.size else i
        }
        return voices(engine)
            .filter { it.locale.language == language || it.locale.language == iso3 }
            .minWithOrNull(
                compareBy<Voice>(
                    { if (TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in it.features.orEmpty()) 1 else 0 },
                    { if (it.isNetworkConnectionRequired) 1 else 0 },
                    { rank(it) },
                    { -it.quality },
                )
            )
    }

    private fun iso3Country(locale: Locale): String = try { locale.isO3Country } catch (e: Exception) { "" }

    fun voiceState(tags: List<String>): VoiceState {
        val engine = tts ?: return VoiceState.MISSING
        val voice = pickVoice(engine, tags)
        if (voice == null) {
            val known = tags.any { engine.isLanguageAvailable(Locale.forLanguageTag(it)) >= TextToSpeech.LANG_AVAILABLE }
            return if (known) VoiceState.OFFLINE else VoiceState.MISSING
        }
        return when {
            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in voice.features.orEmpty() -> VoiceState.NOT_INSTALLED
            voice.isNetworkConnectionRequired -> VoiceState.NEEDS_NETWORK
            else -> VoiceState.OFFLINE
        }
    }

    /** Speaks and returns when the phrase has been played to the end; false if it could not be said. */
    suspend fun say(text: String, tags: List<String>, rate: Float = 1f): Boolean {
        if (text.isBlank()) return true
        return when (speak(text, tags, rate)) {
            Spoken.YES -> true
            Spoken.NO -> false
            Spoken.ENGINE_DOWN -> {
                // The speech engine was updated or killed by the system: connect to it again, once.
                shutdown()
                init() && speak(text, tags, rate) == Spoken.YES
            }
        }
    }

    private suspend fun speak(text: String, tags: List<String>, rate: Float): Spoken = withContext(Dispatchers.Main) {
        val engine = tts ?: return@withContext Spoken.ENGINE_DOWN
        val voice = pickVoice(engine, tags)
        if (voice != null) {
            if (voice != currentVoice) {
                engine.voice = voice
                currentVoice = voice
            }
        } else {
            val locale = tags.map { Locale.forLanguageTag(it) }
                .firstOrNull { engine.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE } ?: return@withContext Spoken.NO
            engine.language = locale
            currentVoice = null
        }
        engine.setSpeechRate(rate)
        engine.setAudioAttributes(attributes)
        val id = "amigo-${counter++}"
        var refused = false
        val played = withTimeoutOrNull(5_000 + text.length * 300L) {
            suspendCancellableCoroutine { cont ->
                waiting[id] = cont
                cont.invokeOnCancellation {
                    waiting.remove(id)
                    engine.stop()
                }
                if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
                    waiting.remove(id)
                    refused = true
                    if (cont.isActive) cont.resume(false)
                }
            }
        }
        when {
            refused -> Spoken.ENGINE_DOWN
            played == true -> Spoken.YES
            else -> {
                AmigoLog.w(if (played == null) "speech timed out: $text" else "speech failed: $text")
                Spoken.NO
            }
        }
    }

    /** Plays a recording bundled with the app, e.g. audio/gn/p1a2b3c4d.mp3. Returns false when there is none. */
    suspend fun playAsset(path: String): Boolean = withContext(Dispatchers.Main) {
        val fd = try { app.assets.openFd(path) } catch (e: IOException) { return@withContext false }
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(attributes)
            fd.use { player.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            player.prepare()
            withTimeoutOrNull(20_000) {
                suspendCancellableCoroutine { cont ->
                    player.setOnCompletionListener { if (cont.isActive) cont.resume(true) }
                    player.setOnErrorListener { _, _, _ -> if (cont.isActive) cont.resume(false); true }
                    player.start()
                }
            } ?: false
        } catch (e: IOException) {
            Log.w("Amigo", "cannot play $path", e)
            false
        } catch (e: IllegalStateException) {
            false
        } finally {
            player.release()
        }
    }

    fun hasAsset(path: String): Boolean = try {
        app.assets.openFd(path).close()
        true
    } catch (e: IOException) {
        false
    }

    suspend fun tone(tone: Tone) {
        val pcm = synth(tone)
        val ms = pcm.size * 1000L / SAMPLE_RATE
        val track = withContext(Dispatchers.Default) {
            try {
                AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(
                        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build().also {
                        it.write(pcm, 0, pcm.size)
                        it.play()
                    }
            } catch (e: RuntimeException) {
                Log.w("Amigo", "cannot play tone", e)
                null
            }
        } ?: return
        try {
            // After a long silence the output (a Bluetooth one above all) needs time to wake up,
            // so wait for the sound itself rather than for the clock.
            withTimeoutOrNull(ms + 1_500) {
                while (played(track) < pcm.size) delay(20)
            }
            delay(60)
        } finally {
            track.release()
        }
    }

    private fun played(track: AudioTrack): Int = try {
        track.playbackHeadPosition
    } catch (e: RuntimeException) {
        Int.MAX_VALUE
    }

    private fun synth(tone: Tone): ShortArray {
        val total = tone.notes.sumOf { it.second } * SAMPLE_RATE / 1000
        val out = ShortArray(total)
        var offset = 0
        for ((freq, ms) in tone.notes) {
            val n = ms * SAMPLE_RATE / 1000
            val fade = SAMPLE_RATE / 100
            for (i in 0 until n) {
                val envelope = min(1.0, min(i, n - 1 - i) / fade.toDouble())
                out[offset + i] = (sin(2 * PI * freq * i / SAMPLE_RATE) * envelope * 0.28 * Short.MAX_VALUE).toInt().toShort()
            }
            offset += n
        }
        return out
    }

    fun stop() {
        tts?.stop()
    }

    fun shutdown() {
        tts?.shutdown()
        tts = null
        voiceCache = null
        currentVoice = null
    }

    companion object {
        private const val GOOGLE_TTS = "com.google.android.tts"
        private const val SAMPLE_RATE = 22050
    }
}
