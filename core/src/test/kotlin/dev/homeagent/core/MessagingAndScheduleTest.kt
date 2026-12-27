package dev.homeagent.core

import dev.homeagent.core.messaging.ApprovedContact
import dev.homeagent.core.messaging.Channel
import dev.homeagent.core.messaging.MessageRefused
import dev.homeagent.core.messaging.PhoneNumbers
import dev.homeagent.core.schedule.DueDispatcher
import dev.homeagent.core.schedule.DueNotifier
import dev.homeagent.core.schedule.PendingMessage
import dev.homeagent.core.schedule.ScheduleKind
import dev.homeagent.core.schedule.ScheduleRepository
import dev.homeagent.core.schedule.ScheduledItem
import dev.homeagent.core.store.MemoryStore
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagingAndScheduleTest {
    private fun refused(block: suspend () -> Unit) {
        assertThrows(MessageRefused::class.java) { runBlocking { block() } }
    }

    @Test fun `only approved contacts on approved channels are reachable`() {
        val fixture = MessagingFixture()
        refused { fixture.messenger.sendNow("Mallory", Channel.SMS, "hi") }
        refused { fixture.messenger.sendNow("+4915123456789", Channel.SMS, "hi") }
        refused { fixture.messenger.sendNow("Dana", Channel.TELEGRAM, "hi") }
        assertTrue(fixture.asked.isEmpty())
        assertTrue(fixture.sms.sent.isEmpty())
    }

    @Test fun `nothing is sent without confirmation`() = runTest {
        val fixture = MessagingFixture(approve = false)
        refused { fixture.messenger.sendNow("dana", Channel.SMS, "hi") }
        assertTrue(fixture.sms.sent.isEmpty())
        fixture.approve = true
        fixture.messenger.sendNow("dana", Channel.SMS, "hi")
        assertEquals(listOf("+4915123456789" to "hi"), fixture.sms.sent)
        assertTrue("hi" in fixture.asked.last().body && "+4915123456789" in fixture.asked.last().body)
    }

    @Test fun `hourly limit applies and recovers`() = runTest {
        val fixture = MessagingFixture(limit = 2)
        repeat(2) { fixture.messenger.sendNow("Dana", Channel.SMS, "hi") }
        refused { fixture.messenger.sendNow("Dana", Channel.SMS, "hi") }
        fixture.time = 3_600_000
        fixture.messenger.sendNow("Dana", Channel.SMS, "hi")
        assertEquals(3, fixture.sms.sent.size)
    }

    @Test fun `a contact removed after scheduling gets nothing`() = runTest {
        val fixture = MessagingFixture()
        fixture.contacts.remove("1")
        refused { fixture.messenger.deliver("1", Channel.SMS, "hi") }
    }

    @Test fun `phone numbers must be international`() {
        assertEquals("+4915123456789", PhoneNumbers.normalize("0049 (151) 234-56789"))
        listOf("015123456789", "+49abc", "", "+0123456789", "110").forEach {
            assertThrows(it, IllegalArgumentException::class.java) { PhoneNumbers.normalize(it) }
        }
    }

    @Test fun `contacts need a unique name and an address`() {
        val fixture = MessagingFixture()
        listOf(
            ApprovedContact("2", "dana", smsNumber = "+4915100000000"),
            ApprovedContact("2", "Eve"),
            ApprovedContact("2", "Eve", telegramChatId = "@eve"),
        ).forEach {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { fixture.contacts.save(it) } }
        }
    }

    private class RecordingNotifier : DueNotifier {
        val due = mutableListOf<Pair<String, Boolean>>()
        val problems = mutableListOf<String>()
        override suspend fun notifyDue(item: ScheduledItem, late: Boolean) { due += item.title to late }
        override suspend fun notifyProblem(title: String, text: String) { problems += text }
    }

    private var time = 1_000L
    private val alarms = FakeAlarms()
    private var ids = 0
    private val schedule = ScheduleRepository(MemoryStore(emptyList()), alarms, { "id${ids++}" }, { time })
    private val message = PendingMessage("1", "Dana", Channel.SMS, "Trash day")

    @Test fun `due items fire once and in order`() = runTest {
        schedule.add(ScheduleKind.TIMER, "b", 3_000)
        schedule.add(ScheduleKind.TIMER, "a", 2_000)
        schedule.add(ScheduleKind.TIMER, "later", 900_000)
        val notifier = RecordingNotifier()
        val dispatcher = DueDispatcher(schedule, notifier, {}, traceLog(), { time })
        time = 3_000
        dispatcher.dispatchDue()
        dispatcher.dispatchDue()
        assertEquals(listOf("a" to false, "b" to false), notifier.due)
        assertEquals(listOf("later"), schedule.items.value.map { it.title })
    }

    @Test fun `past times are rejected and cancelling removes the alarm`() = runTest {
        assertThrows(IllegalArgumentException::class.java) { runBlocking { schedule.add(ScheduleKind.ALARM, "x", 1_000) } }
        val item = schedule.add(ScheduleKind.ALARM, "x", 2_000)
        assertTrue(schedule.cancel(item.id))
        assertTrue(alarms.scheduled.isEmpty() && schedule.items.value.isEmpty())
    }

    @Test fun `network errors are retried and refusals are not`() = runTest {
        for ((failure, expected) in listOf(IOException("offline") to 3, MessageRefused("limit") to 1)) {
            val notifier = RecordingNotifier()
            var attempts = 0
            val dispatcher = DueDispatcher(schedule, notifier, { attempts++; throw failure }, traceLog(), { time })
            schedule.add(ScheduleKind.REMINDER, "r", time + 1, message)
            time += 10
            dispatcher.dispatchDue()
            assertEquals(expected, attempts)
            assertEquals(1, notifier.problems.size)
        }
    }

    @Test fun `a message that is half a day late is not sent`() = runTest {
        val notifier = RecordingNotifier()
        var attempts = 0
        schedule.add(ScheduleKind.REMINDER, "r", time + 1, message)
        time += 13 * 3_600_000L
        DueDispatcher(schedule, notifier, { attempts++ }, traceLog(), { time }).dispatchDue()
        assertEquals(0, attempts)
        assertEquals(listOf("r" to true), notifier.due)
        assertEquals(1, notifier.problems.size)
    }
}
