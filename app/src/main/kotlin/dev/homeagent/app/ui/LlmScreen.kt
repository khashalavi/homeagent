package dev.homeagent.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.homeagent.core.llm.LlmModel
import dev.homeagent.core.settings.LlmSettings
import dev.homeagent.core.settings.Secret
import dev.homeagent.core.settings.SttChoice
import dev.homeagent.core.settings.VoiceSettings

@Composable
fun LlmScreen(model: HubViewModel) {
    val settings by model.hub.settings.state.collectAsStateWithLifecycle()
    val secrets by model.hub.secrets.stored.collectAsStateWithLifecycle()
    val models by model.models.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val test by model.testResult.collectAsStateWithLifecycle()
    val llm = settings.llm
    fun save(change: LlmSettings.() -> LlmSettings) = model.save { it.copy(llm = it.llm.change()) }

    Section("OpenRouter") {
        SecretField("API key", Secret.OPENROUTER_KEY in secrets) { model.saveSecret(Secret.OPENROUTER_KEY, it) }
        SettingField("Model", llm.model) { save { copy(model = it) } }
        ModelPicker(models, busy, model::loadModels) { save { copy(model = it) } }
    }
    Section("Routing") {
        SettingField("Allowed providers", llm.providerOnly.joinToString(", "), placeholder = "morph/fp8, deepinfra") { value ->
            save { copy(providerOnly = value.split(',').map(String::trim).filter(String::isNotEmpty)) }
        }
        Hint("Separate providers with commas. Leave this empty to let OpenRouter choose.")
        SwitchRow("Allow fallbacks", llm.allowFallbacks, "Try another allowed provider if the first one fails") {
            save { copy(allowFallbacks = it) }
        }
        SwitchRow("Reasoning", llm.reasoningEnabled, "Better with several steps, slower to answer") {
            save { copy(reasoningEnabled = it) }
        }
        SettingField("Extra instructions", llm.extraInstructions, singleLine = false) { save { copy(extraInstructions = it) } }
        Button(onClick = model::testLlm, enabled = !busy && Secret.OPENROUTER_KEY in secrets) { Text("Send a test request") }
        test?.let { Text(it) }
    }
    VoiceSection(model, settings.voice, Secret.WHISPER_KEY in secrets)
}

@Composable
private fun ModelPicker(models: List<LlmModel>, busy: Boolean, onLoad: () -> Unit, onPick: (String) -> Unit) {
    var search by remember { mutableStateOf("") }
    if (models.isEmpty()) {
        OutlinedButton(onClick = onLoad, enabled = !busy) { Text("Browse models") }
        return
    }
    OutlinedTextField(search, { search = it }, label = { Text("Search models") }, singleLine = true)
    // Without tool support the assistant could only talk.
    val matches = models.filter { it.supportsTools && (search.isBlank() || search.trim().lowercase() in "${it.id} ${it.name}".lowercase()) }
    Column {
        matches.take(8).forEach { item ->
            ListRow(item.name, item.id + if (item.supportsReasoning) ", reasoning" else "", onClick = { onPick(item.id) })
        }
    }
    Hint(if (matches.size > 8) "${matches.size - 8} more. Keep typing to narrow the list." else "Only models with tool support are listed.")
}

@Composable
private fun VoiceSection(model: HubViewModel, voice: VoiceSettings, hasWhisperKey: Boolean) {
    fun save(change: VoiceSettings.() -> VoiceSettings) = model.save { it.copy(voice = it.voice.change()) }
    Section("Voice") {
        Picker("Speech recognition", SttChoice.entries, voice.stt, text = {
            when (it) {
                SttChoice.ANDROID_CLIP -> "Android, any microphone"
                SttChoice.ANDROID_LIVE -> "Android, default microphone"
                SttChoice.WHISPER_HTTP -> "Whisper server"
            }
        }) { save { copy(stt = it) } }
        when (voice.stt) {
            SttChoice.ANDROID_CLIP -> Hint("If nothing is ever recognized, this phone's recognizer doesn't accept recordings. Switch to one of the other two.")
            SttChoice.ANDROID_LIVE -> Hint("The wake phrase isn't available with this engine.")
            SttChoice.WHISPER_HTTP -> {
                SettingField("Server address", voice.whisperUrl, placeholder = "http://192.168.1.10:8000/v1") { save { copy(whisperUrl = it) } }
                SettingField("Whisper model", voice.whisperModel) { save { copy(whisperModel = it) } }
                SecretField("Whisper key (optional)", hasWhisperKey) { model.saveSecret(Secret.WHISPER_KEY, it) }
            }
        }
        SettingField("Language", voice.languageTag, placeholder = "de-DE, or empty for the phone's language") { save { copy(languageTag = it) } }
        SwitchRow("Speak answers", voice.speakReplies) { save { copy(speakReplies = it) } }
        SwitchRow(
            "Wake phrase",
            voice.wakeEnabled,
            "Keeps the microphone open and transcribes everything said nearby. Needs much more power than the Talk button.",
            enabled = voice.stt != SttChoice.ANDROID_LIVE,
        ) { save { copy(wakeEnabled = it) } }
        if (voice.wakeEnabled) {
            SettingField("Phrase", voice.wakePhrase) { save { copy(wakePhrase = it.ifBlank { "computer" }) } }
            if (voice.stt == SttChoice.WHISPER_HTTP) Hint("Everything loud enough is sent to the Whisper server. Use one you run yourself.")
        }
    }
}
