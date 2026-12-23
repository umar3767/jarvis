package com.jarvis.assistant

import com.jarvis.assistant.agent.Llm
import com.jarvis.assistant.router.*
import com.jarvis.assistant.tasks.TaskControl
import com.jarvis.assistant.voice.ReplyStreamer
import com.jarvis.assistant.voice.VoiceInput
import org.junit.Assert.*
import org.junit.Test

class AuditTest {
    @Test fun mixedTurns() {
        val turns = linkedMapOf(
            "Привет" to "chat", "2+2" to "chat", "Почему небо голубое?" to "chat",
            "Эйнштейн" to "chat", "Включи фонарик" to "Flashlight",
            "Выключи фонарик" to "Flashlight", "Открой камеру" to "OpenCamera",
            "Громкость на 40 процентов" to "Volume", "Запомни, что я люблю чай" to "memory",
            "Стоп" to "cancel", "Сколько будет два плюс два" to "chat",
            "Покажи пример" to "chat", "Сделай вывод" to "chat", "Ответь на вопрос" to "chat",
            "А почему?" to "chat", "Доброе утро" to "chat", "Нажми отправить" to "TapText",
            "Отправь сообщение Анне" to "phone", "Что такое Telegram?" to "chat"
        )
        for (voice in listOf(false, true)) repeat(2) {
            val actual = turns.keys.map {
                val t = if (voice) VoiceInput.clean("Джарвис, $it") else it
                when {
                    TaskControl.parse(t) != null -> "cancel"
                    MemoryIntentParser.parse(t) != null -> "memory"
                    else -> FastCommandRouter.parse(t)?.javaClass?.simpleName
                        ?: if (TaskRouting.isConversation(t)) "chat" else "phone"
                }
            }
            assertEquals(turns.values.toList(), actual)
        }
    }

    @Test fun duplicateAudioCallbacksNeverAdvanceTwoSentences() {
        val spoken = mutableListOf<String>()
        val callbacks = mutableListOf<() -> Unit>()
        var completed = 0
        val stream = ReplyStreamer({ it() }) { t, done -> spoken += t; callbacks += done }
        val expected = (1..40).map { "Это достаточно длинное предложение номер $it." }
        expected.joinToString(" ").chunked(7).forEach(stream::onDelta)
        stream.finish()
        stream.whenDone { completed++ }
        expected.indices.forEach { i ->
            assertEquals(i + 1, spoken.size)
            assertEquals(0, completed)
            callbacks[i](); callbacks[i]()
        }
        stream.onDelta("Поздний текст не должен озвучиваться. ")
        assertEquals(expected, spoken)
        assertEquals(1, completed)
    }

    @Test fun errorsStayDistinctWithoutLeakingResponse() {
        val errors = listOf(401,403,404,429,502).map { Llm.failure(Exception("HTTP $it from Groq secret-fixture")) }
        assertTrue(errors.none { "fixture" in it })
        assertEquals(5, errors.distinct().size)
    }

    @Test fun routeChangesFailClosed() {
        val route = com.jarvis.assistant.service.SpeechAudio.Companion::safeRoute
        assertFalse(route(emptyList()))
        assertFalse(route(listOf(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)))
        assertTrue(route(listOf(android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES)))
        assertFalse(route(listOf(android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)))
        assertFalse(route(listOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)))
        assertTrue(route(listOf(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)))
    }

    @Test fun alternatingCommandsAreNotEchoes() {
        val board = com.jarvis.assistant.tasks.TaskBoard({ 123L })
        listOf("включи", "выключи", "включи").forEachIndexed { index, verb ->
            val command = "$verb фонарик"
            assertNull(board.duplicateOf(command, 2000))
            board.start(index, command, com.jarvis.assistant.tasks.TaskType.INSTANT)
            board.finish(index, true, "Готово")
            assertNotNull(board.duplicateOf(command, 2000))
        }
    }

    @Test fun quotedWakeWordDoesNotTurnQuestionIntoCommand() {
        val phrase = "Что значит Джарвис открой камеру?"
        assertEquals(phrase, VoiceInput.clean(phrase))
        assertTrue(TaskRouting.isConversation(VoiceInput.clean(phrase)))
        assertEquals("Открой камеру", VoiceInput.clean("Эй, Джарвис, открой камеру"))
    }

    @Test fun cancelWhileWaitingForPlaybackDiscardsQueueAndLateEvents() {
        val spoken = mutableListOf<String>()
        lateinit var complete: () -> Unit
        val stream = ReplyStreamer({ it() }) { text, next -> spoken += text; complete = next }
        stream.onDelta("Первое предложение. Второе предложение. ")
        stream.finish()
        stream.whenDone { fail("cancelled playback must not start follow-up") }
        stream.cancel()
        complete()
        stream.onDelta("Поздний ответ.")
        assertEquals(1, spoken.size)
    }

    @Test fun longUnbrokenSpeechCannotExceedTheLimitOrSplitAUnicodePair() {
        val c = com.jarvis.assistant.voice.SentenceChunker(maxLength = 80)
        val text = "я" + "🛰".repeat(4000) + "."
        val output = c.feed("$text ") + listOfNotNull(c.flush())
        assertEquals(text, output.joinToString(""))
        assertTrue(output.all { it.length <= 80 && !it.last().isHighSurrogate() && !it.first().isLowSurrogate() })
    }

    @Test fun concurrentCompletionAndStopHaveOneTerminalOutcome() {
        val board = com.jarvis.assistant.tasks.TaskBoard({ 0L })
        val type = com.jarvis.assistant.tasks.TaskType.CHAT
        val task = board.start(1, "почему", type)
        val barrier = java.util.concurrent.CyclicBarrier(2)
        val done = Thread { barrier.await(); board.finish(1, true, "ответ") }
        done.start()
        barrier.await()
        val stopped = requireNotNull(board.cancel(1)).wasRunning
        done.join(5000)
        assertFalse(done.isAlive)
        assertFalse(task.running)
        assertEquals(stopped, board.isStale(1, 1))
        assertEquals(if (stopped) null else "ответ", task.summary)
    }
}
