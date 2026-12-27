package dev.homeagent.core.messaging

import dev.homeagent.core.log.TraceLog
import dev.homeagent.core.store.Store
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
enum class Channel(val label: String) { SMS("SMS"), TELEGRAM("Telegram"), WHATSAPP("WhatsApp") }

/** Someone the assistant may write to. A channel is allowed only if its address is filled in. */
@Serializable
data class ApprovedContact(
    val id: String,
    val name: String,
    val smsNumber: String = "",
    val telegramChatId: String = "",
    val whatsAppNumber: String = "",
) {
    fun address(channel: Channel): String? = when (channel) {
        Channel.SMS -> smsNumber
        Channel.TELEGRAM -> telegramChatId
        Channel.WHATSAPP -> whatsAppNumber
    }.takeIf { it.isNotBlank() }
}

object PhoneNumbers {
    private val international = Regex("""\+[1-9]\d{6,14}""")

    /** Requires the international form, so a number can't mean different people in different places. */
    fun normalize(input: String): String {
        val compact = input.filterNot { it.isWhitespace() || it in "-/()." }
        val number = if (compact.startsWith("00")) "+" + compact.drop(2) else compact
        require(international.matches(number)) { "Use the international format, for example +49 151 23456789" }
        return number
    }
}

class ContactBook(private val store: Store<List<ApprovedContact>>) {
    val contacts: StateFlow<List<ApprovedContact>> = store.state

    suspend fun save(contact: ApprovedContact) {
        val clean = contact.copy(
            name = contact.name.trim(),
            smsNumber = contact.smsNumber.ifNotBlank(PhoneNumbers::normalize),
            whatsAppNumber = contact.whatsAppNumber.ifNotBlank(PhoneNumbers::normalize),
            telegramChatId = contact.telegramChatId.trim(),
        )
        require(clean.name.isNotEmpty()) { "The contact needs a name" }
        require(Channel.entries.any { clean.address(it) != null }) { "Fill in at least one channel" }
        require(clean.telegramChatId.isEmpty() || clean.telegramChatId.toLongOrNull() != null) {
            "The Telegram chat ID is a number"
        }
        require(contacts.value.none { it.id != clean.id && it.name.equals(clean.name, ignoreCase = true) }) {
            "There already is a contact named ${clean.name}"
        }
        store.update { list -> list.filterNot { it.id == clean.id } + clean }
    }

    suspend fun remove(id: String) { store.update { list -> list.filterNot { it.id == id } } }

    fun byId(id: String) = contacts.value.find { it.id == id }
    fun byName(name: String) = contacts.value.find { it.name.equals(name.trim(), ignoreCase = true) }

    private fun String.ifNotBlank(transform: (String) -> String) = if (isBlank()) "" else transform(this)
}

/** Delivers to one channel. Takes an address that [OutboundMessenger] has already checked. */
interface MessageSender {
    val channel: Channel
    suspend fun send(address: String, text: String)
}

data class ConfirmationRequest(val title: String, val body: String)

/** Asks the person at the phone. No answer counts as no. */
fun interface ConfirmationGate {
    suspend fun confirm(request: ConfirmationRequest): Boolean
}

class MessageRefused(message: String) : Exception(message)

/**
 * The only path to a [MessageSender]. Enforces, in this order: allowlist, length, confirmation,
 * hourly limit. The model names a contact and never supplies an address.
 */
class OutboundMessenger(
    private val contacts: ContactBook,
    private val senders: Map<Channel, MessageSender>,
    private val gate: ConfirmationGate,
    private val log: TraceLog,
    private val maxPerHour: () -> Int,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val sentAt = ArrayDeque<Long>()

    /** Checks the recipient and asks for confirmation, without sending. */
    suspend fun authorize(contactName: String, channel: Channel, text: String, whenText: String? = null): ApprovedContact {
        val contact = contacts.byName(contactName) ?: throw MessageRefused(
            "\"$contactName\" is not an approved contact. Approved: " +
                contacts.contacts.value.joinToString { it.name }.ifEmpty { "none" },
        )
        val address = contact.address(channel)
            ?: throw MessageRefused("${contact.name} is not approved for ${channel.label}")
        if (text.isBlank()) throw MessageRefused("The message is empty")
        if (text.length > MAX_LENGTH) throw MessageRefused("The message is longer than $MAX_LENGTH characters")
        val timing = whenText?.let { " $it" }.orEmpty()
        val approved = gate.confirm(
            ConfirmationRequest("${channel.label} to ${contact.name}$timing?", "$text\n\nTo: $address"),
        )
        if (!approved) throw MessageRefused("The person at the phone didn't confirm the message")
        return contact
    }

    suspend fun sendNow(contactName: String, channel: Channel, text: String) {
        val contact = authorize(contactName, channel, text)
        deliver(contact.id, channel, text)
    }

    /** For a message confirmed earlier. The contact must still be on the list. */
    suspend fun deliver(contactId: String, channel: Channel, text: String) {
        val contact = contacts.byId(contactId) ?: throw MessageRefused("The contact is no longer approved")
        val address = contact.address(channel)
            ?: throw MessageRefused("${contact.name} is no longer approved for ${channel.label}")
        val sender = senders[channel] ?: throw MessageRefused("${channel.label} is not set up")
        reserveSlot()
        sender.send(address, text)
        log.info("message", "${channel.label} to ${contact.name} sent")
    }

    private suspend fun reserveSlot() = mutex.withLock {
        val current = now()
        while (sentAt.isNotEmpty() && current - sentAt.first() >= HOUR_MILLIS) sentAt.removeFirst()
        if (sentAt.size >= maxPerHour()) throw MessageRefused("The hourly message limit is reached")
        sentAt.addLast(current)
    }

    private companion object {
        const val MAX_LENGTH = 1_000
        const val HOUR_MILLIS = 3_600_000L
    }
}
