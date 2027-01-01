/** Rewrites JSON-RPC tools/list responses to preserve exact catalog input and output schemas. */
package io.github.psd2live.agent

import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.response.ApplicationSendPipeline
import kotlinx.serialization.json.*

/** Retain root schema constraints omitted by the SDK's narrow ToolSchema at the JSON transport boundary. */
fun Application.installExactToolPublication(catalog: AgentToolCatalog) =
    installExactToolPublication { catalog }

/** Per-session variant that resolves the active [AgentToolCatalog] for the current `mcp-session-id`. */
fun Application.installExactToolPublication(resolveCatalog: (String?) -> AgentToolCatalog) {
    sendPipeline.intercept(ApplicationSendPipeline.After) {
        val content = subject as? OutgoingContent.ByteArrayContent ?: return@intercept
        if (content.contentType?.match(ContentType.Application.Json) != true) return@intercept
        val original = content.bytes()
        // Image results can be large. Scan bytes before allocating a second JSON tree for a catalog response.
        if (!original.containsToolList()) return@intercept
        val response = runCatching { Json.parseToJsonElement(original.decodeToString()) }.getOrNull() as? JsonObject
            ?: return@intercept
        val sessionId = call.request.header("mcp-session-id") ?: call.response.headers["mcp-session-id"]
        val rewritten = response.withExactToolPublication(resolveCatalog(sessionId))
        if (rewritten == response) return@intercept
        val bytes = rewritten.toString().encodeToByteArray()
        proceedWith(object : OutgoingContent.ByteArrayContent() {
            override val contentType = content.contentType
            override val status = content.status
            override val headers = content.headers
            override val contentLength = bytes.size.toLong()
            override fun bytes() = bytes
        })
    }
}

private fun ByteArray.containsToolList(): Boolean {
    val name = "\"tools\"".encodeToByteArray()
    for (start in indices) {
        if (start + name.size > size || this[start] != name[0]) continue
        if (name.indices.any { this[start + it] != name[it] }) continue
        var end = start + name.size
        fun skipWhitespace() { while (end < size && when (this[end].toInt()) { 9, 10, 13, 32 -> true; else -> false }) end++ }
        skipWhitespace()
        if (end >= size || this[end++].toInt() != ':'.code) continue
        skipWhitespace()
        if (end < size && this[end].toInt() == '['.code) return true
    }
    return false
}

fun JsonObject.withExactToolPublication(catalog: AgentToolCatalog): JsonObject {
    if (this["jsonrpc"] != JsonPrimitive("2.0")) return this
    val result = this["result"] as? JsonObject ?: return this
    val tools = result["tools"] as? JsonArray ?: return this
    val published = tools.map { item ->
        val tool = item.jsonObject
        val entry = catalog.tools[tool.getValue("name").jsonPrimitive.content] ?: return@map tool
        val withInput = tool + ("inputSchema" to entry.inputSchema)
        JsonObject(entry.outputSchema?.let { withInput + ("outputSchema" to it) } ?: (withInput - "outputSchema"))
    }
    return JsonObject(this + ("result" to JsonObject(result + ("tools" to JsonArray(published)))))
}
