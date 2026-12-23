package com.jarvis.assistant

import com.jarvis.assistant.agent.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatAuditTest {
    private val requests = mutableListOf<JSONObject>()
    private val preset = PROVIDERS.single { it.id == "groq" }
    private val frame = """data: {"choices":[{"delta":{"content":"Да. "}}]}""" + "\n\n"

    private fun session(body: String, tools: List<ToolSpec> = emptyList()): ChatSession {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            requests += JSONObject(buffer.readUtf8())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        return OpenAiCompatibleSession(ProviderConfig(preset, preset.defaultBaseUrl, "fixture", "fixture", "", client), "test", tools)
    }

    @Test fun repeatedRealChatRequestsHaveNoPhoneToolsAndNoDuplicatedText() {
        val chat = session(frame.repeat(40) + "data: [DONE]\n")
        val turns = listOf("Привет", "2+2", "Почему небо голубое?", "Эйнштейн", "А почему?", "Спасибо")
        repeat(2) {
            for (query in turns) {
                val deltas = mutableListOf<String>()
                val answer = chat.send(query, emptyList()) { deltas += it }
                assertEquals("Да. ".repeat(40), answer.text)
                assertEquals(answer.text, deltas.joinToString(""))
                assertTrue(answer.toolCalls.isEmpty())
                assertFalse(requests.last().has("tools"))
            }
        }
        assertEquals(12, requests.size)
        assertTrue(requests.last().getJSONArray("messages").length() > 2)
        chat.cancel()
        assertThrows(IOException::class.java) { chat.send("ещё", emptyList()) {} }
        assertEquals(12, requests.size)
    }

    @Test fun rejectsEmptyInterruptedAndToolStreams() {
        for (body in listOf("", "data: [DONE]\n", frame, frame + "data: {\n", frame +
            """data: {"choices":[{"delta":{"tool_calls":[{}]}}]}""" + "\n")) {
            assertTrue(runCatching { session(body).send("Привет", emptyList()) {} }.isFailure)
        }
    }

    @Test fun corruptOrUnlistedActionsNeverReachExecutor() {
        val tools = listOf(ToolSpec("tap", "test", JSONObject()))
        for ((name, args) in listOf("tap" to "{", "unknown" to "{}")) {
            val reply = """{"choices":[{"message":{"tool_calls":[{"id":"1","function":{"name":"$name","arguments":"$args"}}]}}]}"""
            assertTrue(runCatching { session(reply, tools).send("нажми", emptyList()) }.isFailure)
        }
    }

    @Test fun malformedSuccessCannotExecuteToolsOrSpeakMetadata() {
        val tools = listOf(ToolSpec("tap", "test", JSONObject()))
        val call = """{"type":"other","function":{"name":"tap","arguments":"{}"}}"""
        for (message in listOf("""{"content":{"text":"private"}}""", """{"tool_calls":{}}""", """{"tool_calls":[$call]}""")) {
            val json = """{"choices":[{"message":$message}]}"""
            assertThrows(IOException::class.java) { session(json, tools).send("нажми", emptyList()) }
        }
        val error = """{"error":{},"choices":[{"message":{"content":"OK"}}]}"""
        assertThrows(IOException::class.java) { session(error, tools).send("нажми", emptyList()) }
    }

    @Test fun timedOutChatDoesNotReplayOrLeakAnException() {
        var attempts = 0
        val client = OkHttpClient.Builder().addInterceptor {
            attempts++
            throw java.net.SocketTimeoutException("private-fixture")
        }.build()
        val config = ProviderConfig(preset, preset.defaultBaseUrl, "fixture", "fixture", "", client)
        val chat = OpenAiCompatibleSession(config, "test", emptyList())
        val error = assertThrows(java.net.SocketTimeoutException::class.java) {
            chat.send("Привет", emptyList()) { fail("No text expected") }
        }
        assertEquals(1, attempts)
        assertEquals("Время ожидания ответа истекло.", Llm.failure(error))
    }
}
