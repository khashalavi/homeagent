package dev.homeagent.adapters.openrouter

import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.HttpResult
import dev.homeagent.adapters.http.request
import dev.homeagent.adapters.http.text
import dev.homeagent.core.llm.AssistantMessage
import dev.homeagent.core.llm.ChatMessages
import dev.homeagent.core.llm.LlmClient
import dev.homeagent.core.llm.LlmException
import dev.homeagent.core.llm.LlmModel
import dev.homeagent.core.settings.LlmSettings
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.OkHttpClient

/**
 * Chat Completions client. It doesn't stream: that way `reasoning_details` arrives as one finished
 * array instead of fragments that would have to be reassembled.
 */
class OpenRouterClient(
    client: OkHttpClient,
    private val apiKey: () -> String?,
    private val baseUrl: String = "https://openrouter.ai/api/v1",
    private val retryDelayMillis: Long = 1_000,
) : LlmClient {
    private val http = client.newBuilder().readTimeout(150, TimeUnit.SECONDS).build()

    override suspend fun complete(
        settings: LlmSettings,
        messages: List<JsonObject>,
        tools: JsonArray,
    ): AssistantMessage {
        val key = apiKey()?.takeIf { it.isNotBlank() } ?: throw LlmException("No OpenRouter key is set")
        val body = Http.jsonBody(ChatMessages.requestBody(settings, messages, tools))
        val request = request("$baseUrl/chat/completions") {
            header("Authorization", "Bearer $key")
            post(body)
        }
        var attempt = 0
        while (true) {
            val result = Http.send(http, request)
            if (result.status in RETRYABLE && attempt < MAX_RETRIES) {
                val wait = result.retryAfterSeconds?.let { it * 1_000 } ?: (retryDelayMillis shl attempt)
                if (wait <= MAX_WAIT_MILLIS) {
                    attempt++
                    delay(wait)
                    continue
                }
            }
            return parse(result)
        }
    }

    override suspend fun models(): List<LlmModel> {
        val data = Http.send(http, request("$baseUrl/models")).requireSuccess().jsonObject()["data"] as? JsonArray
        return data.orEmpty().mapNotNull { element ->
            val model = element as? JsonObject ?: return@mapNotNull null
            val id = model.text("id") ?: return@mapNotNull null
            val supported = (model["supported_parameters"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            LlmModel(id, model.text("name") ?: id, "tools" in supported, "reasoning" in supported)
        }.sortedBy { it.id }
    }

    private fun parse(result: HttpResult): AssistantMessage {
        val json = try {
            result.jsonObject()
        } catch (e: IOException) {
            throw LlmException("OpenRouter answered with HTTP ${result.status}", result.status, e)
        }
        // Errors can also arrive with status 200, at the top level or inside the choice.
        json["error"]?.let { throw apiError(it, result.status) }
        if (!result.isSuccessful) throw LlmException("OpenRouter answered with HTTP ${result.status}", result.status)
        val choice = (json["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw LlmException("OpenRouter returned no choices")
        choice["error"]?.takeIf { it is JsonObject }?.let { throw apiError(it, result.status) }
        val message = choice["message"] as? JsonObject ?: throw LlmException("OpenRouter returned no message")
        return try {
            AssistantMessage(message, choice.text("finish_reason"))
        } catch (e: RuntimeException) {
            throw LlmException("OpenRouter returned a malformed tool call", cause = e)
        }
    }

    private fun apiError(error: JsonElement, status: Int): LlmException {
        val details = error as? JsonObject
        val code = (details?.get("code") as? JsonPrimitive)?.intOrNull ?: status
        val text = details?.text("message") ?: (error as? JsonPrimitive)?.contentOrNull ?: "Unknown error"
        val hint = when (code) {
            401 -> " Check the API key."
            402 -> " The OpenRouter credit is used up."
            404 -> " Check the model name and the provider list."
            else -> ""
        }
        return LlmException("OpenRouter: $text (code $code).$hint", code)
    }

    private companion object {
        val RETRYABLE = setOf(408, 429, 502, 503)
        const val MAX_RETRIES = 2
        const val MAX_WAIT_MILLIS = 10_000L
    }
}
