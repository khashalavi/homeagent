package dev.homeagent.adapters.power

import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.request
import dev.homeagent.core.power.PlugConfig
import dev.homeagent.core.power.PlugType
import dev.homeagent.core.power.SmartPlug
import java.io.IOException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody

/** Creates the plug for the current settings, or null if none is configured. */
class PlugFactory(private val http: OkHttpClient, private val token: () -> String?) {
    fun create(config: PlugConfig): SmartPlug? = when (config.type) {
        PlugType.NONE -> null
        PlugType.SHELLY_GEN1 -> ShellyGen1Plug(http, config.url, config.channel)
        PlugType.SHELLY_GEN2 -> ShellyGen2Plug(http, config.url, config.channel)
        PlugType.HOME_ASSISTANT -> HomeAssistantPlug(http, config.url, config.entityId, token)
        PlugType.GENERIC_HTTP -> GenericHttpPlug(http, config, token)
    }
}

/** Shelly Plug S and other first-generation devices. */
class ShellyGen1Plug(private val http: OkHttpClient, private val base: String, private val channel: Int) : SmartPlug {
    override suspend fun setPower(on: Boolean) {
        val url = Http.url(base, "/relay/$channel?turn=${if (on) "on" else "off"}")
        val answer = Http.send(http, request(url)).requireSuccess().jsonObject()
        if ((answer["ison"] as? JsonPrimitive)?.booleanOrNull != on) throw IOException("The Shelly didn't switch")
    }
}

/** Shelly Plus, Pro and later. Works while the device has no password. */
class ShellyGen2Plug(private val http: OkHttpClient, private val base: String, private val channel: Int) : SmartPlug {
    override suspend fun setPower(on: Boolean) {
        Http.send(http, request(Http.url(base, "/rpc/Switch.Set?id=$channel&on=$on"))).requireSuccess()
        val status = Http.send(http, request(Http.url(base, "/rpc/Switch.GetStatus?id=$channel"))).requireSuccess().jsonObject()
        if ((status["output"] as? JsonPrimitive)?.booleanOrNull != on) throw IOException("The Shelly didn't switch")
    }
}

/** Any switch in Home Assistant, which is also the way to reach Matter and Tuya plugs. */
class HomeAssistantPlug(
    private val http: OkHttpClient,
    private val base: String,
    private val entityId: String,
    private val token: () -> String?,
) : SmartPlug {
    override suspend fun setPower(on: Boolean) {
        if (!entityId.matches(Regex("[a-z_]+\\.[a-z0-9_]+"))) throw IOException("The entity ID must look like switch.charger")
        val secret = token() ?: throw IOException("No Home Assistant token is set")
        val action = if (on) "turn_on" else "turn_off"
        Http.send(
            http,
            request(Http.url(base, "/api/services/homeassistant/$action")) {
                header("Authorization", "Bearer $secret")
                post(Http.jsonBody(buildJsonObject { put("entity_id", entityId) }))
            },
        ).requireSuccess()
    }
}

/** One address for ON and one for OFF: Home Assistant webhooks, Tasmota, IFTTT and similar. */
class GenericHttpPlug(
    private val http: OkHttpClient,
    private val config: PlugConfig,
    private val token: () -> String?,
) : SmartPlug {
    override suspend fun setPower(on: Boolean) {
        val url = Http.url(if (on) config.url else config.offUrl, "")
        Http.send(
            http,
            request(url) {
                token()?.let { header("Authorization", "Bearer $it") }
                if (config.usePost) post(ByteArray(0).toRequestBody()) else get()
            },
        ).requireSuccess()
    }
}
