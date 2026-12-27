package dev.homeagent.core

import dev.homeagent.core.lights.LampState
import dev.homeagent.core.lights.PhaseAnimator
import dev.homeagent.core.lights.Rgb
import dev.homeagent.core.lights.StatusLamp
import dev.homeagent.core.log.TraceLog
import dev.homeagent.core.settings.AppSettings
import dev.homeagent.core.store.JsonStore
import dev.homeagent.core.voice.AssistantPhase
import dev.homeagent.core.voice.EndpointDetector
import dev.homeagent.core.voice.PcmClip
import dev.homeagent.core.voice.SpeechToText
import dev.homeagent.core.voice.Speaker
import dev.homeagent.core.voice.TextToSpeech
import dev.homeagent.core.voice.VoiceSession
import dev.homeagent.core.voice.WakePhrase
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceAndStoreTest {
    private fun tone(amplitude: Int) = ShortArray(480) { (amplitude * sin(2 * PI * it / 48)).toInt().toShort() }

    @Test fun `detects the start and end of speech and ignores clicks`() {
        val detector = EndpointDetector(frameMillis = 30)
        repeat(50) { detector.accept(tone(100)) }
        repeat(2) { detector.accept(tone(8_000)) }
        repeat(5) { assertEquals(EndpointDetector.State.WAITING, detector.accept(tone(100))) }
        repeat(20) { detector.accept(tone(8_000)) }
        assertEquals(EndpointDetector.State.SPEAKING, detector.state)
        repeat(15) { detector.accept(tone(100)) } // a pause between words
        assertEquals(EndpointDetector.State.SPEAKING, detector.state)
        repeat(20) { detector.accept(tone(8_000)) }
        repeat(30) { detector.accept(tone(100)) }
        assertEquals(EndpointDetector.State.FINISHED, detector.state)
    }

    @Test fun `speech ends at the limit when the noise never stops`() {
        val detector = EndpointDetector(frameMillis = 30, maxSpeechMillis = 3_000)
        repeat(150) { detector.accept(tone(8_000)) }
        assertEquals(EndpointDetector.State.FINISHED, detector.state)
    }

    @Test fun `wake phrase counts only at the start and as whole words`() {
        assertEquals("Licht an", WakePhrase.commandAfter("Computer, Licht an", "computer"))
        assertEquals("what's the time?", WakePhrase.commandAfter("Okay Computer what's the time?", "computer"))
        assertEquals("", WakePhrase.commandAfter("Computer.", "Computer"))
        assertEquals(null, WakePhrase.commandAfter("I bought a new computer yesterday", "computer"))
        assertEquals(null, WakePhrase.commandAfter("computers are great", "computer"))
        assertEquals(null, WakePhrase.commandAfter("", "computer"))
        assertEquals("go", WakePhrase.commandAfter("Hey Jarvis go", "hey jarvis"))
        assertEquals(null, WakePhrase.commandAfter("anything", " "))
    }

    @Test fun `wav header matches the content`() {
        val wav = PcmClip(ShortArray(16_000), 16_000).toWav()
        assertEquals(44 + 32_000, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
    }

    @Test fun `phases run in order and errors return to idle`() = runTest {
        var reply: suspend (String) -> String = { "answer" }
        val phases = mutableListOf<AssistantPhase>()
        lateinit var session: VoiceSession
        session = VoiceSession(
            { object : SpeechToText { override suspend fun listen(languageTag: String) = "question".also { phases += session.phase.value } } },
            { object : TextToSpeech { override suspend fun speak(text: String, languageTag: String) { phases += session.phase.value } } },
            { "de-DE" },
            { phases += session.phase.value; reply(it) },
            traceLog(),
        )
        assertTrue(session.listenAndAnswer())
        assertEquals(listOf(AssistantPhase.LISTENING, AssistantPhase.THINKING, AssistantPhase.SPEAKING), phases)
        reply = { error("boom") }
        session.answer("x")
        assertEquals(Speaker.ERROR, session.transcript.value.last().speaker)
        assertEquals(AssistantPhase.IDLE, session.phase.value)
        assertTrue(session.answer("still usable"))
    }

    @Test fun `the lamp gets its earlier state back`() = runTest {
        val shown = mutableListOf<Rgb>()
        val restored = mutableListOf<LampState>()
        val state = LampState(true, 40, Rgb(1, 2, 3), 0)
        val lamp = object : StatusLamp {
            override val supportsAnimation = true
            override suspend fun snapshot() = state
            override suspend fun show(color: Rgb, brightnessPercent: Int) { shown += color }
            override suspend fun restore(state: LampState) { restored += state }
        }
        val phase = MutableStateFlow(AssistantPhase.IDLE)
        val job = launch { PhaseAnimator({ lamp }, {}).run(phase) }
        for (next in listOf(AssistantPhase.LISTENING, AssistantPhase.THINKING, AssistantPhase.SPEAKING, AssistantPhase.IDLE)) {
            phase.value = next
            advanceTimeBy(2_000)
        }
        job.cancel()
        assertTrue(shown.size > 5)
        assertEquals(listOf(state), restored)
    }

    @Test fun `a store survives a restart and a damaged file`() = runTest {
        val file = File(Files.createTempDirectory("store").toFile(), "settings.json")
        JsonStore(file, AppSettings.serializer(), AppSettings()).update { it.copy(homeLocation = "Köln") }
        assertEquals("Köln", JsonStore(file, AppSettings.serializer(), AppSettings()).state.value.homeLocation)
        file.writeText("""{"homeLocation":"Bonn","removedField":1,"voice":{"stt":"GONE"}}""")
        assertEquals("Bonn", JsonStore(file, AppSettings.serializer(), AppSettings()).state.value.homeLocation)
        file.writeText("{broken")
        assertEquals(AppSettings(), JsonStore(file, AppSettings.serializer(), AppSettings()).state.value)
        assertTrue(File(file.path + ".corrupt").exists())
    }

    @Test fun `credentials don't reach the log`() {
        val text = "failed: https://api.telegram.org/bot123456:AAabcdefghijklmnopqrstuvwxyz012345/getMe sk-or-v1-0123456789abcdef Bearer abcdefghijkl"
        val clean = TraceLog.redact(text)
        listOf("AAabc", "0123456789abcdef", "abcdefghijkl").forEach { assertFalse(it in clean) }
    }
}
