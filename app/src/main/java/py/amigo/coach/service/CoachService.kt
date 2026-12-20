package py.amigo.coach.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import py.amigo.coach.AmigoLog
import py.amigo.coach.Prefs
import py.amigo.coach.R
import py.amigo.coach.audio.AudioRouter
import py.amigo.coach.audio.Ear
import py.amigo.coach.audio.MicMode
import py.amigo.coach.audio.ModelStore
import py.amigo.coach.audio.Speaker
import py.amigo.coach.audio.Tone
import py.amigo.coach.audio.VoiceState
import py.amigo.coach.core.Action
import py.amigo.coach.core.Command
import py.amigo.coach.core.CommandParser
import py.amigo.coach.core.ContentParser
import py.amigo.coach.core.Deck
import py.amigo.coach.core.Evaluator
import py.amigo.coach.core.Item
import py.amigo.coach.core.Kind
import py.amigo.coach.core.KindFilter
import py.amigo.coach.core.Lang
import py.amigo.coach.core.Outcome
import py.amigo.coach.core.Pick
import py.amigo.coach.core.Progress
import py.amigo.coach.core.Scheduler
import py.amigo.coach.core.Stage
import py.amigo.coach.core.Stats
import py.amigo.coach.core.Target
import py.amigo.coach.core.Topic
import py.amigo.coach.core.Vocab
import py.amigo.coach.ui.MainActivity

enum class Phase { IDLE, PREPARING, SPEAKING, LISTENING, PAUSED }

enum class Verdict { NONE, RIGHT, WRONG, SILENT, COMMAND }

data class UiState(
    val running: Boolean = false,
    val paused: Boolean = false,
    val phase: Phase = Phase.IDLE,
    val status: String = "",
    val lang: Lang = Lang.ES,
    val kind: KindFilter = KindFilter.PHRASES,
    val topicId: String? = null,
    val topics: List<Topic> = emptyList(),
    val ru: String = "",
    val target: String = "",
    val heard: String = "",
    val verdict: Verdict = Verdict.NONE,
    val stats: Stats = Stats(0, 0, 0, 0),
    val headsetMic: Boolean = false,
    val error: String? = null,
)

/**
 * The lesson runs here, in a foreground service, so it keeps going with the screen off and the
 * phone in a pocket. One coroutine drives the whole dialogue: speak, beep, listen, judge, repeat.
 */
class CoachService : Service() {

    inner class LocalBinder : Binder() {
        val service: CoachService get() = this@CoachService
    }

    private class Content(val deck: Deck, val vocab: Vocab, val commands: CommandParser)

    private sealed class CardEnd {
        class Done(val outcome: Outcome) : CardEnd()
        class Cmd(val command: Command) : CardEnd()
        /** Nobody has answered for several cards in a row. */
        object Silence : CardEnd()
    }

    private sealed class Raced<out T> {
        class Value<T>(val value: T) : Raced<T>()
        class External(val command: Command) : Raced<Nothing>()
    }

    private enum class Next { CONTINUE, REDO, STOP }
    private enum class PauseReason { USER, SILENCE, FOCUS }
    private val warnedVoices = HashSet<Lang>()
    private var speechFailureShown = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private lateinit var prefs: Prefs
    private lateinit var speaker: Speaker
    private lateinit var ear: Ear
    private lateinit var router: AudioRouter
    private lateinit var content: Deferred<Content>

    private var session: Job? = null
    /** Buttons, headset keys and audio-focus changes reach the lesson through this channel. */
    private val external = Channel<Command>(Channel.CONFLATED)
    private var mediaSession: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var pausedByFocus = false
    private var silentCards = 0
    @Volatile private var deckCache: Deck? = null

    override fun onCreate() {
        super.onCreate()
        AmigoLog.init(this)
        prefs = Prefs(this)
        speaker = Speaker(this)
        ear = Ear(this)
        router = AudioRouter(this)
        content = scope.async(Dispatchers.IO) {
            fun read(name: String) = assets.open("content/$name").bufferedReader().use { it.readText() }
            val deck = ContentParser.deck(read("phrases.txt"), read("words.txt"))
            deckCache = deck
            AmigoLog.i("content: ${deck.items.size} items in ${deck.topics.size} topics")
            Content(deck, Vocab.parse(read("vocab.txt")), CommandParser(read("commands.txt"), read("ru_fillers.txt"), deck.topics))
        }
        createChannel()
        publishFilters()
    }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start()
            ACTION_STOP -> stop()
            ACTION_PAUSE -> togglePause()
            ACTION_NEXT -> skip()
        }
        if (session?.isActive != true) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        releaseSessionResources()
        speaker.shutdown()
        ear.close()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- controls

    fun start() {
        if (session?.isActive == true) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            update { copy(error = "Нужен доступ к микрофону: без него я не услышу ответ.") }
            return
        }
        try {
            ContextCompat.startForegroundService(this, Intent(this, CoachService::class.java))
            val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            ServiceCompat.startForeground(this, NOTIFICATION, buildNotification(), types)
        } catch (e: RuntimeException) {
            // Android refuses a microphone service that is started while the app is not on screen.
            AmigoLog.w("cannot start in the foreground", e)
            update { copy(error = "Открой приложение и нажми «Начать»: Android не даёт включить микрофон из фона.") }
            return
        }
        if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Amigo::lesson")
        wakeLock?.acquire(6 * 60 * 60 * 1000L)
        while (external.tryReceive().isSuccess) Unit
        pausedByFocus = false
        silentCards = 0
        AmigoLog.i("lesson start: ${prefs.lang} ${prefs.kind} topic=${prefs.topic} mic=${prefs.mic}")
        session = scope.launch {
            try {
                runSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AmigoLog.e("lesson failed", e)
                update { copy(error = "Что-то сломалось: ${e.message ?: e.javaClass.simpleName}") }
            } finally {
                withContext(NonCancellable) {
                    AmigoLog.i("lesson end")
                    speaker.stop()
                    ear.closeMic()
                    releaseSessionResources()
                    update { copy(running = false, paused = false, phase = Phase.IDLE, status = "", headsetMic = false) }
                    refreshStats()
                    ServiceCompat.stopForeground(this@CoachService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    fun stop() {
        session?.cancel()
    }

    fun togglePause() = send(Command(Action.PAUSE))
    fun skip() = send(Command(Action.NEXT))
    fun repeat() = send(Command(Action.REPEAT))

    fun setLang(lang: Lang) {
        if (_state.value.running) send(Command(lang.action)) else {
            prefs.lang = lang
            publishFilters()
        }
    }

    fun setKind(kind: KindFilter) {
        val action = when (kind) {
            KindFilter.PHRASES -> Action.PHRASES
            KindFilter.WORDS -> Action.WORDS
            KindFilter.ALL -> Action.MIX
        }
        if (_state.value.running) send(Command(action)) else {
            prefs.kind = kind
            prefs.topic = null
            publishFilters()
        }
    }

    fun setTopic(topicId: String?) {
        val command = if (topicId == null) Command(Action.ALL_TOPICS) else Command(Action.TOPIC, topicId)
        if (_state.value.running) send(command) else {
            applyFilter(command, null)
            publishFilters()
        }
    }

    fun resetProgress() {
        if (_state.value.running) return
        prefs.resetProgress(prefs.lang)
        publishFilters()
    }

    fun clearError() = update { copy(error = null) }

    /** Which voices the phone has. Opens the speech engine if needed. */
    suspend fun voiceReport(): List<Pair<String, VoiceState>> {
        if (!speaker.init()) return emptyList()
        // Voices may have been downloaded while the user was in the phone's settings.
        speaker.refreshVoices()
        return listOf(
            "Русский" to speaker.voiceState(Lang.RU_TTS),
            "Español" to speaker.voiceState(Lang.ES.ttsTags),
            "Português" to speaker.voiceState(Lang.PT.ttsTags),
            "English" to speaker.voiceState(Lang.EN.ttsTags),
        )
    }

    /** Says a sample in every language so the voices can be checked by ear. */
    fun testVoices() {
        if (_state.value.running) return
        scope.launch {
            if (!speaker.init()) return@launch
            speaker.say("Проверка голоса.", Lang.RU_TTS)
            speaker.say("Hola, ¿cómo estás?", Lang.ES.ttsTags, prefs.rate)
            speaker.say("Oi, tudo bem?", Lang.PT.ttsTags, prefs.rate)
            speaker.say("Hi, how are you?", Lang.EN.ttsTags, prefs.rate)
        }
    }

    private fun send(command: Command) {
        if (session?.isActive == true) external.trySend(command)
    }

    private val Lang.action: Action
        get() = when (this) {
            Lang.ES -> Action.LANG_ES
            Lang.PT -> Action.LANG_PT
            Lang.EN -> Action.LANG_EN
            Lang.GN -> Action.LANG_GN
        }

    // ---------------------------------------------------------------- the lesson

    private suspend fun runSession() {
        update {
            copy(running = true, paused = false, phase = Phase.PREPARING, status = "Готовлюсь…", error = null,
                verdict = Verdict.NONE, heard = "", ru = "", target = "")
        }
        val c = content.await()
        if (!speaker.init()) {
            update { copy(error = "Не запускается синтез речи. Проверь в настройках телефона раздел «Синтез речи».") }
            return
        }
        warnedVoices.clear()
        speechFailureShown = false
        if (speaker.voiceState(Lang.RU_TTS) in NO_VOICE) {
            update { copy(error = "На телефоне нет русского голоса, поэтому подсказки не прозвучат. Нажми «Установить голоса» внизу экрана.") }
        }
        router.acquire(prefs.mic, ::onFocusChange)
        if (router.headsetMic && !router.awaitHeadset()) {
            // The headset did not open its call channel: its microphone is out of reach.
            router.release()
            router.acquire(MicMode.PHONE, ::onFocusChange)
        }
        speaker.attributes = router.playbackAttributes
        if (!ear.openMic(router.recordSource) && router.headsetMic) usePhoneMic()
        update { copy(headsetMic = router.headsetMic) }
        routeChangedAt = SystemClock.elapsedRealtime()
        startMediaSession()
        watchHeadphones(true)
        speaker.tone(Tone.START)

        var key: Triple<Lang, KindFilter, String?>? = null
        var items: List<Item> = emptyList()
        var progress = Progress()
        var scheduler = Scheduler(items, progress, System::currentTimeMillis)
        var redo: Pick? = null

        lesson@ while (true) {
            val lang = prefs.lang
            val wanted = Triple(lang, prefs.kind, prefs.topic)
            if (wanted != key) {
                redo = null
                items = c.deck.select(lang, prefs.kind, prefs.topic)
                if (items.isEmpty()) {
                    if (prefs.topic != null) {
                        ru("В этой теме на этом языке пока пусто. Включаю все темы.")
                        prefs.topic = null
                    } else if (prefs.kind != KindFilter.ALL) {
                        prefs.kind = KindFilter.ALL
                    } else {
                        ru("Для этого языка пока нет материалов.")
                        break@lesson
                    }
                    publishFilters()
                    continue@lesson
                }
                progress = prefs.loadProgress(lang)
                scheduler = Scheduler(items, progress, System::currentTimeMillis)
                if (!prepareModels(lang)) {
                    update { copy(error = "Не удалось загрузить языковую модель. Переустанови приложение.") }
                    break@lesson
                }
                key = wanted
                publishFilters()
                update { copy(stats = scheduler.stats()) }
                announce(c, lang)
            }

            if (router.headsetMic && !router.headsetConnected()) usePhoneMic()
            val pick = redo ?: scheduler.next() ?: break@lesson
            redo = null
            val end = when (val raced = race { runCard(c, lang, pick, items) }) {
                is Raced.Value -> raced.value
                is Raced.External -> CardEnd.Cmd(raced.command)
            }
            when (end) {
                is CardEnd.Done -> {
                    scheduler.report(pick.item, end.outcome)
                    prefs.saveProgress(lang, progress)
                    update { copy(stats = scheduler.stats()) }
                }
                is CardEnd.Silence -> if (pause(c, PauseReason.SILENCE)) redo = pick else break@lesson
                is CardEnd.Cmd -> when (handle(end.command, c, pick, scheduler)) {
                    Next.CONTINUE -> {
                        prefs.saveProgress(lang, progress)
                        update { copy(stats = scheduler.stats()) }
                    }
                    Next.REDO -> redo = pick
                    Next.STOP -> {
                        ru("Пока! До встречи.")
                        break@lesson
                    }
                }
            }
        }
    }

    /** The headset's microphone is gone or never came: go on with the phone's own. */
    private suspend fun usePhoneMic(): Boolean {
        AmigoLog.i("switching to the phone microphone")
        ear.closeMic()
        router.release()
        router.acquire(MicMode.PHONE, ::onFocusChange)
        speaker.attributes = router.playbackAttributes
        val ok = ear.openMic(router.recordSource)
        routeChangedAt = SystemClock.elapsedRealtime()
        update { copy(headsetMic = false) }
        return ok
    }

    /**
     * The microphone stopped delivering sound: a phone call, the voice assistant or another app took it,
     * or the Bluetooth link hiccupped. Before, this ended the lesson; now the microphone is opened again.
     */
    private suspend fun reopenMic(): Boolean {
        AmigoLog.w("reopening the microphone")
        ear.closeMic()
        if (router.headsetMic && !router.headsetConnected()) return usePhoneMic()
        delay(300)
        if (ear.openMic(router.recordSource)) return true
        return router.headsetMic && usePhoneMic()
    }

    private suspend fun prepareModels(lang: Lang): Boolean {
        val needed = listOfNotNull(Ear.COMMAND_MODEL, lang.model)
        val missing = needed.filter { !ear.isLoaded(it) }
        if (missing.isEmpty()) return true
        status(Phase.PREPARING, "Загружаю язык…")
        if (missing.any { !ModelStore.isReady(this, it) }) ru("Первый запуск языка. Распаковываю, подожди немного.")
        return try {
            ear.keepOnly(needed.toSet())
            missing.forEach { ear.load(it) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AmigoLog.e("cannot load speech model", e)
            false
        }
    }

    private suspend fun announce(c: Content, lang: Lang) {
        val what = c.deck.topic(prefs.topic)?.title ?: prefs.kind.ruName
        if (!prefs.introduced) {
            prefs.introduced = true
            ru("Привет! Я Амиго. Я говорю фразу по-русски, потом на иностранном языке. " +
                "После сигнала повтори её вслух. Получилось — идём дальше, нет — попробуем ещё раз. " +
                "Мной можно управлять голосом: дальше, повтори, не знаю, пауза. " +
                "А чтобы сменить урок, зови меня по имени: Амиго, учим слова. Амиго, тема магазин. " +
                "Остальное расскажу, если скажешь: Амиго, помощь.")
        }
        ru("Учим ${lang.ruName}. $what.")
        if (lang.model == null) {
            ru("Для этого языка нет проверки произношения. Слушай и повторяй после сигнала.")
        } else if (warnedVoices.add(lang)) when (speaker.voiceState(lang.ttsTags)) {
            VoiceState.MISSING, VoiceState.NOT_INSTALLED -> {
                update { copy(error = "На телефоне не установлен голос для языка «${lang.ruName}». Нажми «Установить голоса» внизу экрана.") }
                ru("Внимание: на телефоне не установлен голос для этого языка. Открой Амиго и нажми: установить голоса.")
            }
            VoiceState.NEEDS_NETWORK -> {
                update { copy(error = "Голос для языка «${lang.ruName}» пока работает только через интернет. Чтобы учиться без сети, нажми «Установить голоса» и скачай его.") }
                ru("Внимание: голос для этого языка работает только через интернет. Чтобы учиться без сети, открой Амиго и скачай голос.")
            }
            VoiceState.OFFLINE -> Unit
        }
    }

    private suspend fun runCard(c: Content, lang: Lang, pick: Pick, items: List<Item>): CardEnd {
        val item = pick.item
        val text = item.text(lang) ?: return CardEnd.Done(Outcome.SKIP)
        val target = Target.of(text, lang, c.vocab)
        val graded = target.canCheck
        var stage = if (pick.stage == Stage.RECALL && graded) Stage.RECALL else Stage.REPEAT
        val maxAttempts = if (item.kind == Kind.WORD) 2 else 3
        val distractors = if (graded && target.checkable <= 2) distractors(c, lang, item, items) else emptyList()
        var attempts = 0
        var recallFailed = false
        var helped = false
        var micRetries = 0

        update { copy(ru = item.ru, target = if (stage == Stage.RECALL) "…" else text, heard = "", verdict = Verdict.NONE) }
        syncMediaSession()
        ru(item.ru)
        if (stage == Stage.REPEAT) {
            delay(200)
            sayTarget(lang, item, text)
        }

        while (true) {
            speaker.tone(Tone.LISTEN)
            status(Phase.LISTENING, if (stage == Stage.RECALL) "Вспомни и скажи…" else "Слушаю тебя…")
            val strictness = prefs.strictness
            val recall = stage == Stage.RECALL
            val words = target.words.size
            val startTimeout = if (recall) 7_000L else 5_000L
            val result = ear.listen(
                Ear.Request(
                    targetModel = lang.model.takeIf { graded },
                    targetGrammar = if (graded) listOf(target.grammarPhrase) + distractors + Evaluator.UNK else null,
                    commandGrammar = c.commands.grammar,
                    startTimeoutMs = startTimeout,
                    maxMs = startTimeout + 2_500 + 800L * words,
                    silenceMs = if (recall) 1_800 else 1_300,
                    done = { heardTarget, heardCommand ->
                        val eval = Evaluator.evaluate(target, heardTarget, strictness)
                        eval.passed || (eval.score < COMMAND_MAX_SCORE && c.commands.parse(heardCommand) != null)
                    },
                )
            )
            if (!result.micOk) {
                if (micRetries++ < MIC_RETRIES && reopenMic()) continue
                AmigoLog.e("microphone is dead, ending the lesson")
                update { copy(error = "Микрофон перестал отвечать. Попробуй другой режим микрофона в настройках.") }
                return CardEnd.Cmd(Command(Action.STOP))
            }
            val eval = Evaluator.evaluate(target, result.target, strictness)
            val command = if (eval.passed) null else c.commands.parse(result.command).takeIf { !graded || eval.score < COMMAND_MAX_SCORE }
            val heardText = result.target.filter { it.word != Evaluator.UNK }.joinToString(" ") { it.word }
            val passed = if (graded) eval.passed else result.spoke && command == null
            AmigoLog.i("${item.id} ${stage.name.lowercase()}: heard «$heardText» score=${"%.2f".format(eval.score)} " +
                "passed=$passed command=${command?.action} commandWords=${result.command.joinToString(" ") { it.word }}")

            when {
                passed -> {
                    silentCards = 0
                    update { copy(heard = heardText, verdict = Verdict.RIGHT, target = text) }
                    speaker.tone(Tone.OK)
                    praise(lang)
                    // After a recall the correct version is played once more: the last thing heard should be the model.
                    if (recall) sayTarget(lang, item, text)
                    return CardEnd.Done(if (helped) Outcome.HARD else if (recallFailed) Outcome.FAIL else Outcome.PASS)
                }
                command != null -> {
                    silentCards = 0
                    update { copy(heard = "команда", verdict = Verdict.COMMAND) }
                    when (command.action) {
                        Action.REPEAT -> {
                            if (recall) ru(item.ru) else sayTarget(lang, item, text)
                        }
                        Action.TRANSLATE -> {
                            ru(item.ru)
                            if (!recall) sayTarget(lang, item, text)
                        }
                        Action.SPELL -> {
                            stage = Stage.REPEAT
                            update { copy(target = text) }
                            spell(lang, item, text, target)
                        }
                        Action.HARD -> {
                            helped = true
                            stage = Stage.REPEAT
                            update { copy(target = text) }
                            ru("Правильно так.")
                            sayTarget(lang, item, text, slow = true)
                        }
                        else -> return CardEnd.Cmd(command)
                    }
                }
                !result.spoke -> {
                    update { copy(heard = "", verdict = Verdict.SILENT) }
                    silentCards++
                    if (silentCards >= SILENT_LIMIT) return CardEnd.Silence
                    if (recall) {
                        recallFailed = true
                        stage = Stage.REPEAT
                        update { copy(target = text) }
                        ru("Правильно так.")
                    }
                    sayTarget(lang, item, text)
                }
                else -> {
                    silentCards = 0
                    attempts++
                    update { copy(heard = heardText.ifEmpty { "не разобрал" }, verdict = Verdict.WRONG, target = text) }
                    speaker.tone(Tone.FAIL)
                    when {
                        recall -> {
                            recallFailed = true
                            stage = Stage.REPEAT
                            attempts = 0
                            ru("Правильно так.")
                            sayTarget(lang, item, text, slow = true)
                        }
                        attempts >= maxAttempts -> {
                            ru("Вернёмся к этому позже.")
                            return CardEnd.Done(Outcome.FAIL)
                        }
                        attempts == 1 || target.words.size < 3 -> {
                            ru("Ещё раз.")
                            sayTarget(lang, item, text, slow = true)
                        }
                        else -> {
                            ru("По словам.")
                            spell(lang, item, text, target)
                        }
                    }
                }
            }
        }
    }

    /** A handful of other short answers, so that a single word has to be told apart from its neighbours. */
    private fun distractors(c: Content, lang: Lang, item: Item, items: List<Item>): List<String> =
        items.asSequence()
            .filter { it.id != item.id && it.kind == item.kind }
            .shuffled()
            .mapNotNull { other -> other.text(lang)?.let { Target.of(it, lang, c.vocab) } }
            .filter { it.canCheck && it.checkable <= 2 }
            .map { it.grammarPhrase }
            .distinct()
            .take(12)
            .toList()

    private suspend fun handle(command: Command, c: Content, pick: Pick, scheduler: Scheduler): Next {
        when (command.action) {
            Action.NEXT -> scheduler.report(pick.item, Outcome.SKIP)
            Action.KNOWN -> {
                scheduler.report(pick.item, Outcome.KNOWN)
                speaker.tone(Tone.OK)
            }
            Action.STOP -> return Next.STOP
            Action.PAUSE -> {
                val byFocus = command.topicId == FOCUS
                // A short interruption (a timer, a notification) may be over before we get here.
                if (byFocus && !pausedByFocus) return Next.REDO
                val reason = if (byFocus) PauseReason.FOCUS else PauseReason.USER
                return if (pause(c, reason)) Next.REDO else Next.STOP
            }
            Action.SLOWER -> {
                prefs.rate -= 0.1f
                ru("Говорю медленнее.")
                return Next.REDO
            }
            Action.FASTER -> {
                prefs.rate += 0.1f
                ru("Говорю быстрее.")
                return Next.REDO
            }
            Action.HELP -> {
                ru(HELP)
                return Next.REDO
            }
            Action.STATS -> {
                val s = scheduler.stats()
                ru("Выучено ${s.learned} из ${s.total}. Ещё в работе: ${s.started}.")
                return Next.REDO
            }
            Action.REPEAT, Action.TRANSLATE, Action.SPELL, Action.HARD, Action.RESUME -> return Next.REDO
            else -> applyFilter(command, c.deck)
        }
        return Next.CONTINUE
    }

    /** Language, kind and topic switches. The lesson loop notices the change and rebuilds the deck. */
    private fun applyFilter(command: Command, deck: Deck?) {
        when (command.action) {
            Action.PHRASES -> { prefs.kind = KindFilter.PHRASES; prefs.topic = null }
            Action.WORDS -> { prefs.kind = KindFilter.WORDS; prefs.topic = null }
            Action.MIX -> { prefs.kind = KindFilter.ALL; prefs.topic = null }
            Action.ALL_TOPICS -> prefs.topic = null
            Action.TOPIC -> {
                prefs.topic = command.topicId
                val topic = (deck ?: loadedDeck())?.topic(command.topicId)
                if (topic != null) prefs.kind = if (topic.kind == Kind.WORD) KindFilter.WORDS else KindFilter.PHRASES
            }
            else -> command.action.lang?.let { prefs.lang = it }
        }
    }

    /** Returns true to go on with the lesson, false to end it. */
    private suspend fun pause(c: Content, reason: PauseReason): Boolean {
        AmigoLog.i("pause: $reason")
        update { copy(paused = true, phase = Phase.PAUSED, status = "Пауза. Скажи: «Амиго, продолжай»") }
        syncMediaSession()
        if (reason != PauseReason.FOCUS) {
            speaker.tone(Tone.PAUSE)
            ru(if (reason == PauseReason.SILENCE) "Тебя не слышно, ставлю на паузу. Чтобы продолжить, скажи: Амиго, продолжай."
            else "Пауза. Чтобы продолжить, скажи: Амиго, продолжай.")
            status(Phase.PAUSED, "Пауза. Скажи: «Амиго, продолжай»")
        }
        val deadline = SystemClock.elapsedRealtime() + PAUSE_LIMIT_MS
        var resume: Boolean? = null
        while (resume == null) {
            if (SystemClock.elapsedRealtime() > deadline) {
                ru("Долгая пауза. Выключаюсь.")
                resume = false
                break
            }
            val raced = race {
                ear.listen(Ear.Request(null, null, c.commands.grammar, 15_000, 20_000, 1_000) { _, heard ->
                    c.commands.parse(heard, requireWake = true) != null
                })
            }
            when (raced) {
                is Raced.External -> when (raced.command.action) {
                    Action.STOP -> resume = false
                    Action.PAUSE, Action.RESUME, Action.NEXT, Action.REPEAT -> resume = true
                    else -> {
                        applyFilter(raced.command, c.deck)
                        resume = true
                    }
                }
                is Raced.Value -> {
                    if (!raced.value.micOk) {
                        // Without this the pause could no longer hear «Амиго, продолжай» after a phone call.
                        delay(1_000)
                        reopenMic()
                    }
                    val command = c.commands.parse(raced.value.command, requireWake = true)
                    when (command?.action) {
                        null, Action.PAUSE, Action.HELP, Action.STATS, Action.KNOWN -> Unit
                        Action.STOP -> resume = false
                        Action.PHRASES, Action.WORDS, Action.MIX, Action.TOPIC, Action.ALL_TOPICS,
                        Action.LANG_ES, Action.LANG_PT, Action.LANG_EN, Action.LANG_GN -> {
                            applyFilter(command, c.deck)
                            resume = true
                        }
                        else -> resume = true
                    }
                }
            }
        }
        val goOn = resume == true
        pausedByFocus = false
        silentCards = 0
        update { copy(paused = false) }
        syncMediaSession()
        if (goOn) {
            router.requestFocus()
            speaker.tone(Tone.START)
        }
        return goOn
    }

    /** Runs [block] until it finishes or a button / headset key / focus change interrupts it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T> race(block: suspend () -> T): Raced<T> = coroutineScope {
        val work = async { block() }
        val interrupt = async { external.receive() }
        select<Raced<T>> {
            work.onAwait {
                interrupt.cancel()
                // A button pressed at the very moment the work ended was already taken off the channel:
                // put it back, otherwise the press is silently lost.
                if (interrupt.isCompleted && !interrupt.isCancelled) external.trySend(interrupt.getCompleted())
                Raced.Value(it)
            }
            interrupt.onAwait {
                work.cancelAndJoin()
                Raced.External(it)
            }
        }
    }

    // ---------------------------------------------------------------- speaking

    private suspend fun ru(text: String) {
        status(Phase.SPEAKING, _state.value.status)
        if (!speaker.say(text, Lang.RU_TTS, 1.05f)) speechFailed("русский")
    }

    /** A lesson of beeps only is worse than an error on the screen. */
    private fun speechFailed(language: String) {
        AmigoLog.w("could not speak ($language)")
        if (speechFailureShown) return
        speechFailureShown = true
        if (_state.value.error == null) update {
            copy(error = "Не получилось произнести фразу ($language). Проверь, что офлайн-голос скачан: кнопка «Установить голоса» внизу экрана.")
        }
    }

    private suspend fun sayTarget(lang: Lang, item: Item, text: String, slow: Boolean = false) {
        status(Phase.SPEAKING, "Говорю…")
        val rate = prefs.rate * if (slow) 0.8f else 1f
        if (lang.ttsTags.isEmpty()) {
            // Guaraní has no system voice: use the bundled recording, or a Spanish voice as a rough guide.
            if (!speaker.playAsset("audio/${lang.code}/${item.id}.mp3")) speaker.say(text, Lang.ES.ttsTags, rate)
        } else {
            if (!speaker.say(text, lang.ttsTags, rate)) speechFailed(lang.ruName)
        }
    }

    private suspend fun spell(lang: Lang, item: Item, text: String, target: Target) {
        if (lang.ttsTags.isEmpty() || target.words.size < 2) {
            sayTarget(lang, item, text, slow = true)
            return
        }
        status(Phase.SPEAKING, "По словам…")
        for (word in target.words) {
            speaker.say(word, lang.ttsTags, prefs.rate * 0.75f)
            delay(350)
        }
        sayTarget(lang, item, text)
    }

    private suspend fun praise(lang: Lang) {
        val options = PRAISE[lang] ?: return
        speaker.say(options.random(), lang.ttsTags, 1f)
    }

    // ---------------------------------------------------------------- state for the screen

    private inline fun update(change: UiState.() -> UiState) {
        _state.value = _state.value.change()
    }

    private fun status(phase: Phase, text: String) = update { copy(phase = phase, status = text) }

    private fun loadedDeck(): Deck? = deckCache

    /** Pushes language / kind / topic from the settings to the screen. */
    private fun publishFilters() {
        val lang = prefs.lang
        val kind = prefs.kind
        update { copy(lang = lang, kind = kind, topicId = prefs.topic) }
        scope.launch {
            val deck = content.await().deck
            val available = deck.items.filter { it.texts.containsKey(lang) }.map { it.topic }.toSet()
            update { copy(topics = deck.topics.filter { it.id in available }) }
            if (!_state.value.running) refreshStats()
        }
    }

    private fun refreshStats() {
        val deck = loadedDeck() ?: return
        val lang = prefs.lang
        val items = deck.select(lang, prefs.kind, prefs.topic)
        update { copy(stats = Scheduler(items, prefs.loadProgress(lang), System::currentTimeMillis).stats()) }
    }

    // ---------------------------------------------------------------- system plumbing

    private fun onFocusChange(change: Int) {
        AmigoLog.i("audio focus change: $change")
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (!_state.value.paused) {
                // A phone call or another player: stop talking and wait quietly.
                pausedByFocus = true
                send(Command(Action.PAUSE, FOCUS))
            }
            AudioManager.AUDIOFOCUS_GAIN -> if (pausedByFocus) {
                if (_state.value.paused) send(Command(Action.RESUME)) else pausedByFocus = false
            }
        }
    }

    /** Headphones unplugged or switched off: do not go on teaching the whole bus through the loudspeaker. */
    private val headphonesGone = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Our own switch to the headset's call channel must not count as "headphones gone".
            val settled = SystemClock.elapsedRealtime() - routeChangedAt > 3_000
            if (settled && !_state.value.paused) send(Command(Action.PAUSE))
        }
    }
    private var watchingHeadphones = false
    private var routeChangedAt = 0L

    private fun watchHeadphones(on: Boolean) {
        if (on == watchingHeadphones) return
        try {
            if (on) ContextCompat.registerReceiver(
                this, headphonesGone, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED,
            ) else unregisterReceiver(headphonesGone)
            watchingHeadphones = on
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot watch the headphones", e)
        }
    }

    private fun startMediaSession() {
        val media = MediaSession(this, "Amigo")
        media.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = send(Command(Action.RESUME))
            override fun onPause() = send(Command(Action.PAUSE))
            override fun onSkipToNext() = send(Command(Action.NEXT))
            override fun onSkipToPrevious() = send(Command(Action.REPEAT))
            override fun onStop() = stop()
        })
        media.isActive = true
        mediaSession = media
        syncMediaSession()
    }

    /** Keeps the lock-screen player and the headset buttons in step with the lesson. */
    private fun syncMediaSession() {
        val media = mediaSession ?: return
        val s = _state.value
        media.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP)
                .setState(if (s.paused) PlaybackState.STATE_PAUSED else PlaybackState.STATE_PLAYING,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build()
        )
        media.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, s.target.ifEmpty { getString(R.string.app_name) })
                .putString(MediaMetadata.METADATA_KEY_ARTIST, s.ru.ifEmpty { "Учим ${s.lang.ruName}" })
                .build()
        )
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, buildNotification())
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot update notification", e)
        }
    }

    private fun releaseSessionResources() {
        watchHeadphones(false)
        router.release()
        mediaSession?.let {
            it.isActive = false
            it.release()
        }
        mediaSession = null
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, "Урок", NotificationManager.IMPORTANCE_LOW)
        channel.description = "Показывается, пока идёт урок"
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val s = _state.value
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        fun action(code: Int, name: String, title: String, icon: Int): Notification.Action {
            val intent = PendingIntent.getService(this, code, Intent(this, CoachService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Action.Builder(Icon.createWithResource(this, icon), title, intent).build()
        }
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_amigo)
            .setContentTitle(s.target.ifEmpty { "Амиго: учим ${s.lang.ruName}" })
            .setContentText(s.ru.ifEmpty { "Урок идёт. Скажи «пауза» или «Амиго, хватит»." })
            .setContentIntent(open)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(1, ACTION_PAUSE, if (s.paused) "Продолжить" else "Пауза",
                if (s.paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause))
            .addAction(action(2, ACTION_NEXT, "Дальше", android.R.drawable.ic_media_next))
            .addAction(action(3, ACTION_STOP, "Стоп", android.R.drawable.ic_menu_close_clear_cancel))
        val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        mediaSession?.let { style.setMediaSession(it.sessionToken) }
        return builder.setStyle(style).build()
    }

    companion object {
        const val ACTION_START = "py.amigo.coach.START"
        const val ACTION_STOP = "py.amigo.coach.STOP"
        const val ACTION_PAUSE = "py.amigo.coach.PAUSE"
        const val ACTION_NEXT = "py.amigo.coach.NEXT"
        private const val TAG = "Amigo"
        private const val CHANNEL = "amigo_lesson"
        private const val NOTIFICATION = 7

        /** A command is believed only when the answer itself was clearly not the phrase. */
        private const val COMMAND_MAX_SCORE = 0.5f
        private const val SILENT_LIMIT = 3
        /** How many times one card may reopen a microphone that went silent before the lesson gives up. */
        private const val MIC_RETRIES = 2
        private const val PAUSE_LIMIT_MS = 10 * 60 * 1000L

        private val PRAISE = mapOf(
            Lang.ES to listOf("¡Muy bien!", "¡Perfecto!", "¡Eso es!", "¡Excelente!", "¡Bien dicho!"),
            Lang.PT to listOf("Muito bem!", "Perfeito!", "Isso aí!", "Ótimo!", "Boa!"),
            Lang.EN to listOf("Great!", "Perfect!", "Well done!", "Exactly!", "Nice!"),
        )

        /** Marks a pause asked for by the system (a call, another player) rather than by the learner. */
        private const val FOCUS = "focus"
        private val NO_VOICE = setOf(VoiceState.MISSING, VoiceState.NOT_INSTALLED)
        private const val HELP = "Команды про текущую фразу говори просто словом. " +
            "Дальше — следующая фраза. Повтори — скажу ещё раз. " +
            "По словам — произнесу медленно, по одному слову. Перевод — напомню по-русски. " +
            "Не знаю — подскажу ответ. Медленнее или быстрее — скорость речи. Пауза — подожду. " +
            "Остальное говори с моим именем. Амиго, учим слова. Амиго, учим фразы. Амиго, всё вместе. " +
            "Амиго, тема магазин. Тема бассейн, тема кондиционер, тема аренда, тема путешествие и другие. Амиго, все темы — снять выбор. " +
            "Амиго, испанский, португальский, английский или гуарани — смена языка. " +
            "Амиго, легко — больше не спрашивать эту фразу. Амиго, статистика — сколько выучено. " +
            "Амиго, продолжай — снять с паузы. Амиго, хватит — закончить урок."
    }
}
