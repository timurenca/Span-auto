package py.amigo.coach.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import py.amigo.coach.AmigoLog
import py.amigo.coach.Prefs
import py.amigo.coach.audio.MicMode
import py.amigo.coach.audio.VoiceState
import py.amigo.coach.core.Kind
import py.amigo.coach.core.KindFilter
import py.amigo.coach.core.Lang
import py.amigo.coach.core.Strictness
import py.amigo.coach.service.CoachService
import py.amigo.coach.service.Phase
import py.amigo.coach.service.UiState
import py.amigo.coach.service.Verdict

private val Background = Color(0xFF0B1120)
private val Card = Color(0xFF131C2E)
private val Accent = Color(0xFF10B981)
private val AccentSoft = Color(0xFF6EE7B7)
private val Warn = Color(0xFFF59E0B)
private val Danger = Color(0xFFF43F5E)
private val TextMain = Color(0xFFF1F5F9)
private val TextDim = Color(0xFF94A3B8)

class MainActivity : ComponentActivity() {

    private var service by mutableStateOf<CoachService?>(null)
    private var resumes by mutableIntStateOf(0)
    private var autoStartPending = false
    private lateinit var prefs: Prefs

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val bound = (binder as CoachService.LocalBinder).service
            service = bound
            maybeAutoStart()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Without the microphone the service does not start a lesson but says why on the screen.
        service?.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AmigoLog.init(this)
        prefs = Prefs(this)
        // "Окей Google, открой Амиго" should be enough to begin a lesson. A rotated screen is not a launch;
        // a task restored after the system killed the app is.
        autoStartPending = savedInstanceState == null || !launchedBefore
        launchedBefore = true
        bindService(Intent(this, CoachService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, surface = Card, background = Background)) {
                Surface(Modifier.fillMaxSize(), color = Background) {
                    val bound = service
                    if (bound == null) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
                    } else {
                        AmigoScreen(bound, prefs, resumes, ::startLesson, ::installVoices)
                    }
                }
            }
        }
    }

    /** The app was already open in the background and has been launched again. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_MAIN) {
            autoStartPending = true
            maybeAutoStart()
        }
    }

    private fun maybeAutoStart() {
        val bound = service ?: return
        if (autoStartPending && prefs.autoStart && hasMic() && !bound.state.value.running) bound.start()
        autoStartPending = false
    }

    override fun onResume() {
        super.onResume()
        resumes++
    }

    override fun onDestroy() {
        unbindService(connection)
        super.onDestroy()
    }

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startLesson() {
        val missing = ArrayList<String>()
        if (!hasMic()) missing.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) missing.add(Manifest.permission.POST_NOTIFICATIONS)
        if (hasMic()) service?.start()
        if (missing.isNotEmpty()) permissionRequest.launch(missing.toTypedArray())
    }

    private companion object {
        /** Lives as long as the process: tells a restored task from a rotated screen. */
        var launchedBefore = false
    }

    /** Opens the phone's screen where offline voices are downloaded. */
    private fun installVoices() {
        val attempts = listOf(
            Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage("com.google.android.tts"),
            Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
            Intent("com.android.settings.TTS_SETTINGS"),
        )
        for (intent in attempts) {
            try {
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                continue
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AmigoScreen(service: CoachService, prefs: Prefs, resumes: Int, onStart: () -> Unit, onInstallVoices: () -> Unit) {
    val s by service.state.collectAsState()
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Амиго", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TextMain)

        LessonCard(s)

        s.error?.let { message ->
            Panel(color = Color(0xFF3B1420)) {
                Text(message, color = Color(0xFFFECDD3), fontSize = 14.sp)
                TextButton(onClick = { service.clearError() }) { Text("Понятно", color = TextMain) }
            }
        }

        if (!s.running) {
            Button(
                onClick = onStart,
                modifier = Modifier.fillMaxWidth().height(64.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color(0xFF052E22)),
            ) { Text("▶  Начать урок", fontSize = 20.sp, fontWeight = FontWeight.Bold) }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ControlButton(if (s.paused) "▶ Дальше" else "⏸ Пауза", Modifier.weight(1f)) { service.togglePause() }
                ControlButton("↻ Повтори", Modifier.weight(1f)) { service.repeat() }
                ControlButton("⏭ Пропусти", Modifier.weight(1f)) { service.skip() }
            }
            OutlinedButton(onClick = { service.stop() }, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(16.dp)) {
                Text("■  Закончить урок", color = Danger, fontSize = 16.sp)
            }
        }

        Panel {
            Label("Язык")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Lang.entries.forEach { lang -> Chip(lang.title, s.lang == lang) { service.setLang(lang) } }
            }
            Label("Что учим")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KindFilter.entries.forEach { kind ->
                    Chip(kind.ruName.replaceFirstChar { it.uppercase() }, s.topicId == null && s.kind == kind) { service.setKind(kind) }
                }
            }
            Label("Тема")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val shown = s.topics.filter { s.kind == KindFilter.ALL || (it.kind == Kind.WORD) == (s.kind == KindFilter.WORDS) }
                shown.forEach { topic -> Chip(topic.title, s.topicId == topic.id) { service.setTopic(if (s.topicId == topic.id) null else topic.id) } }
            }
            Text(
                "Выучено ${s.stats.learned} из ${s.stats.total} · в работе ${s.stats.started} · пора повторить ${s.stats.due}",
                color = AccentSoft, fontSize = 13.sp,
            )
        }

        SettingsPanel(service, prefs, s)
        VoicesPanel(service, resumes, onInstallVoices)
        HelpPanel()
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun LessonCard(s: UiState) {
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val dot = when (s.phase) {
                Phase.LISTENING -> Accent
                Phase.SPEAKING -> Warn
                Phase.PAUSED -> TextDim
                Phase.PREPARING -> Warn
                Phase.IDLE -> Color(0xFF334155)
            }
            Box(Modifier.size(10.dp).background(dot, CircleShape))
            Spacer(Modifier.width(8.dp))
            val status = when {
                !s.running -> "Готов. Наушники надел — и поехали."
                s.status.isNotEmpty() -> s.status
                else -> "Урок идёт"
            }
            Text(status, color = TextDim, fontSize = 13.sp)
        }
        if (s.running && s.ru.isNotEmpty()) {
            Text(s.ru, color = TextDim, fontSize = 17.sp)
            Text(s.target, color = TextMain, fontSize = 26.sp, fontWeight = FontWeight.Bold, lineHeight = 32.sp)
            when (s.verdict) {
                Verdict.RIGHT -> Text("✓ Услышал: «${s.heard}»", color = Accent, fontSize = 15.sp)
                Verdict.WRONG -> Text("✗ Услышал: «${s.heard}»", color = Danger, fontSize = 15.sp)
                Verdict.SILENT -> Text("Ничего не услышал", color = TextDim, fontSize = 15.sp)
                Verdict.COMMAND -> Text("Выполняю команду", color = AccentSoft, fontSize = 15.sp)
                Verdict.NONE -> Unit
            }
            if (s.running) Text(
                if (s.headsetMic) "🎧 слушаю через гарнитуру" else "📱 слушаю через микрофон телефона",
                color = TextDim, fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun SettingsPanel(service: CoachService, prefs: Prefs, s: UiState) {
    var rate by remember { mutableFloatStateOf(prefs.rate) }
    var strictness by remember { mutableStateOf(prefs.strictness) }
    var mic by remember { mutableStateOf(prefs.mic) }
    var autoStart by remember { mutableStateOf(prefs.autoStart) }
    var confirmReset by remember { mutableStateOf(false) }
    // The voice commands «медленнее» / «быстрее» change the speed too.
    LaunchedEffect(s.phase) { rate = prefs.rate }

    Panel {
        Label("Скорость иностранной речи: ${"%.2f".format(rate)}×")
        Slider(
            value = rate,
            onValueChange = { rate = it },
            onValueChangeFinished = { prefs.rate = rate },
            valueRange = Prefs.RATE_MIN..Prefs.RATE_MAX,
        )
        Label("Строгость проверки")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Strictness.entries.forEach { level ->
                Chip(level.ruName.replaceFirstChar { it.uppercase() }, strictness == level) {
                    strictness = level
                    prefs.strictness = level
                }
            }
        }
        Label("Микрофон")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MicMode.entries.forEach { mode ->
                Chip(mode.ruName, mic == mode) {
                    mic = mode
                    prefs.mic = mode
                }
            }
        }
        Text(
            "«Авто»: если подключена Bluetooth-гарнитура, слушаю через её микрофон (звук станет как в телефонном звонке). " +
                "«Телефон»: звук в наушниках лучше, но телефон должен тебя слышать — не из глубокого кармана. " +
                "Изменение действует со следующего урока.",
            color = TextDim, fontSize = 12.sp,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Начинать урок сразу при открытии", color = TextMain, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Switch(checked = autoStart, onCheckedChange = {
                autoStart = it
                prefs.autoStart = it
            })
        }
        if (!s.running) TextButton(onClick = { confirmReset = true }) {
            Text("Сбросить прогресс: ${s.lang.ruName}", color = TextDim)
        }
    }

    if (confirmReset) AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text("Сбросить прогресс?") },
        text = { Text("Всё выученное по языку «${s.lang.ruName}» будет забыто, и обучение начнётся сначала.") },
        confirmButton = {
            TextButton(onClick = {
                confirmReset = false
                service.resetProgress()
            }) { Text("Сбросить", color = Danger) }
        },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Отмена") } },
    )
}

@Composable
private fun VoicesPanel(service: CoachService, resumes: Int, onInstallVoices: () -> Unit) {
    var report by remember { mutableStateOf<List<Pair<String, VoiceState>>?>(null) }
    // Re-check after coming back from the phone's voice settings.
    LaunchedEffect(resumes) { report = service.voiceReport() }
    Panel {
        Label("Голоса на телефоне")
        val lines = report
        when {
            lines == null -> Text("Проверяю…", color = TextDim, fontSize = 13.sp)
            lines.isEmpty() -> Text("Синтез речи не найден. Установи «Синтезатор речи Google».", color = Danger, fontSize = 13.sp)
            else -> lines.forEach { (name, state) ->
                val (text, color) = when (state) {
                    VoiceState.OFFLINE -> "готов, работает без интернета" to Accent
                    VoiceState.NEEDS_NETWORK -> "только через интернет — скачай голос" to Warn
                    VoiceState.NOT_INSTALLED -> "не скачан" to Danger
                    VoiceState.MISSING -> "нет голоса" to Danger
                }
                Row {
                    Text(name, color = TextMain, fontSize = 14.sp, modifier = Modifier.width(110.dp))
                    Text(text, color = color, fontSize = 14.sp)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onInstallVoices) { Text("Установить голоса", color = TextMain) }
            OutlinedButton(onClick = { service.testVoices() }) { Text("Послушать", color = TextMain) }
        }
        Text("Гуарани: системного голоса не существует, поэтому фразы на гуарани записаны в самом приложении.", color = TextDim, fontSize = 12.sp)
    }
}

@Composable
private fun HelpPanel() {
    Panel {
        Label("Голосовые команды")
        val commands = listOf(
            "дальше" to "следующая фраза",
            "повтори" to "сказать ещё раз",
            "по словам" to "медленно, по одному слову",
            "перевод" to "напомнить по-русски",
            "не знаю" to "подсказать ответ",
            "медленнее / быстрее" to "скорость речи",
            "пауза" to "подождать",
            "Амиго, продолжай" to "снять с паузы",
            "Амиго, учим слова / фразы / всё вместе" to "что учим",
            "Амиго, тема магазин" to "выбрать тему; «Амиго, все темы» — снять",
            "Амиго, испанский / португальский / английский / гуарани" to "сменить язык",
            "Амиго, легко" to "больше это не спрашивать",
            "Амиго, статистика" to "сколько выучено",
            "Амиго, помощь" to "перечислить команды голосом",
            "Амиго, хватит" to "закончить урок",
        )
        commands.forEach { (say, what) ->
            Row {
                Text("«$say»", color = AccentSoft, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text(what, color = TextDim, fontSize = 13.sp, modifier = Modifier.weight(1f))
            }
        }
        Text(
            "Команды слушаю после сигнала, вместо ответа. Команды про текущую фразу — просто словом; всё, что меняет урок, — " +
                "с именем «Амиго», чтобы испанское слово случайно не переключило язык или тему. С именем любая команда " +
                "распознаётся надёжнее. Кнопка на наушниках ставит на паузу и снимает с неё.",
            color = TextDim, fontSize = 12.sp,
        )
    }
}

@Composable
private fun Panel(color: Color = Card, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(color, RoundedCornerShape(20.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

@Composable
private fun Label(text: String) {
    Text(text, color = TextDim, fontSize = 12.sp, fontWeight = FontWeight.Medium)
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(text, fontSize = 13.sp) })
}

@Composable
private fun ControlButton(text: String, modifier: Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier.height(56.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B), contentColor = TextMain),
    ) { Text(text, fontSize = 13.sp, maxLines = 1) }
}
