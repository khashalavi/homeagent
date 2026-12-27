package dev.homeagent.app.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import dev.homeagent.core.power.BatteryReading
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

class BatteryMonitor(private val context: Context) {
    /** Android reports changes on its own; there is no polling here. */
    val readings: Flow<BatteryReading> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                read(intent)?.let(::trySend)
            }
        }
        val current = ContextCompat.registerReceiver(context, receiver, FILTER, ContextCompat.RECEIVER_NOT_EXPORTED)
        current?.let(::read)?.let(::trySend)
        awaitClose { context.unregisterReceiver(receiver) }
    }.conflate()

    fun current(): BatteryReading? =
        ContextCompat.registerReceiver(context, null, FILTER, ContextCompat.RECEIVER_NOT_EXPORTED)?.let(::read)

    private fun read(intent: Intent): BatteryReading? {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        // "Plugged" rather than "charging": HyperOS can pause charging while the plug is still on.
        val powered = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        return BatteryReading(level * 100 / scale, powered, System.currentTimeMillis())
    }

    private companion object {
        val FILTER = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    }
}
