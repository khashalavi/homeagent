package dev.homeagent.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.homeagent.core.music.MusicData
import dev.homeagent.core.music.PlayerAction
import dev.homeagent.core.music.Playlist
import dev.homeagent.core.music.Track
import dev.homeagent.core.music.TrackSource

@Composable
fun MusicScreen(model: HubViewModel) {
    val data by model.hub.library.data.collectAsStateWithLifecycle()
    val player by model.hub.musicPlayer.state.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) model.importTracks(uris)
    }
    fun control(action: PlayerAction) = model.act { musicPlayer.control(action) }

    player.track?.let { track ->
        Section(if (player.playing) "Now playing" else "Paused") {
            ListRow(track.title, track.artist)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { control(PlayerAction.PREVIOUS) }) { Text("Back") }
                Button(onClick = { control(if (player.playing) PlayerAction.PAUSE else PlayerAction.PLAY) }) {
                    Text(if (player.playing) "Pause" else "Play")
                }
                TextButton(onClick = { control(PlayerAction.NEXT) }) { Text("Next") }
                TextButton(onClick = { control(PlayerAction.STOP) }) { Text("Stop") }
            }
        }
    }
    PlaylistSection(model, data)
    Section("Tracks") {
        OutlinedButton(onClick = { picker.launch(arrayOf("audio/*")) }, enabled = !busy) { Text("Add files") }
        if (data.tracks.isEmpty()) {
            Hint("Add files from the phone, or send music to your Telegram bot. A hashtag in the caption chooses the playlist.")
        }
        data.tracks.forEachIndexed { index, track ->
            ListRow(track.title, describe(track), onClick = { model.act { musicPlayer.play(data.tracks, index) } }) {
                TextButton(onClick = { model.deleteTrack(track) }) { Text("Delete") }
            }
        }
    }
    Section("Streaming apps") {
        model.hub.streaming.forEach { connector ->
            ListRow(connector.label, connector.limits) {
                TextButton(onClick = { model.act { connector.open("") } }, enabled = connector.isInstalled) {
                    Text(if (connector.isInstalled) "Open" else "Not installed")
                }
            }
        }
    }
}

@Composable
private fun PlaylistSection(model: HubViewModel, data: MusicData) {
    var name by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<String?>(null) }
    Section("Playlists") {
        data.playlists.forEach { playlist ->
            ListRow(playlist.name, if (playlist.trackIds.size == 1) "1 track" else "${playlist.trackIds.size} tracks") {
                TextButton(
                    onClick = { model.act { musicPlayer.play(library.tracksOf(playlist)) } },
                    enabled = playlist.trackIds.isNotEmpty(),
                ) { Text("Play") }
                TextButton(onClick = { editing = if (editing == playlist.id) null else playlist.id }) {
                    Text(if (editing == playlist.id) "Done" else "Edit")
                }
            }
            if (editing == playlist.id) PlaylistEditor(model, playlist, data.tracks)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(name, { name = it }, label = { Text("New playlist") }, singleLine = true, modifier = Modifier.weight(1f))
            TextButton(
                onClick = {
                    val wanted = name
                    name = ""
                    model.act { library.createPlaylist(wanted) }
                },
                enabled = name.isNotBlank(),
            ) { Text("Create") }
        }
    }
}

/** Tracks in the playlist come first, in playing order, with buttons to move them. */
@Composable
private fun PlaylistEditor(model: HubViewModel, playlist: Playlist, tracks: List<Track>) {
    fun update(ids: List<String>) = model.act { library.setPlaylistTracks(playlist.id, ids) }
    val ids = playlist.trackIds
    val byId = tracks.associateBy { it.id }
    ids.mapNotNull(byId::get).forEachIndexed { index, track ->
        EditorRow(track, included = true, onToggle = { update(ids - track.id) }) {
            TextButton(onClick = { update(ids.swap(index, index - 1)) }, enabled = index > 0) { Text("Up") }
            TextButton(onClick = { update(ids.swap(index, index + 1)) }, enabled = index < ids.lastIndex) { Text("Down") }
        }
    }
    tracks.filterNot { it.id in ids }.forEach { track -> EditorRow(track, included = false, onToggle = { update(ids + track.id) }) }
    TextButton(onClick = { model.act { library.deletePlaylist(playlist.id) } }) { Text("Delete playlist") }
}

@Composable
private fun EditorRow(track: Track, included: Boolean, onToggle: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(included, onCheckedChange = { onToggle() })
        Text(track.title, Modifier.weight(1f))
        trailing()
    }
}

private fun List<String>.swap(from: Int, to: Int) = toMutableList().also {
    it[from] = this[to]
    it[to] = this[from]
}

private fun describe(track: Track) = listOfNotNull(
    track.artist.ifBlank { null },
    track.durationMillis.takeIf { it > 0 }?.let { "%d:%02d".format(it / 60_000, it / 1_000 % 60) },
    "Telegram".takeIf { track.source == TrackSource.TELEGRAM },
).joinToString(", ")
