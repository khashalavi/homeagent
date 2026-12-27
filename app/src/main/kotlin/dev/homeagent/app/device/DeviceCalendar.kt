package dev.homeagent.app.device

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import dev.homeagent.core.calendar.CalendarEvent
import dev.homeagent.core.calendar.CalendarRepository
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DeviceCalendarInfo(val id: Long, val name: String, val account: String, val isPrimary: Boolean)

/** Any calendar synced to the phone: Google, Exchange, or CalDAV through an app such as DAVx5. */
class DeviceCalendar(private val context: Context, private val calendarId: () -> Long?) : CalendarRepository {
    suspend fun writableCalendars(): List<DeviceCalendarInfo> = withContext(Dispatchers.IO) {
        requirePermission(Manifest.permission.READ_CALENDAR)
        val columns = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.IS_PRIMARY,
        )
        val selection = "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}"
        context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, columns, selection, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(DeviceCalendarInfo(cursor.getLong(0), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty(), cursor.getInt(3) == 1))
                }
            }
        }.orEmpty()
    }

    override suspend fun create(event: CalendarEvent): String = withContext(Dispatchers.IO) {
        requirePermission(Manifest.permission.WRITE_CALENDAR)
        val calendars = writableCalendars()
        val target = calendars.find { it.id == calendarId() }
            ?: calendars.find { it.isPrimary }
            ?: calendars.firstOrNull()
            ?: throw IOException("There is no writable calendar on this phone")
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, target.id)
            put(CalendarContract.Events.TITLE, event.title)
            put(CalendarContract.Events.DTSTART, event.start.toEpochMilli())
            put(CalendarContract.Events.DTEND, event.end.toEpochMilli())
            put(CalendarContract.Events.EVENT_TIMEZONE, ZoneId.systemDefault().id)
            put(CalendarContract.Events.DESCRIPTION, event.notes)
            put(CalendarContract.Events.EVENT_LOCATION, event.location)
        }
        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: throw IOException("The calendar didn't accept the event")
        ContentUris.parseId(uri).toString()
    }

    /** Reads instances rather than events, so recurring ones show up on the right days. */
    override suspend fun list(from: Instant, until: Instant): List<CalendarEvent> = withContext(Dispatchers.IO) {
        requirePermission(Manifest.permission.READ_CALENDAR)
        val columns = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.EVENT_LOCATION,
        )
        CalendarContract.Instances.query(context.contentResolver, columns, from.toEpochMilli(), until.toEpochMilli())?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        CalendarEvent(
                            title = cursor.getString(0).orEmpty(),
                            start = Instant.ofEpochMilli(cursor.getLong(1)),
                            end = Instant.ofEpochMilli(cursor.getLong(2)),
                            notes = cursor.getString(3).orEmpty(),
                            location = cursor.getString(4).orEmpty(),
                        ),
                    )
                }
            }
        }.orEmpty().sortedBy { it.start }
    }

    private fun requirePermission(permission: String) {
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("The calendar permission is missing")
        }
    }
}
