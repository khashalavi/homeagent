package dev.homeagent.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.homeagent.app.R

private enum class Tab(val label: String) {
    CONSOLE("Talk"), LLM("Model"), DEVICES("Devices"), MUSIC("Music"), PEOPLE("People"), LOGS("Activity")
}

@Composable
fun HubScreen(model: HubViewModel) {
    var tab by rememberSaveable { mutableStateOf(Tab.CONSOLE) }
    val snackbar = remember { SnackbarHostState() }
    val confirmation by model.hub.confirmations.pending.collectAsStateWithLifecycle()
    val ringing by model.hub.ringer.ringing.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val talkRequested by model.talkRequested.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { model.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(talkRequested) { if (talkRequested) tab = Tab.CONSOLE }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { item ->
                    NavigationBarItem(
                        selected = item == tab,
                        onClick = { tab = item },
                        icon = { Icon(icon(item), contentDescription = null) },
                        label = { Text(item.label, maxLines = 1) },
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (ringing) {
                Button(onClick = { model.hub.ringer.stop() }, Modifier.fillMaxWidth().padding(16.dp)) { Text("Stop ringing") }
            }
            when (tab) {
                Tab.CONSOLE -> ConsoleScreen(model)
                Tab.LLM -> Page { LlmScreen(model) }
                Tab.DEVICES -> Page { DevicesScreen(model) }
                Tab.MUSIC -> Page { MusicScreen(model) }
                Tab.PEOPLE -> Page { PeopleScreen(model) }
                Tab.LOGS -> ActivityScreen(model)
            }
        }
    }

    confirmation?.let { pending ->
        AlertDialog(
            // Tapping next to the dialog must not decide anything.
            onDismissRequest = {},
            title = { Text(pending.request.title) },
            text = { Text(pending.request.body) },
            confirmButton = { Button(onClick = { model.hub.confirmations.answer(true) }) { Text("Send") } },
            dismissButton = { TextButton(onClick = { model.hub.confirmations.answer(false) }) { Text("Don't send") } },
        )
    }
}

@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 640.dp).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

@Composable
private fun icon(tab: Tab): Painter = when (tab) {
    Tab.CONSOLE -> painterResource(R.drawable.ic_mic)
    Tab.LLM -> rememberVectorPainter(Icons.Default.Settings)
    Tab.DEVICES -> rememberVectorPainter(Icons.Default.Home)
    Tab.MUSIC -> rememberVectorPainter(Icons.Default.PlayArrow)
    Tab.PEOPLE -> rememberVectorPainter(Icons.Default.Person)
    Tab.LOGS -> rememberVectorPainter(Icons.AutoMirrored.Default.List)
}
