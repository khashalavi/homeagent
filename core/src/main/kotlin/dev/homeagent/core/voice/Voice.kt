package dev.homeagent.core.voice

import kotlinx.coroutines.flow.StateFlow

/** What the assistant is doing. Drives both the UI and the Govee animation. */
enum class AssistantPhase { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

enum class RouteKind { BUILT_IN, BLUETOOTH, WIRED, OTHER }

/** A selectable microphone or speaker. [key] stays the same across reconnects and restarts. */
data class AudioRoute(val key: String, val label: String, val kind: RouteKind)

interface AudioRouter {
    val inputs: StateFlow<List<AudioRoute>>
    val outputs: StateFlow<List<AudioRoute>>
}

/** Mono 16-bit PCM. */
class PcmClip(val samples: ShortArray, val sampleRate: Int) {
    val durationMillis: Long get() = samples.size * 1_000L / sampleRate

    fun toWav(): ByteArray {
        val dataSize = samples.size * 2
        val buffer = java.nio.ByteBuffer.allocate(44 + dataSize)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        buffer.putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(dataSize)
        samples.forEach(buffer::putShort)
        return buffer.array()
    }
}

/** Records one utterance from the selected input. */
fun interface UtteranceRecorder {
    /** @param startTimeoutMillis how long to wait for speech; null waits indefinitely.
     *  @return null when nobody spoke in time. */
    suspend fun record(startTimeoutMillis: Long?): PcmClip?
}

/** Turns a finished clip into text. This is the piece to replace for a new STT engine. */
interface ClipTranscriber {
    suspend fun transcribe(clip: PcmClip, languageTag: String): String
}

interface SpeechToText {
    /** Listens for one utterance. Returns an empty string when nothing was heard. */
    suspend fun listen(languageTag: String): String
}

class ClipSpeechToText(
    private val recorder: UtteranceRecorder,
    private val transcriber: ClipTranscriber,
    private val startTimeoutMillis: Long = 8_000,
) : SpeechToText {
    override suspend fun listen(languageTag: String): String =
        recorder.record(startTimeoutMillis)?.let { transcriber.transcribe(it, languageTag) }?.trim().orEmpty()
}

interface TextToSpeech {
    /** Speaks [text] on the selected output and returns when playback has ended. */
    suspend fun speak(text: String, languageTag: String)
}

/**
 * Energy-based end-of-speech detection. Frames are fed in order; the noise floor adapts so that a
 * fan or a quiet TV doesn't count as speech.
 */
class EndpointDetector(
    private val frameMillis: Int,
    private val startMillis: Int = 120,
    private val endSilenceMillis: Int = 900,
    private val maxSpeechMillis: Int = 20_000,
    private val minimumLevel: Double = 350.0,
) {
    enum class State { WAITING, SPEAKING, FINISHED }

    var state = State.WAITING
        private set
    private var noiseFloor = 120.0
    private var loudMillis = 0
    private var quietMillis = 0
    private var speechMillis = 0

    fun accept(frame: ShortArray, length: Int = frame.size): State {
        if (state == State.FINISHED || length == 0) return state
        val level = rms(frame, length)
        val loud = level > maxOf(minimumLevel, noiseFloor * 3)
        when (state) {
            State.WAITING -> {
                if (loud) {
                    loudMillis += frameMillis
                    if (loudMillis >= startMillis) state = State.SPEAKING
                } else {
                    loudMillis = 0
                }
                // Rises slowly even while loud, so a new constant noise stops counting as speech.
                noiseFloor = if (loud) noiseFloor * 1.01 else noiseFloor * 0.95 + level * 0.05
            }
            State.SPEAKING -> {
                speechMillis += frameMillis
                quietMillis = if (loud) 0 else quietMillis + frameMillis
                if (quietMillis >= endSilenceMillis || speechMillis >= maxSpeechMillis) {
                    state = State.FINISHED
                }
            }
            State.FINISHED -> Unit
        }
        return state
    }

    private fun rms(frame: ShortArray, length: Int): Double {
        var sum = 0.0
        for (i in 0 until length) sum += frame[i].toDouble() * frame[i]
        return kotlin.math.sqrt(sum / length)
    }
}

/** Finds the wake phrase in a transcript and returns what follows it. */
object WakePhrase {
    /** @return null if [phrase] is absent, otherwise the command after it (possibly empty). */
    fun commandAfter(transcript: String, phrase: String): String? {
        val wanted = words(phrase)
        if (wanted.isEmpty()) return null
        val matches = WORD.findAll(transcript).toList()
        // Only near the start: the phrase in the middle of a conversation isn't a call.
        for (start in 0..minOf(MAX_LEADING_WORDS, matches.size - wanted.size)) {
            val candidate = matches.subList(start, start + wanted.size).map { it.value.lowercase() }
            if (candidate == wanted) {
                val end = matches[start + wanted.size - 1].range.last + 1
                return transcript.substring(end).trimStart(' ', ',', '.', '!', '?', ':', '-').trim()
            }
        }
        return null
    }

    private fun words(text: String) = WORD.findAll(text).map { it.value.lowercase() }.toList()
    private val WORD = Regex("""[\p{L}\p{N}]+""")
    private const val MAX_LEADING_WORDS = 2
}
