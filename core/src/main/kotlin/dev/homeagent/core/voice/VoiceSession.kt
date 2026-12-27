package dev.homeagent.core.voice

import dev.homeagent.core.log.TraceLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex

enum class Speaker { USER, ASSISTANT, ERROR }

data class TranscriptLine(val id: Long, val speaker: Speaker, val text: String)

/** One exchange after the other: listen, think, speak. */
class VoiceSession(
    private val speechToText: () -> SpeechToText,
    private val textToSpeech: () -> TextToSpeech?,
    private val languageTag: () -> String,
    private val ask: suspend (String) -> String,
    private val log: TraceLog,
) {
    private val busy = Mutex()
    private val mutablePhase = MutableStateFlow(AssistantPhase.IDLE)
    private val mutableTranscript = MutableStateFlow<List<TranscriptLine>>(emptyList())
    private var nextId = 0L

    val phase: StateFlow<AssistantPhase> = mutablePhase.asStateFlow()
    val transcript: StateFlow<List<TranscriptLine>> = mutableTranscript.asStateFlow()

    /** @return false if another exchange is already running. */
    suspend fun listenAndAnswer(): Boolean = exchange {
        mutablePhase.value = AssistantPhase.LISTENING
        speechToText().listen(languageTag())
    }

    suspend fun answer(text: String): Boolean = exchange { text.trim() }

    fun clearTranscript() { mutableTranscript.value = emptyList() }

    private suspend fun exchange(input: suspend () -> String): Boolean {
        if (!busy.tryLock()) return false
        try {
            val question = input()
            if (question.isBlank()) return true
            add(Speaker.USER, question)
            mutablePhase.value = AssistantPhase.THINKING
            val reply = ask(question)
            add(Speaker.ASSISTANT, reply)
            textToSpeech()?.let {
                mutablePhase.value = AssistantPhase.SPEAKING
                it.speak(reply, languageTag())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("assistant", e)
            add(Speaker.ERROR, TraceLog.redact(TraceLog.describe(e)))
            mutablePhase.value = AssistantPhase.ERROR
            kotlinx.coroutines.delay(ERROR_DISPLAY_MILLIS)
        } finally {
            mutablePhase.value = AssistantPhase.IDLE
            busy.unlock()
        }
        return true
    }

    private fun add(speaker: Speaker, text: String) {
        val line = TranscriptLine(nextId++, speaker, text)
        mutableTranscript.update { (it + line).takeLast(MAX_LINES) }
    }

    private companion object {
        const val ERROR_DISPLAY_MILLIS = 1_500L
        const val MAX_LINES = 200
    }
}
