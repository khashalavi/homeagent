package dev.homeagent.app.music

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import dev.homeagent.core.music.StreamingConnector

/**
 * Opens a search in another app. None of the three offers an interface to stream inside our app
 * without their own SDK, account and terms, so playback stays in theirs.
 */
class AppLinkConnector(
    private val context: Context,
    override val id: String,
    override val label: String,
    override val limits: String,
    private val packageName: String,
    private val searchLink: (String) -> Uri,
    private val isAppVisible: () -> Boolean,
) : StreamingConnector {
    override val isInstalled: Boolean
        get() = context.packageManager.getLaunchIntentForPackage(packageName) != null

    override suspend fun open(query: String): String {
        val launch = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: throw IllegalStateException("$label isn't installed on this phone")
        // Android silently drops screens started from the background, so say so instead.
        check(isAppVisible()) { "$label can only be opened while Home Agent is on the screen" }
        if (query.isBlank()) {
            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "$label was opened"
        }
        val playSearch = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .setPackage(packageName)
            .putExtra(SearchManager.QUERY, query)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(playSearch)
            return "$label was asked to play \"$query\". Whether it starts on its own is up to the app."
        } catch (_: ActivityNotFoundException) {
            val link = Intent(Intent.ACTION_VIEW, searchLink(query)).setPackage(packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(link)
            return "$label shows the search results for \"$query\". Playback has to be started there."
        }
    }

    companion object {
        fun all(context: Context, isAppVisible: () -> Boolean): List<StreamingConnector> = listOf(
            AppLinkConnector(
                context, "spotify", "Spotify",
                "Opens a search in the Spotify app. Control inside Home Agent would need Spotify's App Remote SDK and a registered developer app.",
                "com.spotify.music", { Uri.parse("spotify:search:" + Uri.encode(it)) }, isAppVisible,
            ),
            AppLinkConnector(
                context, "youtube_music", "YouTube Music",
                "Opens a search in the YouTube Music app. There is no official playback API, and background playback needs Premium.",
                "com.google.android.apps.youtube.music",
                { Uri.parse("https://music.youtube.com/search?q=" + Uri.encode(it)) }, isAppVisible,
            ),
            AppLinkConnector(
                context, "amazon_music", "Amazon Music",
                "Opens a search in the Amazon Music app. Its tracks are DRM-protected and can't be added to local playlists.",
                "com.amazon.mp3", { Uri.parse("https://music.amazon.com/search/" + Uri.encode(it)) }, isAppVisible,
            ),
        )
    }
}
