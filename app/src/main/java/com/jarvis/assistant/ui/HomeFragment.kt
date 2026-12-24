package com.jarvis.assistant.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.PersistableBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.os.Bundle
import android.view.*
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.fragment.app.Fragment
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.jarvis.assistant.VoiceDiagnostics
import com.jarvis.assistant.CrashReporter
import com.jarvis.assistant.R
import com.jarvis.assistant.Settings
import com.jarvis.assistant.memory.MemoryActivity
import com.jarvis.assistant.service.JarvisService
import com.jarvis.assistant.service.JarvisService.Companion.Phase

class HomeFragment : Fragment() {
    private var phase by mutableStateOf(Phase.OFF)
    private var status by mutableStateOf("")
    private var query by mutableStateOf<String?>(null)
    private var result by mutableStateOf<String?>(null)
    private var report by mutableStateOf<String?>(null)
    private var needsSetup by mutableStateOf(false)
    private var menu by mutableStateOf(false)
    private var panel by mutableStateOf(false)
    private lateinit var settings: Settings

    internal fun openPanel() { panel = true }
    fun openMenu() { menu = true }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        settings = Settings(requireContext())
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { Home() }
        }
    }

    override fun onResume() {
        super.onResume()
        needsSetup = Setup.remaining(requireContext()).any { it.required && !(settings.textOnly && it == Setup.Item.MICROPHONE) } || settings.primary() == null
        JarvisService.statusListener = { refresh() }
        refresh()
    }

    private fun refresh() {
        phase = if (JarvisService.running) JarvisService.phase else Phase.OFF
        status = if (phase == Phase.OFF) "" else JarvisService.status
        query = JarvisService.lastTask
        result = JarvisService.lastResult
    }

    override fun onPause() {
        JarvisService.statusListener = null
        super.onPause()
    }

    private fun navigate(tab: Int) {
        menu = false
        (activity as? MainActivity)?.goTo(tab)
    }

    private fun memory(history: Boolean) {
        menu = false
        startActivity(Intent(requireContext(), MemoryActivity::class.java).putExtra(MemoryActivity.EXTRA_HISTORY, history))
    }

    private fun togglePower() {
        if (JarvisService.running) JarvisService.stop(requireContext()) else startJarvis()
        view?.postDelayed({ refresh() }, 400)
        menu = false
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable private fun Home() {
        val app = requireContext().applicationContext
        LaunchedEffect(Unit) { report = withContext(Dispatchers.IO) { CrashReporter.pending(app) } }
        val focus = LocalFocusManager.current
        var input by remember { mutableStateOf("") }
        val listening = phase == Phase.LISTENING
        val working = phase == Phase.WORKING || phase == Phase.SPEAKING
        val submit = {
            if (input.isNotBlank() && startJarvis(JarvisService.ACTION_RUN, input.trim())) {
                input = ""
                focus.clearFocus()
            }
        }
        Box(Modifier.fillMaxSize().background(Paper), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 580.dp).fillMaxSize().imePadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 23.dp, vertical = 14.dp), verticalArrangement = Arrangement.SpaceBetween) {
                Spacer(Modifier.height(0.dp))
                if (report != null) {
                    Entry(stringResource(R.string.crash_share), "Отчёт о сбое") {
                        val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, "Jarvis crash report").putExtra(Intent.EXTRA_TEXT, report)
                        try {
                            startActivity(Intent.createChooser(share, getString(R.string.crash_share_title)))
                        } catch (_: android.content.ActivityNotFoundException) {
                            Toast.makeText(app, "Нет приложения для отправки", Toast.LENGTH_SHORT).show()
                        } catch (_: SecurityException) {
                            Toast.makeText(app, "Система запретила отправку", Toast.LENGTH_SHORT).show()
                        }
                    }
                    Entry("Скопировать отчёт") {
                        val clip = ClipData.newPlainText("JARVIS", report)
                        clip.description.extras = PersistableBundle().apply {
                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                        }
                        val clipboard = app.getSystemService(ClipboardManager::class.java)
                        val copied = try {
                            clipboard?.setPrimaryClip(clip)
                            clipboard != null
                        } catch (_: SecurityException) { false }
                        Toast.makeText(app, if (copied) "Отчёт скопирован" else "Буфер обмена недоступен", Toast.LENGTH_SHORT).show()
                    }
                    if (VoiceDiagnostics.hasTrace() && "Trace: protobuf" in report.orEmpty()) {
                        Entry("Экспортировать нативный отчёт") {
                            android.app.AlertDialog.Builder(requireContext())
                                .setMessage("Файл Android может содержать адреса, пути и личные данные. Не публикуйте его. Сохранить копию?")
                                .setNegativeButton("Отмена", null)
                                .setPositiveButton("Сохранить") { _, _ ->
                                    try { exportTrace.launch("jarvis-trace.pb") }
                                    catch (_: android.content.ActivityNotFoundException) {
                                        Toast.makeText(app, "Нет приложения для сохранения", Toast.LENGTH_SHORT).show()
                                    }
                                }.show()
                        }
                    }
                    Entry(stringResource(R.string.dismiss)) { dismissReport() }
                }
                Hero(listening, working)
                Column {
                    query?.let { Copy(it, 14, Muted, Modifier.padding(vertical = 8.dp)) }
                    result?.let {
                        Copy(it, modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp)
                            .background(Surface, RoundedCornerShape(18.dp)).verticalScroll(rememberScrollState()).padding(14.dp))
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (!settings.textOnly) Quick("Вызов", ::openPanel)
                        Quick("Память") { memory(false) }
                        Quick("Сообщения") {
                            try {
                                startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MESSAGING))
                            } catch (_: android.content.ActivityNotFoundException) {
                                Toast.makeText(requireContext(), "Приложение сообщений недоступно", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    Spacer(Modifier.height(7.dp))
                    val shape = RoundedCornerShape(28.dp)
                    Row(Modifier.fillMaxWidth().shadow(3.dp, shape, spotColor = Rule, ambientColor = Rule)
                        .background(Surface, shape).border(1.dp, Rule, shape).padding(start = 16.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        BasicTextField(input, { input = it }, Modifier.weight(1f).heightIn(min = 48.dp),
                            textStyle = TextStyle(Ink, 13.sp), cursorBrush = SolidColor(Ink), singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { submit() }),
                            decorationBox = { field ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (input.isEmpty()) Copy("Спросите что-нибудь", color = Muted)
                                    field()
                                }
                            })
                        when {
                            input.isNotBlank() -> Glyph(R.drawable.p_send, "Отправить", submit, Ink)
                            listening || working -> Glyph(R.drawable.p_close, "Остановить", { stopTask() }, Sage)
                            !settings.textOnly -> Glyph(R.drawable.p_mic, "Голосовая активация", { startJarvis(JarvisService.ACTION_LISTEN) }, Ink)
                        }
                    }
                }
            }
        }
        if (panel || menu) Sheet(listening, working)
    }

    @Composable private fun Hero(listening: Boolean, working: Boolean) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically)) {
            val label = when {
                listening -> "МИКРОФОН ВКЛЮЧЁН"
                phase == Phase.SPEAKING -> "ОТВЕТ"
                working -> "В РАБОТЕ"
                needsSetup -> "ЗАВЕРШИТЬ НАСТРОЙКУ"
                else -> "ГОТОВ К ДИАЛОГУ"
            }
            Copy(label, 10, Muted, Modifier.clickable {
                if (needsSetup) navigate(if (settings.primary() == null) R.id.nav_models else R.id.nav_settings)
                else openMenu()
            }, tracking = .13f, medium = true)
            Wave(Modifier.size(202.dp).align(Alignment.CenterHorizontally)
                .clickable(onClickLabel = "Вызов", onClick = ::openPanel))
            Column {
                Copy(if (listening) "Слушаю…" else if (phase == Phase.SPEAKING) "Говорю…" else if (working) "Выполняю…" else "Добрый день.",
                    42, serif = true, tracking = -.05f)
                Spacer(Modifier.height(8.dp))
                if (!listening && !working) Copy(status.ifBlank { "Ваше время — только ваше." }, color = Muted)
            }
        }
    }

    @Composable private fun Wave(modifier: Modifier) {
        AndroidView(factory = { ArcReactorView(it) }, modifier = modifier,
            update = { it.mode = when (phase) {
                Phase.OFF -> ArcReactorView.Mode.OFF
                Phase.IDLE -> ArcReactorView.Mode.IDLE
                Phase.LISTENING -> ArcReactorView.Mode.LISTENING
                Phase.WORKING -> ArcReactorView.Mode.WORKING
                Phase.SPEAKING -> ArcReactorView.Mode.SPEAKING
            } })
    }

    @Composable private fun Quick(text: String, click: () -> Unit) {
        Box(Modifier.clickable(onClick = click).heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
            Copy(text, 12, modifier = Modifier.border(1.dp, Rule, RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 9.dp))
        }
    }

    @Composable private fun Sheet(listening: Boolean, working: Boolean) {
        val close = { panel = false; menu = false }
        Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            SideEffect { window?.setDimAmount(0f) }
            Box(Modifier.fillMaxSize().background(Color(0x44222222)), contentAlignment = Alignment.BottomCenter) {
                Spacer(Modifier.matchParentSize().clickable(onClickLabel = "Закрыть", onClick = close))
                Column(Modifier.padding(14.dp).widthIn(max = 520.dp).fillMaxWidth().background(Paper, RoundedCornerShape(30.dp))
                    .verticalScroll(rememberScrollState()).padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Wave(Modifier.size(64.dp))
                        Copy("Jarvis", 16, modifier = Modifier.weight(1f).padding(start = 14.dp), medium = true)
                        Glyph(R.drawable.p_close, "Закрыть", close)
                    }
                    if (menu) {
                        if (!settings.textOnly) Entry(if (phase == Phase.OFF) "Включить Jarvis" else "Выключить Jarvis", settings.wakePromptPhrase) { togglePower() }
                        Entry("Модели", settings.primary()?.name.orEmpty()) { navigate(R.id.nav_models) }
                        Entry("История") { memory(true) }
                        Entry("Сценарии") { close(); startActivity(Intent(requireContext(), RoutinesActivity::class.java)) }
                        Entry("Настройки") { navigate(R.id.nav_settings) }
                    } else {
                        Copy(if (listening) "Слушаю вас." else if (phase == Phase.SPEAKING) "Говорю…" else if (working) "Выполняю…" else "Чем помочь?", 20,
                            modifier = Modifier.padding(vertical = 12.dp), medium = true)
                        if (working || listening) query?.let { Copy(it, 14) }
                        else Copy(if (settings.textOnly) "Текстовый режим" else status.ifBlank { "Нажмите, чтобы начать голосовой ввод." }, 14)
                        Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val pill = Modifier.weight(1f).heightIn(min = 48.dp)
                            if (working || listening || !settings.textOnly) Box(pill.background(Ink, RoundedCornerShape(50)).clickable {
                                if (listening || working) stopTask() else startJarvis(JarvisService.ACTION_LISTEN)
                            }, contentAlignment = Alignment.Center) {
                                Copy(if (listening || working) "Остановить" else "Говорить", 12, Paper)
                            }
                            Box(pill.background(Rule, RoundedCornerShape(50)).clickable(onClick = close),
                                contentAlignment = Alignment.Center) { Copy("Закрыть", 12) }
                        }
                    }
                }
            }
        }
    }

    private fun stopTask() { if (JarvisService.running) startJarvis(JarvisService.ACTION_STOP_TASK) }
    private val exportTrace = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val app = context?.applicationContext ?: return@registerForActivityResult
        if (uri != null) lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                try {
                    app.contentResolver.openOutputStream(uri, "wt")?.use { VoiceDiagnostics.export(app, it) } != null
                } catch (_: java.io.IOException) { false } catch (_: RuntimeException) { false }
            }
            Toast.makeText(app, if (saved) "Файл сохранён" else "Не удалось сохранить файл", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dismissReport() {
        val app = requireContext().applicationContext
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { CrashReporter.dismiss(app) }
            report = null
        }
    }

    private fun startJarvis(action: String? = null, task: String? = null): Boolean {
        val started = JarvisService.start(requireContext(), action, task)
        if (!started && settings.textOnly) {
            Toast.makeText(requireContext(), "Не удалось запустить текстовый режим.", Toast.LENGTH_SHORT).show()
        } else if (!started) {
            Toast.makeText(requireContext(), getString(R.string.needs_mic), Toast.LENGTH_LONG).show()
            requireActivity().requestPermissions(Setup.PERMISSIONS, 1)
        }
        return started
    }
}
