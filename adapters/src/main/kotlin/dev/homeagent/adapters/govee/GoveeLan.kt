package dev.homeagent.adapters.govee

import dev.homeagent.adapters.http.obj
import dev.homeagent.adapters.http.text
import dev.homeagent.core.lights.LampState
import dev.homeagent.core.lights.LightCommand
import dev.homeagent.core.lights.Rgb
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

data class GoveeLanDevice(val id: String, val sku: String, val address: InetAddress)

/**
 * Govee's LAN protocol: JSON over UDP. Devices listen for scans on a multicast group, always answer
 * to port 4002 and take commands on 4003. Commands are never acknowledged.
 */
class GoveeLan(
    private val scanTarget: InetSocketAddress = InetSocketAddress("239.255.255.250", 4001),
    private val replyPort: Int = 4002,
    private val controlPort: Int = 4003,
    private val scanMillis: Int = 1_500,
    private val now: () -> Long = System::currentTimeMillis,
) {
    // The reply port is fixed, so only one request can be waiting at a time.
    private val mutex = Mutex()
    private var known: List<GoveeLanDevice> = emptyList()
    private var knownAtMillis = 0L

    suspend fun devices(refresh: Boolean = false): List<GoveeLanDevice> = mutex.withLock {
        if (!refresh && known.isNotEmpty() && now() - knownAtMillis < CACHE_MILLIS) return known
        known = scan()
        knownAtMillis = now()
        known
    }

    suspend fun find(id: String): GoveeLanDevice? =
        devices().find { it.id == id } ?: devices(refresh = true).find { it.id == id }

    suspend fun apply(device: GoveeLanDevice, command: LightCommand) {
        command.on?.let { send(device, "turn", buildJsonObject { put("value", if (it) 1 else 0) }) }
        command.color?.let { send(device, "colorwc", colorData(it, kelvin = 0)) }
        command.brightnessPercent?.let { send(device, "brightness", buildJsonObject { put("value", it) }) }
    }

    suspend fun setTemperature(device: GoveeLanDevice, kelvin: Int) =
        send(device, "colorwc", colorData(Rgb(0, 0, 0), kelvin))

    suspend fun status(device: GoveeLanDevice): LampState? = mutex.withLock {
        val request = message("devStatus", JsonObject(emptyMap()))
        val answers = exchange(request, InetSocketAddress(device.address, controlPort), waitMillis = 800, limit = 1)
        val data = answers.firstOrNull { it.first == device.address }?.second?.obj("msg")?.obj("data") ?: return null
        val color = data.obj("color")
        LampState(
            on = data.number("onOff") == 1,
            brightnessPercent = (data.number("brightness") ?: 100).coerceIn(1, 100),
            color = Rgb(
                color?.number("r")?.coerceIn(0, 255) ?: 255,
                color?.number("g")?.coerceIn(0, 255) ?: 255,
                color?.number("b")?.coerceIn(0, 255) ?: 255,
            ),
            kelvin = data.number("colorTemInKelvin") ?: 0,
        )
    }

    private suspend fun scan(): List<GoveeLanDevice> {
        val request = message("scan", buildJsonObject { put("account_topic", "reserve") })
        return exchange(request, scanTarget, scanMillis, limit = 64).mapNotNull { (address, answer) ->
            val data = answer.obj("msg")?.obj("data") ?: return@mapNotNull null
            val id = data.text("device") ?: return@mapNotNull null
            // The sender's address is used instead of the one it claims in the message.
            GoveeLanDevice(id, data.text("sku") ?: "Govee", address)
        }.distinctBy { it.id }
    }

    private suspend fun send(device: GoveeLanDevice, command: String, data: JsonObject) {
        val payload = message(command, data)
        runInterruptible(Dispatchers.IO) {
            DatagramSocket().use { it.send(DatagramPacket(payload, payload.size, device.address, controlPort)) }
        }
    }

    private suspend fun exchange(
        payload: ByteArray,
        target: InetSocketAddress,
        waitMillis: Int,
        limit: Int,
    ): List<Pair<InetAddress, JsonObject>> = runInterruptible(Dispatchers.IO) {
        val answers = mutableListOf<Pair<InetAddress, JsonObject>>()
        val socket = DatagramSocket(null)
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(replyPort))
            socket.send(DatagramPacket(payload, payload.size, target))
            val deadline = System.nanoTime() + waitMillis * 1_000_000L
            val buffer = ByteArray(4_096)
            while (answers.size < limit) {
                val remaining = ((deadline - System.nanoTime()) / 1_000_000).toInt()
                if (remaining <= 0) break
                socket.soTimeout = remaining
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    break
                }
                parse(String(packet.data, 0, packet.length))?.let { answers += packet.address to it }
            }
        } finally {
            socket.close()
        }
        answers
    }

    private fun parse(text: String): JsonObject? = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    }

    private fun message(command: String, data: JsonObject): ByteArray = buildJsonObject {
        putJsonObject("msg") {
            put("cmd", command)
            put("data", data)
        }
    }.toString().toByteArray()

    private fun colorData(color: Rgb, kelvin: Int) = buildJsonObject {
        putJsonObject("color") {
            put("r", color.red)
            put("g", color.green)
            put("b", color.blue)
        }
        put("colorTemInKelvin", kelvin)
    }

    private fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.intOrNull

    private companion object {
        const val CACHE_MILLIS = 10 * 60_000L
    }
}
