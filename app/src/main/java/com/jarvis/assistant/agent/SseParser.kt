package com.jarvis.assistant.agent

import org.json.JSONObject
import java.io.IOException

/** OpenAI chat only. Ignore transport heartbeats, never interpret nested metadata as speech. */
object SseParser {
    sealed interface Event {
        data class Text(val text: String, val final: Boolean = false) : Event
        data object Done : Event
        data object Other : Event
    }

    fun parseLine(line: String): Event {
        if (!line.startsWith("data:")) return Event.Other
        val payload = line.removePrefix("data:").trim()
        if (payload == "[DONE]") return Event.Done
        if (payload.isEmpty()) return Event.Other
        val root = JSONObject(payload)
        if (root.has("error")) throw IOException("Stream error")
        val choices = root.getJSONArray("choices")
        if (choices.length() == 0) return Event.Other
        val choice = choices.getJSONObject(0)
        val delta = choice.optJSONObject("delta")
        if (delta?.isNull("tool_calls") == false || delta?.isNull("function_call") == false)
            throw IOException("Unexpected tool")
        val stop = !choice.isNull("finish_reason")
        if (stop && choice.getString("finish_reason") != "stop") throw IOException("Incomplete answer")
        if (delta == null || delta.isNull("content")) return if (stop) Event.Done else Event.Other
        val content = delta.get("content") as? String ?: throw IOException("Invalid content")
        return Event.Text(content, stop)
    }
}
