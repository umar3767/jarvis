package com.jarvis.assistant.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Android's built-in text-to-speech. Completion callbacks run on the main thread. */
class SystemVoice(context: Context) : VoiceEngine {
    private val main = Handler(Looper.getMainLooper())
    // Only the main looper owns callbacks. QUEUE_FLUSH replaces every older utterance.
    private var activeId: String? = null
    private var completion: (() -> Unit)? = null
    private var timeout: Runnable? = null
    private var initDone = false
    private var ready = false
    private val generation = AtomicInteger()
    var playbackFailed = false
        private set
    private var queued: (() -> Unit)? = null

    /** The language to speak in. Left unset, Android uses its default voice, which on a phone set to Hindi is a Hindi voice. */
    @Volatile var locale: Locale? = null
    var speed = 1f
    var pitch = 1f
    private var closed = false

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        main.post {
            if (closed) return@post
            initDone = true
            ready = status == TextToSpeech.SUCCESS
            val resume = queued
            queued = null
            resume?.invoke()
        }
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finish(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finish(utteranceId, failed = true)
            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId, failed = true)
        })
    }

    private fun finish(id: String?, failed: Boolean = false) {
        main.post {
            if (closed || id == null || activeId != id) return@post
            val callback = completion
            clear()
            playbackFailed = failed
            callback?.invoke()
        }
    }

    private fun clear() {
        activeId = null
        completion = null
        queued = null
        timeout?.let { main.removeCallbacks(it) }
        timeout = null
    }

    override fun speak(text: String, onDone: () -> Unit) {
        val ticket = generation.incrementAndGet()
        main.post {
            if (closed || generation.get() != ticket) return@post
            if (activeId != null) runCatching { tts.stop() }
            clear()
            playbackFailed = false
            fun play(rest: String) {
                if (closed || generation.get() != ticket) return
                val id = UUID.randomUUID().toString()
                activeId = id
                var next = ""
                completion = {
                    if (generation.get() == ticket) {
                        if (playbackFailed || next.isBlank()) onDone() else play(next)
                    }
                }
                timeout = Runnable {
                    if (id == activeId && generation.get() == ticket) {
                        finish(id, failed = true)
                        runCatching { tts.stop() }
                    }
                }.also { main.postDelayed(it, if (initDone) 240_000 else 15_000) }
                if (!initDone) {
                    queued = { clear(); play(rest) }
                    return
                }
                try {
                    if (!ready || rest.isBlank() || !configure()) return finish(id, failed = true)
                    val (piece, after) = SpeechChunks.take(rest, minOf(500, TextToSpeech.getMaxSpeechInputLength()))
                    next = after
                    if (tts.speak(piece, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.ERROR)
                        finish(id, failed = true)
                } catch (_: RuntimeException) {
                    finish(id, failed = true)
                }
            }
            play(text)
        }
    }

    private fun configure(): Boolean {
        val wanted = locale
        if (wanted?.language == "ru") {
            val voice = tts.voices.orEmpty().filter {
                it.locale.language == "ru" && !it.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
            }.maxByOrNull { it.quality } ?: return false
            if (tts.setVoice(voice) == TextToSpeech.ERROR) return false
        } else if (wanted != null && tts.isLanguageAvailable(wanted) >= TextToSpeech.LANG_AVAILABLE) {
            tts.language = wanted
        }
        tts.setSpeechRate(speed)
        tts.setPitch(pitch)
        return true
    }

    fun stop() {
        generation.incrementAndGet()
        clear()
        runCatching { tts.stop() }
    }

    override fun shutdown() {
        if (closed) return
        closed = true
        stop()
        runCatching { tts.shutdown() }
    }
}
