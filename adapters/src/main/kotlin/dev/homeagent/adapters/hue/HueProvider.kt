package dev.homeagent.adapters.hue

import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.list
import dev.homeagent.adapters.http.obj
import dev.homeagent.adapters.http.request
import dev.homeagent.adapters.http.text
import dev.homeagent.core.lights.Light
import dev.homeagent.core.lights.LightCommand
import dev.homeagent.core.lights.LightProvider
import dev.homeagent.core.lights.LightScene
import dev.homeagent.core.lights.Rgb
import dev.homeagent.core.settings.HueSettings
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.math.pow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient

/**
 * Hue bridges use a certificate that no public authority has signed. We record its fingerprint
 * while pairing, when the owner has just pressed the button on the bridge, and accept only that
 * certificate afterwards.
 */
internal class PinnedTrustManager(private val expected: String?) : X509TrustManager {
    @Volatile
    var seen: String? = null
        private set

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("No certificate")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(leaf.encoded).joinToString("") { "%02x".format(it) }
        if (expected != null && !fingerprint.equals(expected, ignoreCase = true)) {
            throw CertificateException("The Hue bridge's certificate has changed. Pair it again if that is expected.")
        }
        seen = fingerprint
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String): Unit =
        throw CertificateException("Not used")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

internal fun OkHttpClient.trusting(manager: PinnedTrustManager): OkHttpClient {
    val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
    return newBuilder()
        .sslSocketFactory(context.socketFactory, manager)
        // The certificate names the bridge ID, not its IP address. The pin identifies the bridge.
        .hostnameVerifier { _, _ -> true }
        .build()
}

data class HuePairing(val appKey: String, val certificateSha256: String)

class HueLinkButtonException : IOException("Press the round button on the Hue bridge, then try again within 30 seconds")

class HuePairer(private val http: OkHttpClient, private val discoveryUrl: String = "https://discovery.meethue.com") {
    /** Asks Signify's discovery service for bridges behind the same internet connection. */
    suspend fun discover(): List<String> {
        val found = Http.send(http, request(discoveryUrl)).requireSuccess().json() as? JsonArray
        return found.orEmpty().mapNotNull { (it as? JsonObject)?.text("internalipaddress") }
    }

    suspend fun pair(host: String): HuePairing {
        val trust = PinnedTrustManager(expected = null)
        val body = buildJsonObject {
            put("devicetype", "homeagent#room_phone")
            put("generateclientkey", true)
        }
        val answer = Http.send(http.trusting(trust), request("https://${host.trim()}/api") { post(Http.jsonBody(body)) })
            .requireSuccess().json() as? JsonArray
        val entry = answer?.firstOrNull() as? JsonObject ?: throw IOException("Unexpected answer from the Hue bridge")
        (entry["error"] as? JsonObject)?.let { error ->
            if ((error["type"] as? JsonPrimitive)?.intOrNull == 101) throw HueLinkButtonException()
            throw IOException(error.text("description") ?: "Pairing failed")
        }
        val key = (entry["success"] as? JsonObject)?.text("username") ?: throw IOException("Pairing failed")
        return HuePairing(key, trust.seen ?: throw IOException("The Hue bridge showed no certificate"))
    }
}

/** Philips Hue through the bridge's local API, version 2. */
class HueProvider(
    private val http: OkHttpClient,
    private val settings: () -> HueSettings,
    private val appKey: () -> String?,
) : LightProvider {
    override val name = "Hue"
    override val isConfigured: Boolean
        get() = settings().let { it.bridgeHost.isNotBlank() && it.certificateSha256.isNotBlank() } && !appKey().isNullOrBlank()

    private var cachedClient: Pair<String, OkHttpClient>? = null

    override suspend fun lights(): List<Light> {
        val lamps = get("light").mapNotNull { item ->
            val label = item.obj("metadata")?.text("name") ?: return@mapNotNull null
            Light("light/${item.text("id")}", label, name)
        }
        val rooms = (get("room") + get("zone")).mapNotNull { room ->
            val label = room.obj("metadata")?.text("name") ?: return@mapNotNull null
            val group = room.list("services").find { it.text("rtype") == "grouped_light" }?.text("rid")
                ?: return@mapNotNull null
            Light("grouped_light/$group", label, name, isGroup = true)
        }
        return rooms + lamps
    }

    override suspend fun apply(lightId: String, command: LightCommand) {
        put(
            lightId,
            buildJsonObject {
                // Changing color or brightness of a lamp that is off would otherwise do nothing visible.
                putJsonObject("on") { put("on", command.on ?: true) }
                command.brightnessPercent?.let { putJsonObject("dimming") { put("brightness", it) } }
                command.color?.let { color ->
                    val (x, y) = toXy(color)
                    putJsonObject("color") {
                        putJsonObject("xy") {
                            put("x", x)
                            put("y", y)
                        }
                    }
                }
            },
        )
    }

    override suspend fun scenes(): List<LightScene> {
        val groups = (get("room") + get("zone")).associate { it.text("id") to it.obj("metadata")?.text("name") }
        return get("scene").mapNotNull { scene ->
            val label = scene.obj("metadata")?.text("name") ?: return@mapNotNull null
            val room = groups[scene.obj("group")?.text("rid")]
            LightScene("scene/${scene.text("id")}", if (room == null) label else "$label ($room)", name)
        }
    }

    override suspend fun activateScene(sceneId: String) {
        put(sceneId, buildJsonObject { putJsonObject("recall") { put("action", "active") } })
    }

    private suspend fun get(resource: String) = call(resource, null)
    private suspend fun put(resource: String, body: JsonObject) { call(resource, body) }

    private suspend fun call(resource: String, body: JsonObject?): List<JsonObject> {
        val config = settings()
        val key = appKey() ?: throw IOException("The Hue bridge isn't paired")
        val result = Http.send(
            client(config.certificateSha256),
            request("https://${config.bridgeHost}/clip/v2/resource/$resource") {
                header("hue-application-key", key)
                body?.let { put(Http.jsonBody(it)) }
            },
        )
        val answer = result.requireSuccess().jsonObject()
        val errors = answer.list("errors").mapNotNull { it.text("description") }
        if (errors.isNotEmpty()) throw IOException(errors.joinToString())
        return answer.list("data")
    }

    @Synchronized
    private fun client(fingerprint: String): OkHttpClient {
        cachedClient?.takeIf { it.first == fingerprint }?.let { return it.second }
        return http.trusting(PinnedTrustManager(fingerprint)).also { cachedClient = fingerprint to it }
    }

    companion object {
        /** sRGB to CIE xy, as described in the Hue developer documentation. */
        fun toXy(color: Rgb): Pair<Double, Double> {
            fun linear(channel: Int): Double {
                val value = channel / 255.0
                return if (value > 0.04045) ((value + 0.055) / 1.055).pow(2.4) else value / 12.92
            }
            val r = linear(color.red)
            val g = linear(color.green)
            val b = linear(color.blue)
            val x = r * 0.4124 + g * 0.3576 + b * 0.1805
            val y = r * 0.2126 + g * 0.7152 + b * 0.0722
            val z = r * 0.0193 + g * 0.1192 + b * 0.9505
            val sum = x + y + z
            if (sum == 0.0) return 0.3127 to 0.3290
            return x / sum to y / sum
        }
    }
}
