/** Volcengine Ark / BytePlus Ark image-bridge provider for Seedream and SeedEdit generation endpoints. */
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
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.double
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.headersMap
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.int
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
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
 * Volcengine Ark / BytePlus Ark provider (`POST /api/v3/images/generations`) supporting
 * Seedream 5.5 / 5.0 and Doubao SeedEdit models.
 */
class VolcengineArkProvider : ImageBridgeProvider {
    override val id: String = ID
    override val isLocal: Boolean = false
    override val capabilities: BridgeCapabilities = BridgeCapabilities(
        supportedTasks = setOf(
            AssetTaskKind.UPSCALE,
            AssetTaskKind.EDIT_INPAINT,
            AssetTaskKind.DECOMPOSE_LAYERS,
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
            errors += "apiKey is required for Volcengine Ark"
        }
        val baseUrl = resolveBaseUrl(config)
        ProviderHttpSupport.validateUrl(baseUrl)?.let(errors::add)
        return errors
    }

    override suspend fun testConnection(config: JsonObject): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val validation = validateConfig(config)
            if (validation.isNotEmpty()) throw AssetBridgeException(validation.joinToString("; "))
            val baseUrl = resolveBaseUrl(config)
            val apiKey = config.str("apiKey")!!
            val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
            val req = HttpRequest.newBuilder(URI.create("$baseUrl/api/v3/models"))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer $apiKey")
                .apply { config.headersMap().forEach { (k, v) -> header(k, v) } }
                .GET()
                .build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray())
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                throw AssetBridgeException(ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body()), httpStatus = resp.statusCode())
            }
            "Volcengine Ark reachable ($baseUrl)"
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

        val baseUrl = resolveBaseUrl(config)
        val apiKey = config.str("apiKey")!!
        val modelId = config.str("modelId") ?: DEFAULT_MODEL_ID
        val guidanceScale = config.double("guidanceScale", 5.5)
        val seed = config.int("seed", -1)
        val responseFormat = config.str("responseFormat") ?: "b64_json"
        val timeoutSeconds = config.int("timeoutSeconds", 180).coerceIn(10, 600).toLong()
        val autoAlign = config.bool("autoCorrectSmallDrift", true)
        val extraHeaders = config.headersMap()

        val supportsNativeAlpha = modelId.contains("seedream-5-5", ignoreCase = true) ||
            modelId.contains("seedream-5.5", ignoreCase = true) ||
            config.bool("nativeAlpha", false)
        val alphaMode = input.alphaMode
            ?: config.str("alphaMode")?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() }
            ?: if (supportsNativeAlpha) AlphaHandlingMode.NATIVE_RGBA else AlphaHandlingMode.CHROMA_KEY_DESPILL

        val prepared = AlphaSafePipeline.prepareInput(input.raster, alphaMode, checkpoint = checkpoint)
        val dataUri = ProviderHttpSupport.toPngDataUri(AssetBridgeImageIo.encodePng(prepared.providerRaster))
        val prompt = input.prompt?.takeIf { it.isNotBlank() }
            ?: config.str("prompt")
            ?: AssetBridgeConstants.DEFAULT_UPSCALE_PROMPT
        val size = resolveSize(config.str("size"), input.resolvedTargetWidth, input.resolvedTargetHeight)

        val body = buildJsonObject {
            put("model", modelId)
            put("prompt", prompt)
            put("image", dataUri)
            put("size", size)
            put("guidance_scale", guidanceScale)
            if (seed >= 0) put("seed", seed)
            put("response_format", responseFormat)
            put("watermark", false)
        }

        val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
        onProgress(0.15f, "Calling Volcengine Ark ($modelId)")
        val resp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create("$baseUrl/api/v3/images/generations"))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Authorization", "Bearer $apiKey")
                    .header("Content-Type", "application/json")
                    .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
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

        onProgress(0.80f, "Decoding Volcengine Ark output")
        val root = ProviderHttpSupport.parseJsonObject(resp.body())
        val first = (root["data"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw AssetBridgeException("Volcengine Ark response missing data[0]")
        val imageBytes = first["b64_json"]?.jsonPrimitive?.contentOrNull?.let(ProviderHttpSupport::decodeBase64)
            ?: first["url"]?.jsonPrimitive?.contentOrNull?.let { ProviderHttpSupport.downloadBytes(client, it, checkpoint = checkpoint) }
            ?: throw AssetBridgeException("Volcengine Ark response contained neither b64_json nor url")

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
            providerMeta = buildJsonObject {
                put("modelId", modelId)
                put("size", size)
            },
            warnings = finalized.warnings,
            alignmentDriftPx = finalized.alignment.maxDriftPx,
            alignmentIoU = finalized.alignment.silhouetteIoU,
        )
    }

    private fun resolveBaseUrl(config: JsonObject): String {
        config.str("baseUrl")?.let { return ProviderHttpSupport.normalizeBaseUrl(it) }
        return when (config.str("region")?.lowercase()) {
            "byteplus", "intl", "ap-southeast" -> BYTEPLUS_BASE_URL
            else -> CN_BASE_URL
        }
    }

    private fun resolveSize(configured: String?, targetW: Int, targetH: Int): String {
        if (!configured.isNullOrBlank() && !configured.equals("auto", ignoreCase = true)) return configured
        val longEdge = maxOf(targetW, targetH)
        return when {
            longEdge <= 1024 -> "1K"
            longEdge <= 2048 -> "2K"
            else -> "4K"
        }
    }

    companion object {
        const val ID = "volcengine_ark"
        const val CN_BASE_URL = "https://ark.cn-beijing.volces.com"
        const val BYTEPLUS_BASE_URL = "https://ark.ap-southeast.bytepluses.com"
        const val DEFAULT_MODEL_ID = "seedream-5-5"
    }
}
