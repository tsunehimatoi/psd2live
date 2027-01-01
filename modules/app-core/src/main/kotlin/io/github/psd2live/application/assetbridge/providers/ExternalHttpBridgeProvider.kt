/**
 * Lightweight external HTTP bridge adapter (`GET /health` and `POST /process`).
 * Enforces loopback restrictions when a local auth token is configured unless `allowRemote=true`.
 */
package io.github.psd2live.application.assetbridge.providers

import io.github.psd2live.application.assetbridge.AlphaHandlingMode
import io.github.psd2live.application.assetbridge.AlphaSafePipeline
import io.github.psd2live.application.assetbridge.AssetBridgeConstants
import io.github.psd2live.application.assetbridge.AssetBridgeException
import io.github.psd2live.application.assetbridge.AssetBridgeImageIo
import io.github.psd2live.application.assetbridge.AssetTaskKind
import io.github.psd2live.application.assetbridge.BridgeCapabilities
import io.github.psd2live.application.assetbridge.BridgeItemInput
import io.github.psd2live.application.assetbridge.BridgeItemOutput
import io.github.psd2live.application.assetbridge.ExecutionMode
import io.github.psd2live.application.assetbridge.ImageBridgeProvider
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.bool
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.headersMap
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.int
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Standard lightweight external HTTP bridge adapter (`GET /health` + `POST /process`).
 *
 * Enforces loopback host restriction (`127.0.0.1` / `localhost` / `::1`) whenever a local auth
 * token is configured unless `allowRemote=true` is explicitly set.
 */
class ExternalHttpBridgeProvider : ImageBridgeProvider {
    override val id: String = ID
    override val isLocal: Boolean = true
    override val capabilities: BridgeCapabilities = BridgeCapabilities(
        supportedTasks = setOf(
            AssetTaskKind.UPSCALE,
            AssetTaskKind.EDIT_INPAINT,
            AssetTaskKind.DECOMPOSE_LAYERS,
            AssetTaskKind.VECTORIZE,
        ),
        supportedScales = setOf(1, 2, 3, 4),
        supportsCustomPrompt = true,
        nativeAlpha = true,
        executionMode = ExecutionMode.HTTP_SYNC,
        maxInputSide = 4096,
        maxOutputPixels = AssetBridgeConstants.MAX_OUTPUT_PIXELS,
        defaultAlphaMode = AlphaHandlingMode.NATIVE_RGBA,
    )

    override fun validateConfig(config: JsonObject): List<String> {
        val errors = mutableListOf<String>()
        val baseUrl = config.str("baseUrl") ?: DEFAULT_BASE_URL
        ProviderHttpSupport.validateUrl(baseUrl)?.let(errors::add)
        val allowRemote = config.bool("allowRemote", false)
        val hasToken = !config.str("token").isNullOrBlank()
        if (hasToken && !allowRemote && !ProviderHttpSupport.isLoopbackUrl(baseUrl)) {
            errors += "Refusing to send local bridge token to non-loopback host ($baseUrl); set allowRemote=true only if intentional"
        }
        return errors
    }

    override suspend fun testConnection(config: JsonObject): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val validation = validateConfig(config)
            if (validation.isNotEmpty()) throw AssetBridgeException(validation.joinToString("; "))
            val baseUrl = ProviderHttpSupport.normalizeBaseUrl(config.str("baseUrl") ?: DEFAULT_BASE_URL)
            val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
            val req = HttpRequest.newBuilder(URI.create("$baseUrl/health"))
                .timeout(Duration.ofSeconds(10))
                .apply { applyHeaders(this, config) }
                .GET()
                .build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray())
            if (resp.statusCode() !in 200..299) {
                throw AssetBridgeException(ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body()), httpStatus = resp.statusCode())
            }
            val parsed = runCatching { ProviderHttpSupport.parseJsonObject(resp.body()) }.getOrNull()
            val name = parsed?.get("name")?.jsonPrimitive?.contentOrNull ?: "External Bridge"
            val version = parsed?.get("version")?.jsonPrimitive?.contentOrNull?.let { " $it" }.orEmpty()
            "Connected to $name$version ($baseUrl)"
        }
    }

    override suspend fun execute(
        input: BridgeItemInput,
        config: JsonObject,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ): BridgeItemOutput = withContext(Dispatchers.IO) {
        checkpoint()
        val validation = validateConfig(config)
        if (validation.isNotEmpty()) throw AssetBridgeException(validation.joinToString("; "))

        val baseUrl = ProviderHttpSupport.normalizeBaseUrl(config.str("baseUrl") ?: DEFAULT_BASE_URL)
        val timeoutSeconds = config.int("timeoutSeconds", 180).coerceIn(5, 3600).toLong()
        val autoAlign = config.bool("autoCorrectSmallDrift", true)
        val alphaMode = input.alphaMode
            ?: config.str("alphaMode")?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() }
            ?: AlphaHandlingMode.NATIVE_RGBA

        val prepared = AlphaSafePipeline.prepareInput(input.raster, alphaMode, checkpoint = checkpoint)
        val pngBytes = AssetBridgeImageIo.encodePng(prepared.providerRaster)

        val payload = buildJsonObject {
            put("item_key", input.itemKey)
            put("display_name", input.displayName)
            put("task", input.task.name.lowercase())
            put("scale", input.targetScale)
            put("target_width", input.resolvedTargetWidth)
            put("target_height", input.resolvedTargetHeight)
            put("alpha_mode", alphaMode.name)
            put("image_base64", ProviderHttpSupport.encodeBase64(pngBytes))
            input.prompt?.let { put("prompt", it) }
            input.maskPng?.let { put("mask_base64", ProviderHttpSupport.encodeBase64(it)) }
        }

        val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
        onProgress(0.15f, "Calling external HTTP bridge ($baseUrl)")
        val resp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create("$baseUrl/process"))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .apply { applyHeaders(this, config) }
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build()
            },
            checkpoint = checkpoint,
        )
        if (resp.statusCode() !in 200..299) {
            throw AssetBridgeException(
                ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body()),
                retryable = resp.statusCode() == 429 || resp.statusCode() >= 500,
                httpStatus = resp.statusCode(),
            )
        }

        onProgress(0.80f, "Decoding external bridge response")
        val contentType = resp.headers().firstValue("content-type").orElse("").lowercase()
        val (imageBytes, metaObj) = if ("application/json" in contentType) {
            val obj = ProviderHttpSupport.parseJsonObject(resp.body())
            obj["error"]?.jsonPrimitive?.contentOrNull?.let { throw AssetBridgeException("External bridge error: $it") }
            val b64 = obj["image_base64"]?.jsonPrimitive?.contentOrNull
                ?: obj["b64_json"]?.jsonPrimitive?.contentOrNull
            val bytes = when {
                b64 != null -> ProviderHttpSupport.decodeBase64(b64)
                obj["url"]?.jsonPrimitive?.contentOrNull != null ->
                    ProviderHttpSupport.downloadBytes(client, obj["url"]!!.jsonPrimitive.content, checkpoint = checkpoint)
                else -> throw AssetBridgeException("External bridge JSON response missing image_base64 or url")
            }
            bytes to (obj["meta"] as? JsonObject)
        } else {
            resp.body() to null
        }

        val finalized = AlphaSafePipeline.finalizeOutput(
            prepared = prepared,
            sourceOriginal = input.raster,
            rawOutput = AssetBridgeImageIo.decodeImage(imageBytes),
            targetWidth = input.resolvedTargetWidth,
            targetHeight = input.resolvedTargetHeight,
            autoCorrectSmallDrift = autoAlign,
            checkpoint = checkpoint,
        )
        onProgress(1.0f, "Complete")
        BridgeItemOutput(
            raster = finalized.raster,
            providerMeta = metaObj ?: buildJsonObject { put("baseUrl", baseUrl) },
            warnings = finalized.warnings,
            alignmentDriftPx = finalized.alignment.maxDriftPx,
            alignmentIoU = finalized.alignment.silhouetteIoU,
        )
    }

    private fun applyHeaders(builder: HttpRequest.Builder, config: JsonObject) {
        config.str("token")?.let { builder.header("Authorization", "Bearer $it") }
        config.headersMap().forEach { (k, v) -> builder.header(k, v) }
    }

    companion object {
        const val ID = "external_http_bridge"
        const val DEFAULT_BASE_URL = "http://127.0.0.1:8765"
    }
}
