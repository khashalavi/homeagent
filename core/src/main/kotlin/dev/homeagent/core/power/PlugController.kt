package dev.homeagent.core.power

import dev.homeagent.core.log.TraceLog
import dev.homeagent.core.settings.PowerSettings
import dev.homeagent.core.store.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Applies [BatteryPolicy] to incoming readings and remembers what was last acknowledged. */
class PlugController(
    private val settings: () -> PowerSettings,
    private val plug: () -> SmartPlug?,
    private val store: Store<PlugState>,
    private val log: TraceLog,
    private val now: () -> Long = System::currentTimeMillis,
    /** Called when the phone keeps discharging because the plug can't be reached. */
    private val onTrouble: suspend (String) -> Unit = {},
) {
    private val mutex = Mutex()
    val state: StateFlow<PlugState> = store.state

    suspend fun onReading(reading: BatteryReading) = mutex.withLock {
        val current = settings()
        if (!current.automationEnabled) return@withLock
        val policy = BatteryPolicy(BatteryThresholds(current.lowPercent, current.highPercent))
        when (val decision = policy.decide(reading, store.state.value)) {
            PlugDecision.Hold -> Unit
            is PlugDecision.Switch -> {
                val result = switch(decision.on, decision.reason)
                val failures = store.state.value.failures
                if (result.isFailure && decision.on && (failures == TROUBLE_AFTER || reading.percent <= CRITICAL_PERCENT)) {
                    onTrouble("Battery at ${reading.percent} % and the smart plug doesn't respond.")
                }
            }
        }
    }

    /** A one-off command. The limits keep applying: "on" at 50 % still ends at the upper limit. */
    suspend fun command(on: Boolean): Result<Unit> = mutex.withLock { switch(on, "manual") }

    private suspend fun switch(on: Boolean, reason: String): Result<Unit> {
        val target = plug() ?: return Result.failure(IllegalStateException("No smart plug configured"))
        val word = if (on) "ON" else "OFF"
        return try {
            target.setPower(on)
            store.update { PlugState(commandedOn = on, commandedAtMillis = now()) }
            log.info("plug", "$word ($reason)")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.update { it.copy(failures = it.failures + 1, lastAttemptMillis = now()) }
            log.error("plug", "$word failed ($reason): ${TraceLog.describe(e)}")
            Result.failure(e)
        }
    }

    private companion object {
        const val TROUBLE_AFTER = 3
        const val CRITICAL_PERCENT = 8
    }
}
