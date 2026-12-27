package dev.homeagent.app.ui

import android.Manifest
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.homeagent.app.device.DeviceCalendarInfo
import dev.homeagent.core.messaging.ApprovedContact
import dev.homeagent.core.messaging.Channel
import dev.homeagent.core.schedule.ScheduleKind
import dev.homeagent.core.settings.CalendarMode
import dev.homeagent.core.settings.CalendarSettings
import dev.homeagent.core.settings.MessagingSettings
import dev.homeagent.core.settings.Secret
import dev.homeagent.core.settings.WhatsAppMode
import java.util.UUID

@Composable
fun PeopleScreen(model: HubViewModel) {
    val settings by model.hub.settings.state.collectAsStateWithLifecycle()
    val secrets by model.hub.secrets.stored.collectAsStateWithLifecycle()
    val contacts by model.hub.contacts.contacts.collectAsStateWithLifecycle()
    val schedule by model.hub.schedule.items.collectAsStateWithLifecycle()

    ContactsSection(model, contacts)
    ServicesSection(model, settings.messaging, secrets)
    CalendarSection(model, settings.calendar, settings.homeLocation, Secret.CALDAV_PASSWORD in secrets)
    Section("Scheduled reminders") {
        val reminders = schedule.filter { it.kind == ScheduleKind.REMINDER }
        if (reminders.isEmpty()) Hint("Ask the assistant to remind you of something.")
        reminders.forEach { item ->
            val message = item.message?.let { ", then ${it.channel.label} to ${it.contactName}" }.orEmpty()
            ListRow(item.title, formatTime(item.dueAtMillis) + message) {
                TextButton(onClick = { model.act { this.schedule.cancel(item.id) } }) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun ContactsSection(model: HubViewModel, contacts: List<ApprovedContact>) {
    var editing by remember { mutableStateOf<ApprovedContact?>(null) }
    if (contacts.any { it.smsNumber.isNotBlank() }) {
        PermissionCard(listOf(Manifest.permission.SEND_SMS), "Sending SMS to approved contacts")
    }
    Section("Approved contacts") {
        Hint("The assistant can write only to these people, and you confirm every message on the screen.")
        contacts.forEach { contact ->
            ListRow(contact.name, Channel.entries.filter { contact.address(it) != null }.joinToString { it.label }, onClick = { editing = contact }) {
                TextButton(onClick = { model.act { this.contacts.remove(contact.id) } }) { Text("Remove") }
            }
        }
        val current = editing
        if (current == null) {
            OutlinedButton(onClick = { editing = ApprovedContact(UUID.randomUUID().toString(), "") }) { Text("Add contact") }
        } else {
            ContactForm(current, onCancel = { editing = null }) { contact ->
                model.act {
                    this.contacts.save(contact)
                    editing = null
                }
            }
        }
    }
}

@Composable
private fun ContactForm(initial: ApprovedContact, onCancel: () -> Unit, onSave: (ApprovedContact) -> Unit) {
    var contact by remember(initial.id) { mutableStateOf(initial) }
    val phone = KeyboardOptions(keyboardType = KeyboardType.Phone)
    OutlinedTextField(contact.name, { contact = contact.copy(name = it) }, label = { Text("Name") }, singleLine = true)
    OutlinedTextField(contact.smsNumber, { contact = contact.copy(smsNumber = it) }, label = { Text("Number for SMS") }, placeholder = { Text("+49 151 23456789") }, singleLine = true, keyboardOptions = phone)
    OutlinedTextField(contact.telegramChatId, { contact = contact.copy(telegramChatId = it) }, label = { Text("Telegram chat ID") }, singleLine = true)
    Hint("The person writes to your bot first. The chat ID then appears under Activity.")
    OutlinedTextField(contact.whatsAppNumber, { contact = contact.copy(whatsAppNumber = it) }, label = { Text("Number for WhatsApp") }, singleLine = true, keyboardOptions = phone)
    Row {
        Button(onClick = { onSave(contact) }) { Text("Save contact") }
        TextButton(onClick = onCancel) { Text("Cancel") }
    }
}

@Composable
private fun ServicesSection(model: HubViewModel, messaging: MessagingSettings, secrets: Set<Secret>) {
    val busy by model.busy.collectAsStateWithLifecycle()
    fun save(change: MessagingSettings.() -> MessagingSettings) = model.save { it.copy(messaging = it.messaging.change()) }
    Section("Telegram") {
        SecretField("Bot token from @BotFather", Secret.TELEGRAM_BOT_TOKEN in secrets) { model.saveSecret(Secret.TELEGRAM_BOT_TOKEN, it) }
        SwitchRow("Receive music and chat IDs", messaging.telegramEnabled, "Checks constantly while charging, every 15 to 30 minutes on battery") {
            save { copy(telegramEnabled = it) }
        }
        SettingField("Server", messaging.telegramApiBase, keyboard = KeyboardType.Uri) { save { copy(telegramApiBase = it) } }
        Hint("Telegram's public server lets bots download files up to 20 MB. A Bot API server you run yourself has no such limit.")
        OutlinedButton(onClick = model::testTelegram, enabled = !busy && Secret.TELEGRAM_BOT_TOKEN in secrets) { Text("Test connection") }
    }
    Section("WhatsApp") {
        Picker("Connection", WhatsAppMode.entries, messaging.whatsAppMode, text = {
            when (it) {
                WhatsAppMode.OFF -> "Off"
                WhatsAppMode.CLOUD_API -> "Cloud API (official, business number)"
                WhatsAppMode.BRIDGE -> "Your own bridge (unofficial)"
            }
        }) { save { copy(whatsAppMode = it) } }
        when (messaging.whatsAppMode) {
            WhatsAppMode.OFF -> Hint("WhatsApp has no interface for a private account on a phone.")
            WhatsAppMode.CLOUD_API -> {
                SettingField("Phone number ID", messaging.whatsAppPhoneNumberId) { save { copy(whatsAppPhoneNumberId = it) } }
                SettingField("Template name", messaging.whatsAppTemplate) { save { copy(whatsAppTemplate = it) } }
                SettingField("Template language", messaging.whatsAppTemplateLanguage) { save { copy(whatsAppTemplateLanguage = it) } }
                Hint("Without a template, messages arrive only within 24 hours after the person last wrote to you.")
                SettingField("Graph API version", messaging.whatsAppGraphVersion) { save { copy(whatsAppGraphVersion = it) } }
            }
            WhatsAppMode.BRIDGE -> {
                SettingField("Bridge address", messaging.whatsAppBridgeUrl, keyboard = KeyboardType.Uri) { save { copy(whatsAppBridgeUrl = it) } }
                Hint("Automating a private account breaks WhatsApp's terms, and the number can be blocked.")
            }
        }
        if (messaging.whatsAppMode != WhatsAppMode.OFF) {
            SecretField("Access token", Secret.WHATSAPP_TOKEN in secrets) { model.saveSecret(Secret.WHATSAPP_TOKEN, it) }
        }
    }
}

@Composable
private fun CalendarSection(model: HubViewModel, calendar: CalendarSettings, homeLocation: String, hasPassword: Boolean) {
    val context = LocalContext.current
    val calendars by model.calendars.collectAsStateWithLifecycle()
    fun save(change: CalendarSettings.() -> CalendarSettings) = model.save { it.copy(calendar = it.calendar.change()) }
    Section("Calendar and place") {
        Picker("Calendar", CalendarMode.entries, calendar.mode, text = {
            if (it == CalendarMode.DEVICE) "On this phone (Google and others)" else "CalDAV server"
        }) { save { copy(mode = it) } }
        if (calendar.mode == CalendarMode.DEVICE) {
            PermissionCard(listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR), "Reading and adding events", model::loadCalendars)
            LaunchedEffect(Unit) {
                if (context.hasPermission(Manifest.permission.READ_CALENDAR)) model.loadCalendars()
            }
            if (calendars.isNotEmpty()) {
                val options: List<DeviceCalendarInfo?> = listOf(null) + calendars
                Picker("Save new events in", options, calendars.find { it.id == calendar.deviceCalendarId }, text = {
                    it?.let { info -> "${info.name} (${info.account})" } ?: "Main calendar"
                }) { save { copy(deviceCalendarId = it?.id) } }
            }
        } else {
            SettingField("Calendar address", calendar.calDavUrl, placeholder = "https://cloud.example.com/remote.php/dav/calendars/me/home", keyboard = KeyboardType.Uri) { save { copy(calDavUrl = it) } }
            SettingField("User name", calendar.calDavUser) { save { copy(calDavUser = it) } }
            SecretField("App password", hasPassword) { model.saveSecret(Secret.CALDAV_PASSWORD, it) }
        }
        SettingField("City for the weather", homeLocation, placeholder = "Berlin") { city -> model.save { it.copy(homeLocation = city) } }
    }
}
