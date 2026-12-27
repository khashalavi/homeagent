package dev.homeagent.adapters.govee

import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.request
import dev.homeagent.adapters.http.list
import dev.homeagent.adapters.http.obj
import dev.homeagent.adapters.http.text
import dev.homeagent.core.lights.LampState
import dev.homeagent.core.lights.Light
import dev.homeagent.core.lights.LightCommand
import dev.homeagent.core.lights.LightProvider
import dev.homeagent.core.lights.Rgb
import dev.homeagent.core.lights.StatusLamp
import dev.homeagent.core.settings.GoveeSettings
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient

data class GoveeCloudDevice(val id: String, val sku: String, val name: String)

/** Govee's official developer platform. Needs an API key and internet, and has a daily quota. */
class GoveeCloud(
    private val http: OkHttpClient,
    private val apiKey: () -> String?,
    private val baseUrl: String = "https://openapi.api.govee.com",
) {
    val isConfigured get() = !apiKey().isNullOrBlank()
    private var cached: List<GoveeCloudDevice>? = null

    suspend fun devices(refresh: Boolean = false): List<GoveeCloudDevice> {
        cached?.takeUnless { refresh }?.let { return it }
        val answer = call("/router/api/v1/user/devices", null)
        return answer.list("data").filter { it.text("type") == "devices.types.light" }.mapNotNull {
            val id = it.text("device") ?: return@mapNotNull null
            val sku = it.text("sku") ?: return@mapNotNull null
            GoveeCloudDevice(id, sku, it.text("deviceName") ?: sku)
        }.also { cached = it }
    }

    suspend fun apply(device: GoveeCloudDevice, command: LightCommand) {
        command.on?.let { control(device, "on_off", "powerSwitch", JsonPrimitive(if (it) 1 else 0)) }
        command.color?.let { control(device, "color_setting", "colorRgb", JsonPrimitive(it.toInt())) }
        command.brightnessPercent?.let { control(device, "range", "brightness", JsonPrimitive(it)) }
    }

    suspend fun state(device: GoveeCloudDevice): LampState? {
        val answer = call(
            "/router/api/v1/device/state",
            buildJsonObject {
                put("requestId", UUID.randomUUID().toString())
                putJsonObject("payload") {
                    put("sku", device.sku)
                    put("device", device.id)
                }
            },
        )
        val values = answer.obj("payload")?.list("capabilities").orEmpty().associate {
            it.text("instance") to (it.obj("state")?.get("value") as? JsonPrimitive)?.intOrNull
        }
        val color = values["colorRgb"] ?: return null
        return LampState(
            on = values["powerSwitch"] == 1,
            brightnessPercent = (values["brightness"] ?: 100).coerceIn(1, 100),
            color = Rgb((color shr 16) and 0xff, (color shr 8) and 0xff, color and 0xff),
            kelvin = values["colorTemperatureK"] ?: 0,
        )
    }

    suspend fun setTemperature(device: GoveeCloudDevice, kelvin: Int) =
        control(device, "color_setting", "colorTemperatureK", JsonPrimitive(kelvin))

    private suspend fun control(device: GoveeCloudDevice, type: String, instance: String, value: JsonElement) {
        call(
            "/router/api/v1/device/control",
            buildJsonObject {
                put("requestId", UUID.randomUUID().toString())
                putJsonObject("payload") {
                    put("sku", device.sku)
                    put("device", device.id)
                    putJsonObject("capability") {
                        put("type", "devices.capabilities.$type")
                        put("instance", instance)
                        put("value", value)
                    }
                }
            },
        )
    }

    private suspend fun call(path: String, body: JsonObject?): JsonObject {
        val key = apiKey() ?: throw IOException("No Govee API key is set")
        val result = Http.send(
            http,
            request(baseUrl + path) {
                header("Govee-API-Key", key)
                body?.let { post(Http.jsonBody(it)) }
            },
        )
        if (result.status == 429) throw IOException("Govee's request quota is used up for now")
        val answer = result.requireSuccess().jsonObject()
        val code = (answer["code"] as? JsonPrimitive)?.intOrNull ?: 200
        if (code != 200) throw IOException("Govee: ${answer.text("message") ?: answer.text("msg") ?: "error $code"}")
        return answer
    }
}

/** Prefers the LAN and falls back to the cloud for lamps without LAN control. */
class GoveeProvider(
    private val lan: GoveeLan,
    private val cloud: GoveeCloud,
    private val settings: () -> GoveeSettings,
) : LightProvider {
    override val name = "Govee"
    override val isConfigured get() = settings().lanEnabled || cloud.isConfigured

    override suspend fun lights(): List<Light> {
        val local = if (settings().lanEnabled) lan.devices() else emptyList()
        val remote = if (cloud.isConfigured) {
            // A cloud outage must not hide lamps that answer locally.
            try {
                cloud.devices()
            } catch (e: IOException) {
                if (local.isEmpty()) throw e
                emptyList()
            }
        } else {
            emptyList()
        }
        val names = remote.associate { it.id to it.name }
        val localLights = local.map { Light(it.id, names[it.id] ?: "Govee ${it.sku} ${it.id.takeLast(5)}", name) }
        val localIds = local.map { it.id }.toSet()
        return localLights + remote.filterNot { it.id in localIds }.map { Light(it.id, it.name, name) }
    }

    override suspend fun apply(lightId: String, command: LightCommand) {
        val effective = if (command.on == null) command.copy(on = true) else command
        val local = if (settings().lanEnabled) lan.find(lightId) else null
        if (local != null) {
            lan.apply(local, effective)
            return
        }
        cloud.apply(cloudDevice(lightId), effective)
    }

    /** The lamp chosen for the assistant's state, or null if the animation is off. */
    fun statusLamp(): StatusLamp? {
        val config = settings()
        if (!config.animationEnabled || config.animationDeviceId.isBlank()) return null
        return if (config.lanEnabled) LanStatusLamp(config.animationDeviceId) else CloudStatusLamp(config.animationDeviceId)
    }

    private suspend fun cloudDevice(id: String): GoveeCloudDevice {
        if (!cloud.isConfigured) throw IOException("The Govee lamp doesn't answer on the local network")
        return cloud.devices().find { it.id == id } ?: cloud.devices(refresh = true).find { it.id == id }
            ?: throw IOException("The Govee lamp wasn't found")
    }

    private inner class LanStatusLamp(private val id: String) : StatusLamp {
        override val supportsAnimation = true
        private var device: GoveeLanDevice? = null

        private suspend fun device() = device ?: (lan.find(id) ?: throw IOException("The Govee lamp doesn't answer"))
            .also { device = it }

        override suspend fun snapshot() = lan.status(device())

        override suspend fun show(color: Rgb, brightnessPercent: Int) =
            lan.apply(device(), LightCommand(on = true, brightnessPercent = brightnessPercent, color = color))

        override suspend fun restore(state: LampState) {
            // UDP commands can get lost, and a lost one would leave the lamp in the assistant's color.
            repeat(2) { attempt ->
                if (attempt > 0) delay(200)
                val target = device()
                if (state.kelvin > 0) lan.setTemperature(target, state.kelvin)
                lan.apply(target, restoreCommand(state))
                if (!state.on) lan.apply(target, LightCommand(on = false))
            }
        }
    }

    /** Every change costs a request, so this shows one steady color per state. */
    private inner class CloudStatusLamp(private val id: String) : StatusLamp {
        override val supportsAnimation = false
        override suspend fun snapshot() = cloud.state(cloudDevice(id))

        override suspend fun show(color: Rgb, brightnessPercent: Int) =
            cloud.apply(cloudDevice(id), LightCommand(on = true, color = color))

        override suspend fun restore(state: LampState) {
            val target = cloudDevice(id)
            if (state.kelvin > 0) cloud.setTemperature(target, state.kelvin)
            if (state.kelvin == 0) cloud.apply(target, LightCommand(color = state.color))
            if (!state.on) cloud.apply(target, LightCommand(on = false))
        }
    }

    private fun restoreCommand(state: LampState) = LightCommand(
        brightnessPercent = state.brightnessPercent,
        color = state.color.takeIf { state.kelvin == 0 },
    )
}
