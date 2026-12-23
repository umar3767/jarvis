package com.jarvis.assistant.ai

import com.jarvis.assistant.agent.Llm
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object GroqCatalog {
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS).build()
    }

    fun request(key: String): okhttp3.Call {
        require(Llm.validKey(key))
        return client.newCall(Request.Builder().url("https://api.groq.com/openai/v1/models")
            .header("Authorization", "Bearer $key").build())
    }

    fun fetch(call: okhttp3.Call) = call.execute().use { response ->
        if (!response.isSuccessful) throw IOException("HTTP ${response.code} from Groq")
        response.peekBody(512 * 1024 + 1).use {
            if (it.contentLength() > 512 * 1024) throw IOException("Oversized catalog")
            parse(it.string())
        }
    }

    // The listing lacks a uniform capabilities field. Unknown families remain available by manual ID.
    private val idPattern = Regex("[a-zA-Z0-9._/-]{1,160}")
    private val chat = Regex("llama|gpt-oss|qwen|gemma|mixtral|mistral|kimi|deepseek|allam|jais")
    private val excluded = Regex("guard|safety|whisper|tts|speech|audio|embed|moderation|rerank|orpheus|prompt-guard")
    fun parse(json: String): List<String> {
        val root = JSONObject(json)
        if (!root.isNull("error")) throw IOException("Groq catalog error")
        val data = root.getJSONArray("data")
        return (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            if (item.has("active") && item.opt("active") != true) return@mapNotNull null
            val id = item.opt("id") as? String ?: return@mapNotNull null
            val name = id.lowercase()
            id.takeIf { idPattern.matches(id) &&
                chat.containsMatchIn(name) && !excluded.containsMatchIn(name) }
        }.distinct().sorted()
    }
}
