package dev.homeagent.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.homeagent.app.AppContainer
import dev.homeagent.app.container
import dev.homeagent.app.device.DeviceCalendarInfo
import dev.homeagent.core.lights.Light
import dev.homeagent.core.llm.ChatMessages
import dev.homeagent.core.llm.LlmModel
import dev.homeagent.core.log.TraceLog
import dev.homeagent.core.music.Track
import dev.homeagent.core.settings.AppSettings
import dev.homeagent.core.settings.Secret
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray

class HubViewModel(application: Application) : AndroidViewModel(application) {
    val hub: AppContainer = application.container
    private val messageQueue = Channel<String>(Channel.BUFFERED)
    val messages = messageQueue.receiveAsFlow()

    /** Set by the notification's Talk button and cleared by the console. */
    val talkRequested = MutableStateFlow(false)

    val models = MutableStateFlow<List<LlmModel>>(emptyList())
    val lights = MutableStateFlow<List<Light>>(emptyList())
    val lightFailures = MutableStateFlow<List<String>>(emptyList())
    val calendars = MutableStateFlow<List<DeviceCalendarInfo>>(emptyList())
    val hueBridges = MutableStateFlow<List<String>>(emptyList())
    val testResult = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(false)
    private var exchange: Job? = null

    fun requestTalk() { talkRequested.value = true }

    /** Runs [block] and reports the outcome in a snackbar. */
    fun act(success: String? = null, block: suspend AppContainer.() -> Unit) {
        viewModelScope.launch {
            try {
                hub.block()
                success?.let { messageQueue.send(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messageQueue.send(TraceLog.redact(TraceLog.describe(e)))
            }
        }
    }

    private fun busyAct(success: String? = null, block: suspend AppContainer.() -> Unit) = act(success) {
        busy.value = true
        try {
            block()
        } finally {
            busy.value = false
        }
    }

    fun save(change: (AppSettings) -> AppSettings) = act { settings.update(change) }

    fun saveSecret(secret: Secret, value: String?) =
        act(if (value.isNullOrBlank()) "Removed" else "Saved") { secrets.set(secret, value) }

    // The app's scope, so that an answer isn't cut off when the screen is closed.
    fun talk() {
        hub.ringer.stop()
        exchange = hub.scope.launch { hub.voice.listenAndAnswer() }
    }

    fun ask(text: String) { exchange = hub.scope.launch { hub.voice.answer(text) } }
    fun stopExchange() { exchange?.cancel() }

    fun newConversation() = act {
        voice.clearTranscript()
        conversation.reset()
    }

    fun loadModels() = busyAct { models.value = llm.models() }

    fun testLlm() = busyAct {
        testResult.value = null
        val config = settings.state.value.llm
        val started = System.nanoTime()
        testResult.value = try {
            val reply = llm.complete(config, listOf(ChatMessages.user("Reply with the single word: ready")), JsonArray(emptyList()))
            val seconds = (System.nanoTime() - started) / 1e9
            val reasoning = reply.reasoningDetails?.size?.let { ", $it reasoning blocks" } ?: ", no reasoning blocks"
            "Works: \"${reply.text.trim().take(80)}\" after ${"%.1f".format(seconds)} s$reasoning"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "Failed: ${TraceLog.redact(TraceLog.describe(e))}"
        }
    }

    fun loadLights() = busyAct {
        val found = lights.lights()
        this@HubViewModel.lights.value = found.items
        lightFailures.value = found.failures
    }

    fun findHueBridges() = busyAct {
        hueBridges.value = huePairer.discover()
        check(hueBridges.value.isNotEmpty()) { "No bridge found. Enter its address by hand." }
    }

    fun pairHue(host: String) = busyAct("Hue bridge paired") {
        val pairing = huePairer.pair(host)
        secrets.set(Secret.HUE_APP_KEY, pairing.appKey)
        settings.update { it.copy(hue = it.hue.copy(bridgeHost = host.trim(), certificateSha256 = pairing.certificateSha256)) }
    }

    fun switchPlug(on: Boolean) = busyAct(if (on) "Plug switched on" else "Plug switched off") { plug.command(on).getOrThrow() }

    fun loadCalendars() = act { calendars.value = deviceCalendar.writableCalendars() }

    fun testTelegram() = busyAct { messageQueue.send("Connected as @${telegram.userName()}") }

    fun importTracks(uris: List<Uri>) = busyAct {
        var added = 0
        val failed = mutableListOf<String>()
        uris.forEach { uri ->
            try {
                library.addTrack(trackImporter.importUri(uri))
                added++
            } catch (e: java.io.IOException) {
                failed += TraceLog.describe(e)
            }
        }
        messageQueue.send(if (failed.isEmpty()) "$added added" else "$added added, ${failed.size} failed: ${failed.first()}")
    }

    fun deleteTrack(track: Track) = act("Deleted") {
        library.removeTrack(track.id)
        trackImporter.delete(track)
    }
}
