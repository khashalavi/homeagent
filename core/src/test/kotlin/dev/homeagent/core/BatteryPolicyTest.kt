package dev.homeagent.core

import dev.homeagent.core.power.BatteryPolicy
import dev.homeagent.core.power.BatteryReading
import dev.homeagent.core.power.BatteryThresholds
import dev.homeagent.core.power.PlugController
import dev.homeagent.core.power.PlugDecision
import dev.homeagent.core.power.PlugState
import dev.homeagent.core.power.SmartPlug
import dev.homeagent.core.settings.PowerSettings
import dev.homeagent.core.store.MemoryStore
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryPolicyTest {
    private val policy = BatteryPolicy(BatteryThresholds())
    private val minute = 60_000L

    private fun decide(percent: Int, charging: Boolean, state: PlugState = PlugState(), at: Long = 100 * minute) =
        (policy.decide(BatteryReading(percent, charging, at), state) as? PlugDecision.Switch)?.on

    @Test fun `switches on at 15 and off at 80`() {
        assertEquals(true, decide(15, charging = false))
        assertEquals(null, decide(16, charging = false))
        assertEquals(null, decide(79, charging = true))
        assertEquals(false, decide(80, charging = true))
    }

    @Test fun `does nothing between the limits whatever was commanded`() {
        for (percent in 16..79) for (charging in listOf(true, false)) for (on in listOf(true, false, null)) {
            assertEquals(null, decide(percent, charging, PlugState(on, 0)))
        }
    }

    @Test fun `waits before repeating a command that had no effect`() {
        val commanded = PlugState(true, commandedAtMillis = 100 * minute)
        assertEquals(null, decide(15, false, commanded, 104 * minute))
        assertEquals(true, decide(15, false, commanded, 105 * minute))
        assertEquals(null, decide(15, true, commanded, 200 * minute))
    }

    @Test fun `opposite commands keep a minimum distance`() {
        val commanded = PlugState(false, commandedAtMillis = 100 * minute)
        assertEquals(null, decide(15, false, commanded, 100 * minute + 59_000))
        assertEquals(true, decide(15, false, commanded, 101 * minute))
    }

    @Test fun `backs off after failures`() {
        assertEquals(30_000, policy.retryDelay(1))
        assertEquals(15 * minute, policy.retryDelay(50))
        val failed = PlugState(failures = 1, lastAttemptMillis = 100 * minute)
        assertEquals(null, decide(10, false, failed, 100 * minute + 29_000))
        assertEquals(true, decide(10, false, failed, 100 * minute + 30_000))
    }

    @Test fun `a full charge cycle sends exactly one command per limit`() = runTest {
        val commands = mutableListOf<Boolean>()
        var time = 0L
        var on = false
        val controller = controller({ on = it; commands += it }) { time }
        var percent = 20
        repeat(400) {
            time += 2 * minute
            percent = (percent + if (on) 1 else -1).coerceIn(0, 100)
            // Several broadcasts per level are normal.
            repeat(3) { controller.onReading(BatteryReading(percent, on, time)) }
        }
        assertTrue(commands.size >= 5)
        assertEquals(commands.indices.map { it % 2 == 0 }, commands)
    }

    @Test fun `an unreachable plug is retried and reported`() = runTest {
        var time = 0L
        var attempts = 0
        val warnings = mutableListOf<String>()
        val controller = controller({ attempts++; throw IOException("down") }, warnings::add) { time }
        repeat(20) {
            time += 30_000
            controller.onReading(BatteryReading(14, false, time))
        }
        assertEquals(5, attempts) // at 0.5, 1, 2, 4 and 8 minutes
        assertEquals(1, warnings.size)
    }

    private fun controller(
        switch: suspend (Boolean) -> Unit,
        warn: (String) -> Unit = {},
        now: () -> Long,
    ) = PlugController(
        settings = { PowerSettings(automationEnabled = true) },
        plug = { object : SmartPlug { override suspend fun setPower(on: Boolean) = switch(on) } },
        store = MemoryStore(PlugState()),
        log = traceLog(),
        now = now,
        onTrouble = { warn(it) },
    )
}
