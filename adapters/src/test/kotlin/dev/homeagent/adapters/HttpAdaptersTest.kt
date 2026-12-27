package dev.homeagent.adapters

import dev.homeagent.adapters.calendar.CalDavCalendar
import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.isLocal
import dev.homeagent.adapters.messaging.WhatsAppSender
import dev.homeagent.adapters.openrouter.OpenRouterClient
import dev.homeagent.adapters.power.PlugFactory
import dev.homeagent.adapters.voice.WhisperTranscriber
import dev.homeagent.adapters.weather.OpenMeteoWeather
import dev.homeagent.core.calendar.CalendarEvent
import dev.homeagent.core.llm.ChatMessages
import dev.homeagent.core.llm.LlmException
import dev.homeagent.core.power.PlugConfig
import dev.homeagent.core.power.PlugType
import dev.homeagent.core.settings.LlmSettings
import dev.homeagent.core.settings.MessagingSettings
import dev.homeagent.core.settings.WhatsAppMode
import dev.homeagent.core.voice.PcmClip
import java.io.IOException
import java.net.InetAddress
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HttpAdaptersTest {
    private val server = MockWebServer()
    private val http = Http.client()
    private val base get() = server.url("/").toString().trimEnd('/')

    @Before fun start() = server.start()
    @After fun stop() = server.close()

    private fun answer(body: String, code: Int = 200) = server.enqueue(MockResponse(code = code, body = body))
    private fun RecordedRequest.text() = body?.utf8().orEmpty()
    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

    // OpenRouter

    private fun openRouter() = OpenRouterClient(http, { "sk-or-test" }, base, retryDelayMillis = 1)
    private fun ask(settings: LlmSettings = LlmSettings()) = runBlocking {
        openRouter().complete(settings, listOf(ChatMessages.user("...")), JsonArray(emptyList()))
    }

    @Test fun `request has the documented shape`() {
        answer("""{"choices":[{"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}]}""")
        ask()
        val request = server.takeRequest()
        assertEquals("/chat/completions", request.url.encodedPath)
        assertEquals("Bearer sk-or-test", request.headers["Authorization"])
        assertEquals(
            json(
                """{"model":"deepseek/deepseek-v4.1-flash-1214","messages":[{"role":"user","content":"..."}],
                "reasoning":{"enabled":true},"provider":{"only":["morph/fp8"],"allow_fallbacks":false}}""",
            ),
            json(request.text()),
        )
    }

    @Test fun `an empty provider list is left out`() {
        answer("""{"choices":[{"message":{"role":"assistant","content":"hi"}}]}""")
        ask(LlmSettings(providerOnly = emptyList(), allowFallbacks = true, reasoningEnabled = false))
        val body = json(server.takeRequest().text())
        assertEquals(json("""{"allow_fallbacks":true}"""), body["provider"])
        assertEquals(json("""{"enabled":false}"""), body["reasoning"])
    }

    @Test fun `the message comes back untouched`() {
        val message = """{"role":"assistant","content":null,"reasoning_details":[{"type":"reasoning.text","text":"a\"b","index":0,"x":1.0}],"tool_calls":[{"id":"1","type":"function","function":{"name":"get_time","arguments":"{}"}}]}"""
        answer("""{"choices":[{"message":$message,"finish_reason":"tool_calls"}]}""")
        val reply = ask()
        assertEquals(message, reply.raw.toString())
        assertEquals(1, reply.reasoningDetails?.size)
        assertEquals("get_time", reply.toolCalls.single().name)
    }

    @Test fun `overload is retried and errors with status 200 are found`() {
        answer("{}", 503)
        answer("""{"error":{"code":429,"message":"slow down"}}""", 429)
        answer("""{"choices":[{"message":{"role":"assistant","content":"hi"}}]}""")
        assertEquals("hi", ask().text)

        answer("""{"error":{"code":404,"message":"No allowed providers"}}""")
        val error = assertThrows(LlmException::class.java) { ask() }
        assertEquals(404, error.status)
        assertTrue("No allowed providers" in error.message!!)

        answer("<html>", 500)
        assertThrows(LlmException::class.java) { ask() }
    }

    // Cleartext rule

    @Test fun `only local addresses count as local`() {
        listOf("192.168.1.5", "10.0.0.1", "172.16.0.1", "127.0.0.1", "169.254.1.1", "fd00::1", "fe80::1", "100.64.0.1")
            .forEach { assertTrue(it, isLocal(InetAddress.getByName(it))) }
        listOf("8.8.8.8", "172.32.0.1", "100.128.0.1", "2001:db8::1", "193.168.1.1")
            .forEach { assertFalse(it, isLocal(InetAddress.getByName(it))) }
    }

    // Plugs

    private fun switch(config: PlugConfig, on: Boolean) = runBlocking {
        PlugFactory(http) { "secret" }.create(config)!!.setPower(on)
    }

    @Test fun `shelly plugs are switched and checked`() {
        answer("""{"ison":true}""")
        switch(PlugConfig(PlugType.SHELLY_GEN1, base), true)
        assertEquals("/relay/0?turn=on", server.takeRequest().target)

        answer("""{"was_on":true}""")
        answer("""{"id":0,"output":false}""")
        switch(PlugConfig(PlugType.SHELLY_GEN2, base, channel = 1), false)
        assertEquals("/rpc/Switch.Set?id=1&on=false", server.takeRequest().target)
        assertEquals("/rpc/Switch.GetStatus?id=1", server.takeRequest().target)

        answer("""{"ison":false}""")
        assertThrows(IOException::class.java) { switch(PlugConfig(PlugType.SHELLY_GEN1, base), true) }
    }

    @Test fun `home assistant and generic plugs`() {
        answer("[]")
        switch(PlugConfig(PlugType.HOME_ASSISTANT, base, entityId = "switch.charger"), true)
        with(server.takeRequest()) {
            assertEquals("/api/services/homeassistant/turn_on", target)
            assertEquals("Bearer secret", headers["Authorization"])
            assertEquals("""{"entity_id":"switch.charger"}""", text())
        }
        answer("")
        switch(PlugConfig(PlugType.GENERIC_HTTP, "$base/on", "$base/off", usePost = false), false)
        with(server.takeRequest()) {
            assertEquals("GET", method)
            assertEquals("/off", target)
        }
        assertThrows(IOException::class.java) { switch(PlugConfig(PlugType.HOME_ASSISTANT, base, entityId = "x"), true) }
        answer("denied", 401)
        assertThrows(IOException::class.java) { switch(PlugConfig(PlugType.HOME_ASSISTANT, base, entityId = "switch.a"), true) }
    }

    // WhatsApp

    @Test fun `whatsapp uses a template only when one is set`() = runBlocking {
        var settings = MessagingSettings(whatsAppMode = WhatsAppMode.CLOUD_API, whatsAppPhoneNumberId = "42")
        val sender = WhatsAppSender(http, { settings }, { "token" }, base)
        answer("{}")
        sender.send("+4915123456789", "hi")
        with(server.takeRequest()) {
            assertEquals("/v27.0/42/messages", target)
            assertEquals(
                json("""{"messaging_product":"whatsapp","to":"4915123456789","type":"text","text":{"body":"hi"}}"""),
                json(text()),
            )
        }
        settings = settings.copy(whatsAppTemplate = "reminder")
        answer("{}")
        sender.send("+4915123456789", "line one\nline two")
        val body = server.takeRequest().text()
        assertTrue("\"name\":\"reminder\"" in body && "line one line two" in body)

        settings = MessagingSettings(whatsAppMode = WhatsAppMode.BRIDGE, whatsAppBridgeUrl = "$base/send")
        answer("{}")
        sender.send("+4915123456789", "hi")
        assertEquals("""{"to":"+4915123456789","text":"hi"}""", server.takeRequest().text())
    }

    // Weather, with a recorded answer

    @Test fun `weather is read`() = runBlocking {
        answer("""{"results":[{"name":"Berlin","country":"Germany","latitude":52.52437,"longitude":13.41053}]}""")
        val forecast = """{"current":{"temperature_2m":7.7,"weather_code":2,"wind_speed_10m":15.2},"daily":{"time":["2026-12-27","2026-12-28"],
            "weather_code":[61,80],"temperature_2m_max":[9.1,8.8],"temperature_2m_min":[3.8,null],"precipitation_probability_max":[10,100]}}"""
        answer(forecast)
        answer(forecast)
        val weather = OpenMeteoWeather(http, base, base)
        val report = weather.report("Berlin", 2)
        assertEquals("Berlin, Germany", report.place)
        assertEquals("partly cloudy", report.condition)
        assertEquals("light rain", report.days.single().condition)
        weather.report("berlin", 2)
        assertEquals(3, server.requestCount) // the place is looked up once
        answer("""{"generationtime_ms":0.1}""")
        assertThrows(IOException::class.java) { runBlocking { weather.report("Nowhere", 1) } }
        Unit
    }

    // Calendar

    @Test fun `caldav events are written and read back`() = runBlocking {
        val calendar = CalDavCalendar(http, { "$base/cal/" }, { "me" }, { "pässword" }, { ZoneId.of("Europe/Berlin") })
        val event = CalendarEvent(
            "Zahnarzt; Dr. Müller, " + "sehr langer Titel ".repeat(6).trim(),
            Instant.parse("2026-12-28T09:00:00Z"),
            Instant.parse("2026-12-28T10:00:00Z"),
            notes = "line 1\nline 2 \\ end",
        )
        server.enqueue(MockResponse(code = 201))
        val uid = calendar.create(event)
        val put = server.takeRequest()
        assertEquals("/cal/$uid.ics", put.target)
        val ics = put.text()
        assertTrue(ics.split("\r\n").all { it.toByteArray().size <= 75 })

        val xml = ics.replace("&", "&amp;").replace("<", "&lt;").replace("\r", "&#13;")
        val german = "BEGIN:VEVENT&#13;\nDTSTART;TZID=Europe/Berlin:20261228T200000&#13;\nSUMMARY:Kino&#13;\n" +
            "BEGIN:VALARM&#13;\nDESCRIPTION:alarm&#13;\nEND:VALARM&#13;\nEND:VEVENT&#13;\n"
        answer("<multistatus>$xml$german</multistatus>", 207)
        val events = calendar.list(Instant.parse("2026-12-28T00:00:00Z"), Instant.parse("2026-12-29T00:00:00Z"))
        assertEquals("REPORT", server.takeRequest().method)
        assertEquals(event, events[0])
        assertEquals(Instant.parse("2026-12-28T19:00:00Z"), events[1].start)
        assertEquals("", events[1].notes)
    }

    // Speech

    @Test fun `whisper gets a wav file and the short language code`() = runBlocking {
        answer("""{"text":" Licht an "}""")
        val whisper = WhisperTranscriber(http, { "$base/v1" }, { "whisper-1" }, { null })
        assertEquals("Licht an", whisper.transcribe(PcmClip(ShortArray(160), 16_000), "de-DE"))
        val request = server.takeRequest()
        assertEquals("/v1/audio/transcriptions", request.target)
        val body = request.body!!.string(Charsets.ISO_8859_1)
        assertTrue("RIFF" in body && "name=\"language\"" in body && "\r\n\r\nde\r\n" in body)
        assertEquals(null, request.headers["Authorization"])
    }
}
