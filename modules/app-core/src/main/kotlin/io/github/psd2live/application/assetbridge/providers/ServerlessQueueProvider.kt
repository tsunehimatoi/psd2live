/** Async JSON queue image-bridge provider for hosted serverless GPU platforms (e.g., fal.ai, Replicate). */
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Configurable async JSON queue provider covering hosted serverless GPU platforms
 * (fal.ai, Replicate, RunningHub, etc.) running SeedVR2, SUPIR, and other heavy models.
 *
 * Lifecycle: `POST submitUrl` -> poll `GET statusUrlTemplate` -> optional `GET resultUrlTemplate` ->
 * download output image URL or decode inline base64.
 */
class ServerlessQueueProvider : ImageBridgeProvider {
    override val id: String = ID
    override val isLocal: Boolean = false
    override val capabilities: BridgeCapabilities = BridgeCapabilities(
        supportedTasks = setOf(AssetTaskKind.UPSCALE, AssetTaskKind.EDIT_INPAINT),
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
        val submitUrl = config.str("submitUrl")
        if (submitUrl.isNullOrBlank()) {
            errors += "submitUrl is required for serverless_queue"
        } else {
            ProviderHttpSupport.validateUrl(submitUrl)?.let(errors::add)
        }
        config.str("payloadTemplateJson")?.let { raw ->
            runCatching { ProviderHttpSupport.json.parseToJsonElement(raw).jsonObject }
                .onFailure { errors += "payloadTemplateJson must be valid JSON" }
        }
        return errors
    }

    override suspend fun testConnection(config: JsonObject): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val validation = validateConfig(config)
            if (validation.isNotEmpty()) throw AssetBridgeException(validation.joinToString("; "))
            val checkUrl = config.str("healthUrl") ?: config.str("submitUrl")!!
            val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
            val req = HttpRequest.newBuilder(URI.create(checkUrl))
                .timeout(Duration.ofSeconds(15))
                .apply { applyAuthHeaders(this, config) }
                .method(if (config.str("healthUrl") != null) "GET" else "HEAD", HttpRequest.BodyPublishers.noBody())
                .build()
            val resp = client.send(req, HttpResponse.BodyHandlers.discarding())
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                throw AssetBridgeException("Authentication failed (HTTP ${resp.statusCode()})", httpStatus = resp.statusCode())
            }
            "Serverless queue endpoint reachable ($checkUrl)"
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

        val submitUrl = config.str("submitUrl")!!
        val statusUrlTemplate = config.str("statusUrlTemplate")
        val resultUrlTemplate = config.str("resultUrlTemplate")
        val requestIdPath = config.str("requestIdPath") ?: "request_id"
        val statusPath = config.str("statusPath") ?: "status"
        val outputUrlPath = config.str("outputUrlPath") ?: "image.url"
        val pollIntervalMs = config.int("pollIntervalMs", 1000).coerceIn(10, 10_000).toLong()
        val maxPollAttempts = config.int("maxPollAttempts", 180).coerceIn(1, 600)
        val autoAlign = config.bool("autoCorrectSmallDrift", true)
        val completedStatuses = (config["completedStatuses"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.uppercase() }?.toSet()
            ?: setOf("COMPLETED", "SUCCEEDED", "SUCCESS", "DONE")
        val failedStatuses = (config["failedStatuses"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.uppercase() }?.toSet()
            ?: setOf("FAILED", "ERROR", "CANCELED", "CANCELLED")

        val alphaMode = input.alphaMode
            ?: config.str("alphaMode")?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() }
            ?: AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED

        val prepared = AlphaSafePipeline.prepareInput(input.raster, alphaMode, checkpoint = checkpoint)
        val pngBytes = AssetBridgeImageIo.encodePng(prepared.providerRaster)
        val b64 = ProviderHttpSupport.encodeBase64(pngBytes)
        val dataUri = ProviderHttpSupport.toPngDataUri(pngBytes)
        val prompt = input.prompt?.takeIf { it.isNotBlank() }
            ?: config.str("prompt")
            ?: AssetBridgeConstants.DEFAULT_UPSCALE_PROMPT

        val payload = buildSubmitPayload(config, dataUri, b64, input.targetScale, prompt)
        val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))

        onProgress(0.10f, "Submitting serverless queue job")
        val submitResp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create(submitUrl))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .apply { applyAuthHeaders(this, config) }
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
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

        // If the endpoint returned an output directly (synchronous mode), use it right away.
        val directOutput = ProviderHttpSupport.extractJsonPath(submitJson, outputUrlPath)?.jsonPrimitive?.contentOrNull
        var finalJson: JsonObject = submitJson
        val requestId = ProviderHttpSupport.extractJsonPath(submitJson, requestIdPath)?.jsonPrimitive?.contentOrNull
            ?: submitJson["id"]?.jsonPrimitive?.contentOrNull

        val submitUri = URI.create(submitUrl)
        if (directOutput == null) {
            val pollUrl = submitJson["status_url"]?.jsonPrimitive?.contentOrNull
                ?: statusUrlTemplate?.replace("{request_id}", URLEncoder.encode(requestId ?: "", StandardCharsets.UTF_8))
                ?: throw AssetBridgeException("Serverless queue response has no direct output and no status_url / statusUrlTemplate")
            ProviderHttpSupport.validateUrl(pollUrl)?.let { throw AssetBridgeException("Invalid status_url: $it") }
            val pollUri = URI.create(pollUrl)
            val sendPollAuth = isSameOrigin(submitUri, pollUri)

            var completed = false
            for (attempt in 0 until maxPollAttempts) {
                checkpoint()
                if (attempt > 0) ProviderHttpSupport.sleepInterruptible(pollIntervalMs, checkpoint)
                val statusResp = ProviderHttpSupport.sendWithRetry(
                    client = client,
                    requestBuilder = {
                        HttpRequest.newBuilder(pollUri)
                            .timeout(Duration.ofSeconds(30))
                            .apply { if (sendPollAuth) applyAuthHeaders(this, config) }
                            .GET()
                            .build()
                    },
                    checkpoint = checkpoint,
                )
                if (statusResp.statusCode() !in 200..299) {
                    throw AssetBridgeException(
                        ProviderHttpSupport.errorMessageFromBody(statusResp.statusCode(), statusResp.body()),
                        retryable = statusResp.statusCode() == 429 || statusResp.statusCode() >= 500,
                        httpStatus = statusResp.statusCode(),
                    )
                }
                val statusJson = ProviderHttpSupport.parseJsonObject(statusResp.body())
                val status = ProviderHttpSupport.extractJsonPath(statusJson, statusPath)?.jsonPrimitive?.contentOrNull?.uppercase()
                    ?: "PENDING"
                onProgress((0.20f + 0.60f * (attempt.toFloat() / maxPollAttempts.coerceAtLeast(10))).coerceAtMost(0.80f), "Queue status: $status")
                if (status in completedStatuses) {
                    finalJson = statusJson
                    completed = true
                    break
                }
                if (status in failedStatuses) {
                    val err = statusJson["error"]?.jsonPrimitive?.contentOrNull
                        ?: statusJson["message"]?.jsonPrimitive?.contentOrNull
                        ?: "Job $requestId ended with status $status"
                    throw AssetBridgeException("Serverless queue job failed: $err")
                }
            }
            if (!completed) {
                throw AssetBridgeException("Serverless queue job '$requestId' timed out", retryable = true)
            }

            // Optional separate result fetch (e.g. fal.ai response_url)
            val fetchResultUrl = finalJson["response_url"]?.jsonPrimitive?.contentOrNull
                ?: submitJson["response_url"]?.jsonPrimitive?.contentOrNull
                ?: resultUrlTemplate?.replace("{request_id}", URLEncoder.encode(requestId ?: "", StandardCharsets.UTF_8))
            if (fetchResultUrl != null && ProviderHttpSupport.extractJsonPath(finalJson, outputUrlPath) == null) {
                ProviderHttpSupport.validateUrl(fetchResultUrl)?.let { throw AssetBridgeException("Invalid response_url: $it") }
                val fetchResultUri = URI.create(fetchResultUrl)
                val sendResultAuth = isSameOrigin(submitUri, fetchResultUri)
                val resResp = ProviderHttpSupport.sendWithRetry(
                    client = client,
                    requestBuilder = {
                        HttpRequest.newBuilder(fetchResultUri)
                            .timeout(Duration.ofSeconds(30))
                            .apply { if (sendResultAuth) applyAuthHeaders(this, config) }
                            .GET()
                            .build()
                    },
                    checkpoint = checkpoint,
                )
                if (resResp.statusCode() !in 200..299) {
                    throw AssetBridgeException(ProviderHttpSupport.errorMessageFromBody(resResp.statusCode(), resResp.body()), httpStatus = resResp.statusCode())
                }
                finalJson = ProviderHttpSupport.parseJsonObject(resResp.body())
            }
        }

        val outputRef = ProviderHttpSupport.extractJsonPath(finalJson, outputUrlPath)?.jsonPrimitive?.contentOrNull
            ?: throw AssetBridgeException("Serverless queue result missing output at path '$outputUrlPath'")
        onProgress(0.88f, "Downloading serverless queue output")
        val imageBytes = if (outputRef.startsWith("http://", ignoreCase = true) || outputRef.startsWith("https://", ignoreCase = true)) {
            ProviderHttpSupport.downloadBytes(client, outputRef, checkpoint = checkpoint)
        } else {
            ProviderHttpSupport.decodeBase64(outputRef)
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
            providerMeta = buildJsonObject {
                requestId?.let { put("requestId", it) }
                put("submitUrl", submitUrl)
            },
            warnings = finalized.warnings,
            alignmentDriftPx = finalized.alignment.maxDriftPx,
            alignmentIoU = finalized.alignment.silhouetteIoU,
        )
    }

    private fun applyAuthHeaders(builder: HttpRequest.Builder, config: JsonObject) {
        val apiKey = config.str("apiKey")
        if (apiKey != null) {
            val headerName = config.str("authHeader") ?: "Authorization"
            val prefix = config["authPrefix"]?.jsonPrimitive?.contentOrNull ?: "Key "
            builder.header(headerName, prefix + apiKey)
        }
        config.headersMap().forEach { (k, v) -> builder.header(k, v) }
    }

    private fun isSameOrigin(base: URI, target: URI): Boolean {
        val baseScheme = base.scheme?.lowercase() ?: return false
        val targetScheme = target.scheme?.lowercase() ?: return false
        if (baseScheme != targetScheme) return false
        val baseHost = base.host?.lowercase() ?: return false
        val targetHost = target.host?.lowercase() ?: return false
        if (baseHost != targetHost) return false
        return effectivePort(base, baseScheme) == effectivePort(target, targetScheme)
    }

    private fun effectivePort(uri: URI, scheme: String): Int =
        if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80

    private fun buildSubmitPayload(
        config: JsonObject,
        dataUri: String,
        base64: String,
        scale: Int,
        prompt: String,
    ): JsonObject {
        val templateRaw = config.str("payloadTemplateJson")
        if (templateRaw == null) {
            return buildJsonObject {
                put("image_url", dataUri)
                put("scale", scale)
                put("prompt", prompt)
            }
        }
        val templateObj = ProviderHttpSupport.json.parseToJsonElement(templateRaw).jsonObject
        fun replace(el: JsonElement): JsonElement = when (el) {
            is JsonPrimitive -> {
                if (!el.isString) el else when (el.content) {
                    "\$PSD2LIVE_IMAGE_DATA_URI" -> JsonPrimitive(dataUri)
                    "\$PSD2LIVE_IMAGE_BASE64" -> JsonPrimitive(base64)
                    "\$PSD2LIVE_SCALE" -> JsonPrimitive(scale)
                    "\$PSD2LIVE_PROMPT" -> JsonPrimitive(prompt)
                    else -> JsonPrimitive(
                        el.content
                            .replace("\$PSD2LIVE_IMAGE_DATA_URI", dataUri)
                            .replace("\$PSD2LIVE_IMAGE_BASE64", base64)
                            .replace("\$PSD2LIVE_SCALE", scale.toString())
                            .replace("\$PSD2LIVE_PROMPT", prompt),
                    )
                }
            }
            is JsonArray -> JsonArray(el.map(::replace))
            is JsonObject -> JsonObject(el.mapValues { (_, v) -> replace(v) })
        }
        return replace(templateObj).jsonObject
    }

    companion object {
        const val ID = "serverless_queue"
    }
}
