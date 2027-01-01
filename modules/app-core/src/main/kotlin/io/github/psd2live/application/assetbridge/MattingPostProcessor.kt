/** External alpha-matting post-processor merging extracted mattes onto Straight RGBA8 rasters. */
package io.github.psd2live.application.assetbridge

import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.ExternalHttpBridgeProvider
import io.github.psd2live.application.assetbridge.providers.GenericCliProvider
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.bool
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.headersMap
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.int
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.str
import io.github.psd2live.document.art.LayerRaster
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
import java.net.http.HttpRequest
import java.time.Duration
import kotlin.math.roundToInt

/**
 * Post-processing stage for external alpha-matting backends (`EXTERNAL_COMFY_BIREFNET`,
 * `EXTERNAL_COMFY_RMBG2`, `EXTERNAL_HTTP_MATTING`, `EXTERNAL_CLI_MATTING`).
 *
 * Extracts a real 8-bit alpha matte from the external matting model (accepting either an RGBA PNG
 * with transparency or a grayscale alpha mask PNG), merges it cleanly onto the primary provider's
 * enhanced RGB output, strictly zeroes RGB where `alpha == 0`, and recomputes alignment metrics.
 */
class MattingPostProcessor(
    private val comfyProvider: ComfyUiProvider = ComfyUiProvider(),
    private val cliProvider: GenericCliProvider = GenericCliProvider(),
) {
    /** Validates matting configuration for [method]; returns an empty list when valid or non-external. */
    fun validateConfig(method: MattingMethod, config: JsonObject): List<String> {
        if (!method.isExternal) return emptyList()
        val effective = extractMattingConfig(config)
        val errors = mutableListOf<String>()
        when (method) {
            MattingMethod.EXTERNAL_COMFY_BIREFNET,
            MattingMethod.EXTERNAL_COMFY_RMBG2 -> {
                val baseUrl = effective.str("comfyBaseUrl")
                    ?: effective.str("baseUrl")
                    ?: ComfyUiProvider.DEFAULT_BASE_URL
                ProviderHttpSupport.validateUrl(baseUrl)?.let(errors::add)
                effective.str("workflowJson")?.let { raw ->
                    runCatching { ProviderHttpSupport.json.parseToJsonElement(raw).jsonObject }
                        .onFailure { errors += "Matting workflowJson must be a valid ComfyUI API-format JSON object" }
                }
            }

            MattingMethod.EXTERNAL_HTTP_MATTING -> {
                val endpointUrl = effective.str("url") ?: effective.str("baseUrl")
                if (endpointUrl.isNullOrBlank()) {
                    errors += "Matting HTTP URL is required for ${method.id}"
                } else {
                    ProviderHttpSupport.validateUrl(endpointUrl)?.let(errors::add)
                    val allowRemote = effective.bool("allowRemote", false)
                    val hasToken = !effective.str("token").isNullOrBlank()
                    if (hasToken && !allowRemote && !ProviderHttpSupport.isLoopbackUrl(endpointUrl)) {
                        errors += "Refusing to send matting auth token to non-loopback host ($endpointUrl); set allowRemote=true only if intentional"
                    }
                }
            }

            MattingMethod.EXTERNAL_CLI_MATTING -> {
                val cliCfg = buildCliConfig(effective)
                errors += cliProvider.validateConfig(cliCfg).map { "Matting CLI: $it" }
            }

            else -> Unit
        }
        return errors
    }

    /**
     * Runs external matting on [primaryOutput] and merges the extracted alpha matte onto the
     * primary RGB raster as Live2D-safe Straight RGBA8 (`RGB = 0` wherever `alpha == 0`).
     */
    suspend fun applyMatting(
        method: MattingMethod,
        primaryOutput: BridgeItemOutput,
        sourceOriginal: LayerRaster,
        itemKey: String,
        displayName: String,
        config: JsonObject,
        onProgress: (Float, String) -> Unit = { _, _ -> },
        onLog: (BridgeLogEntry) -> Unit = {},
        checkpoint: () -> Unit = {},
    ): BridgeItemOutput = withContext(Dispatchers.IO) {
        if (!method.isExternal) return@withContext primaryOutput
        checkpoint()

        val errors = validateConfig(method, config)
        if (errors.isNotEmpty()) {
            throw AssetBridgeException("Invalid matting configuration for '${method.id}': ${errors.joinToString("; ")}")
        }

        val effective = extractMattingConfig(config)
        val rgbRaster = primaryOutput.raster
        onLog(BridgeLogEntry.info("[$displayName] Running external matting (${method.id}) on ${rgbRaster.width}x${rgbRaster.height} RGB output..."))

        val matteRawRaster = when (method) {
            MattingMethod.EXTERNAL_COMFY_BIREFNET -> runComfyMatting(
                method = method,
                rgbRaster = rgbRaster,
                itemKey = itemKey,
                displayName = displayName,
                effective = effective,
                onProgress = onProgress,
                checkpoint = checkpoint,
            )

            MattingMethod.EXTERNAL_COMFY_RMBG2 -> runComfyMatting(
                method = method,
                rgbRaster = rgbRaster,
                itemKey = itemKey,
                displayName = displayName,
                effective = effective,
                onProgress = onProgress,
                checkpoint = checkpoint,
            )

            MattingMethod.EXTERNAL_HTTP_MATTING -> runHttpMatting(
                rgbRaster = rgbRaster,
                itemKey = itemKey,
                displayName = displayName,
                effective = effective,
                onProgress = onProgress,
                checkpoint = checkpoint,
            )

            MattingMethod.EXTERNAL_CLI_MATTING -> runCliMatting(
                rgbRaster = rgbRaster,
                itemKey = itemKey,
                displayName = displayName,
                effective = effective,
                onProgress = onProgress,
                checkpoint = checkpoint,
            )

            else -> return@withContext primaryOutput
        }

        val extractedAlpha = extractMatteChannel(matteRawRaster)
        val sizedAlpha = if (matteRawRaster.width == rgbRaster.width && matteRawRaster.height == rgbRaster.height) {
            extractedAlpha
        } else {
            AlphaSafePipeline.scaleAlpha(
                alpha = extractedAlpha,
                srcW = matteRawRaster.width,
                srcH = matteRawRaster.height,
                dstW = rgbRaster.width,
                dstH = rgbRaster.height,
                checkpoint = checkpoint,
            )
        }

        val merged = AlphaSafePipeline.mergeRgbAndAlpha(
            rgbRaster = rgbRaster,
            alpha = sizedAlpha,
            dstW = rgbRaster.width,
            dstH = rgbRaster.height,
            zeroTransparent = true,
            checkpoint = checkpoint,
        )
        val alignment = AlphaSafePipeline.detectAlignmentDrift(sourceOriginal, merged)
        val mergedWarnings = LinkedHashSet(primaryOutput.warnings).apply {
            if (alignment.driftWarning) add(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT)
            else remove(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT)
        }.toList()

        val updatedMeta = buildJsonObject {
            primaryOutput.providerMeta?.forEach { (k, v) -> put(k, v) }
            put("mattingMethod", method.id)
        }

        onLog(
            BridgeLogEntry.success(
                "[$displayName] External matting (${method.id}) complete (IoU=${String.format("%.2f", alignment.silhouetteIoU)}, drift=${String.format("%.1f", alignment.maxDriftPx)}px)",
            ),
        )

        primaryOutput.copy(
            raster = AlphaSafePipeline.zeroTransparentRgb(merged),
            providerMeta = updatedMeta,
            warnings = mergedWarnings,
            alignmentDriftPx = alignment.maxDriftPx,
            alignmentIoU = alignment.silhouetteIoU,
        )
    }

    private suspend fun runComfyMatting(
        method: MattingMethod,
        rgbRaster: LayerRaster,
        itemKey: String,
        displayName: String,
        effective: JsonObject,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ): LayerRaster {
        val baseUrl = effective.str("comfyBaseUrl") ?: effective.str("baseUrl") ?: ComfyUiProvider.DEFAULT_BASE_URL
        val workflowJson = effective.str("workflowJson")
            ?: defaultComfyMattingWorkflow(method).toString()
        val comfyCfg = buildJsonObject {
            put("baseUrl", baseUrl)
            put("workflowJson", workflowJson)
            put("alphaMode", AlphaHandlingMode.NATIVE_RGBA.name)
            put("autoCorrectSmallDrift", false)
            effective.str("httpProxy")?.let { put("httpProxy", it) }
            effective["timeoutSeconds"]?.let { put("timeoutSeconds", it) }
            effective["headers"]?.let { put("headers", it) }
        }
        val out = comfyProvider.execute(
            input = BridgeItemInput(
                itemKey = "${itemKey}_matting",
                displayName = "$displayName (matting)",
                raster = rgbRaster,
                targetScale = 1,
                targetWidth = rgbRaster.width,
                targetHeight = rgbRaster.height,
                task = AssetTaskKind.EDIT_INPAINT,
                alphaMode = AlphaHandlingMode.NATIVE_RGBA,
            ),
            config = comfyCfg,
            onProgress = { frac, msg -> onProgress(0.80f + 0.18f * frac, msg) },
            checkpoint = checkpoint,
        )
        return out.raster
    }

    private suspend fun runHttpMatting(
        rgbRaster: LayerRaster,
        itemKey: String,
        displayName: String,
        effective: JsonObject,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ): LayerRaster {
        val rawUrl = effective.str("url")
            ?: (ProviderHttpSupport.normalizeBaseUrl(effective.str("baseUrl") ?: ExternalHttpBridgeProvider.DEFAULT_BASE_URL) + "/matting")
        val timeoutSeconds = effective.int("timeoutSeconds", 120).coerceIn(5, 600).toLong()
        val client = ProviderHttpSupport.buildClient(effective.str("httpProxy"))
        val pngBytes = AssetBridgeImageIo.encodePng(rgbRaster)
        val payload = buildJsonObject {
            put("item_key", itemKey)
            put("display_name", displayName)
            put("task", "matting")
            put("image_base64", ProviderHttpSupport.encodeBase64(pngBytes))
            effective.str("model")?.let { put("model", it) }
        }

        onProgress(0.82f, "Calling external HTTP matting service")
        val resp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                val b = HttpRequest.newBuilder(URI.create(rawUrl))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                effective.str("token")?.let { b.header("Authorization", "Bearer $it") }
                effective.headersMap().forEach { (k, v) -> b.header(k, v) }
                b.POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build()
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
        val contentType = resp.headers().firstValue("content-type").orElse("").lowercase()
        val imageBytes = if ("application/json" in contentType) {
            val obj = ProviderHttpSupport.parseJsonObject(resp.body())
            obj["error"]?.jsonPrimitive?.contentOrNull?.let { throw AssetBridgeException("HTTP matting error: $it") }
            val b64 = obj["alpha_base64"]?.jsonPrimitive?.contentOrNull
                ?: obj["mask_base64"]?.jsonPrimitive?.contentOrNull
                ?: obj["image_base64"]?.jsonPrimitive?.contentOrNull
                ?: obj["b64_json"]?.jsonPrimitive?.contentOrNull
            when {
                b64 != null -> ProviderHttpSupport.decodeBase64(b64)
                obj["url"]?.jsonPrimitive?.contentOrNull != null ->
                    ProviderHttpSupport.downloadBytes(client, obj["url"]!!.jsonPrimitive.content, checkpoint = checkpoint)
                else -> throw AssetBridgeException("HTTP matting JSON response missing image_base64 / mask_base64 / url")
            }
        } else {
            resp.body()
        }
        return AssetBridgeImageIo.decodeImage(imageBytes)
    }

    private suspend fun runCliMatting(
        rgbRaster: LayerRaster,
        itemKey: String,
        displayName: String,
        effective: JsonObject,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ): LayerRaster {
        val cliCfg = buildCliConfig(effective)
        val out = cliProvider.execute(
            input = BridgeItemInput(
                itemKey = "${itemKey}_matting",
                displayName = "$displayName (matting)",
                raster = rgbRaster,
                targetScale = 1,
                targetWidth = rgbRaster.width,
                targetHeight = rgbRaster.height,
                task = AssetTaskKind.EDIT_INPAINT,
                alphaMode = AlphaHandlingMode.NATIVE_RGBA,
            ),
            config = cliCfg,
            onProgress = { frac, msg -> onProgress(0.80f + 0.18f * frac, msg) },
            checkpoint = checkpoint,
        )
        return out.raster
    }

    private fun buildCliConfig(effective: JsonObject): JsonObject = buildJsonObject {
        effective.str("executable")?.let { put("executable", it) }
        effective["argsTemplate"]?.let { put("argsTemplate", it) }
        effective.str("model")?.let { put("model", it) }
        effective.str("workingDir")?.let { put("workingDir", it) }
        effective["timeoutSeconds"]?.let { put("timeoutSeconds", it) }
        put("nativeAlpha", true)
        put("alphaMode", AlphaHandlingMode.NATIVE_RGBA.name)
        put("autoCorrectSmallDrift", false)
    }

    companion object {
        /**
         * Extracts matting-specific config keys from either a dedicated matting [JsonObject],
         * a nested `"matting"` object inside a provider config, or flat `"matting*"` keys on the provider config.
         */
        fun extractMattingConfig(config: JsonObject): JsonObject {
            val merged = LinkedHashMap<String, JsonElement>()
            // 1. Copy nested "matting" object if present
            (config["matting"] as? JsonObject)?.forEach { (k, v) -> merged[k] = v }
            // 2. Copy direct keys when caller passed a standalone mattingConfig object
            for (directKey in listOf("comfyBaseUrl", "baseUrl", "workflowJson", "url", "token", "allowRemote", "executable", "argsTemplate", "model", "workingDir", "httpProxy", "timeoutSeconds", "headers")) {
                if (directKey !in merged && config[directKey] != null) {
                    merged[directKey] = config[directKey]!!
                }
            }
            // 3. Map flat prefixed keys from provider profile config (higher priority than provider baseUrl)
            val flatMappings = mapOf(
                "mattingComfyUrl" to "comfyBaseUrl",
                "mattingComfyWorkflowJson" to "workflowJson",
                "mattingHttpUrl" to "url",
                "mattingHttpToken" to "token",
                "mattingHttpAllowRemote" to "allowRemote",
                "mattingCliExecutable" to "executable",
                "mattingCliArgsTemplate" to "argsTemplate",
                "mattingModel" to "model",
                "mattingHttpProxy" to "httpProxy",
                "mattingTimeoutSeconds" to "timeoutSeconds",
            )
            for ((flatKey, canonicalKey) in flatMappings) {
                config[flatKey]?.let { merged[canonicalKey] = it }
            }
            return JsonObject(merged)
        }

        /**
         * Extracts an 8-bit alpha channel from a matting backend's output raster:
         * - If the raster carries transparency (any pixel with `alpha < 255`), uses its alpha channel directly.
         * - Otherwise (opaque grayscale matte PNG), converts luminance `(0.299 R + 0.587 G + 0.114 B)` to 8-bit alpha.
         */
        fun extractMatteChannel(matteRaster: LayerRaster): ByteArray {
            val count = matteRaster.width * matteRaster.height
            val rgba = matteRaster.rgba
            var hasTransparency = false
            for (i in 0 until count) {
                if ((rgba[i * 4 + 3].toInt() and 0xFF) < 255) {
                    hasTransparency = true
                    break
                }
            }
            if (hasTransparency) {
                return AlphaSafePipeline.extractAlphaChannel(matteRaster)
            }
            val out = ByteArray(count)
            for (i in 0 until count) {
                val o = i * 4
                val r = rgba[o].toInt() and 0xFF
                val g = rgba[o + 1].toInt() and 0xFF
                val b = rgba[o + 2].toInt() and 0xFF
                val lum = (0.299 * r + 0.587 * g + 0.114 * b).roundToInt().coerceIn(0, 255)
                out[i] = lum.toByte()
            }
            return out
        }

        /** Builds a default API-format ComfyUI workflow for BiRefNet or RMBG-2.0 background removal. */
        fun defaultComfyMattingWorkflow(method: MattingMethod): JsonObject {
            val nodeClass = when (method) {
                MattingMethod.EXTERNAL_COMFY_RMBG2 -> "RMBG"
                else -> "BiRefNetUltra"
            }
            val modelParam = when (method) {
                MattingMethod.EXTERNAL_COMFY_RMBG2 -> "RMBG-2.0"
                else -> "BiRefNet-general"
            }
            return buildJsonObject {
                put("1", buildJsonObject {
                    put("class_type", "LoadImage")
                    put("inputs", buildJsonObject { put("image", ComfyUiProvider.PLACEHOLDER_IMAGE) })
                })
                put("2", buildJsonObject {
                    put("class_type", nodeClass)
                    put("inputs", buildJsonObject {
                        put("image", JsonArray(listOf(JsonPrimitive("1"), JsonPrimitive(0))))
                        put("model", modelParam)
                    })
                })
                put("3", buildJsonObject {
                    put("class_type", "SaveImage")
                    put("inputs", buildJsonObject {
                        put("filename_prefix", "psd2live_matte")
                        put("images", JsonArray(listOf(JsonPrimitive("2"), JsonPrimitive(0))))
                    })
                })
            }
        }
    }
}
