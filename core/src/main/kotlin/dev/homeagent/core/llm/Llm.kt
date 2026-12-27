package dev.homeagent.core.llm

import dev.homeagent.core.settings.LlmSettings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

data class ToolCall(val id: String, val name: String, val arguments: String)

/**
 * One assistant turn. [raw] is the message object exactly as the API returned it and is what gets
 * replayed. Parsing it into a typed class and back would drop fields we don't know about and break
 * `reasoning_details`, whose blocks must come back unmodified and in order.
 */
class AssistantMessage(val raw: JsonObject, val finishReason: String?) {
    val text: String = (raw["content"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val reasoningDetails: JsonArray? = raw["reasoning_details"] as? JsonArray
    val toolCalls: List<ToolCall> = (raw["tool_calls"] as? JsonArray).orEmpty().map { element ->
        val call = element.jsonObject
        val function = call.getValue("function").jsonObject
        ToolCall(
            id = call.getValue("id").jsonPrimitive.content,
            name = function.getValue("name").jsonPrimitive.content,
            arguments = (function["arguments"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        )
    }
}

class LlmException(message: String, val status: Int? = null, cause: Throwable? = null) : Exception(message, cause)

data class LlmModel(val id: String, val name: String, val supportsTools: Boolean, val supportsReasoning: Boolean)

interface LlmClient {
    suspend fun complete(settings: LlmSettings, messages: List<JsonObject>, tools: JsonArray): AssistantMessage
    suspend fun models(): List<LlmModel>
}

object ChatMessages {
    fun system(text: String) = simple("system", text)
    fun user(text: String) = simple("user", text)

    fun toolResult(callId: String, result: JsonElement) = buildJsonObject {
        put("role", "tool")
        put("tool_call_id", callId)
        put("content", result.toString())
    }

    private fun simple(role: String, text: String) = buildJsonObject {
        put("role", role)
        put("content", text)
    }

    fun requestBody(settings: LlmSettings, messages: List<JsonObject>, tools: JsonArray): JsonObject = buildJsonObject {
        put("model", settings.model)
        put("messages", JsonArray(messages))
        putJsonObject("reasoning") { put("enabled", settings.reasoningEnabled) }
        putJsonObject("provider") {
            if (settings.providerOnly.isNotEmpty()) {
                putJsonArray("only") { settings.providerOnly.forEach { add(JsonPrimitive(it)) } }
            }
            put("allow_fallbacks", settings.allowFallbacks)
        }
        if (tools.isNotEmpty()) put("tools", tools)
    }
}

internal fun toolDefinitions(tools: Collection<dev.homeagent.core.tools.Tool>): JsonArray = buildJsonArray {
    tools.forEach { tool ->
        add(
            buildJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("parameters", tool.parameters)
                }
            },
        )
    }
}
