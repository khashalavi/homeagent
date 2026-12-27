package dev.homeagent.app.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import dev.homeagent.app.MainActivity
import dev.homeagent.app.container
import dev.homeagent.core.schedule.AlarmScheduler
import dev.homeagent.core.schedule.ScheduleKind
import dev.homeagent.core.schedule.ScheduledItem
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class AndroidAlarmScheduler(private val context: Context) : AlarmScheduler {
    private val manager = context.getSystemService(AlarmManager::class.java)

    override fun schedule(item: ScheduledItem) {
        val fire = intent(item.id, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        if (item.kind == ScheduleKind.REMINDER) {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.dueAtMillis, fire)
        } else {
            // Treated like the clock app's alarms: exact even in Doze.
            val show = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            manager.setAlarmClock(AlarmManager.AlarmClockInfo(item.dueAtMillis, show), fire)
        }
    }

    override fun cancel(id: String) {
        intent(id, PendingIntent.FLAG_NO_CREATE)?.let(manager::cancel)
    }

    private fun intent(id: String, flag: Int): PendingIntent? = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, AlarmReceiver::class.java).setData(Uri.fromParts("item", id, null)),
        flag or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** An exact alarm may start a foreground service from the background, which then does the work. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = HubService.start(context, HubService.ACTION_DUE)
}

/**
 * A safety net for deep sleep, when battery broadcasts can be held back. Inexact, so Android can
 * combine it with other wake-ups.
 */
class HeartbeatReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = context.container
        val pending = goAsync()
        container.scope.launch {
            try {
                withTimeoutOrNull(25_000) { container.heartbeat() }
            } finally {
                schedule(context, container.heartbeatMinutes())
                pending.finish()
            }
        }
        HubService.start(context)
    }

    companion object {
        /** @param minutes null switches the heartbeat off. */
        fun schedule(context: Context, minutes: Long?) {
            val manager = context.getSystemService(AlarmManager::class.java)
            val intent = PendingIntent.getBroadcast(
                context, 0, Intent(context, HeartbeatReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            if (minutes == null) {
                manager.cancel(intent)
            } else {
                val at = SystemClock.elapsedRealtime() + minutes * 60_000
                manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent)
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        context.container.schedule.rescheduleAll()
        HubService.start(context)
    }
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            STOP_RINGING -> context.container.ringer.stop()
            CONFIRM_YES -> context.container.confirmations.answer(true)
            CONFIRM_NO -> context.container.confirmations.answer(false)
        }
    }

    companion object {
        private const val STOP_RINGING = "stop_ringing"
        private const val CONFIRM_YES = "confirm_yes"
        private const val CONFIRM_NO = "confirm_no"

        fun stopRinging(context: Context) = intent(context, STOP_RINGING)
        fun confirm(context: Context, approved: Boolean) = intent(context, if (approved) CONFIRM_YES else CONFIRM_NO)

        private fun intent(context: Context, action: String) = PendingIntent.getBroadcast(
            context, 0, Intent(context, ActionReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
