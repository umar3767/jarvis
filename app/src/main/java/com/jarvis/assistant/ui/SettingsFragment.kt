package com.jarvis.assistant.ui

import com.jarvis.assistant.isLite
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.children
import com.jarvis.assistant.memory.MemoryActivity
import android.os.Bundle
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import com.jarvis.assistant.R
import com.jarvis.assistant.service.JarvisService
import com.jarvis.assistant.voice.WakePhrase
import com.jarvis.assistant.voice.RussianVoice
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import com.jarvis.assistant.ai.Endpoints
import androidx.fragment.app.Fragment
import com.jarvis.assistant.CLOUD_VOICES
import com.jarvis.assistant.CloudVoiceConfig
import com.jarvis.assistant.KOKORO_VOICES
import com.jarvis.assistant.Settings
import com.jarvis.assistant.databinding.FragmentSettingsBinding
import com.jarvis.assistant.voice.Kokoro
import com.jarvis.assistant.voice.Speaker

class SettingsFragment : Fragment() {

    private var _ui: FragmentSettingsBinding? = null
    private val ui get() = _ui!!
    private lateinit var settings: Settings
    private val refreshers = mutableListOf<() -> Unit>()
    private var preview: Speaker? = null
    private val onDownload: () -> Unit = { refreshers.forEach { it() } }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _ui = FragmentSettingsBinding.inflate(inflater, container, false)
        settings = Settings(requireContext())
        val activity = requireActivity()

        // Voice
        ui.engineChips.addChoice("Дмитрий · офлайн", RussianVoice.PIPER)
        ui.engineChips.addChoice(getString(R.string.engine_kokoro), "kokoro")
        ui.engineChips.addChoice(getString(R.string.engine_system), "system")
        CLOUD_VOICES.forEach { ui.engineChips.addChoice(it.name, it.id) }
        ui.engineChips.select(settings.voiceEngine)
        ui.engineChips.setOnCheckedStateChangeListener { _, _ ->
            saveCloudFields()
            settings.voiceEngine = ui.engineChips.selectedTag ?: "kokoro"
            showVoiceSection()
            refreshers.forEach { it() }
        }
        refreshers += Setup.bindRows(activity, ui.kokoroRow, listOf(Setup.Item.VOICE))
        KOKORO_VOICES.forEach { ui.voiceChips.addChoice("${it.name} · ${if (it.accent.startsWith("British")) "UK" else "US"}", it.sid.toString()) }
        ui.voiceChips.select(settings.kokoroSpeaker.toString())
        ui.voiceChips.setOnCheckedStateChangeListener { _, _ ->
            ui.voiceChips.selectedTag?.toIntOrNull()?.let {
                settings.kokoroSpeaker = it
                Kokoro.prerender(requireContext(), it, settings.voiceSpeed)
            }
        }
        ui.speed.value = settings.voiceSpeed.coerceIn(0.7f, 1.5f).let { (Math.round(it * 20) / 20f) }
        ui.speedLabel.text = speedText(ui.speed.value)
        ui.speed.addOnChangeListener { _, v, _ ->
            settings.voiceSpeed = v
            ui.speedLabel.text = speedText(v)
        }
        ui.pitch.value = Math.round(settings.voicePitch * 20) / 20f
        ui.pitchLabel.text = getString(R.string.voice_pitch, ui.pitch.value)
        ui.pitch.addOnChangeListener { _, v, _ ->
            settings.voicePitch = v
            ui.pitchLabel.text = getString(R.string.voice_pitch, v)
        }
        ui.assistantRole.setOnClickListener { AssistActivity.requestRole(activity) }
        ui.previewButton.setOnClickListener { previewVoice() }
        showVoiceSection()

        var previousVoiceUrl = ui.cloudUrl.text.toString()
        ui.cloudUrl.doAfterTextChanged {
            val next = it.toString()
            if (!Endpoints.sameOrigin(previousVoiceUrl, next)) ui.cloudKey.text?.clear()
            previousVoiceUrl = next
        }

        // Wake word
        refreshers += Setup.bindRows(activity, ui.wakeRow, listOf(Setup.Item.WAKE_WORD, Setup.Item.SPEECH))
        refreshers += {
            ui.customWake.visibility = if (settings.speechLanguage == "ru") View.GONE else View.VISIBLE
            ui.customWake.text = getString(R.string.wake_phrase_value, settings.wakePromptPhrase)
        }
        ui.customWake.setOnClickListener { editWakePhrase() }
        ui.wakeSwitch.isChecked = settings.wakeWordEnabled
        if (isLite) {
            ui.bootSwitch.visibility = View.GONE
            ui.islandSwitch.visibility = View.GONE
            ui.bubbleSwitch.visibility = View.GONE
        }
        ui.bootSwitch.isChecked = settings.startOnBoot
        ui.wakeSwitch.setOnCheckedChangeListener { _, v -> settings.wakeWordEnabled = v }
        ui.bootSwitch.setOnCheckedChangeListener { _, v -> settings.startOnBoot = v }
        ui.bargeSwitch.isChecked = settings.interruptByTalking
        ui.bargeSwitch.setOnCheckedChangeListener { _, v -> settings.interruptByTalking = v }
        ui.followUpSwitch.isChecked = settings.followUp
        ui.followUpSwitch.setOnCheckedChangeListener { _, v -> settings.followUp = v }


        // Permissions
        refreshers += Setup.bindRows(activity, ui.permissionRows, Setup.permissionItems)

        // About you
        ui.notes.setText(settings.personalNotes)
        ui.appTips.setText(settings.appTips)
        ui.maxSteps.setText(settings.maxSteps.toString())
        ui.islandSwitch.isChecked = settings.showIsland
        ui.islandSwitch.setOnCheckedChangeListener { _, v -> settings.showIsland = v }
        ui.bubbleSwitch.isChecked = settings.showBubble
        ui.bubbleSwitch.setOnCheckedChangeListener { _, v -> settings.showBubble = v }
        ui.screenshotSwitch.isChecked = settings.allowScreenshots
        ui.screenshotSwitch.setOnCheckedChangeListener { _, v -> settings.allowScreenshots = v }

        ui.rerunSetup.setOnClickListener {
            startActivity(Intent(requireContext(), OnboardingActivity::class.java))
        }
        // Assistant behaviour: AI mode, voice language, safety and memory switches, on-phone model status.
        runCatching {
            refreshers += AssistantSection.attach(requireContext(), settings, ui.scroll.getChildAt(0) as ViewGroup) { refreshers.forEach { it() } }
        }.onFailure { android.util.Log.e("Settings", "could not add the Assistant section", it) }
        val content = ui.scroll.getChildAt(0) as ViewGroup
        val controls = content.children.filter { it != ui.index }.toList()
        var indexVersion by mutableIntStateOf(0)
        val back = object : androidx.activity.OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                isEnabled = false
                controls.forEach { it.visibility = View.GONE }
                indexVersion++
                ui.index.visibility = View.VISIBLE
                ui.scroll.scrollTo(0, 0)
            }
        }
        activity.onBackPressedDispatcher.addCallback(viewLifecycleOwner, back)
        back.handleOnBackPressed()
        fun details(anchor: View) {
            back.isEnabled = true
            ui.index.visibility = View.GONE
            controls.forEach { it.visibility = View.VISIBLE }
            ui.scroll.post { _ui?.scroll?.scrollTo(0, anchor.top) }
        }
        ui.index.setContent {
            key(indexVersion) {
                Column(Modifier.fillMaxWidth()) {
                    Copy("Настройки", 29, tracking = -.05f, medium = true)
                    Copy("Ваш ассистент, ваши правила.", 12, Muted, Modifier.padding(top = 10.dp))
                    fun models() { (activity as MainActivity).goTo(R.id.nav_models) }
                    SectionLabel("АССИСТЕНТ")
                    val voice = when (val id = settings.voiceEngine) {
                        "system" -> "Системный"
                        "kokoro" -> "Kokoro"
                        RussianVoice.PIPER -> "Дмитрий"
                        else -> CLOUD_VOICES.firstOrNull { it.id == id }?.name ?: id
                    }
                    Entry("Голос", voice) { details(ui.voiceTitle) }
                    Entry("Активация", if (settings.wakeWordEnabled) "Голос" else "Вручную") { details(ui.activationTitle) }
                    @Composable fun PreferenceSwitch(label: String, initial: Boolean, save: (Boolean) -> Unit) {
                        var enabled by remember { mutableStateOf(initial) }
                        Row(Modifier.fillMaxWidth().toggleable(enabled, role = Role.Switch) {
                            enabled = it
                            save(it)
                        }.heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically) {
                            Copy(label, modifier = Modifier.weight(1f))
                            Box(Modifier.size(39.dp, 23.dp).background(if (enabled) Sage else Rule, CircleShape).padding(3.dp),
                                contentAlignment = if (enabled) Alignment.CenterEnd else Alignment.CenterStart) {
                                Spacer(Modifier.size(17.dp).background(Surface, CircleShape))
                            }
                        }
                        RuleLine()
                    }
                    PreferenceSwitch("Только текст · без микрофона и звука", settings.textOnly) {
                        settings.switchedOn = false
                        settings.textOnly = it
                    }
                    PreferenceSwitch("Озвучивать ответы в голосовом режиме", settings.ttsEnabled) { settings.ttsEnabled = it }
                    SectionLabel("ИНТЕЛЛЕКТ")
                    Entry("Провайдер", settings.primary()?.name ?: "Выбрать") { models() }
                    Entry("API-ключ", if (settings.primary()?.apiKey.isNullOrBlank()) "Подключить" else "Изменить") { models() }
                    SectionLabel("ПРИВАТНОСТЬ")
                    PreferenceSwitch("Журнал операций", settings.rememberTasks) { settings.rememberTasks = it }
                    PreferenceSwitch("Запоминать предпочтения и привычки автоматически", settings.automaticMemory) { settings.automaticMemory = it }
                    PreferenceSwitch("Передавать подходящие записи облачной модели", settings.shareMemoryWithCloud) { settings.shareMemoryWithCloud = it }
                    Entry("Управление памятью", "Открыть") { startActivity(Intent(activity, MemoryActivity::class.java)) }
                    Entry("Разрешения", "Посмотреть") { details(ui.permissionsTitle) }
                }
            }
        }
        return ui.root
    }

    private fun editWakePhrase() {
        val field = EditText(requireContext()).apply {
            setSingleLine()
            hint = "Hey Computer"
            setText(settings.customWakePhrase)
        }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.custom_wake_title)
            .setMessage(R.string.custom_wake_message)
            .setView(field).setPositiveButton(R.string.save, null).setNegativeButton(R.string.cancel, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val phrase = WakePhrase.normalize(field.text.toString())
            if (phrase.isNotEmpty() && !WakePhrase.isValid(phrase)) {
                field.error = getString(R.string.wake_phrase_invalid)
                return@setOnClickListener
            }
            settings.customWakePhrase = phrase.takeUnless { it.equals(WakePhrase.DEFAULT, true) || it.equals("Jarvis", true) }.orEmpty()
            ui.customWake.text = getString(R.string.wake_phrase_value, settings.wakePromptPhrase)
            if (JarvisService.running) {
                requireContext().startService(Intent(requireContext(), JarvisService::class.java).setAction(JarvisService.ACTION_WAKE_SETTINGS))
            }
            dialog.dismiss()
        }
    }

    override fun onResume() {
        super.onResume()
        if (settings.voiceEngine == "kokoro") Kokoro.warmUp(requireContext()) // so Preview responds quickly
        Downloads.listen(onDownload)
        refreshers.forEach { it() }
    }

    override fun onPause() {
        super.onPause()
        Downloads.unlisten(onDownload)
        if (_ui == null) return
        if (settings.voiceEngine == "kokoro") Kokoro.prerender(requireContext(), settings.kokoroSpeaker, settings.voiceSpeed)
        saveCloudFields()
        settings.personalNotes = ui.notes.text.toString()
        settings.appTips = ui.appTips.text.toString()
        settings.maxSteps = ui.maxSteps.text.toString().toIntOrNull()?.coerceIn(5, 200) ?: 40
    }

    override fun onDestroyView() {
        super.onDestroyView()
        preview?.shutdown()
        preview = null
        refreshers.clear()
        _ui = null
    }

    /** The cloud voice whose settings are in the fields right now, if any. */
    private var shownCloud: String? = null

    private fun showVoiceSection() {
        val engine = settings.voiceEngine
        ui.kokoroSection.visibility = if (engine == "kokoro" || engine == RussianVoice.PIPER) View.VISIBLE else View.GONE
        ui.kokoroTip.visibility = if (engine == "kokoro") View.VISIBLE else View.GONE
        ui.voiceChips.visibility = ui.kokoroTip.visibility
        ui.pitch.visibility = if (engine == RussianVoice.PIPER || engine == "system") View.VISIBLE else View.GONE
        ui.pitchLabel.visibility = ui.pitch.visibility
        val preset = CLOUD_VOICES.firstOrNull { it.id == engine }
        ui.cloudSection.visibility = if (preset != null) View.VISIBLE else View.GONE
        ui.voiceError.visibility = View.GONE
        shownCloud = preset?.id
        if (preset == null) return
        val config = settings.cloudVoice(preset.id)
        ui.cloudHint.setText(preset.keyHint)
        ui.cloudKeyLayout.hint = getString(if (preset.needsKey) R.string.api_key else R.string.api_key_optional)
        ui.cloudVoice.setText(config.voice)
        ui.cloudVoiceHint.setText(preset.voiceHint)
        ui.cloudModel.setText(config.model)
        ui.cloudUrl.setText(config.baseUrl)
        ui.cloudKey.setText(config.apiKey)
        ui.cloudUrlLayout.visibility = if (preset.editableUrl) View.VISIBLE else View.GONE
    }

    private fun saveCloudFields() {
        val id = shownCloud ?: return
        val ui = _ui ?: return
        val preset = CLOUD_VOICES.first { it.id == id }
        val saved = settings.saveCloudVoice(CloudVoiceConfig(
            id = id,
            apiKey = ui.cloudKey.text.toString(),
            model = ui.cloudModel.text.toString().ifBlank { preset.defaultModel },
            voice = ui.cloudVoice.text.toString(),
            baseUrl = if (preset.editableUrl) ui.cloudUrl.text.toString().ifBlank { preset.defaultBaseUrl } else preset.defaultBaseUrl,
        ))
        if (!saved) Toast.makeText(ui.root.context, "Не удалось сохранить настройки голоса.", Toast.LENGTH_LONG).show()
    }

    private fun speedText(v: Float) = getString(R.string.voice_speed, v)

    private fun previewVoice() {
        saveCloudFields()
        val cloud = CLOUD_VOICES.firstOrNull { it.id == settings.voiceEngine }
        if (cloud != null && cloud.needsKey && settings.cloudVoice(cloud.id).apiKey.isBlank()) {
            Toast.makeText(requireContext(), getString(R.string.add_key_first, cloud.name), Toast.LENGTH_SHORT).show()
            return
        }
        if (settings.voiceEngine == "kokoro" && !Kokoro.isInstalled(requireContext())) {
            Toast.makeText(requireContext(), getString(R.string.kokoro_not_downloaded), Toast.LENGTH_SHORT).show()
        }
        ui.previewButton.isEnabled = false
        ui.previewButton.text = getString(R.string.speaking_ellipsis)
        val speaker = preview ?: Speaker(requireContext()).also { preview = it }
        speaker.speak(if (settings.voiceEngine == "kokoro") "Good evening. How may I help?" else "Добрый день. К вашим услугам, сэр. Чем могу помочь?") {
            _ui?.let {
                it.previewButton.isEnabled = true
                it.previewButton.setText(R.string.preview_voice)
                // If the voice had a problem, say so here rather than failing silently.
                val error = speaker.lastError
                // A voice that can't keep up with its own speech has to pause; say why.
                val factor = Kokoro.realTimeFactor?.takeIf { cloud == null && error == null && settings.voiceEngine == "kokoro" && it > 1.1f }
                it.voiceError.visibility = if (error != null || factor != null) View.VISIBLE else View.GONE
                it.voiceError.text = when {
                    factor != null -> it.root.context.getString(R.string.kokoro_slow, factor)
                    cloud != null -> it.root.context.getString(R.string.played_backup, error)
                    else -> error
                }
            }
        }
    }
}
