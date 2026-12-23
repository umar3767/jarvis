package com.jarvis.assistant.ui

import android.os.Bundle
import android.view.View
import androidx.core.widget.doAfterTextChanged
import com.jarvis.assistant.ai.AiMode
import com.jarvis.assistant.ai.GroqCatalog
import com.jarvis.assistant.ai.Endpoints
import com.jarvis.assistant.ai.GeminiModels
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.ApiKind
import com.jarvis.assistant.ModelProfile
import com.jarvis.assistant.PROVIDERS
import com.jarvis.assistant.ProviderPreset
import com.jarvis.assistant.R
import com.jarvis.assistant.Settings
import com.jarvis.assistant.agent.Llm
import com.jarvis.assistant.databinding.ActivityModelEditBinding

/** Add a new model, or edit/delete an existing one. */
class ModelEditActivity : AppCompatActivity() {

    private lateinit var ui: ActivityModelEditBinding
    private lateinit var settings: Settings
    private var existing: ModelProfile? = null
    private var preset: ProviderPreset = PROVIDERS.first()
    private val efforts = listOf("low", "medium", "high", "xhigh", "max")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityModelEditBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ui.root.padForSystemBars()
        settings = Settings(this)
        existing = intent.getStringExtra(EXTRA_ID)?.let { id -> settings.profiles().firstOrNull { it.id == id } }

        ui.pageTitle.text = getString(if (existing == null) R.string.add_model else R.string.edit_model)
        ui.delete.visibility = if (existing == null) View.GONE else View.VISIBLE
        ui.back.setOnClickListener { finish() }
        ui.delete.setOnClickListener { confirmDelete() }
        ui.catalog.setOnClickListener { catalog() }
        ui.apiKey.doAfterTextChanged { resetCatalog() }
        ui.testButton.setOnClickListener { test() }
        ui.saveButton.setOnClickListener { save() }

        PROVIDERS.forEach { ui.providerChips.addChoice(it.label.substringBefore(" ("), it.id) }
        efforts.forEach { ui.effortChips.addChoice(EFFORTS[it]?.let(::getString) ?: it.replaceFirstChar(Char::uppercase), it) }

        val start = existing
        if (start != null) {
            preset = start.preset
            ui.name.setText(start.name)
            ui.apiKey.setText(start.toConfig().apiKey)
            ui.model.setText(start.model)
            ui.baseUrl.setText(start.toConfig().baseUrl)
            ui.effortChips.select(start.effort)
            ui.primarySwitch.isChecked = settings.primaryId == start.id
        } else {
            applyPresetDefaults(preset, previous = null)
            ui.effortChips.select("medium")
            ui.primarySwitch.isChecked = settings.profiles().isEmpty()
        }
        ui.providerChips.select(preset.id)
        showFieldsFor(preset)

        var lastUrl = ui.baseUrl.text.toString()
        ui.baseUrl.doAfterTextChanged {
            val next = it.toString()
            if (!Endpoints.sameOrigin(lastUrl, next)) ui.apiKey.text?.clear()
            lastUrl = next
        }
        ui.providerChips.setOnCheckedStateChangeListener { _, _ ->
            val next = PROVIDERS.firstOrNull { it.id == ui.providerChips.selectedTag } ?: return@setOnCheckedStateChangeListener
            if (next == preset) return@setOnCheckedStateChangeListener
            ui.apiKey.text?.clear()
            applyPresetDefaults(next, previous = preset)
            preset = next
            showFieldsFor(next)
            ui.testResult.visibility = View.GONE
        }
    }

    /** Fill in the new provider's defaults, but keep anything the user typed themselves. */
    private fun applyPresetDefaults(next: ProviderPreset, previous: ProviderPreset?) {
        fun untouched(current: String, oldDefault: String?) = current.isBlank() || current == oldDefault
        if (untouched(ui.name.text.toString(), previous?.label?.substringBefore(" ("))) ui.name.setText(next.label.substringBefore(" ("))
        if (untouched(ui.model.text.toString(), previous?.defaultModel)) ui.model.setText(next.defaultModel)
        ui.baseUrl.setText(next.defaultBaseUrl)
    }

    private fun showFieldsFor(p: ProviderPreset) {
        ui.catalog.visibility = if (p.id == "groq") View.VISIBLE else View.GONE
        val local = p.id in setOf("lmstudio", "ollama", "custom")
        // Cloud providers have a fixed address, so only local/custom servers show it.
        ui.baseUrlLayout.visibility = if (local) View.VISIBLE else View.GONE
        ui.apiKeyLayout.visibility = if (p.needsKey || p.id == "custom") View.VISIBLE else View.GONE
        ui.apiKeyLayout.hint = getString(if (p.needsKey) R.string.api_key else R.string.api_key_optional)
        ui.effortSection.visibility = if (p.kind == ApiKind.ANTHROPIC) View.VISIBLE else View.GONE
        ui.providerHint.text = HINTS[p.id]?.let(::getString).orEmpty() +
            if (p.needsKey || p.id == "custom") "\nПроверка отправит пробный запрос. При работе провайдер получит запросы и нужный контекст, включая разрешённые данные экрана. Учитывайте лимиты своего тарифа." else ""
    }

    private fun current(): ModelProfile? {
        ui.apiKeyLayout.error = null
        ui.name.error = null
        val url = if (preset.needsKey) preset.defaultBaseUrl else ui.baseUrl.text.toString().trim().ifBlank { preset.defaultBaseUrl }
        if (!Endpoints.secure(url)) {
            ui.baseUrlLayout.error = "Используйте HTTPS с доверенным сертификатом."
            return null
        }
        ui.baseUrlLayout.error = null
        val key = if (preset.needsKey || preset.id == "custom") ui.apiKey.text.toString().trim() else ""
        // Gemini picks its own model when the field is left empty or says "auto".
        val model = ui.model.text.toString().trim().ifBlank { if (preset.id == "gemini") GeminiModels.AUTO else "" }
        if (preset.needsKey && key.isBlank()) { ui.apiKeyLayout.error = getString(R.string.paste_api_key); return null }
        if (key.isNotEmpty() && !Llm.validKey(key)) {
            ui.apiKeyLayout.error = "Ключ содержит недопустимые символы или слишком длинный."
            return null
        }
        if (model.isBlank()) { ui.model.error = getString(R.string.enter_model_id); return null }
        return ModelProfile(
            id = existing?.id ?: java.util.UUID.randomUUID().toString(),
            name = ui.name.text.toString().trim().ifBlank { preset.label.substringBefore(" (") },
            providerId = preset.id,
            baseUrl = url,
            apiKey = key,
            model = model,
            effort = ui.effortChips.selectedTag ?: "medium",
        )
    }

    // Editor-local cache. Never persisted or shared between credentials.
    private var pending: okhttp3.Call? = null
    private var cached: List<String>? = null
    private var expires = 0L

    private fun resetCatalog() {
        pending?.cancel()
        pending = null
        cached = null
        ui.catalog.isEnabled = true
        ui.catalog.setText(R.string.groq_catalog)
        ui.testResult.visibility = View.GONE
    }

    override fun onDestroy() {
        pending?.cancel()
        pending = null
        super.onDestroy()
    }

    private fun catalog() {
        fun error(message: String) {
            ui.testResult.visibility = View.VISIBLE
            ui.testResult.setTextColor(color(R.color.danger))
            ui.testResult.text = message
        }
        fun choose(ids: List<String>) {
            if (ids.isEmpty()) return error("Подходящих моделей не найдено. Введите ID вручную.")
            MaterialAlertDialogBuilder(this).setTitle("Groq · проверьте квоту своего тарифа")
                .setItems(ids.toTypedArray()) { _, i -> ui.model.setText(ids[i]) }.show()
        }
        if (settings.aiMode == AiMode.OFFLINE) return error(getString(R.string.mode_offline_hint))
        if (preset.id != "groq" || pending != null) return
        val key = ui.apiKey.text.toString().trim()
        if (!Llm.validKey(key)) return error("Введите корректный личный API-ключ Groq.")
        if (android.os.SystemClock.elapsedRealtime() < expires) cached?.let { return choose(it) }
        val call = GroqCatalog.request(key)
        pending = call
        ui.catalog.isEnabled = false
        ui.catalog.setText(R.string.testing)
        Thread {
            val result = runCatching { GroqCatalog.fetch(call) }
            runOnUiThread {
                if (isDestroyed || isFinishing || call !== pending) return@runOnUiThread
                resetCatalog()
                if (settings.aiMode == AiMode.OFFLINE) return@runOnUiThread
                result.onSuccess {
                    cached = it
                    expires = android.os.SystemClock.elapsedRealtime() + 300_000L
                    choose(it)
                }.onFailure { error(Llm.failure(it) + " Можно ввести ID вручную.") }
            }
        }.start()
    }

    private fun test() {
        if (settings.aiMode == AiMode.OFFLINE) {
            ui.testResult.visibility = View.VISIBLE
            ui.testResult.setTextColor(color(R.color.danger))
            ui.testResult.setText(R.string.mode_offline_hint)
            return
        }
        val profile = current() ?: return
        ui.testButton.isEnabled = false
        ui.testButton.setText(R.string.testing)
        ui.testResult.visibility = View.GONE
        Thread {
            val result = runCatching { Llm.test(profile.toConfig()) }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                ui.testButton.isEnabled = true
                ui.testButton.setText(R.string.test_connection)
                val url = if (preset.needsKey) preset.defaultBaseUrl else ui.baseUrl.text.toString().trim().ifBlank { preset.defaultBaseUrl }
                if (settings.aiMode == AiMode.OFFLINE || profile.baseUrl != url || profile.providerId != preset.id ||
                    profile.model != ui.model.text.toString().trim().ifBlank { if (preset.id == "gemini") GeminiModels.AUTO else "" } ||
                    profile.apiKey != ui.apiKey.text.toString().trim()) return@runOnUiThread
                ui.testResult.visibility = View.VISIBLE
                result.onSuccess {
                    ui.testResult.setTextColor(color(R.color.ok))
                    ui.testResult.text = getString(R.string.test_ok, profile.name)
                }.onFailure {
                    ui.testResult.setTextColor(color(R.color.danger))
                    ui.testResult.text = Llm.failure(it)
                }
            }
        }.start()
    }

    private fun save() {
        val profile = current() ?: return
        if (!settings.saveProfile(profile)) {
            ui.apiKeyLayout.error = "Не удалось защитить ключ. Профиль не сохранён."
            return
        }
        if (ui.primarySwitch.isChecked) settings.primaryId = profile.id
        finish()
    }

    private fun confirmDelete() {
        val profile = existing ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.delete_model_title, profile.name))
            .setMessage(R.string.delete_model_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                settings.deleteProfile(profile.id)
                finish()
            }
            .show()
    }

    companion object {
        const val EXTRA_ID = "id"
        private val EFFORTS = mapOf(
            "low" to R.string.effort_low, "medium" to R.string.effort_medium, "high" to R.string.effort_high,
            "xhigh" to R.string.effort_xhigh, "max" to R.string.effort_max,
        )
        private val HINTS = mapOf(
            "anthropic" to R.string.help_anthropic,
            "openai" to R.string.help_openai,
            "lmstudio" to R.string.help_lmstudio,
            "ollama" to R.string.help_ollama,
            "openrouter" to R.string.help_openrouter,
            "gemini" to R.string.help_gemini,
            "groq" to R.string.help_groq,
            "custom" to R.string.help_custom,
        )
    }
}
