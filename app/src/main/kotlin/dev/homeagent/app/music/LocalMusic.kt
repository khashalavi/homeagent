package dev.homeagent.app.music

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import dev.homeagent.app.audio.AndroidAudioRouter
import dev.homeagent.core.music.MusicPlayer
import dev.homeagent.core.music.PlayerAction
import dev.homeagent.core.music.PlayerState
import dev.homeagent.core.music.Track
import dev.homeagent.core.music.TrackHint
import dev.homeagent.core.music.TrackImporter
import dev.homeagent.core.music.TrackSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Plays files from the library. The session makes the buttons on Bluetooth speakers work. */
class ExoMusicPlayer(
    private val context: Context,
    private val router: AndroidAudioRouter,
    private val routeKey: () -> String?,
    private val onError: (String) -> Unit,
) : MusicPlayer {
    private val mutableState = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = mutableState.asStateFlow()
    private var player: ExoPlayer? = null
    private var session: MediaSession? = null
    private var queue: List<Track> = emptyList()

    override suspend fun play(tracks: List<Track>, startIndex: Int) = withContext(Dispatchers.Main) {
        val existing = withContext(Dispatchers.IO) { tracks.filter { File(it.path).exists() } }
        if (existing.isEmpty()) throw IOException("The music files are missing")
        queue = existing
        val start = tracks.getOrNull(startIndex)?.let(existing::indexOf)?.coerceAtLeast(0) ?: 0
        with(player ?: create()) {
            applyRoute(this)
            setMediaItems(existing.map(::mediaItem), start, C.TIME_UNSET)
            prepare()
            play()
        }
    }

    override suspend fun control(action: PlayerAction) = withContext(Dispatchers.Main) {
        val current = player ?: throw IllegalStateException("No local music is playing")
        when (action) {
            PlayerAction.PLAY -> current.play()
            PlayerAction.PAUSE -> current.pause()
            PlayerAction.NEXT -> current.seekToNextMediaItem()
            PlayerAction.PREVIOUS -> current.seekToPrevious()
            PlayerAction.STOP -> release()
        }
    }

    suspend fun routeChanged() = withContext(Dispatchers.Main) { player?.let(::applyRoute) ?: Unit }

    @OptIn(UnstableApi::class)
    private fun applyRoute(target: ExoPlayer) = target.setPreferredAudioDevice(router.outputDevice(routeKey()))

    @OptIn(UnstableApi::class)
    private fun create(): ExoPlayer {
        val attributes = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        val created = ExoPlayer.Builder(context)
            // Handles ducking while the assistant speaks and pausing while it listens.
            .setAudioAttributes(attributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        created.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                mutableState.value = PlayerState(queue.getOrNull(player.currentMediaItemIndex), player.isPlaying)
                if (player.playbackState == Player.STATE_ENDED) release()
            }

            override fun onPlayerError(error: PlaybackException) {
                onError("Playback failed: ${error.errorCodeName}")
                release()
            }
        })
        player = created
        session = MediaSession.Builder(context, created).build()
        return created
    }

    private fun release() {
        session?.release()
        player?.release()
        session = null
        player = null
        queue = emptyList()
        mutableState.value = PlayerState()
    }

    private fun mediaItem(track: Track) = MediaItem.Builder()
        .setMediaId(track.id)
        .setUri(Uri.fromFile(File(track.path)))
        .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist).build())
        .build()
}

/** Moves files into the app's private music folder and reads their tags. */
class AndroidTrackImporter(private val context: Context) : TrackImporter {
    private val folder = File(context.filesDir, "music")

    override suspend fun import(file: File, hint: TrackHint): Track = withContext(Dispatchers.IO) {
        val tags = readTags(file)
        folder.mkdirs()
        val safeId = hint.id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val extension = hint.fileName.substringAfterLast('.', "").filter(Char::isLetterOrDigit).take(5).ifEmpty { "audio" }
        val target = File(folder, "$safeId.$extension")
        Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        Track(
            id = hint.id,
            path = target.path,
            title = tags.title.ifBlank { hint.title }.ifBlank { hint.fileName.substringBeforeLast('.') },
            artist = tags.artist.ifBlank { hint.artist },
            durationMillis = tags.durationMillis,
            source = hint.source,
        )
    }

    suspend fun importUri(uri: Uri): Track = withContext(Dispatchers.IO) {
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "track"
        val temp = File.createTempFile("import", ".part", context.cacheDir)
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("\"$name\" can't be opened")
            input.use { source -> temp.outputStream().use(source::copyTo) }
            import(temp, TrackHint("im-${UUID.randomUUID()}", name, source = TrackSource.IMPORTED))
        } finally {
            temp.delete()
        }
    }

    suspend fun delete(track: Track) = withContext(Dispatchers.IO) {
        val file = File(track.path)
        if (file.parentFile == folder) file.delete()
        Unit
    }

    private class Tags(val title: String, val artist: String, val durationMillis: Long)

    private fun readTags(file: File): Tags = MediaMetadataRetriever().use { reader ->
        try {
            reader.setDataSource(file.path)
        } catch (e: RuntimeException) {
            throw IOException("This isn't a readable audio file", e)
        }
        Tags(
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty(),
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty(),
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
        )
    }
}
