package dev.homeagent.core.tools

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Something the model can call. Throw [ToolInputException] for mistakes the model can correct. */
interface Tool {
    val name: String
    val description: String

    /** JSON Schema of the arguments. */
    val parameters: JsonObject
    suspend fun execute(arguments: JsonObject): JsonElement
}

class ToolInputException(message: String, cause: Throwable? = null) : Exception(message, cause)

class FunctionTool(
    override val name: String,
    override val description: String,
    override val parameters: JsonObject,
    private val run: suspend (JsonObject) -> JsonElement,
) : Tool {
    override suspend fun execute(arguments: JsonObject) = run(arguments)
}

class SchemaBuilder {
    internal val properties = linkedMapOf<String, JsonObject>()
    internal val required = mutableListOf<String>()

    fun string(name: String, description: String, required: Boolean = false, options: List<String>? = null) =
        property(name, "string", description, required) {
            options?.let { put("enum", JsonArray(it.map(::JsonPrimitive))) }
        }

    fun integer(name: String, description: String, required: Boolean = false) =
        property(name, "integer", description, required)

    fun boolean(name: String, description: String, required: Boolean = false) =
        property(name, "boolean", description, required)

    private fun property(
        name: String,
        type: String,
        description: String,
        isRequired: Boolean,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ) {
        properties[name] = buildJsonObject {
            put("type", type)
            put("description", description)
            extra()
        }
        if (isRequired) required += name
    }
}

fun schema(build: SchemaBuilder.() -> Unit = {}): JsonObject {
    val builder = SchemaBuilder().apply(build)
    return buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { builder.properties.forEach { (name, value) -> put(name, value) } }
        put("required", JsonArray(builder.required.map(::JsonPrimitive)))
    }
}

fun JsonObject.text(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

fun JsonObject.requireText(name: String): String = text(name) ?: throw ToolInputException("\"$name\" is missing")

fun JsonObject.integer(name: String): Int? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive.contentOrNull == null) return null
    // Models sometimes send 5.0 or "5".
    val value = primitive.doubleOrNull ?: primitive.content.toDoubleOrNull()
    if (value == null || value % 1.0 != 0.0 || value !in -1e9..1e9) throw ToolInputException("\"$name\" must be a whole number")
    return value.toInt()
}

fun JsonObject.flag(name: String): Boolean? = (this[name] as? JsonPrimitive)?.let {
    it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull()
}

inline fun <reified T : Enum<T>> JsonObject.option(name: String): T? = text(name)?.let { value ->
    enumValues<T>().find { it.name.equals(value, ignoreCase = true) }
        ?: throw ToolInputException("\"$name\" must be one of ${enumValues<T>().joinToString { it.name.lowercase() }}")
}

/** Reads a local date and time such as 2026-12-27T18:00 in the phone's time zone. */
fun JsonObject.localTime(name: String, zone: ZoneId): Long? = text(name)?.let { value ->
    try {
        LocalDateTime.parse(value).atZone(zone).toInstant().toEpochMilli()
    } catch (e: DateTimeException) {
        throw ToolInputException("\"$name\" must be a local time like 2026-12-27T18:00", e)
    }
}

fun ok(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
    put("ok", true)
    build()
}
