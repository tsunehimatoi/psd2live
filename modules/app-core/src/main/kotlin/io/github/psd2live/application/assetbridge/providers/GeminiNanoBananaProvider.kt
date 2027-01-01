/**
 * Google Gemini / Nano Banana API provider supporting both Interactions and GenerateContent modes.
 * Supports custom base URLs, `x-goog-api-key` or Bearer auth, and optional HTTP proxies.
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Google Gemini / Nano Banana API provider supporting both `/v1beta/interactions` (default)
 * and `/v1beta/models/{model}:generateContent` (relay compatibility mode), with custom Base URL,
 * `x-goog-api-key` or `Authorization: Bearer` authentication, and optional HTTP proxy.
 */
class GeminiNanoBananaProvider : ImageBridgeProvider {
    override val id: String = ID
    override val isLocal: Boolean = false
    override val capabilities: BridgeCapabilities = BridgeCapabilities(
        supportedTasks = setOf(
            AssetTaskKind.UPSCALE,
            AssetTaskKind.EDIT_INPAINT,
            AssetTaskKind.DECOMPOSE_LAYERS,
            AssetTaskKind.VECTORIZE,
        ),
        supportedScales = setOf(1, 2, 4),
        supportsCustomPrompt = true,
        nativeAlpha = true,
        executionMode = ExecutionMode.HTTP_SYNC,
        maxInputSide = 4096,
        maxOutputPixels = AssetBridgeConstants.MAX_OUTPUT_PIXELS,
        defaultAlphaMode = AlphaHandlingMode.NATIVE_RGBA,
    )

    override fun validateConfig(config: JsonObject): List<String> {
        val errors = mutableListOf<String>()
        if (config.str("apiKey").isNullOrBlank()) {
            errors += "apiKey is required for Gemini / Nano Banana"
        }
        val baseUrl = config.str("baseUrl") ?: DEFAULT_BASE_URL
        ProviderHttpSupport.validateUrl(baseUrl)?.let(errors::add)
        val mode = config.str("endpointMode") ?: MODE_INTERACTIONS
        if (mode !in setOf(MODE_INTERACTIONS, MODE_GENERATE_CONTENT)) {
            errors += "endpointMode must be '$MODE_INTERACTIONS' or '$MODE_GENERATE_CONTENT'"
        }
        return errors
    }

    override suspend fun testConnection(config: JsonObject): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val validation = validateConfig(config)
            if (validation.isNotEmpty()) throw AssetBridgeException(validation.joinToString("; "))
            val baseUrl = ProviderHttpSupport.normalizeBaseUrl(config.str("baseUrl") ?: DEFAULT_BASE_URL)
            val apiKey = config.str("apiKey")!!
            val authMode = config.str("authMode") ?: AUTH_X_GOOG
            val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
            val req = HttpRequest.newBuilder(URI.create("$baseUrl/v1beta/models"))
                .timeout(Duration.ofSeconds(15))
                .apply {
                    applyAuth(this, apiKey, authMode)
                    config.headersMap().forEach { (k, v) -> header(k, v) }
                }
                .GET()
                .build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray())
            if (resp.statusCode() !in 200..299) {
                throw AssetBridgeException(ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body()), httpStatus = resp.statusCode())
            }
            "Connected to Gemini API ($baseUrl)"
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
        val apiKey = config.str("apiKey")!!
        val authMode = config.str("authMode") ?: AUTH_X_GOOG
        val endpointMode = config.str("endpointMode") ?: MODE_INTERACTIONS
        val modelId = config.str("modelId") ?: DEFAULT_MODEL_ID
        val apiRevision = config.str("apiRevision") ?: DEFAULT_API_REVISION
        val transparent = config.bool("transparentBackground", true)
        val timeoutSeconds = config.int("timeoutSeconds", 180).coerceIn(10, 600).toLong()
        val autoAlign = config.bool("autoCorrectSmallDrift", true)
        val extraHeaders = config.headersMap()

        val alphaMode = input.alphaMode
            ?: config.str("alphaMode")?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() }
            ?: if (transparent) AlphaHandlingMode.NATIVE_RGBA else AlphaHandlingMode.CHROMA_KEY_DESPILL

        val prepared = AlphaSafePipeline.prepareInput(input.raster, alphaMode, checkpoint = checkpoint)
        val pngBytes = AssetBridgeImageIo.encodePng(prepared.providerRaster)
        val b64Png = ProviderHttpSupport.encodeBase64(pngBytes)
        val prompt = input.prompt?.takeIf { it.isNotBlank() }
            ?: config.str("prompt")
            ?: AssetBridgeConstants.DEFAULT_UPSCALE_PROMPT
        val imageSize = resolveImageSize(config.str("imageSize"), input.resolvedTargetWidth, input.resolvedTargetHeight)

        val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
        onProgress(0.15f, "Sending image to Gemini ($modelId)")

        val (url, bodyJson) = if (endpointMode == MODE_GENERATE_CONTENT) {
            val encodedModel = URLEncoder.encode(modelId, StandardCharsets.UTF_8)
            "$baseUrl/v1beta/models/$encodedModel:generateContent" to buildGenerateContentBody(prompt, b64Png, imageSize)
        } else {
            "$baseUrl/v1beta/interactions" to buildInteractionsBody(modelId, prompt, b64Png, imageSize, transparent)
        }

        val resp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                val b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                applyAuth(b, apiKey, authMode)
                if (endpointMode == MODE_INTERACTIONS && apiRevision.isNotBlank()) {
                    b.header("Api-Revision", apiRevision)
                }
                extraHeaders.forEach { (k, v) -> b.header(k, v) }
                b.POST(HttpRequest.BodyPublishers.ofString(bodyJson.toString())).build()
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

        onProgress(0.8f, "Decoding Gemini response")
        val root = ProviderHttpSupport.parseJsonObject(resp.body())
        val imageBytes = extractOutputImageBytes(client, root, checkpoint)
            ?: throw AssetBridgeException("Gemini response contained no output image data")

        val rawOut = AssetBridgeImageIo.decodeImage(imageBytes)
        val finalized = AlphaSafePipeline.finalizeOutput(
            prepared = prepared,
            sourceOriginal = input.raster,
            rawOutput = rawOut,
            targetWidth = input.resolvedTargetWidth,
            targetHeight = input.resolvedTargetHeight,
            autoCorrectSmallDrift = autoAlign,
            checkpoint = checkpoint,
        )
        onProgress(1.0f, "Complete")
        BridgeItemOutput(
            raster = finalized.raster,
            providerMeta = buildJsonObject {
                put("modelId", modelId)
                put("endpointMode", endpointMode)
                put("imageSize", imageSize)
            },
            warnings = finalized.warnings,
            alignmentDriftPx = finalized.alignment.maxDriftPx,
            alignmentIoU = finalized.alignment.silhouetteIoU,
        )
    }

    private fun applyAuth(builder: HttpRequest.Builder, apiKey: String, authMode: String) {
        if (authMode.equals(AUTH_BEARER, ignoreCase = true)) {
            builder.header("Authorization", "Bearer $apiKey")
        } else {
            builder.header("x-goog-api-key", apiKey)
        }
    }

    private fun resolveImageSize(configured: String?, targetW: Int, targetH: Int): String {
        if (!configured.isNullOrBlank() && !configured.equals("auto", ignoreCase = true)) {
            return configured
        }
        val longEdge = maxOf(targetW, targetH)
        return when {
            longEdge <= 1024 -> "1K"
            longEdge <= 2048 -> "2K"
            else -> "4K"
        }
    }

    private fun buildInteractionsBody(
        modelId: String,
        prompt: String,
        b64Png: String,
        imageSize: String,
        transparent: Boolean,
    ): JsonObject = buildJsonObject {
        put("model", modelId)
        put("input", buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", prompt)
            })
            add(buildJsonObject {
                put("type", "image")
                put("mime_type", "image/png")
                put("data", b64Png)
            })
        })
        put("response_format", buildJsonObject {
            put("type", "image")
            put("mime_type", "image/png")
            put("image_size", imageSize)
            if (transparent) put("transparent_background", true)
        })
    }

    private fun buildGenerateContentBody(
        prompt: String,
        b64Png: String,
        imageSize: String,
    ): JsonObject = buildJsonObject {
        put("contents", buildJsonArray {
            add(buildJsonObject {
                put("role", "user")
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", prompt) })
                    add(buildJsonObject {
                        put("inlineData", buildJsonObject {
                            put("mimeType", "image/png")
                            put("data", b64Png)
                        })
                    })
                })
            })
        })
        put("generationConfig", buildJsonObject {
            put("responseModalities", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("IMAGE")) })
            put("imageConfig", buildJsonObject { put("imageSize", imageSize) })
        })
    }

    private suspend fun extractOutputImageBytes(
        client: java.net.http.HttpClient,
        root: JsonObject,
        checkpoint: () -> Unit,
    ): ByteArray? {
        // 1. Interactions API: outputs[*].data / outputs[*].url / output.data
        val outputs = root["outputs"] as? JsonArray
        if (outputs != null) {
            for (el in outputs) {
                val obj = el as? JsonObject ?: continue
                obj["data"]?.jsonPrimitive?.contentOrNull?.let { return ProviderHttpSupport.decodeBase64(it) }
                (obj["inlineData"] as? JsonObject)?.get("data")?.jsonPrimitive?.contentOrNull
                    ?.let { return ProviderHttpSupport.decodeBase64(it) }
                obj["url"]?.jsonPrimitive?.contentOrNull?.let {
                    return ProviderHttpSupport.downloadBytes(client, it, checkpoint = checkpoint)
                }
            }
        }
        (root["output"] as? JsonObject)?.let { obj ->
            obj["data"]?.jsonPrimitive?.contentOrNull?.let { return ProviderHttpSupport.decodeBase64(it) }
            obj["url"]?.jsonPrimitive?.contentOrNull?.let {
                return ProviderHttpSupport.downloadBytes(client, it, checkpoint = checkpoint)
            }
        }

        // 2. GenerateContent API: candidates[0].content.parts[*].inlineData.data (or inline_data.data)
        val candidates = root["candidates"] as? JsonArray
        if (candidates != null) {
            for (cand in candidates) {
                val parts = ((cand as? JsonObject)?.get("content") as? JsonObject)?.get("parts") as? JsonArray ?: continue
                for (part in parts) {
                    val pObj = part as? JsonObject ?: continue
                    val inline = (pObj["inlineData"] as? JsonObject) ?: (pObj["inline_data"] as? JsonObject)
                    inline?.get("data")?.jsonPrimitive?.contentOrNull?.let { return ProviderHttpSupport.decodeBase64(it) }
                }
            }
        }
        return null
    }

    companion object {
        const val ID = "gemini_nano_banana"
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        const val DEFAULT_MODEL_ID = "gemini-nano-banana-3"
        const val DEFAULT_API_REVISION = "2026-05-20"
        const val MODE_INTERACTIONS = "interactions"
        const val MODE_GENERATE_CONTENT = "generateContent"
        const val AUTH_X_GOOG = "x-goog-api-key"
        const val AUTH_BEARER = "bearer"
    }
}
