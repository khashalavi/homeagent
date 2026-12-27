package dev.homeagent.adapters.http

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

class HttpStatusException(val status: Int, val body: String) :
    IOException("HTTP $status${body.take(200).trim().let { if (it.isEmpty()) "" else ": $it" }}")

class HttpResult(val status: Int, val body: String, val retryAfterSeconds: Long?) {
    val isSuccessful get() = status in 200..299

    fun requireSuccess(): HttpResult = also { if (!isSuccessful) throw HttpStatusException(status, body) }

    fun json(): JsonElement = try {
        Json.parseToJsonElement(body)
    } catch (e: SerializationException) {
        throw IOException("The answer isn't valid JSON: ${body.take(120)}", e)
    }

    fun jsonObject(): JsonObject = json() as? JsonObject ?: throw IOException("Unexpected answer: ${body.take(120)}")
}

/**
 * Unencrypted HTTP is needed for Shelly plugs and similar devices, which Android can only allow for
 * the whole app. This puts the limit back: HTTP works on the local network, everything else needs
 * HTTPS. As a network interceptor it sees the resolved address before anything has been sent.
 */
internal class LocalCleartextOnly : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        if (!chain.request().isHttps) {
            val address = chain.connection()?.route()?.socketAddress?.address
            if (address == null || !isLocal(address)) {
                throw IOException("Unencrypted HTTP is only allowed on the local network. Use https://")
            }
        }
        return chain.proceed(chain.request())
    }
}

internal fun isLocal(address: InetAddress): Boolean {
    val bytes = address.address
    val uniqueLocalV6 = bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc
    // 100.64.0.0/10 is what Tailscale and similar VPNs hand out.
    val sharedV4 = bytes.size == 4 && bytes[0].toInt() == 100 && (bytes[1].toInt() and 0xc0) == 64
    return address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
        uniqueLocalV6 || sharedV4
}

object Http {
    val JSON = "application/json; charset=utf-8".toMediaType()
    private const val MAX_BODY_BYTES = 8L * 1024 * 1024

    /** Redirects stay off because custom auth headers would follow them to another host. */
    fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .followRedirects(false)
        .addNetworkInterceptor(LocalCleartextOnly())
        .build()

    fun jsonBody(value: JsonElement): RequestBody = value.toString().toRequestBody(JSON)

    fun url(base: String, path: String): String {
        val trimmed = base.trim().trimEnd('/')
        if (trimmed.isEmpty()) throw IOException("No address is configured")
        val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
        return withScheme + path
    }

    suspend fun send(client: OkHttpClient, request: Request): HttpResult = client.newCall(request).await { response ->
        val source = response.body.source()
        source.request(MAX_BODY_BYTES + 1)
        if (source.buffer.size > MAX_BODY_BYTES) throw IOException("The answer is too large")
        HttpResult(response.code, source.readUtf8(), response.header("Retry-After")?.toLongOrNull())
    }

    suspend fun download(client: OkHttpClient, request: Request, target: File, maxBytes: Long) {
        client.newCall(request).await { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code, "")
            target.outputStream().use { output ->
                val input = response.body.byteStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > maxBytes) throw IOException("The file is too large")
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    private suspend fun <T> Call.await(read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { response.use(read) }
                if (!continuation.isCancelled) continuation.resumeWith(result)
            }
        })
    }
}

/** Builds a request and turns a malformed address into an error the UI can show. */
fun request(url: String, build: Request.Builder.() -> Unit = {}): Request = try {
    Request.Builder().url(url).apply(build).build()
} catch (e: IllegalArgumentException) {
    throw IOException("Invalid address", e)
}
