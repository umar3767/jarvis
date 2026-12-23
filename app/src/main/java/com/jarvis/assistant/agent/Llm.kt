package com.jarvis.assistant.agent

import com.jarvis.assistant.ApiKind
import com.jarvis.assistant.ai.Endpoints
import com.jarvis.assistant.ProviderConfig
import org.json.JSONObject

/** A tool the model can call, described with a JSON schema. Provider-neutral. */
data class ToolSpec(val name: String, val description: String, val parameters: JSONObject)

data class ToolCall(val id: String, val name: String, val arguments: JSONObject)

/** What the agent sends back after running a tool. */
data class ToolOutput(
    val callId: String,
    val text: String,
    val isError: Boolean = false,
    /** Optional JPEG screenshot to show the model. */
    val imageJpeg: ByteArray? = null,
)

data class AssistantTurn(
    val text: String,
    val toolCalls: List<ToolCall>,
    /** Set when the provider stopped for a reason the agent should surface (e.g. a refusal). */
    val stopNote: String? = null,
)

/**
 * One agent conversation. Each implementation keeps its history in the provider's native
 * format, which matters for providers (like Claude) whose responses must be replayed verbatim.
 */
/** The provider refused because of its request limits; the message says so in words the user can act on. */
class RateLimited(message: String) : java.io.IOException(message)

interface ChatSession {
    /** Progress worth showing while a request waits (a rate limit, a switch to another model). */
    fun onStatus(listener: (String) -> Unit) {}

    /** Cancel an in-flight request when supported by the provider. */
    fun cancel() {}

    /** Seed earlier plain-text conversation exchanges before the first request. */
    fun seedHistory(exchanges: List<Pair<String, String>>) {}

    /** Send the initial user message, or tool outputs for the previous turn's tool calls. */
    fun send(userText: String?, toolOutputs: List<ToolOutput>): AssistantTurn

    /**
     * Like [send], but also reports the reply text piece by piece as it arrives, for providers that can stream it. Others
     * report the whole reply once at the end, so callers need no special case.
     */
    fun send(userText: String?, toolOutputs: List<ToolOutput>, onText: (String) -> Unit): AssistantTurn =
        send(userText, toolOutputs).also { if (it.text.isNotBlank()) onText(it.text) }
}

object Llm {
    fun validKey(value: String): Boolean = value.length in 1..4096 && value.all { it in '!'..'~' }

    // Never surface SDK exceptions, HTTP bodies or a provider's arbitrary validation reply.
    fun failure(error: Throwable): String = when {
        error is RateLimited || error.message?.startsWith("HTTP 429 ") == true -> "Лимит запросов исчерпан. Повторите позже."
        error.message?.startsWith("HTTP 401 ") == true -> "Проверьте API-ключ."
        error.message?.startsWith("HTTP 403 ") == true -> "Провайдер отказал в доступе. Проверьте разрешения ключа."
        error.message?.startsWith("HTTP 404 ") == true -> "Модель или адрес не найдены. Проверьте ID модели и адрес сервера."
        error.message?.startsWith("HTTP 5") == true -> "Сервис провайдера временно недоступен."
        error is java.net.SocketTimeoutException -> "Время ожидания ответа истекло."
        else -> "Не удалось получить ответ. Проверьте соединение и настройки модели."
    }

    /** Sends a tiny request to check the address, key and model. Never exposes provider output. */
    fun test(config: ProviderConfig) {
        val turn = newSession(config, "Reply with the single word OK.", emptyList()).send("Say OK.", emptyList())
        check(turn.text.isNotBlank() && turn.toolCalls.isEmpty())
    }

    fun newSession(config: ProviderConfig, system: String, tools: List<ToolSpec>): ChatSession {
        require(config.runtimeClient != null || Endpoints.secure(config.baseUrl)) { "Update this model to use HTTPS before connecting." }
        require(if (config.preset.needsKey) validKey(config.apiKey) else config.apiKey.isEmpty() || validKey(config.apiKey))
        return when (config.preset.kind) {
            ApiKind.ANTHROPIC -> AnthropicSession(config, system, tools)
            ApiKind.OPENAI_COMPATIBLE -> OpenAiCompatibleSession(config, system, tools)
        }
    }
}
