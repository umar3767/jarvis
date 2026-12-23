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
        parse(response.peekBody(512 * 1024).string())
    }

    // The listing lacks a uniform capabilities field. Unknown families remain available by manual ID.
    private val idPattern = Regex("[a-zA-Z0-9._/-]{1,160}")
    private val chat = Regex("llama|gpt-oss|qwen|gemma|mixtral|mistral|kimi|deepseek|allam|jais")
    private val excluded = Regex("guard|safety|whisper|tts|speech|audio|embed|moderation|rerank|orpheus|prompt-guard")
    fun parse(json: String): List<String> {
        val data = JSONObject(json).getJSONArray("data")
        return (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            val id = item.optString("id")
            val name = id.lowercase()
            id.takeIf { item.optBoolean("active", true) && idPattern.matches(id) &&
                chat.containsMatchIn(name) && !excluded.containsMatchIn(name) }
        }.distinct().sorted()
    }
}
