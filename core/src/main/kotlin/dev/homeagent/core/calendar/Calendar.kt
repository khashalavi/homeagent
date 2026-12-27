package dev.homeagent.core.calendar

import java.time.Instant

data class CalendarEvent(
    val title: String,
    val start: Instant,
    val end: Instant,
    val notes: String = "",
    val location: String = "",
)

interface CalendarRepository {
    /** @return the stored event's identifier. */
    suspend fun create(event: CalendarEvent): String
    suspend fun list(from: Instant, until: Instant): List<CalendarEvent>
}
