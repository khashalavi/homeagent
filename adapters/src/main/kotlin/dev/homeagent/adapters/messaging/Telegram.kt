package dev.homeagent.adapters.messaging

import dev.homeagent.adapters.http.Http
import dev.homeagent.adapters.http.HttpStatusException
import dev.homeagent.adapters.http.request
import dev.homeagent.adapters.http.obj
import dev.homeagent.adapters.http.text
import dev.homeagent.core.log.TraceLog
import dev.homeagent.core.messaging.Channel
import dev.homeagent.core.messaging.ContactBook
import dev.homeagent.core.messaging.MessageSender
import dev.homeagent.core.music.MusicLibrary
import dev.homeagent.core.music.TrackHint
import dev.homeagent.core.music.TrackImporter
import dev.homeagent.core.music.TrackSource
import dev.homeagent.core.store.Store
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import okhttp3.OkHttpClient

/** The Telegram Bot API. The token is part of every URL, so URLs never go into error messages. */
class TelegramBot(client: OkHttpClient, private val token: () -> String?, private val apiBase: () -> String) {
    private val http = client.newBuilder().readTimeout(70, TimeUnit.SECONDS).build()

    suspend fun sendMessage(chatId: String, text: String) {
        call("sendMessage", buildJsonObject {
            put("chat_id", chatId)
            put("text", text)
        })
    }

    /** @return the bot's user name, as a check that the token works. */
    suspend fun userName(): String = (call("getMe") as? JsonObject)?.text("username") ?: throw IOException("Unexpected answer")

    suspend fun updates(offset: Long, waitSeconds: Int): List<JsonObject> {
        val result = call("getUpdates", buildJsonObject {
            put("offset", offset)
            put("timeout", waitSeconds)
            putJsonArray("allowed_updates") { add("message") }
        })
        return (result as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    }

    suspend fun download(fileId: String, target: File) {
        val path = (call("getFile", buildJsonObject { put("file_id", fileId) }) as? JsonObject)?.text("file_path")
            ?: throw IOException("Telegram returned no file")
        Http.download(http, request("${base()}/file/bot${requireToken()}/$path"), target, MAX_FILE_BYTES)
    }

    private suspend fun call(method: String, body: JsonObject = JsonObject(emptyMap())): JsonElement {
        val result = Http.send(http, request("${base()}/bot${requireToken()}/$method") { post(Http.jsonBody(body)) })
        val answer = result.jsonObject()
        if ((answer["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            throw HttpStatusException(result.status, "Telegram: ${answer.text("description") ?: "unknown error"}")
        }
        return answer["result"] ?: throw IOException("Telegram returned no result")
    }

    private fun base() = apiBase().trim().trimEnd('/')
    private fun requireToken() = token()?.takeIf { it.isNotBlank() } ?: throw IOException("No Telegram bot token is set")

    companion object {
        /** Telegram's own limit for bots on the public server. */
        const val PUBLIC_DOWNLOAD_LIMIT = 20L * 1024 * 1024
        private const val MAX_FILE_BYTES = 500L * 1024 * 1024
    }
}

class TelegramSender(private val bot: TelegramBot) : MessageSender {
    override val channel = Channel.TELEGRAM
    override suspend fun send(address: String, text: String) = bot.sendMessage(address, text)
}

/**
 * Collects audio files that approved contacts send to the bot. A hashtag in the caption chooses
 * the playlist. Text messages are not passed to the assistant.
 */
class TelegramMusicInbox(
    private val bot: TelegramBot,
    private val contacts: ContactBook,
    private val importer: TrackImporter,
    private val library: MusicLibrary,
    private val offset: Store<Long>,
    private val tempDir: File,
    private val usesPublicServer: () -> Boolean,
    private val log: TraceLog,
) {
    suspend fun poll(waitSeconds: Int) {
        bot.updates(offset.state.value, waitSeconds).forEach { update ->
            val id = (update["update_id"] as? JsonPrimitive)?.longOrNull ?: return@forEach
            try {
                update.obj("message")?.let { handle(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("telegram", e)
            }
            // Advanced even after a failure: one broken file must not block everything behind it.
            offset.update { maxOf(it, id + 1) }
        }
    }

    private suspend fun handle(message: JsonObject) {
        val chat = message.obj("chat")?.text("id") ?: return
        val contact = contacts.contacts.value.find { it.telegramChatId == chat }
        if (contact == null) {
            log.info("telegram", "Ignored a message from chat ID $chat. Add it under People to approve it.")
            return
        }
        val audio = message.obj("audio")
            ?: message.obj("document")?.takeIf { it.text("mime_type")?.startsWith("audio/") == true }
            ?: return
        val fileId = audio.text("file_id") ?: return
        val size = (audio["file_size"] as? JsonPrimitive)?.longOrNull ?: 0
        val label = audio.text("title") ?: audio.text("file_name") ?: "audio file"
        if (usesPublicServer() && size > TelegramBot.PUBLIC_DOWNLOAD_LIMIT) {
            log.error("telegram", "\"$label\" is over 20 MB, which bots can't download from Telegram's public server")
            return
        }
        tempDir.mkdirs()
        val temp = File.createTempFile("telegram", ".part", tempDir)
        try {
            bot.download(fileId, temp)
            val track = importer.import(
                temp,
                TrackHint(
                    id = "tg-" + (audio.text("file_unique_id") ?: fileId.takeLast(24)),
                    fileName = audio.text("file_name") ?: "track.mp3",
                    title = audio.text("title").orEmpty(),
                    artist = audio.text("performer").orEmpty(),
                    source = TrackSource.TELEGRAM,
                ),
            )
            library.addTrack(track)
            val playlist = HASHTAG.find(message.text("caption").orEmpty())?.groupValues?.get(1)?.replace('_', ' ')
            library.addToPlaylist(playlist ?: DEFAULT_PLAYLIST, track.id)
            log.info("telegram", "Added \"${track.title}\" from ${contact.name}")
        } finally {
            temp.delete()
        }
    }

    private companion object {
        val HASHTAG = Regex("""#([\p{L}\p{N}_]+)""")
        const val DEFAULT_PLAYLIST = "Telegram"
    }
}
