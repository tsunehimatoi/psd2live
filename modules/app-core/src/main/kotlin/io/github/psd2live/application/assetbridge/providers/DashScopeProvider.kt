/**
 * Alibaba Cloud DashScope provider for Wanx async image editing/super-resolution
 * and Qwen-Image multimodal editing and RGBA layer decomposition.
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
 * Alibaba Cloud Model Studio (DashScope) provider supporting:
 * - `wanx_super_resolution` / `wanx_edit`: async `wanx2.1-imageedit` with `X-DashScope-Async: enable`,
 *   exponential polling `GET /api/v1/tasks/{task_id}`, and mandatory `SPLIT_RGB_ALPHA_BLEED` protection.
 * - `qwen_image_edit` / `qwen_image_layered`: Qwen-Image multimodal editing & RGBA layer decomposition.
 */
class DashScopeProvider : ImageBridgeProvider {
    override val id: String = ID
    override val isLocal: Boolean = false
    override val capabilities: BridgeCapabilities = BridgeCapabilities(
        supportedTasks = setOf(
            AssetTaskKind.UPSCALE,
            AssetTaskKind.EDIT_INPAINT,
            AssetTaskKind.DECOMPOSE_LAYERS,
        ),
        supportedScales = setOf(1, 2, 3, 4),
        supportsCustomPrompt = true,
        nativeAlpha = false,
        executionMode = ExecutionMode.HTTP_ASYNC_POLL,
        maxInputSide = 4096,
        maxOutputPixels = AssetBridgeConstants.MAX_OUTPUT_PIXELS,
        defaultAlphaMode = AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED,
    )

    override fun validateConfig(config: JsonObject): List<String> {
        val errors = mutableListOf<String>()
        if (config.str("apiKey").isNullOrBlank()) {
            errors += "apiKey is required for Alibaba DashScope"
        }
        val baseUrl = resolveBaseUrl(config)
        ProviderHttpSupport.validateUrl(baseUrl)?.let(errors::add)
        val mode = resolveModelMode(config)
        if (mode !in setOf(MODE_WANX_SR, MODE_WANX_EDIT, MODE_QWEN_EDIT, MODE_QWEN_LAYERED)) {
            errors += "Unsupported DashScope modelMode: $mode"
        }
        return errors
    }

    override suspend fun testConnection(config: JsonObject): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val validation = validateConfig(config)
            if (validation.isNotEmpty()) throw AssetBridgeException(validation.joinToString("; "))
            val baseUrl = resolveBaseUrl(config)
            val apiKey = config.str("apiKey")!!
            val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
            val req = HttpRequest.newBuilder(URI.create("$baseUrl/api/v1/tasks/health-check"))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer $apiKey")
                .apply { config.headersMap().forEach { (k, v) -> header(k, v) } }
                .GET()
                .build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray())
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                throw AssetBridgeException(ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body()), httpStatus = resp.statusCode())
            }
            "DashScope endpoint reachable ($baseUrl)"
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
        val modelMode = resolveModelMode(config)
        val pollInitialMs = config.int("pollIntervalMs", 1000).coerceIn(10, 10_000).toLong()
        val maxPollAttempts = config.int("maxPollAttempts", 120).coerceIn(1, 600)
        val autoAlign = config.bool("autoCorrectSmallDrift", true)
        val extraHeaders = config.headersMap()
        val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))

        val isQwen = modelMode == MODE_QWEN_EDIT || modelMode == MODE_QWEN_LAYERED
        // Wanx2.1 does not preserve alpha channel: enforce SPLIT_RGB_ALPHA_BLEED unless user explicitly overrides to CHROMA_KEY/MASK_REAPPLY.
        val alphaMode = when {
            modelMode == MODE_QWEN_LAYERED -> input.alphaMode ?: AlphaHandlingMode.NATIVE_RGBA
            modelMode == MODE_QWEN_EDIT -> input.alphaMode ?: AlphaHandlingMode.CHROMA_KEY_DESPILL
            input.alphaMode == AlphaHandlingMode.NATIVE_RGBA || input.alphaMode == null -> AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED
            else -> input.alphaMode
        }

        val prepared = AlphaSafePipeline.prepareInput(input.raster, alphaMode, checkpoint = checkpoint)
        val dataUri = ProviderHttpSupport.toPngDataUri(AssetBridgeImageIo.encodePng(prepared.providerRaster))

        if (isQwen) {
            return@withContext executeQwen(
                client = client,
                baseUrl = baseUrl,
                apiKey = apiKey,
                modelMode = modelMode,
                config = config,
                input = input,
                prepared = prepared,
                dataUri = dataUri,
                extraHeaders = extraHeaders,
                autoAlign = autoAlign,
                onProgress = onProgress,
                checkpoint = checkpoint,
            )
        }

        onProgress(0.10f, "Submitting Wanx2.1 async task")
        val modelId = config.str("modelId") ?: "wanx2.1-imageedit"
        val functionName = if (modelMode == MODE_WANX_EDIT) "description_edit" else "super_resolution"
        val prompt = input.prompt?.takeIf { it.isNotBlank() }
            ?: config.str("prompt")
            ?: if (modelMode == MODE_WANX_EDIT) AssetBridgeConstants.DEFAULT_UPSCALE_PROMPT else "图像超分"
        val upscaleFactor = input.targetScale.coerceIn(1, 4)

        val submitBody = buildJsonObject {
            put("model", modelId)
            put("input", buildJsonObject {
                put("function", functionName)
                put("prompt", prompt)
                put("base_image_url", dataUri)
            })
            put("parameters", buildJsonObject {
                if (functionName == "super_resolution") {
                    put("upscale_factor", upscaleFactor)
                }
                put("n", 1)
            })
        }

        val submitResp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create("$baseUrl/api/v1/services/aigc/image2image/image-synthesis"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer $apiKey")
                    .header("Content-Type", "application/json")
                    .header("X-DashScope-Async", "enable")
                    .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
                    .POST(HttpRequest.BodyPublishers.ofString(submitBody.toString()))
                    .build()
            },
            checkpoint = checkpoint,
        )
        if (submitResp.statusCode() !in 200..299) {
            throw AssetBridgeException(
                ProviderHttpSupport.errorMessageFromBody(submitResp.statusCode(), submitResp.body()),
                retryable = submitResp.statusCode() == 429 || submitResp.statusCode() >= 500,
                httpStatus = submitResp.statusCode(),
            )
        }
        val submitJson = ProviderHttpSupport.parseJsonObject(submitResp.body())
        val taskId = (submitJson["output"] as? JsonObject)?.get("task_id")?.jsonPrimitive?.contentOrNull
            ?: throw AssetBridgeException("DashScope submit response missing output.task_id")

        var resultUrl: String? = null
        for (attempt in 0 until maxPollAttempts) {
            checkpoint()
            val backoffMs = minOf(pollInitialMs * 3L, pollInitialMs * (attempt + 1).coerceAtMost(3))
            if (attempt > 0) ProviderHttpSupport.sleepInterruptible(backoffMs, checkpoint)

            val pollResp = ProviderHttpSupport.sendWithRetry(
                client = client,
                requestBuilder = {
                    HttpRequest.newBuilder(URI.create("$baseUrl/api/v1/tasks/${URLEncoder.encode(taskId, StandardCharsets.UTF_8)}"))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer $apiKey")
                        .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
                        .GET()
                        .build()
                },
                checkpoint = checkpoint,
            )
            if (pollResp.statusCode() !in 200..299) {
                throw AssetBridgeException(
                    ProviderHttpSupport.errorMessageFromBody(pollResp.statusCode(), pollResp.body()),
                    retryable = pollResp.statusCode() == 429 || pollResp.statusCode() >= 500,
                    httpStatus = pollResp.statusCode(),
                )
            }
            val pollJson = ProviderHttpSupport.parseJsonObject(pollResp.body())
            val output = pollJson["output"] as? JsonObject
            val status = output?.get("task_status")?.jsonPrimitive?.contentOrNull?.uppercase() ?: "UNKNOWN"
            onProgress((0.20f + 0.60f * (attempt.toFloat() / maxPollAttempts.coerceAtLeast(10))).coerceAtMost(0.80f), "DashScope task $status")

            when (status) {
                "SUCCEEDED" -> {
                    val results = output?.get("results") as? JsonArray
                    resultUrl = (results?.firstOrNull() as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull
                    break
                }

                "FAILED", "CANCELED", "CANCELLED" -> {
                    val msg = output?.get("message")?.jsonPrimitive?.contentOrNull
                        ?: output?.get("code")?.jsonPrimitive?.contentOrNull
                        ?: "Task ended with status $status"
                    throw AssetBridgeException("DashScope task '$taskId' $status: $msg")
                }
            }
        }

        val url = resultUrl ?: throw AssetBridgeException("DashScope task '$taskId' timed out without an output URL", retryable = true)
        onProgress(0.88f, "Downloading DashScope output")
        val imageBytes = ProviderHttpSupport.downloadBytes(client, url, checkpoint = checkpoint)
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
                put("modelMode", modelMode)
                put("taskId", taskId)
            },
            warnings = finalized.warnings,
            alignmentDriftPx = finalized.alignment.maxDriftPx,
            alignmentIoU = finalized.alignment.silhouetteIoU,
        )
    }

    private suspend fun executeQwen(
        client: java.net.http.HttpClient,
        baseUrl: String,
        apiKey: String,
        modelMode: String,
        config: JsonObject,
        input: BridgeItemInput,
        prepared: io.github.psd2live.application.assetbridge.PreparedAlphaInput,
        dataUri: String,
        extraHeaders: Map<String, String>,
        autoAlign: Boolean,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ): BridgeItemOutput {
        val modelId = config.str("modelId")
            ?: if (modelMode == MODE_QWEN_LAYERED) "qwen-image-layered" else "qwen-image-edit"
        val prompt = input.prompt?.takeIf { it.isNotBlank() }
            ?: config.str("prompt")
            ?: AssetBridgeConstants.DEFAULT_UPSCALE_PROMPT
        val body = buildJsonObject {
            put("model", modelId)
            put("input", buildJsonObject {
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", buildJsonArray {
                            add(buildJsonObject { put("image", dataUri) })
                            add(buildJsonObject { put("text", prompt) })
                        })
                    })
                })
            })
        }
        onProgress(0.20f, "Calling Qwen-Image ($modelId)")
        val resp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create("$baseUrl/api/v1/services/aigc/multimodal-generation/generation"))
                    .timeout(Duration.ofSeconds(180))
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
        val root = ProviderHttpSupport.parseJsonObject(resp.body())
        val imageUrl = extractQwenImageUrl(root)
            ?: throw AssetBridgeException("Qwen-Image response contained no output image URL")
        val bytes = if (imageUrl.startsWith("data:", ignoreCase = true)) {
            ProviderHttpSupport.decodeBase64(imageUrl)
        } else {
            ProviderHttpSupport.downloadBytes(client, imageUrl, checkpoint = checkpoint)
        }
        val finalized = AlphaSafePipeline.finalizeOutput(
            prepared = prepared,
            sourceOriginal = input.raster,
            rawOutput = AssetBridgeImageIo.decodeImage(bytes),
            targetWidth = input.resolvedTargetWidth,
            targetHeight = input.resolvedTargetHeight,
            autoCorrectSmallDrift = autoAlign,
            checkpoint = checkpoint,
        )
        onProgress(1.0f, "Complete")
        return BridgeItemOutput(
            raster = finalized.raster,
            providerMeta = buildJsonObject {
                put("modelId", modelId)
                put("modelMode", modelMode)
            },
            warnings = finalized.warnings,
            alignmentDriftPx = finalized.alignment.maxDriftPx,
            alignmentIoU = finalized.alignment.silhouetteIoU,
        )
    }

    private fun extractQwenImageUrl(root: JsonObject): String? {
        val choices = (root["output"] as? JsonObject)?.get("choices") as? JsonArray
        val content = ((choices?.firstOrNull() as? JsonObject)?.get("message") as? JsonObject)?.get("content") as? JsonArray
        if (content != null) {
            for (part in content) {
                val obj = part as? JsonObject ?: continue
                obj["image"]?.jsonPrimitive?.contentOrNull?.let { return it }
                obj["url"]?.jsonPrimitive?.contentOrNull?.let { return it }
            }
        }
        val results = (root["output"] as? JsonObject)?.get("results") as? JsonArray
        return (results?.firstOrNull() as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull
    }

    fun resolveModelMode(config: JsonObject): String {
        config.str("modelMode")?.let { return it }
        val modelId = config.str("modelId")?.lowercase().orEmpty()
        return when {
            "qwen-image-layered" in modelId -> MODE_QWEN_LAYERED
            modelId.startsWith("qwen-image") -> MODE_QWEN_EDIT
            else -> MODE_WANX_SR
        }
    }

    fun resolveBaseUrl(config: JsonObject): String {
        config.str("baseUrl")?.let { return ProviderHttpSupport.normalizeBaseUrl(it) }
        return when (config.str("region")?.lowercase()) {
            REGION_INTL, "intl", "singapore" -> INTL_BASE_URL
            else -> CN_BASE_URL
        }
    }

    companion object {
        const val ID = "alibaba_dashscope"
        const val REGION_CN = "cn-beijing"
        const val REGION_INTL = "ap-southeast-1"
        const val CN_BASE_URL = "https://dashscope.aliyuncs.com"
        const val INTL_BASE_URL = "https://dashscope-intl.aliyuncs.com"
        const val MODE_WANX_SR = "wanx_super_resolution"
        const val MODE_WANX_EDIT = "wanx_edit"
        const val MODE_QWEN_EDIT = "qwen_image_edit"
        const val MODE_QWEN_LAYERED = "qwen_image_layered"
    }
}
