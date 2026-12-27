package dev.homeagent.core.tools

import dev.homeagent.core.calendar.CalendarEvent
import dev.homeagent.core.calendar.CalendarRepository
import dev.homeagent.core.lights.LightCommand
import dev.homeagent.core.lights.LightHub
import dev.homeagent.core.lights.Rgb
import dev.homeagent.core.messaging.Channel
import dev.homeagent.core.messaging.OutboundMessenger
import dev.homeagent.core.music.MusicLibrary
import dev.homeagent.core.music.MusicPlayer
import dev.homeagent.core.music.PlayerAction
import dev.homeagent.core.music.StreamingConnector
import dev.homeagent.core.power.BatteryReading
import dev.homeagent.core.power.PlugController
import dev.homeagent.core.schedule.PendingMessage
import dev.homeagent.core.schedule.ScheduleKind
import dev.homeagent.core.schedule.ScheduleRepository
import dev.homeagent.core.schedule.ScheduledItem
import dev.homeagent.core.weather.WeatherProvider
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** The tools offered to the model, built only from interfaces. */
class AssistantTools(
    private val schedule: ScheduleRepository,
    private val weather: WeatherProvider,
    private val homeLocation: () -> String,
    private val lights: LightHub,
    private val calendar: () -> CalendarRepository,
    private val messenger: OutboundMessenger,
    private val library: MusicLibrary,
    private val player: MusicPlayer,
    private val streaming: List<StreamingConnector>,
    private val battery: () -> BatteryReading?,
    private val plug: PlugController,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun all(): List<Tool> =
        clock() + weatherTool() + lightTools() + calendarTools() + messageTool() + musicTools() + powerTool()

    private fun clock() = listOf(
        FunctionTool("get_time", "Current local date, time and weekday.", schema()) {
            val time = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now()), zone())
            buildJsonObject {
                put("local_time", LOCAL.format(time))
                put("weekday", time.dayOfWeek.name.lowercase())
                put("time_zone", time.zone.id)
            }
        },
        FunctionTool(
            "set_timer",
            "Starts a countdown timer that rings when it ends.",
            schema {
                integer("seconds", "Total length in seconds", required = true)
                string("label", "What the timer is for")
            },
        ) { args ->
            val seconds = args.integer("seconds") ?: throw ToolInputException("\"seconds\" is missing")
            if (seconds !in 1..86_400) throw ToolInputException("A timer can run from 1 second to 24 hours")
            describe(schedule.add(ScheduleKind.TIMER, args.text("label") ?: "Timer", now() + seconds * 1_000L))
        },
        FunctionTool(
            "set_alarm",
            "Sets an alarm that rings once at a local time.",
            schema {
                string("time", "Local time, for example 2026-12-27T07:00", required = true)
                string("label", "Name of the alarm")
            },
        ) { args -> describe(schedule.add(ScheduleKind.ALARM, args.text("label") ?: "Alarm", futureTime(args, "time"))) },
        FunctionTool(
            "create_reminder",
            "Shows a notification at a local time. Can also send a message to an approved contact at that time.",
            schema {
                string("text", "What to be reminded of", required = true)
                string("time", "Local time, for example 2026-12-27T18:00", required = true)
                string("message_contact", "Name of the approved contact, only if a message was asked for")
                string("message_channel", "Channel for the message", options = channelNames)
                string("message_text", "Exact message text")
            },
        ) { args ->
            val due = futureTime(args, "time")
            val message = args.text("message_contact")?.let { name ->
                val channel = args.option<Channel>("message_channel")
                    ?: throw ToolInputException("\"message_channel\" is missing")
                val text = args.text("message_text") ?: args.requireText("text")
                val contact = messenger.authorize(name, channel, text, "at ${local(due)}")
                PendingMessage(contact.id, contact.name, channel, text)
            }
            describe(schedule.add(ScheduleKind.REMINDER, args.requireText("text"), due, message))
        },
        FunctionTool("list_schedule", "Lists running timers, alarms and reminders.", schema()) {
            buildJsonObject { putJsonArray("items") { schedule.items.value.forEach { add(describe(it)) } } }
        },
        FunctionTool(
            "cancel_schedule",
            "Cancels a timer, alarm or reminder by its id from list_schedule.",
            schema { string("id", "The item's id", required = true) },
        ) { args ->
            if (!schedule.cancel(args.requireText("id"))) throw ToolInputException("There is no item with this id")
            ok()
        },
    )

    private fun weatherTool() = listOf(
        FunctionTool(
            "get_weather",
            "Current weather and forecast.",
            schema {
                string("place", "City. Leave out for home.")
                integer("days", "Forecast days from 1 to 7, today included")
            },
        ) { args ->
            val place = args.text("place") ?: homeLocation().ifBlank { null }
                ?: throw ToolInputException("No home location is set. Ask which city is meant.")
            val report = weather.report(place, (args.integer("days") ?: 2).coerceIn(1, 7))
            buildJsonObject {
                put("place", report.place)
                put("temperature_celsius", report.temperatureCelsius)
                put("condition", report.condition)
                put("wind_kmh", report.windKmh)
                putJsonArray("days") {
                    report.days.forEach { day ->
                        addJsonObject {
                            put("date", day.date)
                            put("condition", day.condition)
                            put("min_celsius", day.minCelsius)
                            put("max_celsius", day.maxCelsius)
                            day.rainChancePercent?.let { put("rain_chance_percent", it) }
                        }
                    }
                }
            }
        },
    )

    private fun lightTools() = listOf(
        FunctionTool("list_lights", "Lists lamps, rooms and light scenes.", schema()) {
            val found = lights.lights()
            val scenes = lights.scenes()
            buildJsonObject {
                putJsonArray("lights") { found.items.forEach { add(if (it.isGroup) "${it.name} (room)" else it.name) } }
                putJsonArray("scenes") { scenes.items.forEach { add(it.name) } }
                val failures = (found.failures + scenes.failures).distinct()
                if (failures.isNotEmpty()) putJsonArray("unreachable") { failures.forEach { add(it) } }
            }
        },
        FunctionTool(
            "control_lights",
            "Switches a lamp or room, or changes its brightness or color.",
            schema {
                string("name", "Lamp or room name from list_lights, or \"all\"", required = true)
                boolean("on", "true to switch on, false to switch off")
                integer("brightness", "Brightness from 1 to 100 percent")
                string("color", "Color as #RRGGBB")
            },
        ) { args ->
            val command = try {
                LightCommand(
                    on = args.flag("on"),
                    brightnessPercent = args.integer("brightness"),
                    color = args.text("color")?.let(Rgb::parse),
                )
            } catch (e: IllegalArgumentException) {
                throw ToolInputException(e.message ?: "Invalid light command", e)
            }
            val found = lights.lights()
            val name = args.requireText("name")
            val targets = if (name.equals("all", ignoreCase = true)) {
                found.items.filterNot { it.isGroup }
            } else {
                match(name, found.items) { it.name }
            }
            if (targets.isEmpty()) {
                val problem = found.failures.joinToString(prefix = " Unreachable: ").takeIf { found.failures.isNotEmpty() }
                throw ToolInputException("No lamp matches \"$name\".${problem.orEmpty()}")
            }
            targets.forEach { lights.apply(it, command) }
            ok { putJsonArray("changed") { targets.forEach { add(it.name) } } }
        },
        FunctionTool(
            "activate_scene",
            "Activates a light scene.",
            schema { string("name", "Scene name from list_lights", required = true) },
        ) { args ->
            val name = args.requireText("name")
            val scene = match(name, lights.scenes().items) { it.name }.firstOrNull()
                ?: throw ToolInputException("No scene matches \"$name\"")
            lights.activate(scene)
            ok { put("scene", scene.name) }
        },
    )

    private fun calendarTools() = listOf(
        FunctionTool(
            "create_event",
            "Adds an event or note to the calendar.",
            schema {
                string("title", "Title", required = true)
                string("start", "Local start, for example 2026-12-27T18:00", required = true)
                integer("duration_minutes", "Length in minutes, 60 if left out")
                string("notes", "Notes")
                string("location", "Place")
            },
        ) { args ->
            val start = args.localTime("start", zone()) ?: throw ToolInputException("\"start\" is missing")
            val minutes = args.integer("duration_minutes") ?: 60
            if (minutes !in 1..20_160) throw ToolInputException("The length must be 1 minute to 14 days")
            val begin = Instant.ofEpochMilli(start)
            calendar().create(
                CalendarEvent(
                    title = args.requireText("title"),
                    start = begin,
                    end = begin.plus(minutes.toLong(), ChronoUnit.MINUTES),
                    notes = args.text("notes").orEmpty(),
                    location = args.text("location").orEmpty(),
                ),
            )
            ok { put("start", local(start)) }
        },
        FunctionTool(
            "list_events",
            "Lists calendar events in a period.",
            schema {
                string("from", "Local start of the period. Leave out for now.")
                integer("days", "Number of days from 1 to 31")
            },
        ) { args ->
            val from = Instant.ofEpochMilli(args.localTime("from", zone()) ?: now())
            val days = (args.integer("days") ?: 1).coerceIn(1, 31)
            val events = calendar().list(from, from.plus(days.toLong(), ChronoUnit.DAYS))
            buildJsonObject {
                putJsonArray("events") {
                    events.take(50).forEach { event ->
                        addJsonObject {
                            put("title", event.title)
                            put("start", local(event.start.toEpochMilli()))
                            put("end", local(event.end.toEpochMilli()))
                            if (event.location.isNotBlank()) put("location", event.location)
                        }
                    }
                }
            }
        },
    )

    private fun messageTool() = listOf(
        FunctionTool(
            "send_message",
            "Sends a message now to an approved contact. The person has to confirm on the phone's screen. " +
                "Only use this when the user asked for a message.",
            schema {
                string("contact", "Name of the approved contact", required = true)
                string("channel", "How to send it", required = true, options = channelNames)
                string("text", "Exact message text", required = true)
            },
        ) { args ->
            val channel = args.option<Channel>("channel") ?: throw ToolInputException("\"channel\" is missing")
            messenger.sendNow(args.requireText("contact"), channel, args.requireText("text"))
            ok()
        },
    )

    private fun musicTools() = listOf(
        FunctionTool(
            "play_music",
            "Plays music from the local library, or opens a search in a streaming app.",
            schema {
                string("query", "Playlist, title or artist. Leave out to play everything in the library.")
                string("service", "Where to play it, local if left out", options = listOf("local") + streaming.map { it.id })
            },
        ) { args ->
            val query = args.text("query").orEmpty()
            val service = args.text("service") ?: "local"
            if (service != "local") {
                val connector = streaming.find { it.id == service } ?: throw ToolInputException("Unknown service $service")
                val result = connector.open(query)
                ok { put("result", result) }
            } else {
                val tracks = library.find(query)
                if (tracks.isEmpty()) throw ToolInputException("Nothing in the local library matches \"$query\"")
                player.play(tracks)
                ok {
                    put("track_count", tracks.size)
                    put("first", tracks.first().title)
                }
            }
        },
        FunctionTool(
            "control_music",
            "Controls local playback.",
            schema {
                string("action", "What to do", required = true, options = PlayerAction.entries.map { it.name.lowercase() })
            },
        ) { args ->
            player.control(args.option<PlayerAction>("action") ?: throw ToolInputException("\"action\" is missing"))
            ok()
        },
    )

    private fun powerTool() = listOf(
        FunctionTool("get_battery", "Battery level of this phone and state of its charger plug.", schema()) {
            val reading = battery() ?: throw ToolInputException("The battery level isn't known yet")
            buildJsonObject {
                put("percent", reading.percent)
                put("charging", reading.charging)
                put("plug", plug.state.value.commandedOn?.let { JsonPrimitive(if (it) "on" else "off") } ?: JsonPrimitive("unknown"))
            }
        },
    )

    private fun futureTime(args: JsonObject, name: String): Long {
        val time = args.localTime(name, zone()) ?: throw ToolInputException("\"$name\" is missing")
        if (time <= now()) throw ToolInputException("${local(time)} is in the past. It is now ${local(now())}.")
        return time
    }

    private fun describe(item: ScheduledItem) = buildJsonObject {
        put("id", item.id)
        put("kind", item.kind.name.lowercase())
        put("title", item.title)
        put("due", local(item.dueAtMillis))
        item.message?.let { put("message_to", it.contactName) }
    }

    private fun local(millis: Long) = LOCAL.format(Instant.ofEpochMilli(millis).atZone(zone()))

    /** Exact name first, then a unique or partial match. */
    private fun <T> match(name: String, items: List<T>, label: (T) -> String): List<T> {
        items.filter { label(it).equals(name, ignoreCase = true) }.ifEmpty { null }?.let { return it.take(1) }
        val partial = items.filter { label(it).contains(name, ignoreCase = true) }
        if (partial.size > 1) {
            throw ToolInputException("\"$name\" is ambiguous: ${partial.joinToString { label(it) }}")
        }
        return partial
    }

    private companion object {
        val LOCAL: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
        val channelNames = Channel.entries.map { it.name.lowercase() }
    }
}
