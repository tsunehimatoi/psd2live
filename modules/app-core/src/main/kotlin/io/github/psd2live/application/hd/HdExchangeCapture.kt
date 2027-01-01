/** Optional local diagnostic capture of HTTP exchanges for SVG vectorization. */
package io.github.psd2live.application

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** Optional, local diagnostics. Only the host can choose a capture directory. Original art is
 * written there, so recording is off by default. Keep one directory per physical HTTP exchange. */
object HdExchangeCapture {
    fun send(request: HttpRequest, png: ByteArray, exchange: () -> HttpResponse<ByteArray>): HttpResponse<ByteArray> {
        val root = System.getProperty("psd2live.svg.captureDirectory")?.takeIf(String::isNotBlank) ?: return exchange()
        val folder = Files.createTempDirectory(Files.createDirectories(Path.of(root)), "exchange-")
        val start = Instant.now()
        Files.write(folder.resolve("input.png"), png)
        Files.writeString(folder.resolve("request.json"), buildJsonObject {
            put("start", start.toString())
            put("method", request.method())
            put("uri", request.uri().toString())
            put("origin", request.headers().firstValue("Origin").orElse(""))
            put("content_type", request.headers().firstValue("Content-Type").orElse(""))
            put("bytes", png.size)
        }.toString())
        try {
            val response = exchange()
            Files.write(folder.resolve(if (response.statusCode() == 200) "raw.svg" else "error.body"), response.body())
            Files.writeString(folder.resolve("response.json"), buildJsonObject {
                put("finish", Instant.now().toString())
                put("http", response.statusCode())
                put("bytes", response.body().size)
                put("content_type", response.headers().firstValue("Content-Type").orElse(""))
            }.toString())
            return response
        } catch (failure: Exception) {
            Files.writeString(folder.resolve("failure.json"), buildJsonObject {
                put("finish", Instant.now().toString())
                put("type", failure.javaClass.name)
                put("message", failure.message.orEmpty())
            }.toString())
            throw failure
        }
    }
}
