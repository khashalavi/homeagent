package dev.homeagent.core.power

import kotlinx.serialization.Serializable

@Serializable
enum class PlugType { NONE, SHELLY_GEN1, SHELLY_GEN2, HOME_ASSISTANT, GENERIC_HTTP }

/**
 * [url] is the device's base URL (Shelly), the Home Assistant base URL, or the ON request (generic).
 * The Home Assistant token and the generic bearer token are stored as a secret.
 */
@Serializable
data class PlugConfig(
    val type: PlugType = PlugType.NONE,
    val url: String = "",
    val offUrl: String = "",
    val entityId: String = "",
    val channel: Int = 0,
    val usePost: Boolean = true,
)

interface SmartPlug {
    /** Returns once the plug has acknowledged the command, and throws otherwise. */
    suspend fun setPower(on: Boolean)
}

data class BatteryReading(val percent: Int, val charging: Boolean, val atMillis: Long)

@Serializable
data class PlugState(
    val commandedOn: Boolean? = null,
    val commandedAtMillis: Long = 0,
    /** Failed attempts since the last acknowledged command. */
    val failures: Int = 0,
    val lastAttemptMillis: Long = 0,
)

data class BatteryThresholds(val lowPercent: Int = 15, val highPercent: Int = 80) {
    init {
        require(lowPercent in 5..50) { "The lower limit must be 5 to 50 %" }
        require(highPercent in 51..100) { "The upper limit must be 51 to 100 %" }
    }
}

sealed interface PlugDecision {
    data object Hold : PlugDecision
    data class Switch(val on: Boolean, val reason: String) : PlugDecision
}

/**
 * Decides when to switch the charger plug. Pure, so every edge can be tested.
 *
 * The gap between the limits is the hysteresis band: nothing happens inside it. The same command
 * is repeated only when the phone's charging state shows that it had no effect.
 */
class BatteryPolicy(
    private val thresholds: BatteryThresholds,
    private val minSwitchIntervalMillis: Long = 60_000,
    private val confirmMillis: Long = 5 * 60_000,
) {
    fun decide(reading: BatteryReading, state: PlugState): PlugDecision {
        val wantOn = when {
            reading.percent <= thresholds.lowPercent -> true
            reading.percent >= thresholds.highPercent -> false
            else -> return PlugDecision.Hold
        }
        if (state.failures > 0 && reading.atMillis - state.lastAttemptMillis < retryDelay(state.failures)) {
            return PlugDecision.Hold
        }
        val sinceCommand = reading.atMillis - state.commandedAtMillis
        if (state.commandedOn == wantOn) {
            // At the top, "charging" also covers a full battery on a cable that isn't on this plug.
            val effective = reading.charging == wantOn
            if (effective || sinceCommand < confirmMillis) return PlugDecision.Hold
            return PlugDecision.Switch(wantOn, "repeat, no effect after ${sinceCommand / 60_000} min")
        }
        if (state.commandedOn == null && reading.charging == wantOn && !wantOn) return PlugDecision.Hold
        if (state.commandedOn != null && sinceCommand < minSwitchIntervalMillis) return PlugDecision.Hold
        return PlugDecision.Switch(wantOn, "battery at ${reading.percent} %")
    }

    /** 30 s, 1 min, 2 min and so on, up to 15 min. */
    fun retryDelay(failures: Int): Long =
        (30_000L shl (failures - 1).coerceIn(0, 5)).coerceAtMost(15 * 60_000)
}
