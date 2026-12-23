package com.jarvis.assistant

import android.content.Context
import com.jarvis.assistant.ai.AiMode
import com.jarvis.assistant.ai.Endpoints
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The kind of wire API a provider speaks. */
enum class ApiKind { ANTHROPIC, OPENAI_COMPATIBLE }

/** A built-in provider preset. Every field except [kind] can be overridden by the user. */
data class ProviderPreset(
    val id: String,
    val label: String,
    val kind: ApiKind,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val needsKey: Boolean,
)

val PROVIDERS = listOf(
    ProviderPreset("groq", "Groq", ApiKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", "", true),
    ProviderPreset("anthropic", "Claude (Anthropic)", ApiKind.ANTHROPIC, "https://api.anthropic.com", "claude-opus-5-5", true),
    ProviderPreset("openai", "OpenAI", ApiKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", "gpt-5", true),
    ProviderPreset("lmstudio", "LM Studio (local)", ApiKind.OPENAI_COMPATIBLE, "https://192.168.1.100:1234/v1", "local-model", false),
    ProviderPreset("ollama", "Ollama (local)", ApiKind.OPENAI_COMPATIBLE, "https://192.168.1.100:11434/v1", "qwen2.5:14b", false),
    ProviderPreset("openrouter", "OpenRouter", ApiKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", "openrouter/free", true),
    // "auto": Jarvis picks the newest supported Gemini model for the key (see GeminiModels); a model ID can still be typed.
    ProviderPreset("gemini", "Google Gemini", ApiKind.OPENAI_COMPATIBLE, "https://generativelanguage.googleapis.com/v1beta/openai", "auto", true),
    ProviderPreset("custom", "Custom (OpenAI-compatible)", ApiKind.OPENAI_COMPATIBLE, "https://localhost:8080/v1", "", false),
)

/** A model the user has saved. Several can exist; one is primary, the rest are fallbacks in order. */
data class ModelProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val providerId: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val effort: String = "medium",
    internal val runtimeClient: OkHttpClient? = null,
) {
    override fun toString() = "ModelProfile(provider=$providerId)"
    val preset get() = PROVIDERS.firstOrNull { it.id == providerId } ?: PROVIDERS.last()
    fun toConfig(): ProviderConfig {
        val fixed = preset.needsKey
        val url = if (fixed) preset.defaultBaseUrl else baseUrl
        val key = when {
            fixed && !Endpoints.sameOrigin(baseUrl, url) -> ""
            !fixed && providerId != "custom" -> ""
            else -> apiKey
        }
        return ProviderConfig(preset, url, key, model, if (preset.kind == ApiKind.ANTHROPIC) effort else "", runtimeClient)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("provider", providerId).put("base", baseUrl)
        .put("key", apiKey).put("keyProvider", providerId).put("keyOrigin", Endpoints.credentialOrigin(baseUrl))
        .put("model", model).put("effort", effort)

    companion object {
        fun fromJson(o: JSONObject) = ModelProfile(
            o.getString("id"), o.optString("name"), o.optString("provider", "custom"), o.optString("base"),
            o.optString("key").takeIf {
                // Models saved before keys were tied to their provider and address have neither field; their key was
                // saved with this provider and address, so it is kept (it was silently dropped, which made a working
                // Gemini model report "no API key" after updating).
                !o.has("keyProvider") || (o.optString("keyProvider") == o.optString("provider") &&
                    o.optString("keyOrigin") == Endpoints.credentialOrigin(o.optString("base")))
            }.orEmpty(), o.optString("model"), o.optString("effort", "medium"),
        )
    }
}

/** Resolved settings for the provider the agent should talk to. */
data class ProviderConfig(
    val preset: ProviderPreset,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    /** Claude only: "low" | "medium" | "high" | "xhigh" | "max" | "" (omit). */
    val effort: String,
    internal val runtimeClient: OkHttpClient? = null,
) {
    override fun toString() = "ProviderConfig(provider=${preset.id})"
}

class Settings(context: Context) {
    private val app = context.applicationContext as JarvisApp
    private val prefs = app.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    // Type mismatches after an upgrade must not grant consent or activate the microphone.
    private inline fun <T> read(default: T, get: () -> T): T =
        try { get() } catch (_: ClassCastException) { default }

    var maxSteps: Int
        get() = read(40) { prefs.getInt("max_steps", 40).coerceIn(1, 200) }
        set(v) = prefs.edit().putInt("max_steps", v).apply()

    /** Whether the model may request screenshots (needs a vision-capable model and Android 14+). */
    var allowScreenshots: Boolean
        get() = read(false) { prefs.getBoolean("screenshots", false) }
        set(v) = prefs.edit().putBoolean("screenshots", v).apply()

    var customWakePhrase: String
        get() = read("") { prefs.getString("custom_wake_phrase", "").orEmpty() }
        set(v) = prefs.edit().putString("custom_wake_phrase", v).apply()

    val wakePromptPhrase get() = if (speechLanguage == "ru") "Джарвис" else customWakePhrase.ifEmpty { com.jarvis.assistant.voice.WakePhrase.DEFAULT }

    var wakeWordEnabled: Boolean
        get() = read(true) { prefs.getBoolean("wake_enabled", true) }
        set(v) = prefs.edit().putBoolean("wake_enabled", v).apply()

    /** Whether the user has Jarvis switched on. Only the user changes this, so "Turn off" sticks. */
    var switchedOn: Boolean
        get() = read(false) { prefs.getBoolean("switched_on", false) }
        set(v) = prefs.edit().putBoolean("switched_on", v).apply()

    var startOnBoot: Boolean
        get() = read(false) { prefs.getBoolean("boot", false) }
        set(v) = prefs.edit().putBoolean("boot", v).apply()

    /** Free-form facts the agent should know, e.g. "My wife is saved as 'Amaka' in WhatsApp". */
    var personalNotes: String
        get() = read("") { prefs.getString("notes", "")!! }
        set(v) = prefs.edit().putString("notes", v).apply()

    /** The user's own app tips, one per line as "App name: tip". See [com.jarvis.assistant.agent.AppTips]. */
    var appTips: String
        get() = read("") { prefs.getString("app_tips", "")!! }
        set(v) = prefs.edit().putString("app_tips", v).apply()

    /** Show the task island at the top of the screen while Jarvis works. */
    var showIsland: Boolean
        get() = read(true) { prefs.getBoolean("island", true) }
        set(v) = prefs.edit().putBoolean("island", v).apply()

    /** Show the floating bubble over other apps (tap to talk). */
    var showBubble: Boolean
        get() = read(true) { prefs.getBoolean("bubble", true) }
        set(v) = prefs.edit().putBoolean("bubble", v).apply()

    /** Where the bubble was left: which side, and how far down the screen (0 top, 1 bottom). */
    var bubbleOnLeft: Boolean
        get() = read(false) { prefs.getBoolean("bubble_left", false) }
        set(v) = prefs.edit().putBoolean("bubble_left", v).apply()

    var bubbleY: Float
        get() = read(0.4f) { prefs.getFloat("bubble_y", 0.4f).takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.4f }
        set(v) = prefs.edit().putFloat("bubble_y", v).apply()

    var onboarded: Boolean
        get() = read(false) { prefs.getBoolean("onboarded", false) }
        set(v) = prefs.edit().putBoolean("onboarded", v).apply()

    // ---- Models ----

    /** Try the next saved model if the primary one fails mid-task. */
    var fallbackEnabled: Boolean
        get() = read(false) { prefs.getBoolean("fallback", false) }
        set(v) = prefs.edit().putBoolean("fallback", v).apply()

    private fun ModelProfile.scope() = JSONArray(listOf("model", id, providerId, Endpoints.credentialOrigin(baseUrl))).toString()

    private fun ModelProfile.stored() = copy(apiKey = "").toJson()
        .put("sealedKey", Credentials.seal(app, scope(), apiKey))

    private fun storedProfiles(): List<JSONObject>? = try {
        val arr = JSONArray(prefs.getString("profiles", "[]"))
        val ids = mutableSetOf<String>()
        List(arr.length()) {
            val row = arr.getJSONObject(it)
            val id = row.get("id") as? String
            require(!id.isNullOrBlank() && ids.add(id))
            row
        }
    } catch (_: org.json.JSONException) { null }
      catch (_: IllegalArgumentException) { null }
      catch (_: ClassCastException) { null }

    fun profiles(): List<ModelProfile> {
        if (!migrateCredentials()) return emptyList()
        return storedProfiles().orEmpty().map { row ->
            val profile = ModelProfile.fromJson(row)
            val key = try {
                Credentials.open(app, profile.scope(), row.optString("sealedKey"))
            } catch (_: Exception) { "" }
            profile.copy(apiKey = key)
        }
    }

    var primaryId: String?
        get() = primary()?.id
        set(v) = prefs.edit().putString("primary", v).apply()

    fun primary(): ModelProfile? = profiles().let { all ->
        val id = read(null) { prefs.getString("primary", null) }
        all.firstOrNull { it.id == id } ?: all.firstOrNull()
    }

    fun modelsInOrder(): List<ModelProfile> {
        val all = profiles()
        val id = read(null) { prefs.getString("primary", null) }
        return all.sortedByDescending { it.id == id }
    }

    /** Only a user's chosen primary may incur cloud charges. */
    fun requestModels(): List<ModelProfile> {
        val all = modelsInOrder()
        if (!fallbackEnabled) return all.take(1)
        return all.filterIndexed { index, p ->
            index == 0 || ((p.providerId == "lmstudio" || p.providerId == "ollama") &&
                Endpoints.secure(p.baseUrl) && Endpoints.isLocal(p.baseUrl))
        }
    }

    fun saveProfile(profile: ModelProfile): Boolean = synchronized(prefs) {
        if (!migrateCredentials()) return false
        val row = try { profile.stored() } catch (_: Exception) { return false }
        val all = storedProfiles()?.toMutableList() ?: return false
        val i = all.indexOfFirst { it.getString("id") == profile.id }
        if (i >= 0) all[i] = row else all += row
        prefs.edit().putString("profiles", JSONArray(all).toString()).apply {
            if (all.size == 1) putString("primary", profile.id)
        }.apply()
        true
    }

    fun deleteProfile(id: String) = synchronized(prefs) {
        if (!migrateCredentials()) return
        val all = storedProfiles()?.filter { it.getString("id") != id } ?: return
        prefs.edit().putString("profiles", JSONArray(all).toString()).apply {
            if (read(null) { prefs.getString("primary", null) } == id) remove("primary")
        }.apply()
    }

    private fun legacyProfiles(): List<ModelProfile> {
        val migrated = PROVIDERS.mapNotNull { p ->
            val key = prefs.getString("p.${p.id}.key", "")!!
            val model = prefs.getString("p.${p.id}.model", null)
            if (key.isBlank() && (p.needsKey || model == null)) return@mapNotNull null
            ModelProfile(
                name = p.label.substringBefore(" ("), providerId = p.id,
                baseUrl = prefs.getString("p.${p.id}.base", null) ?: p.defaultBaseUrl, apiKey = key,
                model = model ?: p.defaultModel, effort = prefs.getString("p.${p.id}.effort", "medium")!!.ifEmpty { "medium" },
            )
        }
        return migrated
    }

    private fun voiceScope(id: String, url: String) = "voice:$id:${Endpoints.credentialOrigin(url)}"

    // One edit removes old keys only after every replacement has been sealed.
    internal fun migrateCredentials(): Boolean = synchronized(prefs) {
        try {
            if (prefs.contains("runtime_key")) prefs.edit().remove("runtime_key").apply()
            if (prefs.getBoolean("sealed_v1", false)) return true
            val edit = prefs.edit()
            val profiles = if (prefs.contains("profiles")) (storedProfiles() ?: return false).map { row ->
                if (row.has("sealedKey")) return false // Never re-seal an empty key after marker loss.
                ModelProfile.fromJson(row)
            }
                else legacyProfiles().also { all ->
                    val provider = prefs.getString("provider", null)
                    edit.putString("primary", all.firstOrNull { it.providerId == provider }?.id ?: all.firstOrNull()?.id)
                }
            edit.putString("profiles", JSONArray(profiles.map { it.stored() }).toString())
            PROVIDERS.forEach { edit.remove("p.${it.id}.key") }
            for (voice in CLOUD_VOICES) {
                val prefix = "tts_${voice.id}_"
                val key = prefs.getString(prefix + "key", null) ?: continue
                val url = voiceUrl(voice)
                edit.putString(prefix + "sealed", Credentials.seal(app, voiceScope(voice.id, url), key))
                edit.remove(prefix + "key")
            }
            edit.putBoolean("sealed_v1", true).apply()
            true
        } catch (_: Exception) { false }
    }

    // ---- Voice ----

    /**
     * "kokoro" (natural on-device neural voice), "system" (Android text-to-speech), or the id of a
     * cloud voice in [CLOUD_VOICES] ("openai", "gemini", "elevenlabs", "fish", "custom").
     */
    var voiceEngine: String
        get() = read("dmitri") { prefs.getString("voice_engine", "dmitri")!!.takeIf { id -> id in listOf("system", "kokoro", "dmitri") || CLOUD_VOICES.any { it.id == id } } ?: "dmitri" }
        set(v) = prefs.edit().putString("voice_engine", v).apply()

    var kokoroSpeaker: Int
        get() = read(KOKORO_VOICES.first().sid) { prefs.getInt("kokoro_sid", KOKORO_VOICES.first().sid).takeIf { id -> KOKORO_VOICES.any { it.sid == id } } ?: KOKORO_VOICES.first().sid }
        set(v) = prefs.edit().putInt("kokoro_sid", v).apply()

    var voicePitch: Float
        get() = read(0.95f) { prefs.getFloat("voice_pitch", 0.95f).takeIf { it.isFinite() }?.coerceIn(0.8f, 1.2f) ?: 0.95f }
        set(v) = prefs.edit().putFloat("voice_pitch", v.coerceIn(0.8f, 1.2f)).apply()

    var voiceSpeed: Float
        get() = read(1.0f) { prefs.getFloat("voice_speed", 1.0f).takeIf { it.isFinite() }?.coerceIn(0.7f, 1.5f) ?: 1.0f }
        set(v) = prefs.edit().putFloat("voice_speed", v).apply()

    // ---- Cloud voices ----

    private fun voiceUrl(preset: CloudVoicePreset) =
        if (preset.editableUrl) read("") { prefs.getString("tts_${preset.id}_url", "").orEmpty() }.ifEmpty { preset.defaultBaseUrl } else preset.defaultBaseUrl

    fun cloudVoice(id: String): CloudVoiceConfig {
        val preset = CLOUD_VOICES.first { it.id == id }
        val url = voiceUrl(preset)
        val box = if (migrateCredentials()) read("invalid") { prefs.getString("tts_${id}_sealed", "").orEmpty() } else ""
        return CloudVoiceConfig(
            id = id,
            apiKey = if (box.isNotEmpty()) try {
                Credentials.open(app, voiceScope(id, url), box)
            } catch (_: Exception) { "" } else {
                when (id) {
                    "openai" -> keyFromModels("openai")
                    "gemini" -> keyFromModels("gemini")
                    else -> ""
                }
            },
            model = read("") { prefs.getString("tts_${id}_model", "").orEmpty() }.ifEmpty { preset.defaultModel },
            voice = read(null) { prefs.getString("tts_${id}_voice", null) } ?: preset.defaultVoice,
            baseUrl = url,
        )
    }

    fun saveCloudVoice(c: CloudVoiceConfig): Boolean {
        if (!migrateCredentials()) return false
        val box = try { Credentials.seal(app, voiceScope(c.id, c.baseUrl), c.apiKey.trim()) }
            catch (_: Exception) { return false }
        prefs.edit()
            .putString("tts_${c.id}_sealed", box)
            .putString("tts_${c.id}_model", c.model.trim())
            .putString("tts_${c.id}_voice", c.voice.trim())
            .putString("tts_${c.id}_url", c.baseUrl.trim().trimEnd('/'))
            .apply()
        return true
    }

    /** Re-use the key of an OpenAI or Gemini model the user already added, so they don't have to paste it twice. */
    private fun keyFromModels(provider: String): String =
        modelsInOrder().filter { it.providerId == provider }.firstNotNullOfOrNull { it.toConfig().apiKey.ifBlank { null } }.orEmpty()

    // ---- Conversation ----

    /** Let the user talk over Jarvis to interrupt it (the microphone stays on while it speaks). */
    var interruptByTalking: Boolean
        get() = read(true) { prefs.getBoolean("barge_in", true) }
        set(v) = prefs.edit().putBoolean("barge_in", v).apply()

    /** After answering, keep listening for a few seconds so a follow-up needs no wake word. */
    var followUp: Boolean
        get() = read(true) { prefs.getBoolean("follow_up", true) }
        set(v) = prefs.edit().putBoolean("follow_up", v).apply()

    // ---- Assistant behaviour ----

    /** AUTO, ONLINE or OFFLINE. Controls which model answers; simple phone actions never use a model. */
    var aiMode: AiMode
        get() = read(AiMode.OFFLINE) {
            val mode = prefs.getString("ai_mode", null) ?: return AiMode.AUTO
            AiMode.entries.firstOrNull { it.name.equals(mode, true) } ?: AiMode.OFFLINE
        }
        set(v) = prefs.edit().putString("ai_mode", v.name).apply()

    /** Russian and English have separate local models. Hindi uses Android recognition. */
    var speechLanguage: String
        get() = read("ru") { prefs.getString("speech_lang", "ru") ?: "ru" }
        set(v) = prefs.edit().putString("speech_lang", if (v == "hi" || v == "en") v else "ru").apply()


    /** Let cloud models see memories you asked Jarvis to keep. Off by default: memories stay on the phone. */
    var shareMemoryWithCloud: Boolean
        get() = read(false) { prefs.getBoolean("share_memory_cloud", false) }
        set(v) = prefs.edit().putBoolean("share_memory_cloud", v).apply()

    // ---- Local model server (llama-server in Termux) ----

    /** Start the local server through Termux when it is needed and not running. */
    var localServerAutoStart: Boolean
        get() = !isLite && read(false) { prefs.getBoolean("local_autostart", true) }
        set(v) = prefs.edit().putBoolean("local_autostart", v).apply()

    /** Script installed by termux/install-termux.sh. Must be an absolute path inside Termux. */
    var termuxScriptPath: String
        get() = read(DEFAULT_TERMUX_SCRIPT) { prefs.getString("termux_script", DEFAULT_TERMUX_SCRIPT) ?: DEFAULT_TERMUX_SCRIPT }
        set(v) = prefs.edit().putString("termux_script", v.ifBlank { DEFAULT_TERMUX_SCRIPT }).apply()

    /** Local date (yyyy-MM-dd) of the last daily greeting. Kept across restarts so Jarvis greets once per day. */
    var lastGreetingDate: String?
        get() = read(null) { prefs.getString("last_greeting_date", null) }
        set(v) = prefs.edit().putString("last_greeting_date", v).apply()

    var textOnly: Boolean
        get() = read(true) { prefs.getBoolean("text_only", false) }
        set(value) { prefs.edit().putBoolean("text_only", value).apply() }

    var ttsEnabled: Boolean
        get() = read(true) { prefs.getBoolean("tts_enabled", true) }
        set(value) { prefs.edit().putBoolean("tts_enabled", value).apply() }

    var streamReplies: Boolean
        get() = read(true) { prefs.getBoolean("stream_replies", true) }
        set(v) = prefs.edit().putBoolean("stream_replies", v).apply()

    var automaticMemory: Boolean
        get() = read(false) { prefs.getBoolean("automatic_memory", false) }
        set(v) = prefs.edit().putBoolean("automatic_memory", v).apply()

    /** Save the latest 100 eligible tasks and their replay steps on this device. */
    var rememberTasks: Boolean
        get() = read(false) { prefs.getBoolean("remember_tasks", false) }
        set(v) = prefs.edit().putBoolean("remember_tasks", v).apply()

    // ---- On-device model runtime (llama-server shipped inside the app) ----

    /** Use the model server that ships inside the app. Turn off to rely on Termux or cloud models only. */
    var embeddedRuntimeEnabled: Boolean
        get() = read(true) { prefs.getBoolean("embedded_runtime", true) }
        set(v) = prefs.edit().putBoolean("embedded_runtime", v).apply()

    /** Minutes without a request before the model is unloaded to free about 1 GB of memory. 0 = keep it loaded. */
    var runtimeKeepWarmMinutes: Int
        get() = read(20) { prefs.getInt("runtime_keep_warm_min", 20) }
        set(v) = prefs.edit().putInt("runtime_keep_warm_min", v.coerceAtLeast(0)).apply()

    /** Allow the 1 GB model download on mobile data. Off by default: it waits for Wi-Fi. */
    var downloadModelOnMobile: Boolean
        get() = read(false) { prefs.getBoolean("model_download_mobile", false) }
        set(v) = prefs.edit().putBoolean("model_download_mobile", v).apply()

    companion object {
        const val DEFAULT_TERMUX_SCRIPT = "/data/data/com.termux/files/home/.jarvis/start-llama.sh"
    }
}

data class CloudVoiceConfig(val id: String, val apiKey: String, val model: String, val voice: String, val baseUrl: String) {
    override fun toString() = "CloudVoiceConfig(provider=$id)"
}

data class CloudVoicePreset(
    val id: String,
    val name: String,
    val defaultModel: String,
    val defaultVoice: String,
    val defaultBaseUrl: String,
    /** Where to get a key. */
    @androidx.annotation.StringRes val keyHint: Int,
    /** What to put in the voice field. */
    @androidx.annotation.StringRes val voiceHint: Int,
    val needsKey: Boolean = true,
    val editableUrl: Boolean = false,
)

/** Voices that run in the cloud. Audio streams back as it's generated, so speech starts quickly. */
val CLOUD_VOICES = listOf(
    CloudVoicePreset(
        "openai", "OpenAI", "gpt-4o-mini-tts", "onyx", "https://api.openai.com/v1",
        keyHint = R.string.openai_key_hint,
        voiceHint = R.string.openai_voice_hint,
    ),
    CloudVoicePreset(
        // Gemini's own voices. "auto" picks the newest speech model for the key; the key of a Gemini model is reused.
        "gemini", "Google Gemini", "auto", "Charon", "https://generativelanguage.googleapis.com/v1beta",
        keyHint = R.string.gemini_voice_key_hint,
        voiceHint = R.string.gemini_voice_voice_hint,
    ),
    CloudVoicePreset(
        "elevenlabs", "ElevenLabs", "eleven_flash_v2_5", "JBFqnCBsd6RMkjVDRZzb", "https://api.elevenlabs.io/v1",
        keyHint = R.string.elevenlabs_key_hint,
        voiceHint = R.string.elevenlabs_voice_hint,
    ),
    CloudVoicePreset(
        "fish", "Fish Audio", "s2.1-pro", "", "https://api.fish.audio/v1",
        keyHint = R.string.fish_key_hint,
        voiceHint = R.string.fish_voice_hint,
    ),
    CloudVoicePreset(
        "custom", "Custom", "tts-1", "alloy", "https://192.168.1.10:8880/v1",
        keyHint = R.string.custom_voice_key_hint,
        voiceHint = R.string.custom_voice_voice_hint,
        needsKey = false, editableUrl = true,
    ),
)

data class KokoroVoice(val sid: Int, val name: String, val accent: String)

/** Speakers in the kokoro-en-v0_19 model; sid is the model's speaker id. British male first: it suits Jarvis. */
val KOKORO_VOICES = listOf(
    KokoroVoice(9, "George", "British male"),
    KokoroVoice(10, "Lewis", "British male"),
    KokoroVoice(7, "Emma", "British female"),
    KokoroVoice(8, "Isabella", "British female"),
    KokoroVoice(5, "Adam", "American male"),
    KokoroVoice(6, "Michael", "American male"),
    KokoroVoice(1, "Bella", "American female"),
    KokoroVoice(2, "Nicole", "American female"),
    KokoroVoice(3, "Sarah", "American female"),
    KokoroVoice(4, "Sky", "American female"),
    KokoroVoice(0, "Default", "American female"),
)

internal val isLite = BuildConfig.FLAVOR == "lite"
