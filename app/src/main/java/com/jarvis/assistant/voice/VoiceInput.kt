package com.jarvis.assistant.voice

import com.jarvis.assistant.VoiceDiagnostics
import com.jarvis.assistant.VoiceDiagnostics.Event
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/** The "Hey Jarvis" keyword model: a 17 MB download, of which only ~5 MB of int8 files are kept. */
object WakeModel {
    const val URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2"
    const val ENCODER = "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    const val DECODER = "decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    const val JOINER = "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    val KEEP_FILES = setOf(ENCODER, DECODER, JOINER, "tokens.txt")
    /** BPE tokens from the model's bpe.model, with per-keyword boost (:) and threshold (#). Tuned: 18/18 hits, 0/60 false alarms. */
    const val KEYWORDS = "▁HE Y ▁JA R VI S :2.0 #0.1 @HEY_JARVIS\n▁JA R VI S :2.0 #0.15 @JARVIS\n"
    /** Listened for while Jarvis speaks: "stop" cuts it off even when the words are drowned by its own voice. */
    const val STOP_KEYWORD = "▁ST O P :2.0 #0.15 @STOP"
    fun dir(context: Context) = File(context.filesDir, "kws")
    fun isInstalled(context: Context) = KEEP_FILES.all { File(dir(context), it).exists() }
}

/** Offline English speech recognition for commands (Kroko streaming zipformer, ~70 MB). */
object SpeechModel {
    const val URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06.tar.bz2"
    val KEEP_FILES = setOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")
    fun dir(context: Context) = File(context.filesDir, "asr")
    fun isInstalled(context: Context) = KEEP_FILES.all { File(dir(context), it).exists() }
}

/**
 * Owns the microphone. Listens for the wake word, then transcribes the command from the same
 * audio stream, so nothing is lost between "Hey Jarvis" and what follows. Everything runs on
 * the phone. Callbacks are delivered on the main thread.
 */
class VoiceInput(private val context: Context, val russian: Boolean = false, private val onWake: () -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var spotter: KeywordSpotter? = null
    @Volatile private var recognizer: OnlineRecognizer? = null
    @Volatile private var running = false
    /** Set by [release]; a model load still in progress must not bring the microphone back. */
    @Volatile private var released = false
    @Volatile private var commandId = 0
    private var loader: Thread? = null
    private val recorderLock = Any()
    private var thread: Thread? = null
    @Volatile private var activeRecorder: AudioRecord? = null

    /** Bumped by every start() and stop(), so a microphone thread that is still winding down can never run beside a new one. */
    @Volatile private var generation = 0


    /** Called on the main thread when the microphone stopped working and is being reopened (problem is "failed" or "blocked"), or "ok" once it recovered. */
    @Volatile var onMicProblem: ((problem: String, attempts: Int) -> Unit)? = null

    /** While true, microphone audio is ignored (Jarvis is talking and mustn't hear itself). */
    @Volatile var muted = false

    /** Microphone loudness right now, 0..1, for the island's sound bars. */
    @Volatile var level = 0f
        private set

    @Volatile var customWakePhrase = ""
    private var capturedPhrase = ""

    @Volatile var wakeEnabled = true

    /** Use the phone's echo cancellation so the user can talk over Jarvis. Applies when the microphone next opens. */
    @Volatile var echoCancellation = true

    // While Jarvis speaks with the microphone open: the words it's saying, so its own echo isn't
    // mistaken for the user. Set by [listenWhileSpeaking].
    @Volatile private var speakingWords: Set<String>? = null
    @Volatile private var speakingSaysName = false
    @Volatile private var speakingSaysStop = false
    @Volatile private var onBargeIn: ((stop: Boolean) -> Unit)? = null
    private var echoStream: OnlineStream? = null // audio thread only
    private var stopStream: OnlineStream? = null // audio thread only
    private var echoFor: Set<String>? = null
    private val sinceSpeaking = ArrayDeque<FloatArray>() // last few seconds while Jarvis speaks
    /** For diagnostics: what was heard while Jarvis was speaking, phrase by phrase. */
    val echoLog = mutableListOf<String>()
    /** For diagnostics: what was last heard while Jarvis was speaking. */
    @Volatile var lastEchoHeard = ""
        private set
    /** Jarvis's words to strip from the start of a command that began by talking over it. */
    private var echoToStrip: Set<String>? = null

    // Automatic gain: a normal or quiet voice is lifted to the level the models handle well. See [MicGain].
    @Volatile var autoGain = true
    private val micGain = MicGain() // audio thread only
    val gain get() = if (autoGain) micGain.gain else 1f

    // Command state, touched by the audio thread and main thread.
    private val lock = Any()
    @Volatile private var command: CommandSession? = null

    /** Text recognised so far in the current command, or "" when not transcribing. */
    val partialText: String get() = command?.text.orEmpty()

    /**
     * True once the user has made speech-like sound since the wake word. Unlike [partialText] this
     * reacts instantly (recognition lags ~0.5 s behind), so it's what decides whether to say "Yes?".
     */
    @Volatile var speechSinceWake = false
        private set

    // Background noise level, learned while waiting for the wake word, so "speech" adapts to the room.
    private val noiseFloor get() = micGain.noiseFloor
    // Audio heard between the wake word and the command session starting, so no words are lost.
    private val afterWake = ArrayList<FloatArray>()
    @Volatile private var capturing = false
    // The last 1.5 s heard while waiting for the wake word. The keyword is only confirmed a moment
    // after it's said, so this is replayed into the transcriber to catch words said straight after it.
    private val recent = ArrayDeque<FloatArray>()

    val canTranscribe get() = recognizer != null

    /** Whether the microphone is open. */
    val isListening get() = running
    val hasWakeWord get() = spotter != null

    /**
     * Keep listening while Jarvis says [spoken], so the user can interrupt by talking (or by saying
     * "Jarvis" or "stop"). [bargeIn] runs on the main thread when they do, with stop = true if they
     * just said "stop"; otherwise the words they said are waiting for the next [listenForCommand].
     */
    @Synchronized fun listenWhileSpeaking(spoken: String, bargeIn: (stop: Boolean) -> Unit) {
        onBargeIn = bargeIn
        val tokens = words(spoken)
        val custom = customWakePhrase
        speakingSaysName = (custom.isNotEmpty() && " ${tokens.joinToString(" ")} ".contains(" ${custom.lowercase()} ")) ||
            tokens.any { it.length in 4..8 && (editDistance(it, "jarvis") <= 1 || editDistance(it, "джарвис") <= 1) }
        speakingSaysStop = soundsLikeStop(tokens)
        speakingWords = tokens.toSet()
        muted = false
    }

    @Synchronized fun stopListeningWhileSpeaking() {
        speakingWords = null
        onBargeIn = null
    }

    /** Loads whichever models are installed. Calls [ready] on the main thread with an error message or null. */
    private val waiting = mutableListOf<(String?) -> Unit>()

    fun load(ready: (error: String?) -> Unit) {
        if (released) return
        if (spotter != null && recognizer != null) {
            main.post { if (!released) ready(null) }
            return
        }
        waiting += ready
        if (waiting.size > 1) return
        val ru = File(context.filesDir, "asr-ru")
        loader = Thread {
            val errors = mutableListOf<String>()
            synchronized(ModelDownloader) {
                VoiceDiagnostics.record(Event.ASR_LOAD, generation)
                val available = russian && RussianVoice.speechReady(context.filesDir) && ModelDownloader.valid(ru)
                if (russian && !available) errors += "Проверьте установку русской модели речи."
                if (spotter == null && (if (russian) available else WakeModel.isInstalled(context))) {
                    try {
                        val dir = if (russian) ru else WakeModel.dir(context)
                        if (!russian) check(ModelDownloader.valid(dir))
                        val keywords = File(dir, "jarvis_keywords.txt")
                        keywords.writeText(if (russian) RussianVoice.WAKE else WakeModel.KEYWORDS)
                        spotter = KeywordSpotter(
                            config = if (russian) RussianVoice.spotter(dir, keywords) else KeywordSpotterConfig(
                                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                                modelConfig = OnlineModelConfig(
                                    transducer = OnlineTransducerModelConfig(
                                        encoder = File(dir, WakeModel.ENCODER).absolutePath,
                                        decoder = File(dir, WakeModel.DECODER).absolutePath,
                                        joiner = File(dir, WakeModel.JOINER).absolutePath,
                                    ),
                                    tokens = File(dir, "tokens.txt").absolutePath,
                                    numThreads = 1,
                                ),
                                keywordsFile = keywords.absolutePath,
                                keywordsScore = 2.0f,
                                keywordsThreshold = 0.1f,
                            ),
                        )
                    } catch (e: Throwable) { // native errors included: report, never crash
                        Log.e(TAG, "wake word model failed to load", e)
                        errors += if (russian) "Не удалось запустить русскую активацию." else "The wake word couldn't start. Try downloading it again in Settings."
                    }
                }
                if (recognizer == null && (if (russian) available else SpeechModel.isInstalled(context))) {
                    try {
                        val dir = SpeechModel.dir(context)
                        if (!russian) check(ModelDownloader.valid(dir))
                        recognizer = OnlineRecognizer(
                            config = OnlineRecognizerConfig(
                                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                                modelConfig = if (russian) RussianVoice.transducer(ru, 2) else OnlineModelConfig(
                                    transducer = OnlineTransducerModelConfig(
                                        encoder = File(dir, "encoder.onnx").absolutePath,
                                        decoder = File(dir, "decoder.onnx").absolutePath,
                                        joiner = File(dir, "joiner.onnx").absolutePath,
                                    ),
                                    tokens = File(dir, "tokens.txt").absolutePath,
                                    numThreads = 2,
                                ),
                                enableEndpoint = true,
                                endpointConfig = EndpointConfig(
                                    rule1 = EndpointRule(false, 2.4f, 0f),
                                    // A pause of under two seconds is part of the sentence ("open YouTube ... and search for").
                                    rule2 = EndpointRule(true, END_OF_SPEECH_MS / 1000f, 0f),
                                    rule3 = EndpointRule(false, 0f, MAX_COMMAND_MS / 1000f),
                                ),
                            ),
                        )
                    } catch (e: Throwable) {
                        Log.e(TAG, "speech model failed to load", e)
                        errors += if (russian) "Не удалось запустить русское распознавание." else "Offline speech recognition couldn't start."
                    }
                }
            }
            if (released) return@Thread
            main.post {
                val callbacks = waiting.toList()
                waiting.clear()
                for (callback in callbacks) if (!released) callback(errors.firstOrNull())
            }
        }.apply { start() }
    }

    /** Opens the microphone and starts listening (for the wake word, and for commands when asked). */
    fun start() {
        if (released || running || (spotter == null && recognizer == null)) return
        running = true
        val gen = ++generation
        val previous = thread?.takeIf { it.isAlive }
        thread = Thread({
            previous?.join()
            if (alive(gen)) loop(gen)
        }, "jarvis-mic").apply { start() }
    }

    /** Closes the microphone (e.g. so Google's recognizer can use it). */
    fun stop() {
        running = false
        generation++
        // Unblock AudioRecord.read before waiting. A slow driver must not stall the UI.
        synchronized(recorderLock) { runCatching { activeRecorder?.stop() } }
        thread?.let { if (it !== Thread.currentThread()) it.join(150) }
        if (released) {
            speakingWords = null
            lastEchoHeard = ""
            onBargeIn = null
        }
    }

    fun release() {
        if (released) return
        released = true
        waiting.clear()
        stop()
        val previous = thread
        val loading = loader
        Thread({
            loading?.join()
            previous?.join()
            cancelCommand()
            releaseModels()
        }, "jarvis-mic-close").start()
    }

    @Synchronized private fun releaseModels() {
        VoiceDiagnostics.record(Event.ASR_CLOSE, generation)
        spotter?.release(); spotter = null
        recognizer?.release(); recognizer = null
    }

    /**
     * Transcribe what the user says next. [onResult] gets the text, or null if nothing was said
     * within [silenceTimeoutMs]. Requires the speech model ([canTranscribe]).
     */
    fun listenForCommand(silenceTimeoutMs: Long = 7000, onResult: (String?) -> Unit) {
        if (released) { onResult(null); return }
        if (recognizer == null) { onResult(null); return }
        synchronized(lock) {
            command?.stream?.release()
            commandId++
            VoiceDiagnostics.record(Event.ASR_START, generation)
            command = CommandSession(silenceTimeoutMs, onResult, echoToStrip, capturedPhrase).apply {
                pending.addAll(afterWake) // replay what was said right after the wake word
            }
            afterWake.clear()
            capturing = false
            echoToStrip = null
            capturedPhrase = ""
        }
        start()
    }

    private fun discardCapture() {
        synchronized(lock) {
            capturing = false
            afterWake.clear()
            echoToStrip = null
            capturedPhrase = ""
        }
    }

    fun cancelCommand() {
        commandId++
        VoiceDiagnostics.record(Event.ASR_CANCEL, generation)
        synchronized(lock) { command?.stream?.release(); command = null; capturing = false; afterWake.clear(); echoToStrip = null; capturedPhrase = "" }
    }

    private class CommandSession(val silenceTimeoutMs: Long, val onResult: (String?) -> Unit, val echo: Set<String>?, val wakePhrase: String) {
        var stream: OnlineStream? = null
        val pending = ArrayList<FloatArray>()
        @Volatile var text = ""
        var transcript: String? = null
        var continuing = false
        var stop = false
        var samples = 0L
        var lastChangeAt = 0L
    }

    private enum class MicExit { STOPPED, NO_PERMISSION, FAILED, BLOCKED, RESTART }

    @Volatile private var micProblemReported = false

    private fun alive(gen: Int) = running && !released && generation == gen

    /** True while the microphone is open in "voice call" mode (echo cancellation on). */
    @Volatile private var openedWithEcho = false

    /** Last time Jarvis was speaking; echo cancellation stays on a little after, so the end of a sentence is not heard as the user. */
    @Volatile private var lastSpeakingAt = 0L

    private fun wantsEchoCancellation(): Boolean {
        if (!echoCancellation) return false
        val now = SystemClock.elapsedRealtime()
        if (speakingWords != null) lastSpeakingAt = now
        return now - lastSpeakingAt < ECHO_HOLD_MS
    }

    private fun isDigitalSilence(pcm: ShortArray, n: Int): Boolean {
        for (i in 0 until n) if (pcm[i].toInt() != 0) return false
        return true
    }

    /**
     * Keeps the microphone open. If Android takes it away (another app, a call, a dead audio object) or silences it, the
     * microphone is reopened with a growing pause, instead of leaving "Hey Jarvis" deaf until the service restarts.
     */
    private fun loop(gen: Int) {
        var failures = 0
        var blocked = 0
        while (alive(gen)) {
            val startedAt = SystemClock.elapsedRealtime()
            val exit = runMic(gen, detectSilence = blocked <= MAX_BLOCKED_RESTARTS)
            if (!alive(gen)) return
            when (exit) {
                MicExit.NO_PERMISSION -> { running = false; main.post { if (!released && gen == generation) onMicProblem?.invoke("permission", 0) }; return }
                MicExit.STOPPED -> return
                MicExit.RESTART -> Unit // switching microphone mode on purpose: reopen at once, not a failure
                MicExit.FAILED, MicExit.BLOCKED -> {
                    if (SystemClock.elapsedRealtime() - startedAt > 30_000) failures = 0 // it was healthy for a while
                    failures++
                    if (exit == MicExit.BLOCKED) blocked++
                    Log.w(TAG, "microphone restart: $exit (attempt $failures)")
                    if (failures >= 2 || exit == MicExit.BLOCKED) {
                        micProblemReported = true
                        main.post { if (alive(gen)) onMicProblem?.invoke(exit.name.lowercase(), failures) }
                    }
                    var waited = 0L
                    val pause = (500L * failures).coerceAtMost(5000L)
                    while (waited < pause && alive(gen)) { Thread.sleep(100); waited += 100 }
                }
            }
        }
    }

    private fun runMic(gen: Int, detectSilence: Boolean): MicExit {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "no microphone permission")
            return MicExit.NO_PERMISSION
        }
        var record: AudioRecord? = null
        var wakeStream: OnlineStream? = null
        var streamPhrase = ""
        var echoCanceller: AcousticEchoCanceler? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // The "voice call" source switches on the phone's echo cancellation, so Jarvis's own voice
            // is largely removed from what the microphone hears and the user can talk over it.
            // Idle listening uses the plain recognition source: the "voice call" source runs the phone's call-quality noise
            // suppression and gain control, which flattens quiet or distant speech and makes "Hey Jarvis" much harder to
            // catch. The call source (with echo cancellation) is used only while Jarvis is talking, so the user can interrupt.
            val withEcho = wantsEchoCancellation()
            openedWithEcho = withEcho
            val source = if (withEcho) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION
            record = AudioRecord(
                source, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, SAMPLE_RATE / 5 * 2),
            )
            if (withEcho) echoCanceller = runCatching {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()
            if (record.state != AudioRecord.STATE_INITIALIZED) return MicExit.FAILED
            if (!alive(gen)) return MicExit.STOPPED
            record.startRecording()
            synchronized(recorderLock) { activeRecorder = record }
            VoiceDiagnostics.record(Event.RECORD_START, gen)
            val pcm = ShortArray(SAMPLE_RATE / 10) // 100 ms
            var errorReads = 0
            var zeroReads = 0
            var reads = 0
            while (alive(gen)) {
                val n = record.read(pcm, 0, pcm.size)
                if (!alive(gen)) break
                if (n < 0) {
                    if (n == AudioRecord.ERROR_DEAD_OBJECT || ++errorReads >= MAX_READ_ERRORS) return MicExit.FAILED
                    Thread.sleep(20)
                    continue
                }
                if (n == 0) {
                    if (++errorReads >= MAX_READ_ERRORS) return MicExit.FAILED
                    Thread.sleep(10)
                    continue
                }
                errorReads = 0
                reads++
                if (reads % 10 == 0 && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) return MicExit.NO_PERMISSION
                if (reads % 10 == 0 && record.recordingState != AudioRecord.RECORDSTATE_RECORDING) return MicExit.FAILED
                // Checked every 0.3 s so the call-mode microphone is ready within a moment of Jarvis starting to speak.
                if (reads % 3 == 0 && wantsEchoCancellation() != openedWithEcho) return MicExit.RESTART
                if (reads == 10 && micProblemReported) {
                    micProblemReported = false
                    main.post { if (alive(gen)) onMicProblem?.invoke("ok", 0) } // a second of real audio: the microphone is back
                }
                if (detectSilence) {
                    // Android hands a blocked app endless exact zeros instead of an error.
                    if (isDigitalSilence(pcm, n)) { if (++zeroReads >= SILENT_READS) return MicExit.BLOCKED } else zeroReads = 0
                }
                if (muted) {
                    // The pre-roll and partial wake hypothesis belong to the previous audio interval.
                    recent.clear()
                    wakeStream?.release()
                    wakeStream = null
                    level = 0f
                    continue
                }
                if (!detectSilence && isDigitalSilence(pcm, n) && speakingWords == null &&
                    synchronized(lock) { command == null && !capturing }) { level = 0f; continue }
                val samples = FloatArray(n) { pcm[it] / 32768f }
                // The room's noise is learnt only while waiting for the wake word, not from a command or Jarvis's own voice.
                val waiting = speakingWords == null && synchronized(lock) { command == null && !capturing }
                val rawLevel = if (autoGain) micGain.process(samples, learn = waiting) else rms(samples)
                val level = rawLevel * gain
                this.level = (level * 8).coerceAtMost(1f)
                if (level > maxOf(MIN_SPEECH_LEVEL, noiseFloor * gain * 3)) speechSinceWake = true

                val (session, backlog) = synchronized(lock) {
                    val c = command
                    if (c == null && capturing) {
                        if (afterWake.size < 50) afterWake += samples // up to 5 s
                        return@synchronized null to null
                    }
                    c to c?.pending?.takeIf { it.isNotEmpty() }?.toList()?.also { c.pending.clear() }
                }
                if (session != null) {
                    if (!backlog.isNullOrEmpty()) {
                        backlog.forEach { feedCommand(session, it) }
                        // Replayed audio is from the past: the "they've stopped talking" timer starts now.
                        session.lastChangeAt = session.samples
                    }
                    feedCommand(session, samples)
                    continue
                }
                if (capturing) continue
                recent.addLast(samples)
                while (recent.size > 15) recent.removeFirst()
                if (checkBargeIn(samples)) continue
                val kws = spotter
                if (kws != null && wakeEnabled && !muted && !(speakingWords != null && speakingSaysName)) {
                    val phrase = if (russian) "" else customWakePhrase
                    if (phrase != streamPhrase) {
                        wakeStream?.release()
                        wakeStream = null
                        streamPhrase = phrase
                    }
                    val stream = wakeStream ?: kws.createStream(
                        if (phrase.isEmpty()) "" else WakePhrase.keyword(context, phrase)
                    ).also { wakeStream = it }
                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    while (kws.isReady(stream)) {
                        kws.decode(stream)
                        val hit = kws.getResult(stream).keyword
                        if (hit.isNotBlank()) {
                            kws.reset(stream)
                            synchronized(lock) {
                                afterWake.clear()
                                capturedPhrase = if (hit == "CUSTOM") phrase else ""
                                afterWake.addAll(recent) // includes "Jarvis" itself; clean() strips it from the text
                                capturing = recognizer != null
                            }
                            recent.clear()
                            speechSinceWake = false
                            main.post {
                                if (!alive(gen)) return@post
                                if (wakeEnabled && !muted && (speakingWords == null || !speakingSaysName)) onWake()
                                else discardCapture()
                            }
                            break
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            if (!alive(gen)) return MicExit.STOPPED
            Log.e(TAG, "microphone loop failed", e)
            val (session, id) = synchronized(lock) {
                command.also { command = null } to commandId
            }
            session?.stream?.release()
            session?.let { s -> main.post { if (alive(gen) && id == commandId) s.onResult(null) } }
            return MicExit.FAILED
        } finally {
            synchronized(recorderLock) { if (activeRecorder === record) activeRecorder = null }
            VoiceDiagnostics.record(Event.RECORD_END, gen)
            runCatching { record?.stop() }
            record?.release()
            echoCanceller?.release()
            recent.clear()
            sinceSpeaking.clear()
            wakeStream?.release()
            echoStream?.release(); echoStream = null; echoFor = null
            stopStream?.release(); stopStream = null
        }
        return MicExit.STOPPED
    }

    /**
     * While Jarvis speaks, transcribes what the microphone hears and compares it with what Jarvis is
     * saying. Words Jarvis isn't saying mean the user is talking: their audio is kept for the
     * command and [onBargeIn] fires. Returns true if it fired.
     */
    private fun checkBargeIn(samples: FloatArray): Boolean {
        val spoken = speakingWords
        if (spoken !== echoFor) { // a new utterance (or none): start afresh
            echoStream?.release(); echoStream = null
            stopStream?.release(); stopStream = null
            sinceSpeaking.clear()
            echoFor = spoken
        }
        if (spoken == null) return false
        val asr = recognizer ?: return false
        sinceSpeaking.addLast(samples)
        while (sinceSpeaking.size > 30) sinceSpeaking.removeFirst() // 3 s
        if (!speakingSaysStop && heardStop(samples)) {
            noteEcho("stop [keyword]")
            dispatchStop(spoken)
            return true
        }
        val stream = echoStream ?: asr.createStream("").also { echoStream = it }
        stream.acceptWaveform(samples, SAMPLE_RATE)
        while (asr.isReady(stream)) asr.decode(stream)
        val heard = asr.getResult(stream).text
        lastEchoHeard = if (heard.isBlank()) "" else "speech"
        if (!isBargeIn(heard, spoken)) {
            if (asr.isEndpoint(stream)) {
                if (heard.isNotBlank()) noteEcho("echo")
                asr.reset(stream)
            }
            return false
        }
        noteEcho("interrupt")
        if (RussianStop.matches(heard)) {
            dispatchStop(spoken)
            return true
        }
        val callback = takeInterruption(spoken) ?: return true
        synchronized(lock) {
            afterWake.clear()
            afterWake.addAll(sinceSpeaking) // what they've said so far (with some of Jarvis's echo, stripped later)
            capturing = true
            echoToStrip = spoken
        }
        speechSinceWake = true
        main.post {
            if (!released && !muted && speakingWords == null) callback(false) else discardCapture()
        }
        return true
    }

    // A new utterance may have started on main while native decoding was in progress.
    @Synchronized private fun takeInterruption(spoken: Set<String>): ((Boolean) -> Unit)? {
        if (speakingWords !== spoken) return null
        val callback = onBargeIn
        stopListeningWhileSpeaking()
        return callback
    }

    private fun dispatchStop(spoken: Set<String>) {
        val callback = takeInterruption(spoken) ?: return
        main.post { if (!released) callback(true) }
    }

    private fun noteEcho(event: String) = synchronized(echoLog) {
        if (echoLog.size >= 20) echoLog.removeAt(0)
        echoLog += event
    }

    private fun heardStop(samples: FloatArray): Boolean {
        val kws = spotter ?: return false
        val stream = stopStream ?: kws.createStream(if (russian) RussianVoice.STOP else WakeModel.STOP_KEYWORD).also { stopStream = it }
        stream.acceptWaveform(samples, SAMPLE_RATE)
        while (kws.isReady(stream)) {
            kws.decode(stream)
            if (kws.getResult(stream).keyword == "STOP") { kws.reset(stream); return true }
        }
        return false
    }

    // Never release a native stream concurrently with decode, or reuse it while replaying the pre-roll.
    private fun feedCommand(session: CommandSession, samples: FloatArray): Unit = synchronized(lock) {
        if (command !== session) return
        val asr = recognizer ?: return
        val stream = session.stream ?: asr.createStream("").also { session.stream = it }
        stream.acceptWaveform(samples, SAMPLE_RATE)
        while (asr.isReady(stream)) asr.decode(stream)
        session.samples += samples.size
        val raw = asr.getResult(stream).text
        if (raw != session.transcript) {
            session.transcript = raw
            val heard = stripEcho(raw, session.echo)
            val text = clean(if (russian) heard.removePrefix("слушаю ").takeUnless { it == "слушаю" }.orEmpty() else heard, session.wakePhrase)
            if (text != session.text) {
                session.text = text
                session.continuing = endsMidSentence(text)
                session.stop = russian && RussianStop.matches(text)
                session.lastChangeAt = session.samples
            }
        }
        val text = session.text
        val ms = { s: Long -> s * 1000 / SAMPLE_RATE }
        val quietFor = ms(session.samples - session.lastChangeAt)
        // "Open YouTube and ..." is not finished, however long the pause: the model's own end-of-speech is ignored then.
        val continuing = session.continuing
        val done = when {
            text.isEmpty() -> ms(session.samples) >= session.silenceTimeoutMs        // nobody spoke
            ms(session.samples) >= MAX_COMMAND_MS -> true
            !continuing && asr.isEndpoint(stream) -> true                    // model heard the end
            session.stop && quietFor >= 500L -> true
            quietFor >= (if (continuing) CONTINUATION_MS else END_OF_SPEECH_MS) -> true                                // words stopped changing
            else -> false
        }
        if (!done) return
        command = null
        stream.release()
        val result = text.ifEmpty { null }
        val gen = generation
        val id = commandId
        VoiceDiagnostics.record(Event.ASR_END, gen)
        main.post { if (alive(gen) && commandId == id) session.onResult(result) }
        Unit
    }

    companion object {
        private const val TAG = "VoiceInput"
        const val SAMPLE_RATE = 16000
        /** Quiet needed after a sentence before it is acted on. Shorter pauses happen between the steps of one request. */
        const val END_OF_SPEECH_MS = 2000L
        /** Quiet needed when the words so far end mid-sentence ("... and", "... then", "search for"). */
        const val CONTINUATION_MS = 3500L
        /** Words after which a sentence is not finished. */
        private val CONTINUES = setOf("и", "затем", "потом", "and", "then", "also", "plus", "but", "after", "before", "so", "to", "for", "with",
            "the", "a", "an", "of", "in", "on", "into", "aur", "phir", "fir", "uske", "baad", "ke")

        /** True when [text] stops in the middle of a sentence, so more is coming. */
        fun endsMidSentence(text: String): Boolean = words(text).lastOrNull() in CONTINUES

        /**
         * How long the user must have been quiet before [text] is complete: longer when it ends mid-sentence. Short
         * commands get no shortcut: the recognizer writes a trailing "and" out late, so "turn on the flashlight ... and
         * set a timer" looked complete and was cut off when they did (measured with the real speech model).
         */
        fun silenceNeededMs(text: String): Long = if (endsMidSentence(text)) CONTINUATION_MS else END_OF_SPEECH_MS
        private const val MAX_READ_ERRORS = 10
        private const val ECHO_HOLD_MS = 1200L
        private const val SILENT_READS = 50          // 5 s of exact zeros = the microphone is blocked
        private const val MAX_BLOCKED_RESTARTS = 2   // after that, assume the phone really outputs digital silence

        /** Words that mean "be quiet" when said over Jarvis. */
        val STOP_WORDS = setOf("стоп", "отмена", "остановись", "замолчи", "хватит", "stop", "wait", "cancel", "quiet", "enough", "pause", "hold", "shush")

        private val whitespace = Regex("""\s+""")

        /** Lower-case words, letters and apostrophes only. */
        fun words(text: String): List<String> =
            text.lowercase().split(whitespace).map { w -> w.filter { it.isLetter() || it == '\'' } }.filter { it.isNotEmpty() }

        /**
         * Whether a sentence Jarvis is about to say contains something the "stop" keyword could mistake
         * for "stop" ("top", "stock", "start", "story"…). For those sentences the keyword is switched off.
         */
        fun soundsLikeStop(spoken: String) = soundsLikeStop(words(spoken))

        private fun soundsLikeStop(ws: List<String>): Boolean {
            return ws.withIndex().any { (i, w) ->
                w.startsWith("стоп") || w.startsWith("отмен") || w.startsWith("останов") || w.startsWith("st") && w.length >= 3 && w[2] in "aeiouy" ||               // stop, stock, start, story, step
                    w.startsWith("top") ||                                                  // top
                    (i > 0 && ws[i - 1].endsWith("s") && w.startsWith("to") && w.length <= 4) // "its top", "bus too"
            }
        }

        /** Whether [word] is something Jarvis said: the same word, nearly, or part of a longer one. */
        private fun isEcho(word: String, spoken: Set<String>) = spoken.any {
            it == word || (word.length >= 4 && kotlin.math.abs(it.length - word.length) <= 1 && editDistance(word, it) <= 1) || (word.length >= 3 && it.length > word.length && word in it)
        }

        /** Whether [heard] is someone talking over Jarvis, rather than Jarvis hearing itself say [spoken]. */
        fun isBargeIn(heard: String, spoken: Set<String>): Boolean {
            val foreign = words(heard).filter { w -> !isEcho(w, spoken) }
            if (RussianStop.matches(heard) && foreign.isNotEmpty() && !soundsLikeStop(spoken.toList())) return true
            if (foreign.any { it in STOP_WORDS }) return true
            if (foreign.count { w -> w.length >= 3 && w.any { it in 'а'..'я' } } >= 2) return true
            return foreign.count { it.length >= 2 } >= 3
        }

        /** Drops Jarvis's own words (picked up as echo) from the start of [text]. */
        fun stripEcho(text: String, echo: Set<String>?): String {
            if (echo == null) return text
            val ws = text.trim().split(whitespace).filter { it.isNotEmpty() }
            var i = 0
            while (i < ws.size && words(ws[i]).firstOrNull()?.let { w -> isEcho(w, echo) } == true) i++
            return ws.drop(i).joinToString(" ")
        }

        /** "Stop", "never mind" and the like: the user wants Jarvis to stop, not to do something. */
        fun isStopCommand(text: String): Boolean {
            val t = words(text).joinToString(" ")
            return RussianStop.matches(text) || t in stopPhrases
        }
        private val stopPhrases = setOf("stop", "stop it", "stop that", "stop talking", "cancel", "cancel that", "never mind", "nevermind",
                "shut up", "be quiet", "quiet", "enough", "that's enough", "thats enough", "okay stop", "ok stop", "wait", "hold on", "no stop")
        private const val MIN_SPEECH_LEVEL = 0.02f

        private fun rms(x: FloatArray) = MicGain.rms(x)
        /** The longest command: long enough for several steps said in one go. */
        const val MAX_COMMAND_MS = 30_000L

        private val RU_NAMES = setOf("чарльвис", "джарыш", "джарвиз", "джавес", "джарвес", "джарвис", "жарвис", "чарвис", "джавис", "джарвист", "жарвист", "шарвис", "джервис", "тарвис")
        private val greetings = setOf("эй", "привет", "слушай")
        private val LEADING_YES = Regex("^(?i)yes[,.!?]*\\s+")

        /**
         * Removes the wake word (and anything before it) from the front of a transcript, plus Jarvis's
         * own "Yes?" prompt. The recogniser spells the wake word inconsistently ("Jarvis", "Arvis",
         * "Page Arvis"), so any of the first three words within one letter of "jarvis" counts.
         */
        fun clean(raw: String, wakePhrase: String = ""): String {
            if (raw.isBlank()) return ""
            val words = raw.trim().split(whitespace)
            var cut = 0
            if (wakePhrase.isNotEmpty()) {
                // The pre-roll can start partway through a long wake phrase.
                val phrase = words(wakePhrase)
                val heard = words.map(::letters)
                cut = (minOf(phrase.size, heard.size) downTo 1)
                    .firstOrNull { heard.take(it) == phrase.takeLast(it) } ?: 0
            } else {
                for (i in 0 until minOf(3, words.size)) {
                    val one = letters(words[i])
                    val two = if (i + 1 < words.size) one + letters(words[i + 1]) else ""
                    when {
                        one in RU_NAMES && (i == 0 || i == 1 && letters(words[0]) in greetings) -> { cut = i + 1; break }
                        two in RU_NAMES && (i == 0 || i == 1 && letters(words[0]) in greetings) -> { cut = i + 2; break }
                        one.length in 5..7 && one.all { it in 'a'..'z' } && editDistance(one, "jarvis") <= 1 -> { cut = i + 1; break }
                        two.length in 5..7 && two.all { it in 'a'..'z' } && editDistance(two, "jarvis") <= 1 -> { cut = i + 2; break } // "jar vis"
                    }
                }
            }
            val rest = (if (cut == 0 && raw.trim() == raw && raw.indexOf("  ") < 0 && raw.none { it.isWhitespace() && it != ' ' }) raw
                else words.drop(cut).joinToString(" ")).trimStart(',', '.', '!', '?', ' ')
            return LEADING_YES.replace(rest, "").trim().replaceFirstChar { it.uppercase() }
        }

        private fun letters(w: String) = w.lowercase().filter { it.isLetter() }

        fun editDistance(a: String, b: String): Int {
            val d = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                var prev = d[0]; d[0] = i
                for (j in 1..b.length) {
                    val tmp = d[j]
                    d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                    prev = tmp
                }
            }
            return d[b.length]
        }
    }
}
