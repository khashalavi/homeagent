package dev.homeagent.adapters.voice

import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.request
import dev.homeagent.adapters.http.text
import dev.homeagent.core.voice.ClipTranscriber
import dev.homeagent.core.voice.PcmClip
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody

/** Any server with OpenAI's `/audio/transcriptions` endpoint, such as a local faster-whisper. */
class WhisperTranscriber(
    private val http: OkHttpClient,
    private val baseUrl: () -> String,
    private val model: () -> String,
    private val apiKey: () -> String?,
) : ClipTranscriber {
    override suspend fun transcribe(clip: PcmClip, languageTag: String): String {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "speech.wav", clip.toWav().toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", model())
            .addFormDataPart("response_format", "json")
        languageTag.substringBefore('-').takeIf { it.isNotBlank() }?.let { form.addFormDataPart("language", it) }
        val request = request(Http.url(baseUrl(), "/audio/transcriptions")) {
            apiKey()?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") }
            post(form.build())
        }
        return Http.send(http, request).requireSuccess().jsonObject().text("text").orEmpty().trim()
    }
}
