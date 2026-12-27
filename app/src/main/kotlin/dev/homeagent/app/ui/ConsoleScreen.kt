package dev.homeagent.app.ui

import android.Manifest
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.homeagent.app.R
import dev.homeagent.app.service.HubService
import dev.homeagent.core.lights.PhaseAnimation
import dev.homeagent.core.settings.Secret
import dev.homeagent.core.settings.SttChoice
import dev.homeagent.core.voice.AssistantPhase
import dev.homeagent.core.voice.AudioRoute
import dev.homeagent.core.voice.Speaker
import dev.homeagent.core.voice.TranscriptLine

@Composable
fun ConsoleScreen(model: HubViewModel) {
    val hub = model.hub
    val context = LocalContext.current
    val phase by hub.voice.phase.collectAsStateWithLifecycle()
    val transcript by hub.voice.transcript.collectAsStateWithLifecycle()
    val settings by hub.settings.state.collectAsStateWithLifecycle()
    val secrets by hub.secrets.stored.collectAsStateWithLifecycle()
    val inputs by hub.router.inputs.collectAsStateWithLifecycle()
    val outputs by hub.router.outputs.collectAsStateWithLifecycle()
    val talkRequested by model.talkRequested.collectAsStateWithLifecycle()
    var showAudio by rememberSaveable { mutableStateOf(false) }
    val list = rememberLazyListState()

    LaunchedEffect(transcript.size) { if (transcript.isNotEmpty()) list.animateScrollToItem(transcript.size - 1) }
    LaunchedEffect(talkRequested) {
        if (talkRequested) {
            model.talkRequested.value = false
            if (context.hasPermission(Manifest.permission.RECORD_AUDIO)) model.talk()
        }
    }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PhaseHeader(phase, showAudio) { showAudio = !showAudio }
        PermissionCard(
            listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS),
            "Microphone, Bluetooth speakers and notifications for timers",
        ) {
            hub.router.refresh()
            HubService.start(context)
        }
        if (Secret.OPENROUTER_KEY !in secrets) Hint("Add your OpenRouter key under Model to get answers.")
        if (showAudio) {
            RoutePicker("Microphone", inputs, settings.voice.inputRouteKey, enabled = settings.voice.stt != SttChoice.ANDROID_LIVE) { key ->
                model.save { it.copy(voice = it.voice.copy(inputRouteKey = key)) }
            }
            RoutePicker("Speaker", outputs, settings.voice.outputRouteKey) { key ->
                model.save { it.copy(voice = it.voice.copy(outputRouteKey = key)) }
            }
        }
        if (transcript.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    "Try \"Set a timer for ten minutes\" or \"Dim the living room lights\".",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.widthIn(max = 280.dp),
                )
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(transcript, key = { it.id }) { Bubble(it) }
            }
        }
        InputBar(phase, model)
    }
}

@Composable
private fun PhaseHeader(phase: AssistantPhase, showAudio: Boolean, onToggleAudio: () -> Unit) {
    val color by animateColorAsState(phaseColor(phase), label = "phase")
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(20.dp).background(color, CircleShape))
        Text(
            when (phase) {
                AssistantPhase.IDLE -> "Ready"
                AssistantPhase.LISTENING -> "Listening"
                AssistantPhase.THINKING -> "Thinking"
                AssistantPhase.SPEAKING -> "Speaking"
                AssistantPhase.ERROR -> "That didn't work"
            },
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        )
        TextButton(onClick = onToggleAudio) { Text(if (showAudio) "Hide audio" else "Audio") }
    }
}

/** The same color the Govee lamp shows for this state. */
@Composable
private fun phaseColor(phase: AssistantPhase): Color =
    PhaseAnimation.frames(phase).firstOrNull()?.color?.let { Color(it.red, it.green, it.blue) }
        ?: MaterialTheme.colorScheme.outline

@Composable
private fun RoutePicker(label: String, routes: List<AudioRoute>, selected: String?, enabled: Boolean = true, onSelect: (String?) -> Unit) {
    val options = listOf(null) + routes.map { it.key }
    // A Bluetooth device that is switched off stays selected and is used again once it's back.
    Picker(
        label,
        if (enabled) options else listOf(null),
        if (enabled) selected else null,
        text = { key ->
            when {
                !enabled -> "Chosen by Android for this speech engine"
                key == null -> "Phone (default)"
                else -> routes.find { it.key == key }?.label ?: "${key.substringAfter('|')} (not connected)"
            }
        },
        onSelect = onSelect,
    )
}

@Composable
private fun Bubble(line: TranscriptLine) {
    val fromUser = line.speaker == Speaker.USER
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth(), contentAlignment = if (fromUser) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = when (line.speaker) {
                Speaker.USER -> colors.primaryContainer
                Speaker.ASSISTANT -> colors.surfaceContainerHigh
                Speaker.ERROR -> colors.errorContainer
            },
            modifier = Modifier.widthIn(max = 320.dp),
        ) { Text(line.text, Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) }
    }
}

@Composable
private fun InputBar(phase: AssistantPhase, model: HubViewModel) {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    val idle = phase == AssistantPhase.IDLE
    fun send() {
        if (text.isBlank() || !idle) return
        model.ask(text)
        text = ""
    }
    Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = { Text("Or type a request") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            trailingIcon = { if (text.isNotBlank()) TextButton(onClick = ::send, enabled = idle) { Text("Send") } },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (idle) {
                Button(
                    onClick = model::talk,
                    enabled = context.hasPermission(Manifest.permission.RECORD_AUDIO),
                    modifier = Modifier.weight(1f),
                    contentPadding = ButtonDefaults.ContentPadding,
                ) {
                    Icon(painterResource(R.drawable.ic_mic), null, Modifier.size(24.dp))
                    Text("Talk", Modifier.padding(start = 8.dp, top = 8.dp, bottom = 8.dp))
                }
            } else {
                Button(
                    onClick = model::stopExchange,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError),
                ) { Text("Stop", Modifier.padding(vertical = 8.dp)) }
            }
            TextButton(onClick = model::newConversation, enabled = idle) { Text("Start over") }
        }
    }
}
