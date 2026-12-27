package dev.homeagent.core.lights

import dev.homeagent.core.voice.AssistantPhase
import kotlinx.serialization.Serializable

@Serializable
data class Rgb(val red: Int, val green: Int, val blue: Int) {
    init { require(listOf(red, green, blue).all { it in 0..255 }) { "Color channels must be 0 to 255" } }

    fun toInt(): Int = (red shl 16) or (green shl 8) or blue

    fun scaled(factor: Double) = Rgb(
        (red * factor).toInt().coerceIn(0, 255),
        (green * factor).toInt().coerceIn(0, 255),
        (blue * factor).toInt().coerceIn(0, 255),
    )

    companion object {
        fun parse(hex: String): Rgb {
            val digits = hex.trim().removePrefix("#")
            require(digits.length == 6 && digits.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                "Color must look like #RRGGBB"
            }
            val value = digits.toInt(16)
            return Rgb(value shr 16, (value shr 8) and 0xff, value and 0xff)
        }
    }
}

data class Light(val id: String, val name: String, val provider: String, val isGroup: Boolean = false)

data class LightScene(val id: String, val name: String, val provider: String)

/** Fields left null stay unchanged. */
data class LightCommand(
    val on: Boolean? = null,
    val brightnessPercent: Int? = null,
    val color: Rgb? = null,
) {
    init {
        require(on != null || brightnessPercent != null || color != null) { "Nothing to change" }
        require(brightnessPercent == null || brightnessPercent in 1..100) { "Brightness must be 1 to 100" }
    }
}

interface LightProvider {
    val name: String
    val isConfigured: Boolean
    suspend fun lights(): List<Light>
    suspend fun apply(lightId: String, command: LightCommand)
    suspend fun scenes(): List<LightScene> = emptyList()
    suspend fun activateScene(sceneId: String): Unit = throw UnsupportedOperationException("$name has no scenes")
}

/** Presents every configured provider as one set of lights. */
class LightHub(private val providers: List<LightProvider>) {
    data class Listing<T>(val items: List<T>, val failures: List<String>)

    suspend fun lights(): Listing<Light> = collect { it.lights() }
    suspend fun scenes(): Listing<LightScene> = collect { it.scenes() }

    suspend fun apply(light: Light, command: LightCommand) = provider(light.provider).apply(light.id, command)
    suspend fun activate(scene: LightScene) = provider(scene.provider).activateScene(scene.id)

    private fun provider(name: String) = providers.first { it.name == name }

    /** One unreachable bridge must not hide the lamps of the others. */
    private suspend fun <T> collect(read: suspend (LightProvider) -> List<T>): Listing<T> {
        val failures = mutableListOf<String>()
        val items = providers.filter { it.isConfigured }.flatMap { provider ->
            try {
                read(provider)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "${provider.name}: ${e.message}"
                emptyList()
            }
        }
        return Listing(items, failures)
    }
}

data class AnimationFrame(val color: Rgb, val brightnessPercent: Int, val holdMillis: Long)

/** Frames per assistant state. An empty list means "give the lamp back to the user". */
object PhaseAnimation {
    private val listening = Rgb(0, 120, 255)
    private val thinking = Rgb(150, 60, 255)
    private val speaking = Rgb(0, 210, 120)
    private val error = Rgb(255, 40, 0)

    fun frames(phase: AssistantPhase): List<AnimationFrame> = when (phase) {
        AssistantPhase.IDLE -> emptyList()
        AssistantPhase.LISTENING -> listOf(AnimationFrame(listening, 80, 1_000))
        AssistantPhase.THINKING -> pulse(thinking, 25, 70, 600)
        AssistantPhase.SPEAKING -> pulse(speaking, 50, 90, 400)
        AssistantPhase.ERROR -> listOf(AnimationFrame(error, 60, 1_000))
    }

    private fun pulse(color: Rgb, low: Int, high: Int, holdMillis: Long) =
        listOf(AnimationFrame(color, high, holdMillis), AnimationFrame(color, low, holdMillis))
}
