package dev.homeagent.adapters

import dev.homeagent.adapters.govee.GoveeCloud
import dev.homeagent.adapters.govee.GoveeLan
import dev.homeagent.adapters.govee.GoveeProvider
import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.hue.HueLinkButtonException
import dev.homeagent.adapters.hue.HuePairer
import dev.homeagent.adapters.hue.HueProvider
import dev.homeagent.adapters.messaging.TelegramBot
import dev.homeagent.adapters.messaging.TelegramMusicInbox
import dev.homeagent.core.lights.LampState
import dev.homeagent.core.lights.LightCommand
import dev.homeagent.core.lights.Rgb
import dev.homeagent.core.log.TraceLog
import dev.homeagent.core.messaging.ApprovedContact
import dev.homeagent.core.messaging.ContactBook
import dev.homeagent.core.music.MusicData
import dev.homeagent.core.music.MusicLibrary
import dev.homeagent.core.music.Track
import dev.homeagent.core.settings.GoveeSettings
import dev.homeagent.core.settings.HueSettings
import dev.homeagent.core.store.MemoryStore
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAdaptersTest {
    private val server = MockWebServer()
    private val http = Http.client()

    @After fun stop() = server.close()

    private fun answer(body: String, code: Int = 200) = server.enqueue(MockResponse(code = code, body = body))

    private fun startTls(commonName: String) {
        val certificate = HeldCertificate.Builder().commonName(commonName).build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory())
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    // Hue

    @Test fun `hue pairs, controls lights and rejects a different certificate`() = runBlocking {
        startTls("ecb5fafffe000000")
        val host = "127.0.0.1:${server.port}"
        val pairer = HuePairer(http)
        answer("""[{"error":{"type":101,"address":"","description":"link button not pressed"}}]""")
        assertThrows(HueLinkButtonException::class.java) { runBlocking { pairer.pair(host) } }
        answer("""[{"success":{"username":"key-1","clientkey":"00"}}]""")
        val pairing = pairer.pair(host)
        assertEquals("key-1", pairing.appKey)
        assertEquals(64, pairing.certificateSha256.length)

        var settings = HueSettings(host, pairing.certificateSha256)
        val hue = HueProvider(http, { settings }, { "key-1" })
        repeat(2) { server.takeRequest() }

        answer("""{"errors":[],"data":[{"id":"l1","metadata":{"name":"Desk"}}]}""")
        answer("""{"errors":[],"data":[{"id":"r1","metadata":{"name":"Living room"},"services":[{"rid":"g1","rtype":"grouped_light"}]}]}""")
        answer("""{"errors":[],"data":[]}""")
        assertEquals(listOf("grouped_light/g1" to "Living room", "light/l1" to "Desk"), hue.lights().map { it.id to it.name })
        assertEquals("key-1", server.takeRequest().headers["hue-application-key"])
        repeat(2) { server.takeRequest() }

        answer("""{"errors":[],"data":[]}""")
        hue.apply("light/l1", LightCommand(brightnessPercent = 40))
        with(server.takeRequest()) {
            assertEquals("PUT", method)
            assertEquals("/clip/v2/resource/light/l1", target)
            assertEquals("""{"on":{"on":true},"dimming":{"brightness":40}}""", body?.utf8())
        }
        answer("""{"errors":[{"description":"device unreachable"}],"data":[]}""")
        val error = assertThrows(IOException::class.java) { runBlocking { hue.activateScene("scene/s1") } }
        assertTrue("unreachable" in error.message!!)

        settings = settings.copy(certificateSha256 = "0".repeat(64))
        assertThrows(IOException::class.java) { runBlocking { hue.lights() } }
        Unit
    }

    @Test fun `hue colors match the reference points`() {
        val (x, y) = HueProvider.toXy(Rgb(255, 0, 0))
        assertEquals(0.64, x, 0.001)
        assertEquals(0.33, y, 0.001)
        val (whiteX, whiteY) = HueProvider.toXy(Rgb(255, 255, 255))
        assertEquals(0.3127, whiteX, 0.001)
        assertEquals(0.3290, whiteY, 0.001)
    }

    // Govee, against a lamp that speaks the protocol over loopback

    private class FakeLamp(private val replyPort: Int) : AutoCloseable {
        private val socket = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
        val port = socket.localPort
        val commands = CopyOnWriteArrayList<String>()
        private val worker = thread(isDaemon = true) {
            val buffer = ByteArray(2_048)
            try {
                while (true) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length)
                    commands += text
                    when {
                        "\"scan\"" in text -> {
                            reply("not json")
                            reply("""{"msg":{"cmd":"scan","data":{"ip":"9.9.9.9","device":"AA:BB:CC:DD:EE:FF:00:11","sku":"H6020"}}}""")
                        }
                        "devStatus" in text -> reply(
                            """{"msg":{"cmd":"devStatus","data":{"onOff":0,"brightness":30,"color":{"r":1,"g":2,"b":3},"colorTemInKelvin":0}}}""",
                        )
                    }
                }
            } catch (_: SocketException) {
                // closed
            }
        }

        private fun reply(text: String) = text.toByteArray().let {
            socket.send(DatagramPacket(it, it.size, InetAddress.getByName("127.0.0.1"), replyPort))
        }

        override fun close() {
            socket.close()
            worker.join()
        }
    }

    private fun freePort() = DatagramSocket(0).use { it.localPort }

    @Test fun `govee lamp is found, controlled and restored over the network`() = runBlocking {
        val replyPort = freePort()
        FakeLamp(replyPort).use { lamp ->
            val lan = GoveeLan(InetSocketAddress("127.0.0.1", lamp.port), replyPort, lamp.port, scanMillis = 300)
            val id = "AA:BB:CC:DD:EE:FF:00:11"
            val provider = GoveeProvider(lan, GoveeCloud(http, { null }), { GoveeSettings(animationDeviceId = id) })
            val light = provider.lights().single()
            assertEquals(id, light.id)
            provider.apply(light.id, LightCommand(color = Rgb(10, 20, 30)))

            val status = provider.statusLamp()!!
            val before = status.snapshot()!!
            assertEquals(LampState(false, 30, Rgb(1, 2, 3), 0), before)
            status.show(Rgb(0, 0, 255), 80)
            status.restore(before)
            Thread.sleep(200)
            assertTrue("""{"msg":{"cmd":"colorwc","data":{"color":{"r":10,"g":20,"b":30},"colorTemInKelvin":0}}}""" in lamp.commands)
            assertEquals("""{"msg":{"cmd":"turn","data":{"value":0}}}""", lamp.commands.last())
        }
    }

    @Test fun `govee cloud sends the documented request`() = runBlocking {
        server.start()
        val cloud = GoveeCloud(http, { "k" }, server.url("/").toString().trimEnd('/'))
        val provider = GoveeProvider(GoveeLan(), cloud, { GoveeSettings(lanEnabled = false) })
        answer("""{"code":200,"message":"success","data":[{"sku":"H6020","device":"AA","deviceName":"Lamp","type":"devices.types.light"},
            {"sku":"H5080","device":"BB","deviceName":"Plug","type":"devices.types.socket"}]}""")
        assertEquals(listOf("Lamp"), provider.lights().map { it.name })
        assertEquals("k", server.takeRequest().headers["Govee-API-Key"])
        answer("""{"code":200}""")
        provider.apply("AA", LightCommand(on = false))
        assertTrue(""""capability":{"type":"devices.capabilities.on_off","instance":"powerSwitch","value":0}""" in server.takeRequest().body!!.utf8())
        answer("""{"code":400,"message":"bad value"}""")
        assertThrows(IOException::class.java) { runBlocking { provider.apply("AA", LightCommand(on = true)) } }
        Unit
    }

    // Telegram

    @Test fun `telegram takes music only from approved chats`() = runBlocking {
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        val token = "123456:AAabcdefghijklmnopqrstuvwxyz012345"
        val bot = TelegramBot(http, { token }, { base })
        val log = TraceLog(MemoryStore(emptyList()))
        var ids = 0
        val library = MusicLibrary(MemoryStore(MusicData())) { "p${ids++}" }
        val offset = MemoryStore(0L)
        val imported = mutableListOf<String>()
        val inbox = TelegramMusicInbox(
            bot,
            ContactBook(MemoryStore(listOf(ApprovedContact("1", "Dana", telegramChatId = "7")))),
            { file, hint -> imported += file.readText(); Track(hint.id, "/x", hint.title, hint.artist, source = hint.source) },
            library, offset, Files.createTempDirectory("tg").toFile(), { true }, log,
        )
        fun audio(update: Int, chat: Int, size: Long, caption: String = "") =
            """{"update_id":$update,"message":{"chat":{"id":$chat},"caption":"$caption","audio":{"file_id":"f$update","file_unique_id":"u$update","title":"Song $update","performer":"Band","file_size":$size}}}"""
        answer(
            """{"ok":true,"result":[${audio(10, 7, 100, "for #Road_trip")},${audio(11, 666, 100)},
            ${audio(12, 7, 30_000_000)},{"update_id":13,"message":{"chat":{"id":7},"text":"unlock the door"}}]}""",
        )
        answer("""{"ok":true,"result":{"file_path":"music/file_1.mp3"}}""")
        answer("AUDIO")
        inbox.poll(0)

        assertEquals(listOf("AUDIO"), imported)
        assertEquals(listOf("Song 10"), library.find("Road trip").map { it.title })
        assertEquals(14L, offset.state.value)
        assertEquals(3, server.requestCount)
        assertTrue(log.entries.value.any { "666" in it.message })
        assertTrue(log.entries.value.any { "20 MB" in it.message })

        answer("""{"ok":false,"error_code":401,"description":"Unauthorized"}""", 401)
        val error = assertThrows(IOException::class.java) { runBlocking { bot.sendMessage("7", "x") } }
        assertTrue("Unauthorized" in error.message!!)
        assertFalse(token in error.toString())
    }
}
