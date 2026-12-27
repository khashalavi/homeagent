package dev.homeagent.app.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import dev.homeagent.core.voice.EndpointDetector
import dev.homeagent.core.voice.PcmClip
import dev.homeagent.core.voice.UtteranceRecorder
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Records one utterance from the chosen input. The lock keeps the wake loop and push-to-talk apart. */
class MicRecorder(
    private val context: Context,
    private val router: AndroidAudioRouter,
    private val routeKey: () -> String?,
) {
    private val microphone = Mutex()

    /** Push-to-talk: pauses other audio and may use a Bluetooth microphone. */
    val forCommands = UtteranceRecorder { startTimeout ->
        microphone.withLock {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val device = router.inputDevice(routeKey())
            router.withFocus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE, attributes) {
                router.withInputLink(device) { capture(startTimeout, useBluetooth = true) }
            }
        }
    }

    /**
     * Wake phrase: leaves other audio alone and never uses Bluetooth, because an open microphone
     * link would hold the speaker in call quality and drain both batteries.
     */
    val forWakePhrase = UtteranceRecorder { startTimeout ->
        microphone.withLock { capture(startTimeout, useBluetooth = false) }
    }

    private suspend fun capture(startTimeoutMillis: Long?, useBluetooth: Boolean): PcmClip? = withContext(Dispatchers.IO) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("The microphone permission is missing")
        }
        val chosen = router.inputDevice(routeKey())
        val bluetooth = router.isBluetooth(chosen)
        val device = if (bluetooth && !useBluetooth) router.inputDevice(null) else chosen
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = if (bluetooth && useBluetooth) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val record = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minimum, FRAME_SAMPLES * 2 * 8))
            .build()
        try {
            if (record.state != AudioRecord.STATE_INITIALIZED) throw IOException("The microphone couldn't be opened")
            device?.let(record::setPreferredDevice)
            record.startRecording()
            readUtterance(record, startTimeoutMillis)
        } finally {
            record.release()
        }
    }

    private suspend fun readUtterance(record: AudioRecord, startTimeoutMillis: Long?): PcmClip? = withContext(Dispatchers.IO) {
        val detector = EndpointDetector(FRAME_MILLIS)
        // Speech is recognized a moment after it begins, so the frames just before it are kept.
        val leadIn = ArrayDeque<ShortArray>()
        val speech = mutableListOf<ShortArray>()
        var waited = 0L
        while (detector.state != EndpointDetector.State.FINISHED) {
            ensureActive()
            val frame = ShortArray(FRAME_SAMPLES)
            val count = record.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
            if (count < 0) throw IOException("The microphone stopped (code $count)")
            val state = detector.accept(frame, count)
            if (state == EndpointDetector.State.WAITING) {
                leadIn.addLast(frame)
                if (leadIn.size > LEAD_IN_FRAMES) leadIn.removeFirst()
                waited += FRAME_MILLIS
                if (startTimeoutMillis != null && waited >= startTimeoutMillis) return@withContext null
            } else {
                speech.addAll(leadIn)
                leadIn.clear()
                speech += frame
            }
        }
        val samples = ShortArray(speech.sumOf { it.size })
        speech.forEachIndexed { index, frame -> frame.copyInto(samples, index * FRAME_SAMPLES) }
        PcmClip(samples, SAMPLE_RATE)
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_MILLIS = 30
        const val FRAME_SAMPLES = SAMPLE_RATE / 1_000 * FRAME_MILLIS
        const val LEAD_IN_FRAMES = 14
    }
}
