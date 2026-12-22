package com.jarvis.assistant.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Build
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.jarvis.assistant.router.AlternativePicker
import com.jarvis.assistant.router.FastCommandRouter
import com.jarvis.assistant.router.MemoryIntentParser
import com.jarvis.assistant.tasks.TaskControl

/** One-shot transcription of what the user says after the wake word. Must be used on the main thread. */
class CommandListener(private val context: Context) {
    private var recognizer: SpeechRecognizer? = null

    fun listen(onResult: (String?) -> Unit) = listen(null, onResult)

    /**
     * [language] is a BCP-47 tag such as "hi-IN". Google's Hindi recognizer also understands Hinglish (English words
     * inside Hindi sentences) and may answer in Devanagari or Roman letters; the command router accepts both.
     */
    private fun local() = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
    fun available(offline: Boolean) = try {
        if (offline) local() else SpeechRecognizer.isRecognitionAvailable(context) || local()
    } catch (_: RuntimeException) { false }

    fun listen(language: String?, onResult: (String?) -> Unit) = listen(language, false, onResult)

    fun listen(language: String?, offline: Boolean, onResult: (String?) -> Unit) {
        cancel()
        val r = try {
            when {
                Build.VERSION.SDK_INT >= 31 && local() && (offline || language == "ru-RU") ->
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                !offline && SpeechRecognizer.isRecognitionAvailable(context) -> SpeechRecognizer.createSpeechRecognizer(context)
                else -> { onResult(null); return }
            }
        } catch (_: RuntimeException) { onResult(null); return }
        recognizer = r
        var delivered = false
        fun deliver(text: String?) {
            if (delivered || recognizer !== r) return
            delivered = true
            recognizer = null
            runCatching { r.destroy() }
            onResult(text)
        }
        val listener = object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                // Google returns several guesses. Take the first one Jarvis can act on, not just the first one.
                val alternatives = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                deliver(
                    AlternativePicker.pick(alternatives) { text ->
                        FastCommandRouter.parse(text) != null || MemoryIntentParser.parse(text) != null || TaskControl.parse(text) != null
                    },
                )
            }
            override fun onError(error: Int) {
                if (recognizer === r && (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)) {
                    android.widget.Toast.makeText(context, "Язык недоступен. Загрузите модель в настройках активации.",
                        android.widget.Toast.LENGTH_LONG).show()
                }
                deliver(null)
            }
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            // The same pause as offline listening: a breath between the steps of one request doesn't end it.
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, VoiceInput.END_OF_SPEECH_MS)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, VoiceInput.END_OF_SPEECH_MS)
        if (language != null) {
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
        }
        if (language == "ru-RU" || offline) intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        try {
            r.setRecognitionListener(listener)
            r.startListening(intent)
        } catch (_: RuntimeException) { deliver(null) }
    }

    fun cancel() {
        val old = recognizer
        recognizer = null
        runCatching { old?.destroy() }
    }
}
