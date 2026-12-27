package dev.homeagent.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.homeagent.core.log.TraceKind
import dev.homeagent.core.schedule.ScheduleKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.delay

@Composable
fun ActivityScreen(model: HubViewModel) {
    val entries by model.hub.log.entries.collectAsStateWithLifecycle()
    val schedule by model.hub.schedule.items.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf<TraceKind?>(null) }
    val active = schedule.filter { it.kind != ScheduleKind.REMINDER }
    val hasTimers = active.any { it.kind == ScheduleKind.TIMER }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(hasTimers) {
        while (hasTimers) {
            now = System.currentTimeMillis()
            delay(1_000 - now % 1_000)
        }
    }
    val shown = entries.asReversed().filter { filter == null || it.kind == filter }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Section("Timers and alarms", Modifier.padding(top = 16.dp)) {
                if (active.isEmpty()) Hint("Nothing is running.")
                active.forEach { item ->
                    val time = if (item.kind == ScheduleKind.TIMER) formatCountdown(item.dueAtMillis - now) else formatTime(item.dueAtMillis)
                    ListRow(item.title, time) {
                        TextButton(onClick = { model.act { this.schedule.cancel(item.id) } }) { Text("Cancel") }
                    }
                }
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(filter == null, { filter = null }, { Text("All") })
                FilterChip(filter == TraceKind.TOOL, { filter = TraceKind.TOOL }, { Text("Tool calls") })
                FilterChip(filter == TraceKind.ERROR, { filter = TraceKind.ERROR }, { Text("Errors") })
                TextButton(onClick = { model.act { log.clear() } }, enabled = entries.isNotEmpty()) { Text("Clear") }
            }
        }
        if (shown.isEmpty()) item { Hint("No entries.") }
        items(shown) { entry ->
            SelectionContainer {
                Text(
                    "${formatTime(entry.atMillis)}  ${entry.source}\n${entry.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.kind == TraceKind.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
            }
        }
    }
}

fun formatTime(millis: Long): String {
    val time = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
    val formatter = if (time.toLocalDate() == LocalDate.now()) {
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    } else {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
    }
    return time.format(formatter)
}

private fun formatCountdown(millis: Long): String {
    val seconds = (millis.coerceAtLeast(0) + 999) / 1_000
    return if (seconds >= 3_600) {
        "%d:%02d:%02d".format(seconds / 3_600, seconds / 60 % 60, seconds % 60)
    } else {
        "%d:%02d".format(seconds / 60, seconds % 60)
    }
}
