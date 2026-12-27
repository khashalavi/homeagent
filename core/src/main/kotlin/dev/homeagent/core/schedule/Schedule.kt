package dev.homeagent.core.schedule

import dev.homeagent.core.log.TraceLog
import dev.homeagent.core.messaging.Channel
import dev.homeagent.core.store.Store
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class ScheduleKind { TIMER, ALARM, REMINDER }

/** A message confirmed when the reminder was created and sent when it is due. */
@Serializable
data class PendingMessage(val contactId: String, val contactName: String, val channel: Channel, val text: String)

@Serializable
data class ScheduledItem(
    val id: String,
    val kind: ScheduleKind,
    val title: String,
    val dueAtMillis: Long,
    val message: PendingMessage? = null,
)

/** Wakes the app at a point in time, also from Doze. */
interface AlarmScheduler {
    fun schedule(item: ScheduledItem)
    fun cancel(id: String)
}

interface DueNotifier {
    /** Shows the notification and, for timers and alarms, starts ringing. */
    suspend fun notifyDue(item: ScheduledItem, late: Boolean)
    suspend fun notifyProblem(title: String, text: String)
}

class ScheduleRepository(
    private val store: Store<List<ScheduledItem>>,
    private val alarms: AlarmScheduler,
    private val newId: () -> String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val items: StateFlow<List<ScheduledItem>> = store.state

    suspend fun add(kind: ScheduleKind, title: String, dueAtMillis: Long, message: PendingMessage? = null): ScheduledItem {
        require(dueAtMillis > now()) { "The time is in the past" }
        require(items.value.size < MAX_ITEMS) { "Too many scheduled items" }
        val item = ScheduledItem(newId(), kind, title.trim().ifEmpty { kind.name.lowercase() }, dueAtMillis, message)
        // Persist first: if the process dies in between, rescheduling on restart picks it up.
        store.update { (it + item).sortedBy(ScheduledItem::dueAtMillis) }
        alarms.schedule(item)
        return item
    }

    suspend fun cancel(id: String): Boolean {
        val existed = items.value.any { it.id == id }
        alarms.cancel(id)
        store.update { list -> list.filterNot { it.id == id } }
        return existed
    }

    /** Removes and returns everything due, so that each item is handed out exactly once. */
    suspend fun takeDue(): List<ScheduledItem> {
        val cutoff = now() + EARLY_TOLERANCE_MILLIS
        var due = emptyList<ScheduledItem>()
        store.update { list ->
            due = list.filter { it.dueAtMillis <= cutoff }
            list - due.toSet()
        }
        return due
    }

    /** Alarms don't survive a reboot or an app update. */
    fun rescheduleAll() = items.value.forEach(alarms::schedule)

    private companion object {
        const val MAX_ITEMS = 200
        const val EARLY_TOLERANCE_MILLIS = 500L
    }
}

/** Fires due items: notification first, then the optional message with a few retries. */
class DueDispatcher(
    private val schedule: ScheduleRepository,
    private val notifier: DueNotifier,
    private val deliver: suspend (PendingMessage) -> Unit,
    private val log: TraceLog,
    private val now: () -> Long = System::currentTimeMillis,
    private val retryDelaysMillis: List<Long> = listOf(5_000, 30_000),
) {
    suspend fun dispatchDue() {
        val due = schedule.takeDue()
        due.forEach { item ->
            val late = now() - item.dueAtMillis > LATE_AFTER_MILLIS
            log.info("schedule", "${item.kind.name.lowercase()} \"${item.title}\" due${if (late) " (late)" else ""}")
            notifier.notifyDue(item, late)
        }
        due.forEach { item -> item.message?.let { send(item, it) } }
    }

    private suspend fun send(item: ScheduledItem, message: PendingMessage) {
        if (now() - item.dueAtMillis > MAX_MESSAGE_DELAY_MILLIS) {
            notifier.notifyProblem("Message not sent", "\"${item.title}\" was due over 12 hours ago.")
            return
        }
        for (attempt in 0..retryDelaysMillis.size) {
            try {
                deliver(message)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                log.error("schedule", "Message to ${message.contactName}, attempt ${attempt + 1}: ${TraceLog.describe(e)}")
                if (attempt < retryDelaysMillis.size) delay(retryDelaysMillis[attempt])
            } catch (e: Exception) {
                log.error("schedule", e)
                break
            }
        }
        notifier.notifyProblem("Message not sent", "${message.channel.label} to ${message.contactName}: ${message.text}")
    }

    private companion object {
        const val LATE_AFTER_MILLIS = 60_000L
        const val MAX_MESSAGE_DELAY_MILLIS = 12 * 3_600_000L
    }
}
