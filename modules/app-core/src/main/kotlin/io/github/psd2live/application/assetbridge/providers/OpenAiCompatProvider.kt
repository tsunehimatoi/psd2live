/**
 * OpenAI Images (`/v1/images/edits`) and compatible relay aggregator provider.
 * Supports transparent PNG output, configurable input fidelity, and chat-completions image fallback.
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
import io.github.psd2live.application.assetbridge.ModelCatalog
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.MultipartPart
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
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * OpenAI Images (`POST /v1/images/edits`) and compatible relay aggregator provider.
 *
 * Supports `background="transparent"`, `output_format="png"`, `input_fidelity="high"` (by default only for
 * models that take it; see `BridgeModelDescriptor.supportsInputFidelity`),
 * both `b64_json` and `url` responses, and `chat_completions_image` relay fallback.
 */
class OpenAiCompatProvider : ImageBridgeProvider {
    override val id: String = ID
    override val isLocal: Boolean = false
    override val capabilities: BridgeCapabilities = BridgeCapabilities(
        supportedTasks = setOf(AssetTaskKind.UPSCALE, AssetTaskKind.EDIT_INPAINT),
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
            errors += "apiKey is required for OpenAI-compatible provider"
        }
        val baseUrl = config.str("baseUrl") ?: DEFAULT_BASE_URL
        ProviderHttpSupport.validateUrl(baseUrl)?.let(errors::add)
        val flavor = config.str("protocolFlavor") ?: FLAVOR_IMAGES_EDITS
        if (flavor !in setOf(FLAVOR_IMAGES_EDITS, FLAVOR_CHAT_COMPLETIONS)) {
            errors += "protocolFlavor must be '$FLAVOR_IMAGES_EDITS' or '$FLAVOR_CHAT_COMPLETIONS'"
        }
        return errors
    }

    override suspend fun testConnection(config: JsonObject): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val validation = validateConfig(config)
            if (validation.isNotEmpty()) throw AssetBridgeException(validation.joinToString("; "))
            val baseUrl = ProviderHttpSupport.normalizeBaseUrl(config.str("baseUrl") ?: DEFAULT_BASE_URL)
            val apiKey = config.str("apiKey")!!
            val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
            val req = HttpRequest.newBuilder(URI.create("$baseUrl/v1/models"))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer $apiKey")
                .apply { config.headersMap().forEach { (k, v) -> header(k, v) } }
                .GET()
                .build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray())
            if (resp.statusCode() !in 200..299) {
                throw AssetBridgeException(ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body()), httpStatus = resp.statusCode())
            }
            "Connected to OpenAI-compatible API ($baseUrl)"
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
        val modelId = config.str("modelId") ?: DEFAULT_MODEL_ID
        val flavor = config.str("protocolFlavor") ?: FLAVOR_IMAGES_EDITS
        val transparent = config.bool("transparentBackground", true)
        val inputFidelity = config.str("inputFidelity")
            ?: if (ModelCatalog.find(ID, modelId)?.supportsInputFidelity == false) "omit" else "high"
        val size = config.str("size")
        val timeoutSeconds = config.int("timeoutSeconds", 180).coerceIn(10, 600).toLong()
        val autoAlign = config.bool("autoCorrectSmallDrift", true)
        val extraHeaders = config.headersMap()

        val alphaMode = input.alphaMode
            ?: config.str("alphaMode")?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() }
            ?: if (transparent) AlphaHandlingMode.NATIVE_RGBA else AlphaHandlingMode.CHROMA_KEY_DESPILL

        val prepared = AlphaSafePipeline.prepareInput(input.raster, alphaMode, checkpoint = checkpoint)
        val pngBytes = AssetBridgeImageIo.encodePng(prepared.providerRaster)
        val prompt = input.prompt?.takeIf { it.isNotBlank() }
            ?: config.str("prompt")
            ?: AssetBridgeConstants.DEFAULT_UPSCALE_PROMPT

        val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
        onProgress(0.15f, "Sending image to $modelId")

        val resp = if (flavor == FLAVOR_CHAT_COMPLETIONS) {
            sendChatCompletionsImage(client, baseUrl, apiKey, modelId, prompt, pngBytes, timeoutSeconds, extraHeaders, checkpoint)
        } else {
            sendImagesEdits(
                client = client,
                baseUrl = baseUrl,
                apiKey = apiKey,
                modelId = modelId,
                prompt = prompt,
                pngBytes = pngBytes,
                maskPng = input.maskPng,
                transparent = transparent,
                inputFidelity = inputFidelity,
                size = size,
                timeoutSeconds = timeoutSeconds,
                extraHeaders = extraHeaders,
                checkpoint = checkpoint,
            )
        }

        if (resp.statusCode() !in 200..299) {
            val baseErr = ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body())
            val hint = if (resp.statusCode() == 400 && ("unknown parameter" in baseErr.lowercase() || "unrecognized" in baseErr.lowercase())) {
                " (Hint: set inputFidelity='omit' or disable transparentBackground for relay compatibility)"
            } else ""
            throw AssetBridgeException(
                baseErr + hint,
                retryable = resp.statusCode() == 429 || resp.statusCode() >= 500,
                httpStatus = resp.statusCode(),
            )
        }

        onProgress(0.8f, "Decoding response image")
        val root = ProviderHttpSupport.parseJsonObject(resp.body())
        val imageBytes = extractImageBytes(client, root, checkpoint)
            ?: throw AssetBridgeException("OpenAI-compatible response contained neither b64_json nor image url")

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
                put("protocolFlavor", flavor)
            },
            warnings = finalized.warnings,
            alignmentDriftPx = finalized.alignment.maxDriftPx,
            alignmentIoU = finalized.alignment.silhouetteIoU,
        )
    }

    private suspend fun sendImagesEdits(
        client: java.net.http.HttpClient,
        baseUrl: String,
        apiKey: String,
        modelId: String,
        prompt: String,
        pngBytes: ByteArray,
        maskPng: ByteArray?,
        transparent: Boolean,
        inputFidelity: String,
        size: String?,
        timeoutSeconds: Long,
        extraHeaders: Map<String, String>,
        checkpoint: () -> Unit,
    ): HttpResponse<ByteArray> {
        val parts = mutableListOf(
            MultipartPart.text("model", modelId),
            MultipartPart.text("prompt", prompt),
            MultipartPart.text("output_format", "png"),
            MultipartPart.file("image", "input.png", "image/png", pngBytes),
        )
        if (maskPng != null) {
            parts += MultipartPart.file("mask", "mask.png", "image/png", maskPng)
        }
        if (transparent) {
            parts += MultipartPart.text("background", "transparent")
        }
        if (!inputFidelity.equals("omit", ignoreCase = true) && inputFidelity.isNotBlank()) {
            parts += MultipartPart.text("input_fidelity", inputFidelity)
        }
        if (!size.isNullOrBlank() && !size.equals("auto", ignoreCase = true)) {
            parts += MultipartPart.text("size", size)
        }
        val (contentType, body) = ProviderHttpSupport.buildMultipartBody(parts)
        return ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create("$baseUrl/v1/images/edits"))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Authorization", "Bearer $apiKey")
                    .header("Content-Type", contentType)
                    .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build()
            },
            checkpoint = checkpoint,
        )
    }

    private suspend fun sendChatCompletionsImage(
        client: java.net.http.HttpClient,
        baseUrl: String,
        apiKey: String,
        modelId: String,
        prompt: String,
        pngBytes: ByteArray,
        timeoutSeconds: Long,
        extraHeaders: Map<String, String>,
        checkpoint: () -> Unit,
    ): HttpResponse<ByteArray> {
        val dataUri = ProviderHttpSupport.toPngDataUri(pngBytes)
        val payload = buildJsonObject {
            put("model", modelId)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject { put("type", "text"); put("text", prompt) })
                        add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", dataUri) })
                        })
                    })
                })
            })
        }.toString()
        return ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create("$baseUrl/v1/chat/completions"))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Authorization", "Bearer $apiKey")
                    .header("Content-Type", "application/json")
                    .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build()
            },
            checkpoint = checkpoint,
        )
    }

    private suspend fun extractImageBytes(
        client: java.net.http.HttpClient,
        root: JsonObject,
        checkpoint: () -> Unit,
    ): ByteArray? {
        // 1. Standard /v1/images/edits: data[0].b64_json or data[0].url
        val data = root["data"] as? JsonArray
        val first = data?.firstOrNull() as? JsonObject
        if (first != null) {
            first["b64_json"]?.jsonPrimitive?.contentOrNull?.let { return ProviderHttpSupport.decodeBase64(it) }
            first["url"]?.jsonPrimitive?.contentOrNull?.let {
                return ProviderHttpSupport.downloadBytes(client, it, checkpoint = checkpoint)
            }
        }

        // 2. Relay chat completions returning data URI or image URL in choices[0].message.content
        val choices = root["choices"] as? JsonArray
        val msg = (choices?.firstOrNull() as? JsonObject)?.get("message") as? JsonObject
        val content = msg?.get("content")?.jsonPrimitive?.contentOrNull
        if (content != null) {
            DATA_URI_REGEX.find(content)?.let { match ->
                return ProviderHttpSupport.decodeBase64(match.value)
            }
            IMAGE_URL_REGEX.find(content)?.let { match ->
                return ProviderHttpSupport.downloadBytes(client, match.groupValues[1], checkpoint = checkpoint)
            }
        }
        return null
    }

    companion object {
        const val ID = "openai_compat"
        const val DEFAULT_BASE_URL = "https://api.openai.com"
        const val DEFAULT_MODEL_ID = "gpt-image-2.6-sunburst"
        const val FLAVOR_IMAGES_EDITS = "images_edits"
        const val FLAVOR_CHAT_COMPLETIONS = "chat_completions_image"
        private val DATA_URI_REGEX = Regex("""data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=\s]+""")
        private val IMAGE_URL_REGEX = Regex("""(https?://[^\s)"']+\.(?:png|webp|jpg|jpeg)(?:\?[^\s)"']*)?)""", RegexOption.IGNORE_CASE)
    }
}
