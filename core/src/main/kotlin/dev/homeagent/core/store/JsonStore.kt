package dev.homeagent.core.store

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Observable state that survives a restart. */
interface Store<T> {
    val state: StateFlow<T>
    suspend fun update(transform: (T) -> T): T
}

/**
 * One JSON document on disk. Writes go to a temporary file that then replaces the old one, so a
 * crash mid-write leaves the previous version intact. An unreadable file is kept as `*.corrupt`.
 */
class JsonStore<T>(
    private val file: File,
    private val serializer: KSerializer<T>,
    default: T,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : Store<T> {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(load(default))
    override val state: StateFlow<T> = mutableState.asStateFlow()

    override suspend fun update(transform: (T) -> T): T = mutex.withLock {
        val next = transform(mutableState.value)
        if (next != mutableState.value) {
            withContext(io) { write(next) }
            mutableState.value = next
        }
        next
    }

    private fun load(default: T): T {
        if (!file.exists()) return default
        return try {
            json.decodeFromString(serializer, file.readText())
        } catch (_: SerializationException) {
            quarantine()
            default
        } catch (_: IllegalArgumentException) {
            quarantine()
            default
        }
    }

    private fun quarantine() {
        val backup = File(file.path + ".corrupt")
        Files.move(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun write(value: T) {
        file.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp")
        temp.writeText(json.encodeToString(serializer, value))
        Files.move(
            temp.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }

    private companion object {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }
    }
}

/** Non-persistent [Store] for tests and previews. */
class MemoryStore<T>(initial: T) : Store<T> {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(initial)
    override val state: StateFlow<T> = mutableState.asStateFlow()

    override suspend fun update(transform: (T) -> T): T = mutex.withLock {
        transform(mutableState.value).also { mutableState.value = it }
    }
}
