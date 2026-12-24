package com.jarvis.assistant.service

import com.jarvis.assistant.VoiceDiagnostics
import com.jarvis.assistant.VoiceDiagnostics.Event
import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.R
import com.jarvis.assistant.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.apps.YouTubeAction
import com.jarvis.assistant.Settings
import com.jarvis.assistant.agent.AgentHost
import com.jarvis.assistant.agent.PhoneAgent
import com.jarvis.assistant.agent.Llm
import com.jarvis.assistant.agent.AgentResult
import com.jarvis.assistant.agent.ChatSession
import com.jarvis.assistant.agent.RateLimited
import com.jarvis.assistant.ai.AiMode
import com.jarvis.assistant.ai.AiRouter
import com.jarvis.assistant.ai.Endpoints
import com.jarvis.assistant.ai.LocalServerManager
import com.jarvis.assistant.ai.LocalWarmup
import com.jarvis.assistant.ai.TaskKind
import com.jarvis.assistant.memory.MemoryStore
import com.jarvis.assistant.memory.MemoryPrompt
import com.jarvis.assistant.memory.SensitiveFilter
import com.jarvis.assistant.persona.DailyGreeting
import com.jarvis.assistant.persona.GreetingStore
import com.jarvis.assistant.persona.Persona
import com.jarvis.assistant.persona.ReplyLanguage
import com.jarvis.assistant.runtime.EmbeddedRuntime
import com.jarvis.assistant.tasks.Interrupt
import com.jarvis.assistant.tasks.TaskHistory
import com.jarvis.assistant.tasks.TaskBoard
import com.jarvis.assistant.tasks.TaskControl
import com.jarvis.assistant.tasks.TaskType
import com.jarvis.assistant.routines.Routine
import com.jarvis.assistant.routines.RoutineRun
import com.jarvis.assistant.routines.RoutineStore
import com.jarvis.assistant.runtime.RuntimeConfig
import com.jarvis.assistant.router.AppMatcher
import com.jarvis.assistant.router.FastActionExecutor
import com.jarvis.assistant.router.FastCommand
import com.jarvis.assistant.router.FastCommandRouter
import com.jarvis.assistant.router.MemoryIntent
import com.jarvis.assistant.router.MemoryIntentParser
import com.jarvis.assistant.router.PhraseCorrector
import com.jarvis.assistant.router.TaskRouting
import com.jarvis.assistant.util.LatencyTrace
import com.jarvis.assistant.voice.ReplyStreamer
import com.jarvis.assistant.voice.Kokoro
import com.jarvis.assistant.ui.MainActivity
import com.jarvis.assistant.voice.CommandListener
import com.jarvis.assistant.voice.Speaker
import com.jarvis.assistant.voice.VoiceInput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.TimeUnit

/**
 * Long-running foreground service: waits for "Hey Jarvis", listens for the command, runs the
 * phone agent on a worker thread, and speaks the result. Voice work happens on the main thread.
 */
class JarvisService : Service() {

    private enum class State { IDLE, LISTENING_COMMAND, WORKING }

    private val main = Handler(Looper.getMainLooper())
    // A pool, not a single thread: a new command must never wait behind the task it is replacing, and a background
    // answer must keep running while the next command starts.
    private val worker = Executors.newCachedThreadPool { r -> Thread(r, "jarvis-task").apply { isDaemon = true } }
    private lateinit var settings: Settings
    private lateinit var speaker: Speaker
    private lateinit var voice: VoiceInput
    private var inputTicket = 0
    private fun voiceInput() = VoiceInput(this, settings.speechLanguage == "ru") { onWakeWord() }.apply {
        customWakePhrase = settings.customWakePhrase
        wakeEnabled = settings.wakeWordEnabled
        onMicProblem = { problem, _ -> this@JarvisService.onMicProblem(problem) }
    }
    /** Fallback when the offline speech model isn't downloaded. */
    private lateinit var google: CommandListener

    // The assistant's brain. Created on first use so starting the service stays cheap.
    private val memoryStore by lazy { MemoryStore.get(this) }
    private val localServer by lazy { LocalServerManager(this, settings) }
    private val runtime by lazy { EmbeddedRuntime.get(this) }
    private val aiRouter by lazy { AiRouter(this, settings, localServer, { runCatching { memoryStore }.getOrNull() }, runtime) }
    @Volatile private var prestarting = false

    // ---- Tasks: what is running, what was cancelled, what must not run twice ----
    private val routines by lazy { RoutineStore(this) }
    private var pausedRoutine: RoutineRun? = null
    private val board = TaskBoard(now = { SystemClock.elapsedRealtime() })
    private val history by lazy { TaskHistory(this) }
    private val idCounter = AtomicInteger(0)

    /** Only one task at a time may drive the screen. A task that replaces another waits briefly for it to let go. */
    private val uiLock = ReentrantLock(true)

    /** The user spoke to Jarvis while a task was running. The task goes on unless a new command is actually heard. */
    @Volatile private var interruptedWork = false

    /** A finished task's reply that arrived while the user was talking. Spoken afterwards, or dropped if they gave a new command. */
    private var heldDelivery: (() -> Unit)? = null

    /** Something honest to say with the next reply ("part of the earlier task was already done"). */
    private var pendingNote: String? = null

    /** The streamed spoken reply of the chat task [first], if one is in progress. Touched only on the main thread, except when set. */
    @Volatile private var streamerFor: Pair<Int, ReplyStreamer>? = null

    /** What the user taught about how they sound ("you too" means "youtube"). Loaded once, off the main thread. */
    @Volatile private var phraseMap: Map<String, String> = emptyMap()
    @Volatile private var phrasesLoaded = false

    /** Replies of background tasks that finished while Jarvis was busy. */
    private val backgroundDone = ArrayDeque<String>()

    private val greeting by lazy {
        DailyGreeting(object : GreetingStore {
            override var lastDate: String?
                get() = settings.lastGreetingDate
                set(v) { settings.lastGreetingDate = v }
        })
    }
    private val acks = Persona.AckPicker()
    private var pendingAck: Runnable? = null
    private val fastActions by lazy { FastActionExecutor(this, settings) { runCatching { memoryStore }.getOrNull() } }
    private val trace = LatencyTrace({ SystemClock.elapsedRealtime() }) { Log.i("JarvisLatency", it) }

    /** An app name that could not be opened, and when. If the user repeats the command with the right name soon after, the old phrase is learned. */
    @Volatile private var failedApp: Pair<String, Long>? = null
    @Volatile private var state = State.IDLE
    @Volatile private var cancelled = false
    private var typedTurn = false
    private lateinit var audio: SpeechAudio
    private val canSpeak get() = !settings.textOnly && settings.ttsEnabled
    private var startFailed = false
    private val locked get() = getSystemService(KeyguardManager::class.java).let { it.isKeyguardLocked || it.isDeviceLocked }
    private val privacyPrefs by lazy { getSharedPreferences("jarvis", MODE_PRIVATE) }
    private val modeChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (destroyed) return@OnSharedPreferenceChangeListener
        if (key == "text_only") { stop(this); return@OnSharedPreferenceChangeListener }
        if (key == "tts_enabled" && !canSpeak && afterSpeech != null) onBargeIn(true)
        if (key == "ai_mode" || key == "share_memory_cloud" || key == "screenshots") endPrivateWork()
        if (key == "wake_enabled") voice.wakeEnabled = settings.wakeWordEnabled
        if (key == "speech_lang" || key == "wake_enabled" || key == "speech_installed") resumeListening()
        // The island switch (Settings or the notification) takes effect at once, also in the middle of a task.
        if (key == "island" && !destroyed) applyIslandSetting()
    }

    /** Shows or hides the island to match the setting. Hiding it never stops the task; it only stops being shown. */
    private fun applyIslandSetting() {
        if (!settings.showIsland) JarvisAccessibilityService.instance?.island?.hide()
        else if (state == State.WORKING) island { it.working(board.foreground()?.text) }
        update(status)
    }
    private val screenOff = object : BroadcastReceiver() {
        // The conversation (kept in memory for ten minutes) survives the screen going off, so "now search for..."
        // after unlocking still continues the task. It is never used while the phone is locked.
        override fun onReceive(context: Context, intent: Intent) = endPrivateWork(keepConversation = true)
    }

    private fun endPrivateWork(keepConversation: Boolean = false) {
        inputTicket++
        board.running().forEach { board.cancel(it.id); history.finish(it.id, "Cancelled") }
        cancelForeground()
        google.cancel()
        voice.cancelCommand()
        interruptSpeech()
        backgroundDone.clear()
        if (!keepConversation) conversation.clear()
        interruptedWork = false
        heldDelivery = null
        lastTask = null
        lastResult = null
        JarvisAccessibilityService.instance?.island?.hide()
        state = State.IDLE
        update("Готов")
        resumeListening()
    }
    /** Set in onDestroy; stops late callbacks (speech finishing, models loading) from listening again. */
    @Volatile private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        VoiceDiagnostics.record(Event.SERVICE)
        settings = Settings(this)
        speaker = Speaker(this)
        voice = voiceInput()
        runCatching { setupRuntime() }.onFailure { Log.w(TAG, "runtime setup skipped", it) }
        google = CommandListener(this)
        audio = SpeechAudio(this, main, { if (!destroyed && afterSpeech != null) onBargeIn(true) }) {
            if (!destroyed && afterSpeech != null) {
                voice.muted = true
                voice.stopListeningWhileSpeaking()
            }
        }
        privacyPrefs.registerOnSharedPreferenceChangeListener(modeChanged)
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (settings.textOnly) { running = true; return }
        createChannel()
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification("Запуск…"),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            )
        } catch (e: Exception) {
            // Android refuses microphone services without the permission, or when started from the background.
            Log.w(TAG, "could not start in the foreground", e)
            startFailed = true
            stopSelf()
            return
        }
        running = true
        // Directory traversal must never delay foreground startup.
        worker.execute {
            for (name in listOf("vosk-model", "kws.old")) runCatching {
                java.io.File(filesDir, name).takeIf { it.exists() }?.deleteRecursively()
            }
        }
        resumeListening()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (startFailed) return START_NOT_STICKY
        if (settings.textOnly && intent?.action !in setOf(ACTION_RUN, ACTION_STOP_TASK, ACTION_SHUTDOWN)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!settings.textOnly && ((intent == null && !settings.switchedOn) ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)) {
            settings.switchedOn = false
            endPrivateWork()
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP_TASK -> {
                inputTicket++
                cancelForeground()
                board.running().filter { it.type == TaskType.INSTANT }.forEach {
                    board.cancel(it.id)
                    history.finish(it.id, "Cancelled")
                }
                voice.cancelCommand()
                google.cancel()
                heldDelivery = null
                interruptSpeech()
                state = State.IDLE
                island { it.hide() }
                update("Отменено")
                if (settings.switchedOn) {
                    resumeListening()
                }
            }
            ACTION_SHUTDOWN -> {
                settings.switchedOn = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RUN -> intent.getStringExtra(EXTRA_TASK)?.let {
                typedTurn = true
                runTask(it)
            }
            ACTION_WAKE_SETTINGS -> {
                voice.customWakePhrase = settings.customWakePhrase
                if (state == State.IDLE && voice.hasWakeWord && settings.wakeWordEnabled) {
                    update(if (voice.russian) "Скажите «Джарвис»" else "Say \"${settings.wakePromptPhrase}\"")
                }
            }
            ACTION_LISTEN -> if (state != State.LISTENING_COMMAND) {
                val ticket = ++inputTicket
                voice.load {
                    if (!destroyed && ticket == inputTicket && !locked) onWakeWord()
                }
            }
            ACTION_TOGGLE_ISLAND -> settings.showIsland = !settings.showIsland // applied by the preference listener
        }
        return if (settings.textOnly) START_NOT_STICKY else START_STICKY
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Android is short of memory: give back the voice model (about 200 MB). It reloads on the next reply.
        if (level == TRIM_RUNNING_CRITICAL || level >= TRIM_BACKGROUND) {
            conversation.clear()
            Kokoro.unload()
            // The on-device model needs about 1 GB; it starts again by itself when it is next needed.
            if (!worker.isShutdown) worker.execute { if (!destroyed) runCatching { runtime.stop("low memory") } }
        }
    }

    /** Wires up the on-device runtime: progress text, and the first-time model download (Wi-Fi unless you allowed mobile data). */
    private fun setupRuntime() {
        runtime.attach(this)
        if (!settings.embeddedRuntimeEnabled) return
        runtime.onStatus = { s -> main.post { onRuntimeStatus(s) } }
        // The on-device model (about 1 GB) is fetched in the background only when it is the only brain Jarvis has. With
        // a cloud model saved it is a fallback, downloaded from Settings when wanted.
        if (runtime.isSupported() && settings.aiMode != AiMode.OFFLINE && !aiRouter.hasCloudModel()) {
            runtime.startDownloadIfNeeded(settings.downloadModelOnMobile)
        }
    }

    private fun onRuntimeStatus(s: EmbeddedRuntime.Status) {
        if (destroyed || state != State.IDLE) return
        when (s.phase) {
            EmbeddedRuntime.Phase.DOWNLOADING -> update("Загрузка локальной модели… ${if (s.percent >= 0) "${s.percent}%" else s.detail}")
            EmbeddedRuntime.Phase.FAILED, EmbeddedRuntime.Phase.NO_MODEL -> if (s.detail.isNotBlank()) update(s.detail)
            EmbeddedRuntime.Phase.STOPPED -> if (runtime.hasModel() && voice.isListening && settings.wakeWordEnabled) update("Скажите «${settings.wakePromptPhrase}»")
            else -> Unit
        }
    }

    private fun onMicProblem(problem: String) {
        if (destroyed) return
        if (problem == "permission") {
            settings.switchedOn = false
            endPrivateWork()
            stopSelf()
            return
        }
        if (destroyed || state != State.IDLE) return
        when (problem) {
            "ok" -> update(if (voice.russian) "Скажите «Джарвис»" else "Say \"${settings.wakePromptPhrase}\"")
            "blocked" -> update("Android заблокировал микрофон. Откройте JARVIS и повторите попытку.")
            else -> update("Микрофон занят. Повторяю подключение…")
        }
    }

    override fun onDestroy() {
        VoiceDiagnostics.record(Event.DESTROY)
        destroyed = true
        unregisterReceiver(screenOff)
        privacyPrefs.unregisterOnSharedPreferenceChangeListener(modeChanged)
        running = false
        phase = Phase.OFF
        lastTask = null
        lastResult = null
        status = "Выключен"
        com.jarvis.assistant.CrashReporter.record(phase)
        statusListener?.invoke(status)
        JarvisAccessibilityService.instance?.bubble?.refresh()
        cancelled = true
        taskId++
        activeSession?.cancel()
        activeSession = null
        main.removeCallbacksAndMessages(null)
        heldDelivery = null
        afterSpeech = null
        JarvisAccessibilityService.instance?.island?.let {
            it.onStop = {}
            runCatching { it.hide() }
        }
        audio.close()
        streamerFor?.second?.cancel()
        voice.release()
        google.cancel()
        speaker.shutdown()
        com.jarvis.assistant.voice.AudioOut.release()
        runtime.onStatus = null
        runtime.detach(this)
        history.interruptAll()
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---- Voice flow ----
    //
    // A conversation: "Hey Jarvis" (or a follow-up straight after a reply) → listen → work → reply.
    // Use half duplex unless Android reports a private output route.
    private var afterSpeech: (() -> Unit)? = null
    private var speechId = 0
    /** Increases with every task; a result from a task that was interrupted is never spoken. */
    @Volatile private var taskId = 0
    @Volatile private var activeSession: ChatSession? = null
    /** Recent requests and replies, so follow-ups like "and tell her I'll be late" make sense. */
    private val conversation = ArrayDeque<Pair<String, String>>()
    private var lastExchangeAt = 0L

    /**
     * Speaks [text]. If [interruptible] (and the user allows it), the microphone stays open and
     * talking over Jarvis stops it and becomes the next command; otherwise the microphone is muted
     * so Jarvis never hears itself. While the phone is locked only [public] lines are spoken (the time, the volume,
     * "I didn't catch that"); answers that may hold private details wait for an unlock.
     */
    private fun say(text: String, interruptible: Boolean = false, public: Boolean = false, local: Boolean = false, then: () -> Unit = {}) {
        if (destroyed) return
        if (!canSpeak || (locked && !public && text != UNLOCK_PROMPT) || !audio.acquire()) {
            val ticket = speechId
            main.post { if (!destroyed && ticket == speechId) then() }
            return
        }
        val id = ++speechId
        voice.stopListeningWhileSpeaking()
        val bargeIn = !typedTurn && audio.headphones() && interruptible && settings.interruptByTalking && useOfflineAsr && !locked
        if (bargeIn) voice.start()
        if (bargeIn) voice.listenWhileSpeaking(text) { stop -> if (!destroyed && id == speechId && afterSpeech != null && !voice.muted) onBargeIn(stop) } else voice.muted = true
        afterSpeech = {
            voice.stopListeningWhileSpeaking()
            // After muted speech, let the speaker's echo die away before listening again.
            main.postDelayed({
                if (!destroyed && id == speechId) {
                    voice.muted = false
                    then()
                    if (phase == Phase.SPEAKING && afterSpeech == null) update(when (state) {
                        State.LISTENING_COMMAND -> "Слушаю…"
                        State.WORKING -> "Выполняю…"
                        State.IDLE -> "Готов"
                    })
                }
            }, if (bargeIn) 0L else 200L)
        }
        update("Озвучиваю…")
        island { it.speaking(text) { speaker.level() } }
        speaker.speak(text, local) { if (id == speechId) finishSpeech() }
    }

    private fun finishSpeech() {
        val then = afterSpeech ?: return
        afterSpeech = null
        audio.release()
        island { if (it.isShowing) it.speakingDone() }
        then()
    }

    /** Stops talking now and forgets what was going to happen next (the user has taken over). */
    private fun interruptSpeech() {
        streamerFor?.second?.cancel()
        streamerFor = null
        audio.release()
        speechId++
        afterSpeech = null
        voice.stopListeningWhileSpeaking()
        voice.muted = false
        speaker.stop()
        island { if (it.isShowing) it.speakingDone() }
    }

    private fun onWakeWord() {
        if (destroyed || settings.textOnly || !settings.switchedOn) return
        typedTurn = false
        if (state != State.LISTENING_COMMAND) {
            trace.begin("wake")
            warmLocalModel()
        }
        when (state) {
            State.LISTENING_COMMAND -> return
            State.WORKING -> {
                // "Hey Jarvis" during a task: listen for the next command, but let the task go on. It is replaced only
                // when a new command is actually heard, so a stray detection no longer kills a slow request.
                interruptedWork = board.foreground() != null
                interruptSpeech()
                listen(promptIfQuiet = true)
            }
            State.IDLE -> {
                interruptSpeech()
                listen(promptIfQuiet = true)
            }
        }
    }

    /** The user talked over Jarvis: what they're saying is the next command, or they said "stop". */
    private fun onBargeIn(stop: Boolean) {
        if (destroyed) return
        interruptSpeech()
        if (stop) {
            val said = if (state == State.WORKING || pausedRoutine != null) cancelForeground() else null
            interruptedWork = false
            heldDelivery = null
            state = State.IDLE
            voice.cancelCommand()
            island { it.hide() }
            update(said ?: "Готов")
            resumeListening()
        } else {
            // Talking over Jarvis: stop the speech and listen. A running task is only replaced if a command follows.
            interruptedWork = state == State.WORKING && board.foreground() != null
            listen(promptIfQuiet = false, interrupted = true)
        }
    }

    /**
     * Transcribes the next thing the user says. After "Hey Jarvis" ([promptIfQuiet]) Jarvis says
     * "Yes?" if they pause; for a [followUp] it waits quietly for a few seconds and gives up silently.
     */
    private fun listen(promptIfQuiet: Boolean, followUp: Boolean = false, interrupted: Boolean = false) {
        if (destroyed) return
        val ticket = ++inputTicket
        state = State.LISTENING_COMMAND
        update(if (voice.russian) "Слушаю…" else "Listening…")
        if (canSpeak) speaker.warmUp() // load the voice now, so the reply has no delay
        island { it.listening(if (useOfflineAsr) ({ voice.partialText }) else null, { voice.level }) }
        if (useOfflineAsr) {
            voice.start()
            // Keeps transcribing from the wake word on, so "Hey Jarvis, call mum" works in one breath.
            voice.listenForCommand(if (followUp) FOLLOW_UP_MS else 7000) { text -> if (ticket == inputTicket && !destroyed) onHeard(text, followUp, interrupted) }
            // The recognizer is already live. A spoken prompt here feeds back into the next command.
        } else if (locked || !google.available(settings.aiMode == AiMode.OFFLINE)) {
            state = State.IDLE
            resumeListening()
            update("Распознавание недоступно. Проверьте локальную модель и разрешения.")
        } else {
            voice.stop() // Google's recognizer needs the microphone
            val heard: (String?) -> Unit = { text -> if (!destroyed && ticket == inputTicket) onHeard(text, followUp) }
            val listenOnline = {
                if (!locked && ticket == inputTicket && !destroyed) google.listen(googleLanguage(), settings.aiMode == AiMode.OFFLINE, heard) else heard(null)
            }
            if (followUp) listenOnline() else say(wakePrompt(), then = listenOnline)
        }
    }

    /** What Jarvis says when woken and the user has not started speaking: the day's first greeting, otherwise "Yes?". */
    private fun wakePrompt(): String = if (voice.russian) "Слушаю." else greeting.takeGreeting() ?: "Yes?"

    private val useOfflineAsr get() = voice.canTranscribe && settings.speechLanguage == (if (voice.russian) "ru" else "en")

    private fun googleLanguage(): String = ReplyLanguage.recognizerTag(settings.speechLanguage)

    private fun onHeard(text: String?, followUp: Boolean = false, interrupted: Boolean = false) {
        if (state != State.LISTENING_COMMAND) return
        val stop = text != null && VoiceInput.isStopCommand(text)
        when {
            // A one-word interruption is almost always "stop", "wait" or "no", often half drowned out
            // by Jarvis's voice. Don't act on it; just listen for what comes next.
            interrupted && text != null && !stop && VoiceInput.words(text).size <= 1 ->
                listen(promptIfQuiet = false, followUp = true)
            // Spoken to while a task runs, but nothing was said: carry on with the task (and its held reply, if any).
            text.isNullOrBlank() && interruptedWork -> resumeWork()
            text.isNullOrBlank() && followUp -> {
                // Nothing more was said after a reply: go back to waiting, quietly.
                state = State.IDLE
                island { it.hide() }
                resumeListening()
            }
            text.isNullOrBlank() -> {
                state = State.IDLE
                update("Не расслышал")
                say(if (voice.russian) "Не расслышал." else "Sorry, I didn't catch that.", interruptible = true, public = true) { island { it.hide() }; resumeListening() }
            }
            stop -> {
                val said = cancelForeground()
                interruptedWork = false
                heldDelivery = null
                state = State.IDLE
                island { it.hide() }
                update(said ?: "Готов")
                if (said != null && said != "Cancelled." && said != "Отменено.") say(said, interruptible = true, public = true) { resumeListening() } else resumeListening()
            }
            else -> runTask(text)
        }
    }


    /** Lightweight conversational path: no accessibility, screen observation or phone tools. */
    private fun runChatTask(
        task: String,
        earlier: List<Pair<String, String>>,
        id: Int
    ): AgentResult {
        // Which models, in which order, depends on the mode (auto / online / offline) and on what is reachable right now.
        val models = aiRouter.plan(task, TaskKind.CHAT)
        if (models.isEmpty()) {
            return AgentResult(
                false,
                if (settings.modelsInOrder().isEmpty()) "Выберите модель в настройках."
                else "В этом режиме нет доступных моделей.",
            )
        }

        var lastError = ""
        var limitMessage: String? = null
        // The first model's problem is the one worth saying, not that a fallback after it wasn't ready.
        fun note(error: String) { if (lastError.isEmpty()) lastError = error }
        for ((index, profile) in models.withIndex()) {
            if (isStale(id)) {
                return AgentResult(false, "Cancelled.")
            }

            val config = profile.toConfig()
            if (config.preset.needsKey && config.apiKey.isBlank()) {
                note("Не задан API-ключ.")
                continue
            }

            // For the on-phone model this checks that the server answers and starts it through Termux if it does not.
            val usable = aiRouter.ready(profile, hasAlternative = index < models.lastIndex) { text ->
                main.post { if (!isStale(id) && !destroyed) update(text) }
            }
            if (!usable) {
                note(if (Endpoints.isLoopback(profile.baseUrl)) aiRouter.localFailureHint() else "Модель недоступна.")
                continue
            }

            try {
                main.post {
                    if (!isStale(id) && !destroyed) update("Обдумываю ответ…")
                }

                // Notes the user asked Jarvis to keep go in the message, not the system prompt, so the system prompt stays cacheable.
                if (locked || isStale(id)) return AgentResult(false, UNLOCK_PROMPT)
                val memory = aiRouter.memoryContext(task, profile)
                val message = if (memory.isEmpty()) task else "$memory\n\n$task"

                val session = Llm.newSession(config, chatPrompt(), emptyList())
                session.onStatus { text -> main.post { if (!isStale(id) && !destroyed) update(text) } }

                if (profile.runtimeClient != null || settings.shareMemoryWithCloud) session.seedHistory(earlier)
                activeSession = session
                if (isStale(id)) session.cancel()
                // Speak the answer sentence by sentence while it is still being written.
                val streamer = if (canSpeak && settings.streamReplies && !isStale(id)) {
                    ReplyStreamer({ run -> main.post { if (!destroyed && !isStale(id) && taskId == id && streamerFor?.first == id) run() } }, prepare = { if (canSpeak) speaker.prepare(it) }) { text, done ->
                        cancelAck() // the answer has started: no acknowledgement over it
                        trace.mark("firstSpeech")
                        say(text, interruptible = true, then = done)
                    }
                } else null
                main.post {
                    if (!destroyed && !isStale(id) && taskId == id && state == State.WORKING)
                        streamerFor = streamer?.let { id to it }
                }
                history.step(id, "Ответ запрошен.")
                val turn = try {
                    if (locked || isStale(id) || (settings.aiMode == AiMode.OFFLINE && profile.runtimeClient == null)) {
                        dropStreamer(id)
                        return AgentResult(false, "Запрос остановлен.")
                    }
                    session.send(message, emptyList()) { delta ->
                        if (locked || isStale(id) || (settings.aiMode == AiMode.OFFLINE && profile.runtimeClient == null)) {
                            session.cancel()
                            throw java.util.concurrent.CancellationException()
                        }
                        streamer?.onDelta(delta)
                    }
                } finally {
                    if (activeSession === session) activeSession = null
                }
                if (turn.toolCalls.isNotEmpty()) {
                    dropStreamer(id)
                    note("Модель запросила недоступное действие.")
                    continue
                }

                val reply = turn.text.trim()
                if (reply.isNotBlank()) {
                    history.step(id, "Ответ получен.")
                    aiRouter.report(profile, true)
                    streamer?.finish()
                    return AgentResult(true, reply)
                }
                dropStreamer(id)

                note("Модель не вернула ответ.")
            } catch (e: Throwable) {
                history.step(id, "Не удалось получить ответ.")
                if (e is java.util.concurrent.CancellationException) {
                    dropStreamer(id)
                    return AgentResult(false, "Запрос остановлен.")
                }
                if (isStale(id)) {
                    return AgentResult(false, "Остановлено.")
                }
                dropStreamer(id)
                aiRouter.report(profile, false)
                Log.e(TAG, "chat failed: ${e.javaClass.simpleName}")
                if (e is RateLimited) limitMessage = Llm.failure(e)
                note(Llm.failure(e))
            }
        }

        return AgentResult(
            false, limitMessage ?: "Модели недоступны. $lastError"
        )
    }

    /**
     * Loads the on-phone model into memory while the user is still speaking, so its answer starts sooner. Only the short
     * chat prompt is sent: the phone-control prompt is about a thousand tokens, and a server that is busy with it would
     * make a following chat question wait. Never starts the server.
     */
    private fun warmLocalModel() {
        // Loading it on every "Hey Jarvis" took memory and time even when the cloud model was going to answer.
        if (settings.aiMode == AiMode.ONLINE || !aiRouter.localFirst()) return
        // The on-device model: bring it up now if it was stopped, then warm it. Starting is safe to ask for repeatedly.
        if (settings.embeddedRuntimeEnabled && runtime.isSupported() && runtime.hasModel() && !prestarting) {
            prestarting = true
            Thread({
                try {
                    if (runtime.ensureRunning(20_000)) {
                        LocalWarmup.warmAsync(runtime, RuntimeConfig.MODEL_NAME, chatPrompt())
                    }
                } finally {
                    prestarting = false
                }
            }, "jarvis-prestart").apply { isDaemon = true }.start()
            return
        }

    }

    private fun isStale(id: Int) = board.isStale(id, taskId)

    /** Stops a half-spoken streamed answer (the task was replaced, cancelled, or failed part way). Any thread. */
    private fun dropStreamer(id: Int) {
        main.post {
            if (!destroyed && streamerFor?.first == id) interruptSpeech()
        }
    }

    /**
     * Stops the task the user is waiting on. Returns what can honestly be said: "Cancelled.", or that part of it was
     * already done and cannot be undone. Instant commands and background answers are not touched.
     */
    private fun cancelForeground(): String? {
        val wasPaused = pausedRoutine != null
        pausedRoutine = null
        val outcome = board.foreground()?.let { board.cancel(it.id) }
        outcome?.let { history.finish(it.task.id, "Cancelled") }
        cancelled = true
        taskId++ // anything still working for the old foreground id is now stale
        activeSession?.cancel()
        activeSession = null
        cancelAck()
        return outcome?.message(voice.russian) ?: getString(R.string.routine_stopped).takeIf { wasPaused }
    }

    private fun typeOf(c: FastCommand) = when (c) {
        is FastCommand.Volume, is FastCommand.Flashlight, is FastCommand.Media, is FastCommand.Ask,
        is FastCommand.SetMode, is FastCommand.SetLanguage, is FastCommand.SetAlarm, is FastCommand.SetTimer,
        FastCommand.Screenshot, FastCommand.LockScreen, is FastCommand.RuntimeControl,
        -> TaskType.INSTANT
        else -> TaskType.PHONE
    }

    /** Runs [block] holding the screen lock (when [needed]); gives [busy] if the previous screen task does not let go in time. */
    private fun <T> withUi(needed: Boolean, busy: T, block: () -> T): T {
        if (!needed) return block()
        var got = false
        try {
            got = uiLock.tryLock(UI_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (!got) return busy
        try {
            return block()
        } finally {
            uiLock.unlock()
        }
    }

    /** "Cancel", or "stop that, open YouTube". */
    private fun handleCancel(then: String?) {
        interruptSpeech()
        val said = cancelForeground()
        interruptedWork = false
        heldDelivery = null
        if (then != null) {
            if (said != null && said != "Cancelled." && said != "Отменено.") pendingNote = said
            runTask(then)
            return
        }
        state = State.IDLE
        island { it.hide() }
        update(said ?: "Нет активной задачи")
        say(said ?: "Нет активной задачи.", interruptible = true) { resumeListening() }
    }

    /** "Put that in the background (and open WhatsApp)". Only a spoken-answer task can; a screen task needs the screen. */
    private fun handleBackground(then: String?) {
        val fg = board.foreground()
        val moved = fg != null && board.moveToBackground(fg.id)
        if (moved) {
            interruptSpeech()
            history.step(fg.id, "Выполняется в фоне.")
            cancelAck()
        }
        interruptedWork = false
        heldDelivery = null
        when {
            moved && then != null -> runTask(then)
            !moved && fg != null && then != null -> handleCancel(then) // a screen task cannot wait in the background: the new command replaces it
            else -> {
                val msg = when {
                    fg == null -> "Нет активной задачи."
                    moved -> "Продолжу в фоновом режиме."
                    else -> "Задача использует экран. Для остановки скажите «Отмена»."
                }
                if (moved || fg == null) { state = State.IDLE; island { it.hide() } }
                else { state = State.WORKING; island { it.working(fg?.text ?: "") } }
                say(msg, interruptible = true) { if (state == State.IDLE) resumeListening() }
            }
        }
    }

    /** Back to the running task after the user spoke but said nothing. A reply that arrived meanwhile is spoken now. */
    private fun resumeWork() {
        interruptedWork = false
        val held = heldDelivery
        heldDelivery = null
        val fg = board.foreground()
        when {
            held != null -> held()
            fg != null -> {
                state = State.WORKING
                island { it.working(fg.text) }
                update("Выполняю…")
            }
            else -> {
                state = State.IDLE
                island { it.hide() }
                resumeListening()
            }
        }
    }

    private fun runTask(spoken: String) {
        if (destroyed || spoken.isBlank()) return
        if (!phrasesLoaded && !locked) {
            phrasesLoaded = true
            worker.execute { if (!locked) runCatching { phraseMap = memoryStore.phraseCorrections() } }
        }
        val key = Routine.key(spoken)
        if (key == "отмени сценарий" || key == "cancel routine" || key == "रूटीन रोकें") { handleCancel(null); return }
        val resume = key == "продолжи сценарий" || key == "continue routine" || key == "रूटीन जारी रखें"
        val prefix = listOf("запусти сценарий", "выполни сценарий", "run routine", "रूटीन चलाओ").firstOrNull { key == it || key.startsWith("$it ") }
        val explicitRoutine = resume || prefix != null
        val task = if (explicitRoutine) spoken else PhraseCorrector.apply(spoken, phraseMap)
        // Phrases about the tasks themselves are never tasks: "cancel", "stop that, open YouTube", "what are you doing".
        when (val control = if (explicitRoutine) null else TaskControl.parse(task)) {
            is TaskControl.Cancel -> { handleCancel(control.then); return }
            is TaskControl.Background -> { handleBackground(control.then); return }
            TaskControl.Status -> {
                val running = board.foreground() != null
                state = if (running) State.WORKING else State.IDLE
                interruptedWork = false
                say(board.describeRunning(voice.russian), interruptible = true) { if (!running) { island { it.hide() }; resumeListening() } }
                return
            }
            null -> Unit
        }
        // A bare name must not intercept built-in commands such as "offline mode" or "forget my note".
        val memoryIntent = if (explicitRoutine) null else MemoryIntentParser.parse(task, settings.automaticMemory && !locked && spoken == task)
        val parsed = if (!explicitRoutine && memoryIntent == null) FastCommandRouter.parse(task) else null
        // "Search for X" right after "open YouTube" searches YouTube; in another app Jarvis opened, phone control searches it.
        val searchInApp = parsed is FastCommand.WebSearch && searchesAppInFront(parsed, task)
        val fast = when {
            !searchInApp -> parsed
            foregroundPackage() == YouTubeAction.packageName -> (parsed as FastCommand.WebSearch).copy(site = "youtube")
            else -> null
        }
        val routine = when {
            resume -> pausedRoutine?.takeIf { it.routine in routines.all() }
            memoryIntent != null || fast != null -> null
            else -> {
                val name = if (prefix == null) key else key.removePrefix(prefix).trim()
                routines.all().firstOrNull { Routine.key(it.name) == name }?.let(::RoutineRun)
            }
        }
        val routineRequest = explicitRoutine || routine != null
        // The same sentence heard twice (a double wake-up, an echo): do it once.
        board.duplicateOf(task, DUPLICATE_WINDOW_MS)?.takeUnless { resume && routine != null }?.let { dup ->
            Log.i(TAG, "ignoring a repeat of task ${dup.id}")
            if (afterSpeech == null && streamerFor == null) resumeWork()
            return
        }

        if (typedTurn) interruptSpeech()
        trace.mark("heard")
        pausedRoutine = null
        val type = when {
            routineRequest || memoryIntent != null -> TaskType.PHONE
            fast != null && locked && needsUnlock(fast) -> TaskType.PHONE
            fast != null -> typeOf(fast)
            // Only explicit device requests can enter the phone agent.
            searchInApp || !TaskRouting.isConversation(task) -> TaskType.PHONE
            else -> TaskType.CHAT
        }

        // A new command replaces the task in front, except instant ones (volume, flashlight, time) that run alongside it.
        val decision = Interrupt.forNewTask(type, board.foreground())
        decision.cancel?.let { replaced ->
            board.cancel(replaced.id)
            history.finish(replaced.id, "Cancelled")
            activeSession?.cancel()
            activeSession = null
            cancelAck()
            if (decision.note != null) pendingNote = decision.note
        }
        val id = idCounter.incrementAndGet()
        board.start(id, task, type)
        val keep = !routineRequest && !locked && memoryIntent == null &&
            fast !is FastCommand.TypeText && fast !is FastCommand.Dial && fast !is FastCommand.CallContact &&
            fast !is FastCommand.Notifications && fast !is FastCommand.Chain
        if (routineRequest && !locked) history.start(id, "Сценарий", forContext = false)
        else if (fast is FastCommand.Chain && !locked) history.start(id, "Цепочка действий", forContext = false)
        else if (memoryIntent is MemoryIntent.Reminder && !locked) history.start(id, "Напоминание", forContext = false)
        else if (keep && !SensitiveFilter.isSensitive(task)) history.start(id, task, forContext = type == TaskType.CHAT)
        if (type != TaskType.INSTANT) {
            taskId = id
            cancelled = false
            activeSession = null
        }
        interruptedWork = false
        heldDelivery = null
        state = State.WORKING
        inputTicket++
        google.cancel()
        voice.cancelCommand()
        if (!settings.wakeWordEnabled) voice.stop()
        // Do not restart wake-word detection during model processing.
        // This prevents accidental wake-word detections from cancelling a slow Qwen request.
        lastResult = null
        lastTask = task.takeUnless { locked || SensitiveFilter.isSensitive(it) }
        island { it.working(board.foreground()?.text ?: task) }
        update("Выполняю…")

        if (routineRequest) {
            runRoutine(task, id, routine, resume)
            return
        }

        // Instant paths first: what the user is teaching Jarvis, then simple phone commands. No language model involved,
        // so they work offline and finish in milliseconds.
        if (memoryIntent != null || fast != null) {
            trace.mark("routed")
            worker.execute {
                val busy = FastActionExecutor.Result(true, false, "Завершаю предыдущую задачу. Повторите через несколько секунд.")
                val outcome = try {
                    if (memoryIntent != null) {
                        if (!waitForUnlock(id)) {
                            main.post { deliver(task, id, AgentResult(false, UNLOCK_PROMPT), false, "instant") }
                            return@execute
                        }
                        val host = hostFor(id)
                        fastActions.handleMemory(memoryIntent, { !host.isCancelled }, host::ask).also {
                            if (memoryIntent is MemoryIntent.TeachPhrase || memoryIntent is MemoryIntent.Forget) runCatching { phraseMap = memoryStore.phraseCorrections() }
                        }
                    } else {
                        withUi(type == TaskType.PHONE, busy) {
                            val command = requireNotNull(fast)
                            val requiresUnlock = needsUnlock(command)
                            if ((requiresUnlock && !waitForUnlock(id)) || destroyed || isStale(id)) return@withUi FastActionExecutor.Result(true, false, UNLOCK_PROMPT)
                            fastActions.execute(command, canAct = { !destroyed && !isStale(id) && (!requiresUnlock || !locked) }, recordStep = { history.step(id, it) }) { question -> hostFor(id).ask(question) }
                        }
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "instant action failed: ${e.javaClass.simpleName}")
                    FastActionExecutor.Result(true, false, "Не удалось выполнить действие.")
                }
                trace.mark("acted")
                if (outcome.irreversible) board.markIrreversible(id)
                if (settings.automaticMemory && fast is FastCommand.OpenApp && !outcome.success && outcome.app == null) {
                    failedApp = fast.query to SystemClock.elapsedRealtime()
                }
                history.step(id, outcome.message)
                val message = learnFromRetry(outcome)
                main.post { deliver(task, id, AgentResult(outcome.success, message), keepInHistory = keep, via = "instant", publicReply = fast is FastCommand.Ask) }
            }
            return
        }
        runModelTask(task, id, type)
    }

    private fun runRoutine(task: String, id: Int, run: RoutineRun?, resuming: Boolean) {
        worker.execute {
            val busy = RoutineRun.Result(false, getString(R.string.routine_busy))
            val host = hostFor(id)
            val result = withUi(true, busy) {
                val unlocked = try { waitForUnlock(id) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                if (!unlocked) return@withUi RoutineRun.Result(false, UNLOCK_PROMPT)
                if (run == null) return@withUi RoutineRun.Result(false, getString(
                    if (resuming) R.string.routine_not_paused else R.string.routine_not_found))
                run.execute(this, { !host.isCancelled }) { step, progress ->
                    host.status(progress)
                    host.recordStep(progress)
                    val action = fastActions.execute(step.command(), {}, { !host.isCancelled }, null)
                    action.message.takeUnless { action.success }
                }
            }
            main.post {
                if (destroyed || isStale(id)) return@post
                pausedRoutine = result.remaining.takeUnless { locked }
                deliver(task, id, AgentResult(result.success, result.message), keepInHistory = false, via = "routine")
            }
        }
    }

    private fun needsUnlock(c: FastCommand) = c !is FastCommand.Ask

    /**
     * If the user repeats a failed "open <name>" with the correct app name, the first name was probably a mis-hearing.
     * It is saved so it works next time, but only when the two names plausibly sound alike (so "open maps" after a
     * failed "open whtsup" never teaches that whtsup means Maps).
     */
    private fun learnFromRetry(outcome: FastActionExecutor.Result): String {
        if (!settings.automaticMemory) return outcome.message
        val failed = failedApp
        val entry = outcome.app
        if (failed == null || entry == null || !outcome.success) return outcome.message
        failedApp = null
        if (SystemClock.elapsedRealtime() - failed.second > RETRY_LEARN_MS) return outcome.message
        if (outcome.how !in setOf("exact", "builtin", "learned", "prefix")) return outcome.message
        if (!AppMatcher.similar(failed.first, entry.label)) return outcome.message
        fastActions.learnAlias(failed.first, entry)
        return "${outcome.message} Запомнил название приложения."
    }

    /** The model path: acknowledge, then let the phone agent or the chat model answer on the worker thread. */
    private fun runModelTask(task: String, id: Int, type: TaskType) {
        scheduleAck(id)
        val earlier = if (locked) emptyList() else MemoryPrompt.recent(task, recentConversation())
        val phoneAction = type == TaskType.PHONE

        worker.execute {
            val result = try {
                if (phoneAction) {
                    withUi(true, AgentResult(false, "Завершаю предыдущую задачу. Повторите через несколько секунд.")) {
                        if (!waitForUnlock(id)) return@withUi AgentResult(false, UNLOCK_PROMPT)
                        // Tapping through apps doesn't count as using the phone, so without this the screen timed out
                        // and locked part way through a longer task, which stopped it after the first steps.
                        keepScreenOn { PhoneAgent(settings, hostFor(id), aiRouter).run(task, earlier) }
                    }
                } else {
                    if (waitForUnlock(id)) runChatTask(task, earlier, id) else AgentResult(false, UNLOCK_PROMPT)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "task failed: ${e.javaClass.simpleName}")
                AgentResult(false, Llm.failure(e))
            }
            trace.mark("model")
            main.post { deliver(task, id, result, keepInHistory = !phoneAction, via = "model") }
        }
    }

    /**
     * No "On it." before every request. If the answer takes more than a moment, one short, varied acknowledgement is
     * spoken; fast answers get none. Instant commands never get one.
     */
    private fun scheduleAck(id: Int) {
        if (!canSpeak || typedTurn) return
        cancelAck()
        val r = Runnable {
            pendingAck = null
            if (!destroyed && !isStale(id) && state == State.WORKING) say(if (voice.russian) "Секунду." else acks.next())
        }
        pendingAck = r
        main.postDelayed(r, ACK_DELAY_MS)
    }

    private fun cancelAck() {
        pendingAck?.let { main.removeCallbacks(it) }
        pendingAck = null
    }

    /** Shows and speaks the result of task [id], unless the user interrupted it meanwhile. */
    private fun deliver(task: String, id: Int, result0: AgentResult, keepInHistory: Boolean, via: String, publicReply: Boolean = false) {
        if (destroyed || isStale(id)) return
        val tracked = board.get(id)?.takeIf { it.running } ?: return
        if (id == taskId) cancelAck()
        board.finish(id, result0.success, result0.summary)
        if (!result0.success && via == "model") history.step(id, result0.summary)
        history.finish(id, if (result0.success) "Completed" else "Failed")
        when {
            // Finished while the user moved on: say so when Jarvis is free, without taking over the conversation.
            tracked.background -> { announceBackground(tracked.text, result0); return }
            // An instant command that ran next to a longer task: answer it briefly; the longer task is still in front.
            tracked.type == TaskType.INSTANT && board.foreground() != null -> { say(result0.summary, interruptible = true, local = via != "model", public = publicReply); return }
            // The user is talking to Jarvis right now: do not talk over them. Spoken afterwards, or dropped if they say something new.
            state == State.LISTENING_COMMAND -> { heldDelivery = { deliverNow(task, id, result0, keepInHistory, via, publicReply) }; return }
        }
        deliverNow(task, id, result0, keepInHistory, via, publicReply)
    }

    private fun announceBackground(text: String, result: AgentResult) {
        val line = "Finished: ${result.summary}"
        if (state == State.IDLE) say(line, interruptible = true) else backgroundDone.addLast(line)
        Log.i(TAG, "background task finished: ${text.length} chars")
    }

    private fun deliverNow(task: String, id: Int, result0: AgentResult, keepInHistory: Boolean, via: String, publicReply: Boolean) {
        if (destroyed || isStale(id)) return
        // The first interaction of the day carries a greeting: "Good morning, sir. Opened YouTube."
        val streamer = streamerFor?.takeIf { it.first == id }?.second
        val streamed = streamer != null && streamer.spoken > 0
        // A streamed answer was already spoken piece by piece, so the greeting and notes are kept for the next reply.
        val prefix = if (streamed || voice.russian) null else greeting.takePrefix()
        val note = if (streamed) null else pendingNote.also { pendingNote = null }
        val result = AgentResult(result0.success, listOfNotNull(prefix, note, result0.summary).joinToString(" "))
        lastResult = result.summary.takeUnless { locked }
        if (keepInHistory && !locked && !SensitiveFilter.isSensitive(task) && !SensitiveFilter.isSensitive(result.summary))
            remember(task, result.summary)
        if (streamed) {
            // Each sentence is shown as it is spoken; the final text appears when the last one is done.
            update(if (afterSpeech != null) "Озвучиваю…" else "Выполняю…")
            streamer.whenDone {
                streamerFor = null
                island { it.finish(result.success, result.summary) }
                update("Готов")
                state = State.IDLE
                afterReply()
            }
        } else {
            if (streamer != null) {
                streamer.cancel()
                streamerFor = null
            }
            island { it.finish(result.success, result.summary) }
            update("Готов")
            say(result.summary, interruptible = true, local = via != "model", public = publicReply) {
                state = State.IDLE
                afterReply()
            }
        }
        trace.finish(via)
    }

    /** After a reply: listen for a follow-up without the wake word, or go back to waiting. */
    private fun afterReply() {
        if (destroyed) return
        // Background tasks that finished meanwhile are announced first, one at a time.
        backgroundDone.removeFirstOrNull()?.let { line ->
            say(line, interruptible = true) { afterReply() }
            return
        }
        // Follow-ups without the wake word, with offline recognition or (online, unlocked) Google's.
        val canListen = !settings.textOnly && !locked && (useOfflineAsr || google.available(settings.aiMode == AiMode.OFFLINE))
        if (!typedTurn && settings.followUp && canListen) listen(promptIfQuiet = false, followUp = true)
        else resumeListening()
    }

    private fun remember(task: String, reply: String) {
        conversation.addLast(task to reply)
        while (conversation.size > MAX_EXCHANGES) conversation.removeFirst()
        lastExchangeAt = System.currentTimeMillis()
    }

    /** The last few exchanges, if the conversation is still going (within 10 minutes). */
    private fun recentConversation(): List<Pair<String, String>> {
        if (System.currentTimeMillis() - lastExchangeAt > 10 * 60_000) conversation.clear()
        return conversation.toList()
    }

    /** Goes back to waiting for "Hey Jarvis" (loading any models downloaded since). */
    private fun resumeListening() {
        if (destroyed || state != State.IDLE) return
        if (settings.textOnly) { update("Готов"); return }
        if (!settings.switchedOn) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onMicProblem("permission")
            return
        }
        if (voice.russian != (settings.speechLanguage == "ru")) {
            voice.release()
            voice = voiceInput()
        }
        if (!settings.wakeWordEnabled) {
            voice.stop()
            update("Для вызова нажмите на микрофон.")
            return
        }
        voice.echoCancellation = settings.interruptByTalking
        voice.load { error ->
            if (destroyed || settings.textOnly || !settings.switchedOn || state != State.IDLE) return@load
            voice.wakeEnabled = settings.wakeWordEnabled
            when {
                error != null -> { voice.stop(); update(error) }
                !settings.wakeWordEnabled -> { voice.stop(); update("Для разговора нажмите на микрофон.") }
                !voice.hasWakeWord -> { voice.stop(); update("Загрузите модель активации в настройках.") }
                else -> { voice.start(); update(if (voice.russian) "Скажите «Джарвис»" else "Say \"${settings.wakePromptPhrase}\"") }
            }
        }
    }

    /** Runs [block] with the screen kept on (at most [PHONE_TASK_SCREEN_MS]). */
    @Suppress("DEPRECATION")
    private fun <T> keepScreenOn(block: () -> T): T {
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "jarvis:task").apply { setReferenceCounted(false) }
        lock.acquire(PHONE_TASK_SCREEN_MS)
        try {
            return block()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private fun foregroundPackage(): String? =
        runCatching { JarvisAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString() }.getOrNull()

    /**
     * True when a search that names no site ("search for a CCNA course") belongs to the app in front rather than Google:
     * YouTube is in front, or the last exchange was moments ago and left an ordinary app (not the home screen, a
     * browser or Jarvis) open.
     */
    private fun searchesAppInFront(search: FastCommand.WebSearch, task: String): Boolean {
        if (search.site != "google" || "google" in task.lowercase()) return false
        val front = foregroundPackage() ?: return false
        if (front == YouTubeAction.packageName) return true
        if (System.currentTimeMillis() - lastExchangeAt > IN_APP_SEARCH_MS || conversation.isEmpty()) return false
        if (front == packageName || front == "com.android.systemui") return false
        val pm = packageManager
        val home = pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
        val browser = pm.resolveActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com")), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
        return front != home && front != browser
    }

    /** Accessibility services can't act behind the lock screen, so wake the screen and wait for an unlock. */
    @Suppress("DEPRECATION")
    private fun waitForUnlock(id: Int): Boolean {
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (destroyed || isStale(id)) return false
        if (!keyguard.isKeyguardLocked) return true
        val pm = getSystemService(PowerManager::class.java)
        pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "jarvis:wake")
            .acquire(3000)
        main.post { if (!destroyed && !isStale(id) && locked) say(UNLOCK_PROMPT) }
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (locked && SystemClock.elapsedRealtime() < deadline && !destroyed && !isStale(id)) Thread.sleep(200)
        return !destroyed && !isStale(id) && !locked
    }

    /** Bridges the agent (worker thread) to the voice UI (main thread) for task [id]. */
    private fun hostFor(id: Int) = object : AgentHost {
        override val isCancelled get() = destroyed || locked || isStale(id)
        override fun recordStep(label: String) = history.step(id, label)
        override fun onIrreversible() {
            board.markIrreversible(id)
        }
        override fun attachSession(session: ChatSession) {
            activeSession = session
            if (isStale(id)) session.cancel()
        }
        override fun status(text: String) {
            main.post {
                if (!destroyed && !isStale(id)) update(text)
            }
        }
        override fun ask(question: String): String? {
            if (!canSpeak || locked) return null
            val latch = CountDownLatch(1)
            var answer: String? = null
            main.post {
                // Never interpret ambient speech as consent to a question that was not played.
                if (isCancelled || !canSpeak || !audio.acquire()) {
                    latch.countDown()
                    return@post
                }
                update("Требуется подтверждение")
                say(question, local = true) {
                    if (speaker.playbackFailed || isCancelled || !canSpeak) {
                        latch.countDown()
                        return@say
                    }
                    island { it.listening(if (useOfflineAsr) ({ voice.partialText }) else null, { voice.level }) }
                    val got: (String?) -> Unit = { text ->
                        if (!isCancelled) {
                            answer = text
                            island { it.working() }
                        }
                        latch.countDown()
                    }
                    if (isCancelled) got(null)
                    else if (useOfflineAsr) voice.listenForCommand(10_000) { got(it) }
                    else if (locked) got(null)
                    else {
                        voice.stop()
                        google.listen(googleLanguage(), settings.aiMode == AiMode.OFFLINE) { got(it) }
                    }
                }
            }
            // Give up after a minute, or straight away if the task is stopped.
            val deadline = SystemClock.elapsedRealtime() + 60_000
            while (!latch.await(200, TimeUnit.MILLISECONDS)) {
                if (isCancelled || !canSpeak || SystemClock.elapsedRealtime() > deadline) {
                    main.post {
                        if (!destroyed && taskId == id) {
                            interruptSpeech()
                            voice.cancelCommand()
                            google.cancel()
                        }
                    }
                    return null
                }
            }
            return answer.takeUnless { isCancelled }
        }
    }

    // ---- Notification ----

    /** Runs [block] on the task island, if phone control is on and the island is enabled. */
    private fun island(block: (com.jarvis.assistant.ui.TaskIsland) -> Unit) {
        if (locked || !settings.showIsland) return
        JarvisAccessibilityService.instance?.island?.let {
            val app = applicationContext
            it.onStop = { start(app, ACTION_STOP_TASK) }
            runCatching { block(it) }
        }
    }

    private fun update(message: String) {
        if (destroyed) return
        val text = if (locked) "Разблокируйте устройство" else message
        status = text
        if (state == State.WORKING && afterSpeech == null) island { it.status(text) }
        phase = if (afterSpeech != null) Phase.SPEAKING else when (state) {
            State.IDLE -> Phase.IDLE
            State.LISTENING_COMMAND -> Phase.LISTENING
            State.WORKING -> Phase.WORKING
        }
        if (!settings.textOnly) runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(text)) }
        com.jarvis.assistant.CrashReporter.record(phase)
        statusListener?.invoke(text)
        JarvisAccessibilityService.instance?.bubble?.refresh()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, "Jarvis", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        fun action(action: String, code: Int) =
            PendingIntent.getService(this, code, Intent(this, JarvisService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle("Jarvis")
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            // Android shows three buttons at most: Talk when idle, Stop task while busy, then the island switch and Turn off.
            .apply {
                if (state == State.IDLE) addAction(0, getString(R.string.talk), action(ACTION_LISTEN, 1))
                else addAction(0, getString(R.string.notif_stop_task), action(ACTION_STOP_TASK, 2))
            }
            .addAction(0, getString(if (settings.showIsland) R.string.notif_hide_island else R.string.notif_show_island), action(ACTION_TOGGLE_ISLAND, 4))
            .addAction(0, getString(R.string.turn_off), action(ACTION_SHUTDOWN, 3))
            .build()
    }

    companion object {
        private const val UNLOCK_PROMPT = "Please unlock your phone to continue."
        private const val TAG = "JarvisService"
        private const val CHANNEL = "jarvis"
        private const val NOTIFICATION_ID = 1
        const val ACTION_RUN = "com.jarvis.assistant.RUN"
        const val ACTION_WAKE_SETTINGS = "com.jarvis.assistant.WAKE_SETTINGS"
        const val ACTION_LISTEN = "com.jarvis.assistant.LISTEN"
        const val ACTION_STOP_TASK = "com.jarvis.assistant.STOP_TASK"
        const val ACTION_SHUTDOWN = "com.jarvis.assistant.SHUTDOWN"
        const val ACTION_TOGGLE_ISLAND = "com.jarvis.assistant.TOGGLE_ISLAND"
        const val EXTRA_TASK = "task"
        /** Exchanges kept so follow-ups ("now open the first video") continue the same task. */
        private const val MAX_EXCHANGES = 6
        /** A search that names no site, this soon after the last exchange, is about the app Jarvis left in front. */
        private const val IN_APP_SEARCH_MS = 3 * 60_000L
        /** How long to wait for a follow-up after a reply. */
        private const val FOLLOW_UP_MS = 6000L
        /** The same sentence starting again within this time of the first is one request heard twice (a double wake-up or an echo). */
        private const val DUPLICATE_WINDOW_MS = 1200L
        /** A new screen task waits this long for the one it replaces to let go of the screen. */
        private const val UI_LOCK_WAIT_MS = 5000L
        /** The longest a phone task keeps the screen on. */
        private const val PHONE_TASK_SCREEN_MS = 5 * 60_000L
        /** An answer that takes longer than this gets one short acknowledgement. */
        private const val ACK_DELAY_MS = 1500L
        /** A repeated command within this time after a failed one can teach Jarvis the first (mis-heard) name. */
        private const val RETRY_LEARN_MS = 20_000L
        private const val TRIM_BACKGROUND = 40 // UI_HIDDEN (20) alone is not memory pressure
        private const val TRIM_RUNNING_CRITICAL = 15 // ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL

        /** The chat model's system prompt. It changes only with the language setting, so it stays cacheable. */
        fun chatPrompt() = ReplyLanguage.PERSONA +
            " В этом режиме вы только ведёте диалог. Управление телефоном недоступно. Не утверждайте, что выполнили действие."

        enum class Phase { OFF, IDLE, LISTENING, WORKING, SPEAKING }

        @Volatile var running = false
            private set
        @Volatile var phase = Phase.OFF
            private set
        @Volatile var status = "Off"
            private set
        @Volatile var lastTask: String? = null
            private set
        @Volatile var lastResult: String? = null
            private set
        @androidx.annotation.VisibleForTesting
        fun resetForTest() { lastTask = null; lastResult = null; status = "Off"; phase = Phase.OFF }

        /** Set by the visible activity to mirror status changes. Called on the main thread. */
        var statusListener: ((String) -> Unit)? = null

        /** Returns false if Jarvis can't start yet because microphone permission is missing. */
        fun start(context: Context, action: String? = null, task: String? = null): Boolean {
            val settings = Settings(context)
            if (settings.textOnly && action != ACTION_RUN && action != ACTION_STOP_TASK) return false
            if (!settings.textOnly && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
            val intent = Intent(context, JarvisService::class.java).setAction(action).putExtra(EXTRA_TASK, task)
            return try {
                if (settings.textOnly) context.startService(intent) else {
                    ContextCompat.startForegroundService(context, intent)
                    settings.switchedOn = true
                }
                true
            } catch (_: IllegalStateException) { false }
              catch (_: SecurityException) { false }
        }

        /** Turns Jarvis off and keeps it off until the user turns it on again. */
        fun stop(context: Context) {
            Settings(context).switchedOn = false
            // stopService never creates the service, unlike sending it a "shut down" intent.
            context.stopService(Intent(context, JarvisService::class.java))
        }

        /** For automatic starts (boot, phone control connecting): only if the user left Jarvis on. */
        fun startIfSwitchedOn(context: Context) {
            val settings = Settings(context)
            if (settings.switchedOn && settings.wakeWordEnabled) start(context)
        }
    }
}
