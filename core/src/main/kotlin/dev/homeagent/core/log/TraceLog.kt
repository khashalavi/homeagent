package dev.homeagent.core.log

import dev.homeagent.core.store.Store
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class TraceKind { TOOL, INFO, ERROR }

@Serializable
data class TraceEntry(
    val atMillis: Long,
    val kind: TraceKind,
    val source: String,
    val message: String,
)

/** The tool call trace and error log. Keeps the newest [capacity] entries. */
class TraceLog(
    private val store: Store<List<TraceEntry>>,
    private val now: () -> Long = System::currentTimeMillis,
    private val capacity: Int = 400,
) {
    val entries: StateFlow<List<TraceEntry>> = store.state

    suspend fun tool(name: String, message: String) = add(TraceKind.TOOL, name, message)
    suspend fun info(source: String, message: String) = add(TraceKind.INFO, source, message)
    suspend fun error(source: String, message: String) = add(TraceKind.ERROR, source, message)
    suspend fun error(source: String, cause: Throwable) = error(source, describe(cause))
    suspend fun clear() { store.update { emptyList() } }

    private suspend fun add(kind: TraceKind, source: String, message: String) {
        val entry = TraceEntry(now(), kind, source, redact(message).take(MAX_LENGTH))
        store.update { (it + entry).takeLast(capacity) }
    }

    companion object {
        private const val MAX_LENGTH = 1_000

        // Bot tokens travel in the URL path, so an exception that quotes a URL would leak one.
        private val secrets = listOf(
            Regex("""bot\d+:[A-Za-z0-9_-]{20,}"""),
            Regex("""sk-or-[A-Za-z0-9-]{10,}"""),
            Regex("""(?i)bearer\s+[A-Za-z0-9._~+/=-]{8,}"""),
        )

        fun redact(text: String): String =
            secrets.fold(text) { acc, pattern -> pattern.replace(acc, "[redacted]") }

        fun describe(cause: Throwable): String =
            cause.message?.takeIf { it.isNotBlank() } ?: cause::class.simpleName ?: "Unknown error"
    }
}
