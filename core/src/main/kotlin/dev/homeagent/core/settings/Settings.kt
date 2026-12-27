package dev.homeagent.core.settings

import dev.homeagent.core.power.PlugConfig
import kotlinx.serialization.Serializable

@Serializable
data class LlmSettings(
    val model: String = "deepseek/deepseek-v4.1-flash-1214",
    /** Sent as `provider.only`. Empty leaves the choice of provider to OpenRouter. */
    val providerOnly: List<String> = listOf("morph/fp8"),
    val allowFallbacks: Boolean = false,
    val reasoningEnabled: Boolean = true,
    val extraInstructions: String = "",
)

@Serializable
enum class SttChoice {
    /** We record (any input route) and hand the clip to Android's recognizer. */
    ANDROID_CLIP,

    /** Android's recognizer records by itself. Always uses the system's default microphone. */
    ANDROID_LIVE,

    /** We record and post the clip to an OpenAI-compatible transcription server. */
    WHISPER_HTTP,
}

@Serializable
data class VoiceSettings(
    /** Key of the chosen route, or null for the phone's own microphone or speaker. */
    val inputRouteKey: String? = null,
    val outputRouteKey: String? = null,
    val stt: SttChoice = SttChoice.ANDROID_CLIP,
    /** BCP-47 tag. Empty follows the phone's language. */
    val languageTag: String = "",
    val whisperUrl: String = "",
    val whisperModel: String = "whisper-1",
    val speakReplies: Boolean = true,
    val wakeEnabled: Boolean = false,
    val wakePhrase: String = "computer",
)

@Serializable
data class HueSettings(
    val bridgeHost: String = "",
    /** SHA-256 of the bridge certificate, recorded while pairing. */
    val certificateSha256: String = "",
)

@Serializable
data class GoveeSettings(
    val lanEnabled: Boolean = true,
    /** Device id of the lamp that shows the assistant's state. */
    val animationDeviceId: String = "",
    val animationEnabled: Boolean = true,
)

@Serializable
data class PowerSettings(
    val automationEnabled: Boolean = false,
    val lowPercent: Int = 15,
    val highPercent: Int = 80,
    val plug: PlugConfig = PlugConfig(),
    val lowPowerMode: Boolean = false,
)

@Serializable
enum class WhatsAppMode { OFF, CLOUD_API, BRIDGE }

@Serializable
data class MessagingSettings(
    val telegramEnabled: Boolean = false,
    /** Override only for a self-hosted Bot API server. */
    val telegramApiBase: String = "https://api.telegram.org",
    val whatsAppMode: WhatsAppMode = WhatsAppMode.OFF,
    val whatsAppPhoneNumberId: String = "",
    val whatsAppGraphVersion: String = "v27.0",
    /** Approved template with one body variable; needed outside the 24-hour window. */
    val whatsAppTemplate: String = "",
    val whatsAppTemplateLanguage: String = "en_US",
    val whatsAppBridgeUrl: String = "",
    val maxMessagesPerHour: Int = 10,
)

@Serializable
enum class CalendarMode { DEVICE, CALDAV }

@Serializable
data class CalendarSettings(
    val mode: CalendarMode = CalendarMode.DEVICE,
    val deviceCalendarId: Long? = null,
    val calDavUrl: String = "",
    val calDavUser: String = "",
)

@Serializable
data class AppSettings(
    val llm: LlmSettings = LlmSettings(),
    val voice: VoiceSettings = VoiceSettings(),
    val hue: HueSettings = HueSettings(),
    val govee: GoveeSettings = GoveeSettings(),
    val power: PowerSettings = PowerSettings(),
    val messaging: MessagingSettings = MessagingSettings(),
    val calendar: CalendarSettings = CalendarSettings(),
    val homeLocation: String = "",
)

enum class Secret {
    OPENROUTER_KEY,
    WHISPER_KEY,
    HUE_APP_KEY,
    GOVEE_API_KEY,
    PLUG_TOKEN,
    TELEGRAM_BOT_TOKEN,
    WHATSAPP_TOKEN,
    CALDAV_PASSWORD,
}

/** Credentials. The Android implementation encrypts them with a Keystore key. */
interface SecretStore {
    fun get(secret: Secret): String?

    /** A null or blank value deletes the entry. */
    fun set(secret: Secret, value: String?)

    fun has(secret: Secret): Boolean = !get(secret).isNullOrBlank()
}

class MemorySecretStore(vararg initial: Pair<Secret, String>) : SecretStore {
    private val values = initial.toMap().toMutableMap()

    @Synchronized
    override fun get(secret: Secret): String? = values[secret]

    @Synchronized
    override fun set(secret: Secret, value: String?) {
        if (value.isNullOrBlank()) values.remove(secret) else values[secret] = value
    }
}
