package dev.homeagent.app.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech.OnInitListener
import android.speech.tts.UtteranceProgressListener
import dev.homeagent.core.voice.ClipTranscriber
import dev.homeagent.core.voice.PcmClip
import dev.homeagent.core.voice.SpeechToText
import dev.homeagent.core.voice.TextToSpeech
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.speech.tts.TextToSpeech as AndroidTts

private fun recognizerIntent(languageTag: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag.ifBlank { Locale.getDefault().toLanguageTag() })
    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)

/** Prefers the on-device recognizer. The other one may send the audio to its vendor. */
private suspend fun recognize(context: Context, intent: Intent, timeoutMillis: Long): String =
    withContext(Dispatchers.Main) {
        val recognizer = when {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context) -> SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            SpeechRecognizer.isRecognitionAvailable(context) -> SpeechRecognizer.createSpeechRecognizer(context)
            else -> throw IOException("This phone has no speech recognition. Install \"Speech Recognition & Synthesis\" or use a Whisper server.")
        }
        try {
            withTimeoutOrNull(timeoutMillis) {
                suspendCancellableCoroutine { continuation ->
                    recognizer.setRecognitionListener(ResultListener(continuation))
                    recognizer.startListening(intent)
                }
            } ?: throw IOException("Speech recognition took too long")
        } finally {
            recognizer.destroy()
        }
    }

private class ResultListener(private val continuation: CancellableContinuation<String>) : RecognitionListener {
    override fun onResults(results: Bundle) {
        val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        if (continuation.isActive) continuation.resume(text)
    }

    override fun onError(error: Int) {
        if (!continuation.isActive) return
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> continuation.resume("")
            else -> continuation.resumeWithException(IOException(explain(error)))
        }
    }

    private fun explain(error: Int) = when (error) {
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "The language isn't installed. Download it in the phone's speech recognition settings."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Speech recognition has no microphone permission"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition has no connection"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognition is busy"
        else -> "Speech recognition failed (code $error)"
    }

    override fun onReadyForSpeech(params: Bundle?) = Unit
    override fun onBeginningOfSpeech() = Unit
    override fun onRmsChanged(rmsdB: Float) = Unit
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onEndOfSpeech() = Unit
    override fun onPartialResults(partialResults: Bundle?) = Unit
    override fun onEvent(eventType: Int, params: Bundle?) = Unit
}

/** Feeds our own recording to the recognizer, so the chosen microphone is respected. */
class AndroidClipTranscriber(private val context: Context) : ClipTranscriber {
    override suspend fun transcribe(clip: PcmClip, languageTag: String): String = coroutineScope {
        val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
        val writer = launch(Dispatchers.IO) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { it.write(clip.toBytes()) }
            } catch (_: IOException) {
                // The recognizer had heard enough and closed its end.
            }
        }
        val intent = recognizerIntent(languageTag)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readEnd)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, clip.sampleRate)
        try {
            recognize(context, intent, timeoutMillis = 20_000 + clip.durationMillis)
        } finally {
            // Also unblocks the writer if the recognizer never read anything.
            readEnd.close()
            writer.cancel()
        }
    }

    private fun PcmClip.toBytes(): ByteArray {
        val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asShortBuffer().put(samples)
        return buffer.array()
    }
}

/** The recognizer records by itself. The microphone can't be chosen here; Android decides. */
class AndroidLiveSpeechToText(private val context: Context) : SpeechToText {
    override suspend fun listen(languageTag: String): String = recognize(context, recognizerIntent(languageTag), 30_000)
}

/**
 * Android's TTS can't be told which speaker to use. So it writes a file, and we play that on the
 * chosen output.
 */
class AndroidTextToSpeech(
    private val context: Context,
    private val router: AndroidAudioRouter,
    private val routeKey: () -> String?,
) : TextToSpeech {
    private val mutex = Mutex()
    private var engine: AndroidTts? = null

    override suspend fun speak(text: String, languageTag: String) = mutex.withLock {
        val tts = engine ?: start().also { engine = it }
        val locale = if (languageTag.isBlank()) Locale.getDefault() else Locale.forLanguageTag(languageTag)
        if (tts.setLanguage(locale) < AndroidTts.LANG_AVAILABLE) {
            throw IOException("No voice for ${locale.displayLanguage} is installed")
        }
        split(text, AndroidTts.getMaxSpeechInputLength() - 1).forEach { part ->
            val file = File.createTempFile("speech", ".wav", context.cacheDir)
            try {
                synthesize(tts, part, file)
                play(file)
            } finally {
                file.delete()
            }
        }
    }

    private suspend fun start(): AndroidTts = withContext(Dispatchers.Main) {
        lateinit var tts: AndroidTts
        val status = withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine { continuation ->
                tts = AndroidTts(context, OnInitListener { if (continuation.isActive) continuation.resume(it) })
            }
        }
        if (status != AndroidTts.SUCCESS) {
            tts.shutdown()
            throw IOException("Text-to-speech isn't available on this phone")
        }
        tts
    }

    private suspend fun synthesize(tts: AndroidTts, text: String, file: File) {
        val id = UUID.randomUUID().toString()
        withTimeoutOrNull(60_000) {
            suspendCancellableCoroutine<Unit> { continuation ->
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String) = Unit
                    override fun onDone(utteranceId: String) {
                        if (utteranceId == id && continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onError(utteranceId: String, errorCode: Int) {
                        if (utteranceId == id && continuation.isActive) {
                            continuation.resumeWithException(IOException("Text-to-speech failed (code $errorCode)"))
                        }
                    }

                    @Deprecated("Replaced by the version with an error code")
                    override fun onError(utteranceId: String) = onError(utteranceId, AndroidTts.ERROR)
                })
                continuation.invokeOnCancellation { tts.stop() }
                if (tts.synthesizeToFile(text, Bundle(), file, id) != AndroidTts.SUCCESS && continuation.isActive) {
                    continuation.resumeWithException(IOException("Text-to-speech refused the text"))
                }
            }
        } ?: throw IOException("Text-to-speech took too long")
    }

    private suspend fun play(file: File) {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        router.withFocus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, attributes) {
            val player = MediaPlayer()
            try {
                withContext(Dispatchers.IO) {
                    player.setAudioAttributes(attributes)
                    player.setDataSource(file.path)
                    player.prepare()
                }
                router.outputDevice(routeKey())?.let(player::setPreferredDevice)
                suspendCancellableCoroutine<Unit> { continuation ->
                    player.setOnCompletionListener { if (continuation.isActive) continuation.resume(Unit) }
                    player.setOnErrorListener { _, what, _ ->
                        if (continuation.isActive) continuation.resumeWithException(IOException("Playback failed (code $what)"))
                        true
                    }
                    player.start()
                }
            } finally {
                player.release()
            }
        }
    }

    private fun split(text: String, limit: Int): List<String> {
        val parts = mutableListOf<String>()
        var rest = text.trim()
        while (rest.length > limit) {
            val end = rest.lastIndexOfAny(charArrayOf('.', '!', '?', '\n', ' '), limit - 1).takeIf { it > 0 } ?: (limit - 1)
            parts += rest.substring(0, end + 1)
            rest = rest.substring(end + 1).trim()
        }
        if (rest.isNotEmpty()) parts += rest
        return parts
    }
}
