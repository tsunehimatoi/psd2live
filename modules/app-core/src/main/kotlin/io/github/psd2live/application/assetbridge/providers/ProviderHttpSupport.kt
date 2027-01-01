/**
 * Shared JDK HTTP, multipart, retry, Base64, and JSON helpers for asset bridge providers.
 */
package io.github.psd2live.application.assetbridge.providers

import io.github.psd2live.application.assetbridge.AssetBridgeException
import io.github.psd2live.application.assetbridge.AssetBridgeSecrets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Base64
import java.util.UUID

/** Shared JDK-21 HTTP, multipart, retry, and JSON helpers for asset bridge providers. */
object ProviderHttpSupport {
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun buildClient(
        proxyUrl: String? = null,
        connectTimeoutSeconds: Long = 15L,
    ): HttpClient {
        val builder = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(connectTimeoutSeconds))
            .followRedirects(HttpClient.Redirect.NORMAL)
        proxyUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val uri = URI.create(if ("://" in raw) raw else "http://$raw")
            val host = uri.host ?: throw AssetBridgeException("Invalid HTTP proxy URL: $raw")
            val port = if (uri.port > 0) uri.port else 8080
            builder.proxy(ProxySelector.of(InetSocketAddress(host, port)))
        }
        return builder.build()
    }

    suspend fun sendWithRetry(
        client: HttpClient,
        requestBuilder: () -> HttpRequest,
        maxRetries: Int = 3,
        initialBackoffMs: Long = 400L,
        checkpoint: () -> Unit = {},
    ): HttpResponse<ByteArray> {
        var lastError: Throwable? = null
        for (attempt in 0..maxRetries) {
            checkpoint()
            try {
                val resp = client.send(requestBuilder(), HttpResponse.BodyHandlers.ofByteArray())
                val status = resp.statusCode()
                if (status != 429 && status != 502 && status != 503 && status != 504) {
                    return resp
                }
                if (attempt == maxRetries) return resp
                val retryAfterSec = resp.headers().firstValue("retry-after").orElse(null)?.toLongOrNull()
                val sleepMs = if (retryAfterSec != null && retryAfterSec in 1..15) {
                    retryAfterSec * 1000L
                } else {
                    minOf(8_000L, initialBackoffMs * (1L shl attempt))
                }
                sleepInterruptible(sleepMs, checkpoint)
            } catch (e: CancellationException) {
                throw e
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt == maxRetries) {
                    throw AssetBridgeException(
                        "HTTP request failed after ${attempt + 1} attempts: ${AssetBridgeSecrets.redact(e.message ?: e::class.simpleName.orEmpty())}",
                        retryable = true,
                        cause = e,
                    )
                }
                sleepInterruptible(minOf(5_000L, initialBackoffMs * (1L shl attempt)), checkpoint)
            }
        }
        throw AssetBridgeException("HTTP request exhausted retries", retryable = true, cause = lastError)
    }

    suspend fun sleepInterruptible(totalMs: Long, checkpoint: () -> Unit) {
        var remaining = totalMs
        while (remaining > 0L) {
            checkpoint()
            val slice = minOf(remaining, 100L)
            delay(slice)
            remaining -= slice
        }
        checkpoint()
    }

    suspend fun downloadBytes(
        client: HttpClient,
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 120L,
        checkpoint: () -> Unit = {},
    ): ByteArray {
        val resp = sendWithRetry(
            client = client,
            requestBuilder = {
                val b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .GET()
                headers.forEach { (k, v) -> b.header(k, v) }
                b.build()
            },
            checkpoint = checkpoint,
        )
        if (resp.statusCode() !in 200..299) {
            throw AssetBridgeException(
                "Failed to download output image (HTTP ${resp.statusCode()}): ${resp.body().decodeToString().take(300)}",
                retryable = resp.statusCode() >= 500 || resp.statusCode() == 429,
                httpStatus = resp.statusCode(),
            )
        }
        return resp.body()
    }

    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun decodeBase64(b64: String): ByteArray {
        val clean = if (b64.startsWith("data:", ignoreCase = true) && "," in b64) {
            b64.substringAfter(",")
        } else {
            b64
        }
        return Base64.getMimeDecoder().decode(clean.trim())
    }

    fun toPngDataUri(pngBytes: ByteArray): String = "data:image/png;base64,${encodeBase64(pngBytes)}"

    fun isLoopbackUrl(url: String): Boolean {
        val host = runCatching { URI.create(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
    }

    fun validateUrl(url: String): String? {
        return try {
            val uri = URI.create(url)
            if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                "Invalid HTTP(S) URL: $url"
            } else null
        } catch (_: Exception) {
            "Malformed URL: $url"
        }
    }

    fun normalizeBaseUrl(raw: String): String = raw.trim().trimEnd('/')

    fun buildMultipartBody(parts: List<MultipartPart>): Pair<String, ByteArray> {
        val boundary = "----PSD2LiveBoundary${UUID.randomUUID().toString().replace("-", "")}"
        val out = ByteArrayOutputStream()
        fun writeAscii(s: String) = out.write(s.toByteArray(StandardCharsets.UTF_8))
        for (part in parts) {
            writeAscii("--$boundary\r\n")
            if (part.filename != null) {
                writeAscii("Content-Disposition: form-data; name=\"${part.name}\"; filename=\"${part.filename}\"\r\n")
                writeAscii("Content-Type: ${part.contentType ?: "application/octet-stream"}\r\n\r\n")
            } else {
                writeAscii("Content-Disposition: form-data; name=\"${part.name}\"\r\n\r\n")
            }
            out.write(part.bytes)
            writeAscii("\r\n")
        }
        writeAscii("--$boundary--\r\n")
        return "multipart/form-data; boundary=$boundary" to out.toByteArray()
    }

    class MultipartPart(
        val name: String,
        val bytes: ByteArray,
        val filename: String? = null,
        val contentType: String? = null,
    ) {
        companion object {
            fun text(name: String, value: String) = MultipartPart(name, value.toByteArray(StandardCharsets.UTF_8))
            fun file(name: String, filename: String, contentType: String, bytes: ByteArray) =
                MultipartPart(name, bytes, filename, contentType)
        }
    }

    fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    fun JsonObject.bool(key: String, default: Boolean): Boolean = this[key]?.jsonPrimitive?.booleanOrNull ?: default
    fun JsonObject.int(key: String, default: Int): Int = this[key]?.jsonPrimitive?.intOrNull ?: default
    fun JsonObject.double(key: String, default: Double): Double = this[key]?.jsonPrimitive?.doubleOrNull ?: default
    fun JsonObject.headersMap(key: String = "headers"): Map<String, String> =
        (this[key] as? JsonObject)?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }?.toMap().orEmpty()

    /** Resolves a simple dot/index path like `output.results.0.url` inside a [JsonElement]. */
    fun extractJsonPath(root: JsonElement, path: String): JsonElement? {
        var cur: JsonElement = root
        for (segment in path.split('.').filter { it.isNotBlank() }) {
            cur = when (cur) {
                is JsonObject -> cur[segment] ?: return null
                is JsonArray -> {
                    val idx = segment.toIntOrNull() ?: return null
                    cur.getOrNull(idx) ?: return null
                }
                else -> return null
            }
        }
        return cur
    }

    fun parseJsonObject(bytes: ByteArray): JsonObject =
        json.parseToJsonElement(bytes.decodeToString()).jsonObject

    fun errorMessageFromBody(status: Int, body: ByteArray): String {
        val text = body.decodeToString().trim()
        val parsedMsg = runCatching {
            val obj = json.parseToJsonElement(text).jsonObject
            (obj["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                ?: obj["error"]?.jsonPrimitive?.contentOrNull
                ?: obj["message"]?.jsonPrimitive?.contentOrNull
                ?: obj["detail"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        val raw = parsedMsg ?: text.take(400)
        return AssetBridgeSecrets.redact("HTTP $status: $raw")
    }

    fun validateArgvNoControlChars(argv: List<String>) {
        require(argv.isNotEmpty()) { "Command argv must not be empty" }
        for (arg in argv) {
            if (arg.any { it == '\u0000' || it == '\r' || it == '\n' }) {
                throw AssetBridgeException("Rejected CLI argument containing forbidden control characters")
            }
        }
    }
}
