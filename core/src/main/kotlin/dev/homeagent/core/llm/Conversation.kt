package dev.homeagent.core.llm

import dev.homeagent.core.log.TraceLog
import dev.homeagent.core.settings.LlmSettings
import dev.homeagent.core.tools.Tool
import dev.homeagent.core.tools.ToolInputException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A running conversation with the tool loop.
 *
 * History is committed only when a turn has finished. A failed or cancelled turn leaves no
 * assistant message whose tool calls were never answered, which the API would reject.
 */
class Conversation(
    private val client: LlmClient,
    private val settings: () -> LlmSettings,
    private val systemPrompt: () -> String,
    tools: List<Tool>,
    private val log: TraceLog,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxRounds: Int = 8,
    private val maxTurns: Int = 12,
    private val idleResetMillis: Long = 15 * 60_000,
) {
    private val toolsByName = tools.associateBy { it.name }
    private val definitions = toolDefinitions(tools)
    private val mutex = Mutex()

    /** One list per user turn, so trimming never separates a tool call from its result. */
    private val turns = ArrayDeque<List<JsonObject>>()
    private var historyModel: String? = null
    private var lastUsedMillis = 0L

    suspend fun reset() = mutex.withLock { turns.clear() }

    suspend fun ask(text: String): String = mutex.withLock {
        val config = settings()
        // Reasoning blocks can be signed or encrypted for one model, so they don't move to another.
        if (config.model != historyModel || now() - lastUsedMillis > idleResetMillis) turns.clear()
        historyModel = config.model
        lastUsedMillis = now()

        val turn = mutableListOf(ChatMessages.user(text))
        repeat(maxRounds) {
            val messages = listOf(ChatMessages.system(systemPrompt())) + turns.flatten() + turn
            val reply = client.complete(config, messages, definitions)
            turn += reply.raw
            if (reply.toolCalls.isEmpty()) {
                if (reply.text.isBlank()) throw LlmException(emptyReplyReason(reply.finishReason))
                turns.addLast(turn)
                while (turns.size > maxTurns) turns.removeFirst()
                lastUsedMillis = now()
                return@withLock reply.text.trim()
            }
            // One after the other: some tools wait for a confirmation on screen.
            reply.toolCalls.forEach { call -> turn += ChatMessages.toolResult(call.id, run(call)) }
        }
        throw LlmException("Stopped after $maxRounds rounds of tool calls without an answer")
    }

    private fun emptyReplyReason(finishReason: String?) = when (finishReason) {
        "length" -> "The model used its whole output limit for reasoning. Turn reasoning off or pick another model."
        else -> "The model returned an empty answer (${finishReason ?: "no reason given"})"
    }

    private suspend fun run(call: ToolCall): JsonElement {
        val result = try {
            val tool = toolsByName[call.name] ?: throw ToolInputException("Unknown tool ${call.name}")
            tool.execute(parseArguments(call.arguments))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(call.name, e)
            buildJsonObject { put("error", TraceLog.redact(TraceLog.describe(e))) }
        }
        log.tool(call.name, "${call.arguments.ifBlank { "{}" }} -> $result")
        return result
    }

    private fun parseArguments(arguments: String): JsonObject {
        if (arguments.isBlank()) return JsonObject(emptyMap())
        val parsed = try {
            Json.parseToJsonElement(arguments)
        } catch (e: SerializationException) {
            throw ToolInputException("The arguments are not valid JSON", e)
        }
        return parsed as? JsonObject ?: throw ToolInputException("The arguments must be a JSON object")
    }
}
