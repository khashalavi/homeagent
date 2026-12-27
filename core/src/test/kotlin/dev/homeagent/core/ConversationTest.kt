package dev.homeagent.core

import dev.homeagent.core.llm.AssistantMessage
import dev.homeagent.core.llm.Conversation
import dev.homeagent.core.llm.LlmClient
import dev.homeagent.core.llm.LlmException
import dev.homeagent.core.llm.LlmModel
import dev.homeagent.core.settings.LlmSettings
import dev.homeagent.core.tools.FunctionTool
import dev.homeagent.core.tools.ToolInputException
import dev.homeagent.core.tools.ok
import dev.homeagent.core.tools.requireText
import dev.homeagent.core.tools.schema
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTest {
    private class ScriptedClient(vararg replies: String) : LlmClient {
        val replies = ArrayDeque(replies.toList())
        val requests = mutableListOf<List<JsonObject>>()
        override suspend fun complete(settings: LlmSettings, messages: List<JsonObject>, tools: JsonArray): AssistantMessage {
            requests += messages
            val next = replies.removeFirst()
            if (next == "FAIL") throw LlmException("down")
            return AssistantMessage(Json.parseToJsonElement(next).jsonObject, "stop")
        }
        override suspend fun models() = emptyList<LlmModel>()
    }

    private val echo = FunctionTool("echo", "", schema { string("text", "", required = true) }) { args ->
        ok { put("text", args.requireText("text")) }
    }
    private val broken = FunctionTool("broken", "", schema()) { throw ToolInputException("no such lamp") }

    private fun call(id: String, name: String, arguments: String) =
        """{"id":"$id","type":"function","function":{"name":"$name","arguments":${Json.encodeToString(arguments)}}}"""

    private var settings = LlmSettings()
    private var time = 0L
    private fun conversation(client: LlmClient, maxTurns: Int = 12) = Conversation(
        client, { settings }, { "system" }, listOf(echo, broken), traceLog(), now = { time }, maxTurns = maxTurns,
    )

    private val assistantWithReasoning = """{"role":"assistant","content":null,"refusal":null,"reasoning":"hm",""" +
        """"reasoning_details":[{"type":"reasoning.text","text":"hm ü","signature":"a+/=","id":null,"index":0,"score":1.50},""" +
        """{"type":"reasoning.encrypted","data":"AAA=","format":"unknown-v9","index":1}],""" +
        """"tool_calls":[${call("c1", "echo", """{"text":"hi"}""")}]}"""

    @Test fun `replays the assistant message byte for byte during the loop and in later turns`() = runTest {
        val client = ScriptedClient(assistantWithReasoning, """{"role":"assistant","content":"done"}""", """{"role":"assistant","content":"again"}""")
        val conversation = conversation(client)
        assertEquals("done", conversation.ask("go"))
        assertEquals("again", conversation.ask("more"))

        assertEquals(assistantWithReasoning, client.requests[1][2].toString())
        assertEquals(assistantWithReasoning, client.requests[2][2].toString())
        val toolMessage = client.requests[1][3]
        assertEquals("c1", toolMessage.getValue("tool_call_id").jsonPrimitive.content)
        assertEquals("""{"ok":true,"text":"hi"}""", toolMessage.getValue("content").jsonPrimitive.content)
    }

    @Test fun `every call gets an answer even when it is broken`() = runTest {
        val calls = listOf(call("a", "broken", "{}"), call("b", "missing", ""), call("c", "echo", "{oops"), call("d", "echo", "[1]"))
        val client = ScriptedClient(
            """{"role":"assistant","content":"","tool_calls":[${calls.joinToString(",")}]}""",
            """{"role":"assistant","content":"sorry"}""",
        )
        conversation(client).ask("go")
        val results = client.requests[1].drop(3)
        assertEquals(listOf("a", "b", "c", "d"), results.map { it.getValue("tool_call_id").jsonPrimitive.content })
        assertTrue(results.all { "error" in it.getValue("content").jsonPrimitive.content })
    }

    @Test fun `a failed turn leaves no trace in the history`() = runTest {
        val client = ScriptedClient(assistantWithReasoning, "FAIL", """{"role":"assistant","content":"ok"}""")
        val conversation = conversation(client)
        assertThrows(LlmException::class.java) { kotlinx.coroutines.runBlocking { conversation.ask("one") } }
        conversation.ask("two")
        assertEquals(listOf("system", "user"), client.requests.last().map { it.getValue("role").jsonPrimitive.content })
    }

    @Test fun `history is dropped after a model change and after a long pause`() = runTest {
        val answer = """{"role":"assistant","content":"ok"}"""
        val client = ScriptedClient(answer, answer, answer, answer)
        val conversation = conversation(client)
        conversation.ask("1")
        conversation.ask("2")
        settings = settings.copy(model = "other/model")
        conversation.ask("3")
        time += 16 * 60_000
        conversation.ask("4")
        assertEquals(listOf(2, 4, 2, 2), client.requests.map { it.size })
    }

    @Test fun `trimming removes whole turns`() = runTest {
        val answer = """{"role":"assistant","content":"ok"}"""
        val client = ScriptedClient(assistantWithReasoning, answer, answer, answer, answer)
        val conversation = conversation(client, maxTurns = 2)
        repeat(4) { conversation.ask("q$it") }
        val last = client.requests.last()
        assertEquals("q1", last[1].getValue("content").jsonPrimitive.content)
        assertTrue(last.none { it["role"]?.jsonPrimitive?.content == "tool" })
    }

    @Test fun `an endless tool loop is stopped`() {
        val client = ScriptedClient(*Array(20) { assistantWithReasoning })
        assertThrows(LlmException::class.java) { kotlinx.coroutines.runBlocking { conversation(client).ask("go") } }
        assertEquals(8, client.requests.size)
    }
}
