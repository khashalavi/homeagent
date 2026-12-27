package dev.homeagent.core

import dev.homeagent.core.log.TraceLog
import dev.homeagent.core.messaging.ApprovedContact
import dev.homeagent.core.messaging.Channel
import dev.homeagent.core.messaging.ConfirmationRequest
import dev.homeagent.core.messaging.ContactBook
import dev.homeagent.core.messaging.MessageSender
import dev.homeagent.core.messaging.OutboundMessenger
import dev.homeagent.core.schedule.AlarmScheduler
import dev.homeagent.core.schedule.ScheduledItem
import dev.homeagent.core.store.MemoryStore

fun traceLog() = TraceLog(MemoryStore(emptyList()))

class FakeAlarms : AlarmScheduler {
    val scheduled = mutableListOf<ScheduledItem>()
    override fun schedule(item: ScheduledItem) { scheduled += item }
    override fun cancel(id: String) { scheduled.removeAll { it.id == id } }
}

class FakeSender(override val channel: Channel) : MessageSender {
    val sent = mutableListOf<Pair<String, String>>()
    var failure: Exception? = null
    override suspend fun send(address: String, text: String) {
        failure?.let { throw it }
        sent += address to text
    }
}

class MessagingFixture(var approve: Boolean = true, limit: Int = 10, var time: Long = 0) {
    val sms = FakeSender(Channel.SMS)
    val telegram = FakeSender(Channel.TELEGRAM)
    val contacts = ContactBook(MemoryStore(listOf(ApprovedContact("1", "Dana", smsNumber = "+4915123456789"))))
    val asked = mutableListOf<ConfirmationRequest>()
    val messenger = OutboundMessenger(
        contacts,
        mapOf(Channel.SMS to sms, Channel.TELEGRAM to telegram),
        { asked += it; approve },
        traceLog(),
        maxPerHour = { limit },
        now = { time },
    )
}
