package dev.homeagent.adapters.calendar

import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.request
import dev.homeagent.core.calendar.CalendarEvent
import dev.homeagent.core.calendar.CalendarRepository
import java.io.IOException
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody

/** One CalDAV collection (Nextcloud, Radicale, Fastmail and others) with a user name and app password. */
class CalDavCalendar(
    private val http: OkHttpClient,
    private val collectionUrl: () -> String,
    private val user: () -> String,
    private val password: () -> String?,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : CalendarRepository {
    override suspend fun create(event: CalendarEvent): String {
        val uid = UUID.randomUUID().toString()
        val body = ICalendar.write(event, uid, Instant.now()).toRequestBody("text/calendar; charset=utf-8".toMediaType())
        Http.send(
            http,
            request("${base()}/$uid.ics") {
                header("Authorization", authorization())
                header("If-None-Match", "*")
                put(body)
            },
        ).requireSuccess()
        return uid
    }

    override suspend fun list(from: Instant, until: Instant): List<CalendarEvent> {
        val start = ICalendar.UTC.format(from.atOffset(ZoneOffset.UTC))
        val end = ICalendar.UTC.format(until.atOffset(ZoneOffset.UTC))
        // "expand" makes the server turn recurring events into single ones.
        val query = """
            <?xml version="1.0" encoding="utf-8"?>
            <c:calendar-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
              <d:prop><c:calendar-data><c:expand start="$start" end="$end"/></c:calendar-data></d:prop>
              <c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT">
                <c:time-range start="$start" end="$end"/>
              </c:comp-filter></c:comp-filter></c:filter>
            </c:calendar-query>
        """.trimIndent()
        val result = Http.send(
            http,
            request("${base()}/") {
                header("Authorization", authorization())
                header("Depth", "1")
                method("REPORT", query.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            },
        ).requireSuccess()
        return ICalendar.read(unescapeXml(result.body), zone())
            .filter { it.start < until && it.end > from }
            .sortedBy { it.start }
    }

    private fun base() = Http.url(collectionUrl(), "")
    private fun authorization() =
        Credentials.basic(user(), password() ?: throw IOException("No CalDAV password is set"), Charsets.UTF_8)

    private fun unescapeXml(text: String) = text
        .replace("&#13;", "\r").replace("&#xD;", "\r")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&amp;", "&")
}

/** The small part of RFC 5545 that single events need. */
internal object ICalendar {
    val UTC: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
    private val LOCAL = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
    private val EVENT = Regex("BEGIN:VEVENT\n(.*?)END:VEVENT", RegexOption.DOT_MATCHES_ALL)

    fun write(event: CalendarEvent, uid: String, createdAt: Instant): String = buildList {
        add("BEGIN:VCALENDAR")
        add("VERSION:2.0")
        add("PRODID:-//homeagent//EN")
        add("BEGIN:VEVENT")
        add("UID:$uid")
        add("DTSTAMP:${UTC.format(createdAt.atOffset(ZoneOffset.UTC))}")
        add("DTSTART:${UTC.format(event.start.atOffset(ZoneOffset.UTC))}")
        add("DTEND:${UTC.format(event.end.atOffset(ZoneOffset.UTC))}")
        add("SUMMARY:${escape(event.title)}")
        if (event.notes.isNotBlank()) add("DESCRIPTION:${escape(event.notes)}")
        if (event.location.isNotBlank()) add("LOCATION:${escape(event.location)}")
        add("END:VEVENT")
        add("END:VCALENDAR")
    }.joinToString("\r\n", postfix = "\r\n", transform = ::fold)

    fun read(text: String, zone: ZoneId): List<CalendarEvent> {
        val unfolded = text.replace("\r\n", "\n").replace("\r", "\n").replace(Regex("\n[ \t]"), "")
        return EVENT.findAll(unfolded).mapNotNull { match ->
            // Alarms inside the event have their own DESCRIPTION.
            val own = match.groupValues[1].replace(Regex("BEGIN:VALARM.*?END:VALARM\n", RegexOption.DOT_MATCHES_ALL), "")
            val fields = own.lines().filter { ':' in it }.associate { line ->
                val head = line.substringBefore(':')
                head.substringBefore(';') to (head.substringAfter(';', "") to line.substringAfter(':'))
            }
            val start = fields["DTSTART"]?.let { (options, value) -> time(value, options, zone) } ?: return@mapNotNull null
            val end = fields["DTEND"]?.let { (options, value) -> time(value, options, zone) } ?: start.plus(1, ChronoUnit.HOURS)
            CalendarEvent(
                title = unescape(fields["SUMMARY"]?.second.orEmpty()),
                start = start,
                end = end,
                notes = unescape(fields["DESCRIPTION"]?.second.orEmpty()),
                location = unescape(fields["LOCATION"]?.second.orEmpty()),
            )
        }.toList()
    }

    private fun time(value: String, options: String, zone: ZoneId): Instant? = try {
        when {
            value.endsWith("Z") -> LocalDateTime.parse(value, UTC).toInstant(ZoneOffset.UTC)
            value.length == 8 -> LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay(zone).toInstant()
            else -> {
                val named = Regex("TZID=\"?([^;\"]+)").find(options)?.groupValues?.get(1)
                val eventZone = try {
                    named?.let(ZoneId::of)
                } catch (_: DateTimeException) {
                    null
                }
                LocalDateTime.parse(value, LOCAL).atZone(eventZone ?: zone).toInstant()
            }
        }
    } catch (_: DateTimeException) {
        null
    }

    private fun escape(text: String) = text.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,")
        .replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\\n")

    private fun unescape(text: String) = Regex("""\\(.)""").replace(text) {
        if (it.groupValues[1].equals("n", ignoreCase = true)) "\n" else it.groupValues[1]
    }

    /** Lines may hold 75 bytes; continuation lines start with a space. */
    private fun fold(line: String): String {
        val result = StringBuilder()
        var bytes = 0
        line.codePoints().forEach { codePoint ->
            val character = String(Character.toChars(codePoint))
            val size = character.toByteArray().size
            if (bytes + size > 75) {
                result.append("\r\n ")
                bytes = 1
            }
            result.append(character)
            bytes += size
        }
        return result.toString()
    }
}
