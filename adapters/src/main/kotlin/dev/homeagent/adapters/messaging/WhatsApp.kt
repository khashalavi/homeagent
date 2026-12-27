package dev.homeagent.adapters.messaging

import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.request
import dev.homeagent.core.messaging.Channel
import dev.homeagent.core.messaging.MessageSender
import dev.homeagent.core.settings.MessagingSettings
import dev.homeagent.core.settings.WhatsAppMode
import java.io.IOException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient

/**
 * WhatsApp has no API for a personal account on a phone. Two ways out:
 *  - Cloud API: official, needs a business number. Outside the 24 hours after the recipient's last
 *    message, only an approved template is delivered.
 *  - Bridge: a worker you run yourself (for example with Baileys). Unofficial, and WhatsApp can
 *    block the number. It gets `POST {url}` with `{"to":"+49...","text":"..."}` and a bearer token.
 */
class WhatsAppSender(
    private val http: OkHttpClient,
    private val settings: () -> MessagingSettings,
    private val token: () -> String?,
    private val graphBase: String = "https://graph.facebook.com",
) : MessageSender {
    override val channel = Channel.WHATSAPP

    override suspend fun send(address: String, text: String) {
        val config = settings()
        val secret = token()?.takeIf { it.isNotBlank() }
        val (url, body) = when (config.whatsAppMode) {
            WhatsAppMode.OFF -> throw IllegalStateException("WhatsApp is not set up")
            WhatsAppMode.CLOUD_API -> {
                if (config.whatsAppPhoneNumberId.isBlank()) throw IllegalStateException("The WhatsApp phone number ID is missing")
                "$graphBase/${config.whatsAppGraphVersion}/${config.whatsAppPhoneNumberId}/messages" to cloudBody(config, address, text)
            }
            WhatsAppMode.BRIDGE -> Http.url(config.whatsAppBridgeUrl, "") to buildJsonObject {
                put("to", address)
                put("text", text)
            }
        }
        if (secret == null) throw IOException("No WhatsApp token is set")
        Http.send(
            http,
            request(url) {
                header("Authorization", "Bearer $secret")
                post(Http.jsonBody(body))
            },
        ).requireSuccess()
    }

    private fun cloudBody(config: MessagingSettings, address: String, text: String): JsonObject = buildJsonObject {
        put("messaging_product", "whatsapp")
        put("to", address.removePrefix("+"))
        if (config.whatsAppTemplate.isBlank()) {
            put("type", "text")
            putJsonObject("text") { put("body", text) }
        } else {
            put("type", "template")
            putJsonObject("template") {
                put("name", config.whatsAppTemplate)
                putJsonObject("language") { put("code", config.whatsAppTemplateLanguage) }
                putJsonArray("components") {
                    addJsonObject {
                        put("type", "body")
                        putJsonArray("parameters") {
                            addJsonObject {
                                put("type", "text")
                                // Template variables can't contain line breaks.
                                put("text", text.replace(Regex("\\s+"), " "))
                            }
                        }
                    }
                }
            }
        }
    }
}
