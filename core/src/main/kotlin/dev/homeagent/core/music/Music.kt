package dev.homeagent.core.music

import dev.homeagent.core.store.Store
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class TrackSource { IMPORTED, TELEGRAM }

@Serializable
data class Track(
    val id: String,
    val path: String,
    val title: String,
    val artist: String = "",
    val durationMillis: Long = 0,
    val source: TrackSource = TrackSource.IMPORTED,
)

@Serializable
data class Playlist(val id: String, val name: String, val trackIds: List<String> = emptyList())

@Serializable
data class MusicData(val tracks: List<Track> = emptyList(), val playlists: List<Playlist> = emptyList())

class MusicLibrary(private val store: Store<MusicData>, private val newId: () -> String) {
    val data: StateFlow<MusicData> = store.state

    suspend fun addTrack(track: Track) {
        store.update { data -> data.copy(tracks = data.tracks.filterNot { it.id == track.id } + track) }
    }

    suspend fun removeTrack(id: String) {
        store.update { data ->
            data.copy(
                tracks = data.tracks.filterNot { it.id == id },
                playlists = data.playlists.map { it.copy(trackIds = it.trackIds - id) },
            )
        }
    }

    suspend fun createPlaylist(name: String): Playlist {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "A playlist needs a name" }
        require(data.value.playlists.none { it.name.equals(clean, ignoreCase = true) }) {
            "A playlist named \"$clean\" already exists"
        }
        val playlist = Playlist(newId(), clean)
        store.update { it.copy(playlists = it.playlists + playlist) }
        return playlist
    }

    suspend fun deletePlaylist(id: String) {
        store.update { data -> data.copy(playlists = data.playlists.filterNot { it.id == id }) }
    }

    suspend fun setPlaylistTracks(id: String, trackIds: List<String>) {
        store.update { data ->
            data.copy(playlists = data.playlists.map { if (it.id == id) it.copy(trackIds = trackIds) else it })
        }
    }

    suspend fun addToPlaylist(playlistName: String, trackId: String) {
        val playlist = data.value.playlists.find { it.name.equals(playlistName, ignoreCase = true) }
            ?: createPlaylist(playlistName)
        store.update { data ->
            data.copy(
                playlists = data.playlists.map {
                    if (it.id == playlist.id && trackId !in it.trackIds) it.copy(trackIds = it.trackIds + trackId) else it
                },
            )
        }
    }

    fun tracksOf(playlist: Playlist): List<Track> {
        val byId = data.value.tracks.associateBy { it.id }
        return playlist.trackIds.mapNotNull(byId::get)
    }

    /** A playlist whose name matches wins over individual tracks. An empty query means everything. */
    fun find(query: String): List<Track> {
        val terms = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (terms.isEmpty()) return data.value.tracks
        data.value.playlists.find { it.name.equals(query.trim(), ignoreCase = true) }?.let { return tracksOf(it) }
        return data.value.tracks.filter { track ->
            val text = "${track.title} ${track.artist}".lowercase()
            terms.all { it in text }
        }
    }
}

enum class PlayerAction { PLAY, PAUSE, NEXT, PREVIOUS, STOP }

data class PlayerState(val track: Track? = null, val playing: Boolean = false)

interface MusicPlayer {
    val state: StateFlow<PlayerState>
    suspend fun play(tracks: List<Track>, startIndex: Int = 0)
    suspend fun control(action: PlayerAction)
}

/** Hands a search over to another music app. We neither stream nor download from these services. */
interface StreamingConnector {
    val id: String
    val label: String
    val limits: String
    val isInstalled: Boolean

    /** @return a sentence describing what actually happened. */
    suspend fun open(query: String): String
}

/** What a source knows about an audio file before it has been read. */
data class TrackHint(
    val id: String,
    val fileName: String,
    val title: String = "",
    val artist: String = "",
    val source: TrackSource,
)

/** Moves a downloaded file into the app's music folder and reads its tags. */
fun interface TrackImporter {
    suspend fun import(file: java.io.File, hint: TrackHint): Track
}
