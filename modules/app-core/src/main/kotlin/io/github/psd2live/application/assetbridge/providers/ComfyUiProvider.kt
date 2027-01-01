/**
 * Native ComfyUI provider using JDK HTTP and WebSocket for workflow submission and progress tracking.
 * Supports API-format workflow placeholder injection and automatic LoadImage fallback.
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
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.MultipartPart
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.bool
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.headersMap
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.int
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.str
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Native ComfyUI provider using JDK 21 HTTP + WebSocket:
 * `POST /upload/image` -> `WS /ws?clientId=...` -> `POST /prompt` -> WS progress/completion ->
 * `GET /history/{prompt_id}` -> `GET /view?...`, with `POST /interrupt` on cancellation.
 *
 * Supports custom API-format workflow JSON placeholder injection (`$PSD2LIVE_IMAGE`, `$PSD2LIVE_ALPHA`,
 * `$PSD2LIVE_SCALE`, `$PSD2LIVE_PROMPT`, `$PSD2LIVE_SEED`) and automatic `LoadImage` / `SaveImage` fallback.
 */
class ComfyUiProvider : ImageBridgeProvider {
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
        nativeAlpha = false,
        executionMode = ExecutionMode.COMFY_WS,
        maxInputSide = 4096,
        maxOutputPixels = AssetBridgeConstants.MAX_OUTPUT_PIXELS,
        defaultAlphaMode = AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED,
    )

    override fun validateConfig(config: JsonObject): List<String> {
        val errors = mutableListOf<String>()
        val baseUrl = config.str("baseUrl") ?: DEFAULT_BASE_URL
        ProviderHttpSupport.validateUrl(baseUrl)?.let(errors::add)
        config.str("workflowJson")?.let { raw ->
            runCatching { ProviderHttpSupport.json.parseToJsonElement(raw).jsonObject }
                .onFailure { errors += "workflowJson must be a valid ComfyUI API-format JSON object" }
        }
        return errors
    }

    override suspend fun testConnection(config: JsonObject): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val baseUrl = ProviderHttpSupport.normalizeBaseUrl(config.str("baseUrl") ?: DEFAULT_BASE_URL)
            val headers = config.headersMap()
            val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
            val req = HttpRequest.newBuilder(URI.create("$baseUrl/system_stats"))
                .timeout(Duration.ofSeconds(10))
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .GET()
                .build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray())
            if (resp.statusCode() !in 200..299) {
                throw AssetBridgeException(ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body()), httpStatus = resp.statusCode())
            }
            val parsed = runCatching { ProviderHttpSupport.parseJsonObject(resp.body()) }.getOrNull()
            val comfyVersion = (parsed?.get("system") as? JsonObject)?.get("comfyui_version")?.jsonPrimitive?.contentOrNull
            if (comfyVersion != null) "Connected to ComfyUI $comfyVersion ($baseUrl)" else "Connected to ComfyUI ($baseUrl)"
        }
    }

    override suspend fun execute(
        input: BridgeItemInput,
        config: JsonObject,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ): BridgeItemOutput = withContext(Dispatchers.IO) {
        checkpoint()
        val baseUrl = ProviderHttpSupport.normalizeBaseUrl(config.str("baseUrl") ?: DEFAULT_BASE_URL)
        val headers = config.headersMap()
        val client = ProviderHttpSupport.buildClient(config.str("httpProxy"))
        val timeoutSeconds = config.int("timeoutSeconds", 300).coerceIn(10, 3600).toLong()
        val alphaMode = input.alphaMode
            ?: config.str("alphaMode")?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() }
            ?: AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED
        val autoAlign = config.bool("autoCorrectSmallDrift", true)

        val prepared = AlphaSafePipeline.prepareInput(input.raster, alphaMode, checkpoint = checkpoint)
        val workflowTemplate = loadWorkflowTemplate(config)
        val templateText = workflowTemplate.toString()

        onProgress(0.05f, "Uploading image to ComfyUI")
        val rgbPng = AssetBridgeImageIo.encodePng(prepared.providerRaster)
        val uploadedImageName = uploadImage(client, baseUrl, headers, "psd2live_rgb_${UUID.randomUUID()}.png", rgbPng, checkpoint)

        val uploadedAlphaName = if (PLACEHOLDER_ALPHA in templateText) {
            val alphaPng = AssetBridgeImageIo.encodeGrayscaleAlphaPng(
                prepared.originalAlpha,
                prepared.originalWidth,
                prepared.originalHeight,
            )
            uploadImage(client, baseUrl, headers, "psd2live_alpha_${UUID.randomUUID()}.png", alphaPng, checkpoint)
        } else {
            null
        }

        val seed = config.int("seed", -1).let { if (it >= 0) it.toLong() else System.nanoTime() and 0x7FFFFFFFL }
        val promptText = input.prompt ?: config.str("prompt") ?: AssetBridgeConstants.DEFAULT_UPSCALE_PROMPT
        val injectedWorkflow = injectWorkflowPlaceholders(
            workflow = workflowTemplate,
            imageName = uploadedImageName,
            alphaName = uploadedAlphaName,
            scale = input.targetScale,
            prompt = promptText,
            seed = seed,
        )

        val clientId = UUID.randomUUID().toString()
        val wsState = ComfyWsState(onProgress)
        val ws = connectWebSocket(client, baseUrl, clientId, headers, wsState)

        try {
            checkpoint()
            onProgress(0.15f, "Submitting ComfyUI prompt")
            val promptId = submitPrompt(client, baseUrl, headers, injectedWorkflow, clientId, checkpoint)
            wsState.targetPromptId.set(promptId)

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (!wsState.done.isDone) {
                checkpoint()
                if (System.nanoTime() > deadline) {
                    sendInterrupt(client, baseUrl, headers)
                    throw AssetBridgeException("ComfyUI workflow timed out after ${timeoutSeconds}s", retryable = true)
                }
                if (wsState.closedUnexpectedly.get()) {
                    // Fallback to history polling if WS closed before sending completion event
                    val historyImages = fetchHistoryOutputs(client, baseUrl, headers, promptId, checkpoint)
                    if (historyImages.isNotEmpty()) break
                }
                runQuietly { wsState.done.get(150, TimeUnit.MILLISECONDS) }
            }
            wsState.error.get()?.let { errMsg ->
                throw AssetBridgeException("ComfyUI execution error: $errMsg")
            }

            onProgress(0.85f, "Downloading output from ComfyUI")
            val outputs = fetchHistoryOutputsWithRetry(client, baseUrl, headers, promptId, checkpoint)
            val first = outputs.firstOrNull()
                ?: throw AssetBridgeException("ComfyUI finished prompt '$promptId' but produced no output images")
            val imageBytes = downloadViewImage(client, baseUrl, headers, first, checkpoint)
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
                    put("promptId", promptId)
                    put("filename", first.filename)
                    put("subfolder", first.subfolder)
                    put("type", first.type)
                },
                warnings = finalized.warnings,
                alignmentDriftPx = finalized.alignment.maxDriftPx,
                alignmentIoU = finalized.alignment.silhouetteIoU,
            )
        } catch (t: Throwable) {
            if (t is InterruptedException || t is kotlinx.coroutines.CancellationException) {
                runQuietly { sendInterrupt(client, baseUrl, headers) }
            }
            throw t
        } finally {
            runQuietly { ws?.sendClose(WebSocket.NORMAL_CLOSURE, "done")?.get(1, TimeUnit.SECONDS) }
            runQuietly { ws?.abort() }
        }
    }

    private fun loadWorkflowTemplate(config: JsonObject): JsonObject {
        val raw = config.str("workflowJson")
        if (raw != null) {
            return ProviderHttpSupport.json.parseToJsonElement(raw).jsonObject
        }
        val modelName = config.str("upscaleModel") ?: "RealESRGAN_x4plus_anime_6B.pth"
        return buildDefaultUpscaleWorkflow(modelName)
    }

    private suspend fun uploadImage(
        client: HttpClient,
        baseUrl: String,
        headers: Map<String, String>,
        filename: String,
        pngBytes: ByteArray,
        checkpoint: () -> Unit,
    ): String {
        val (contentType, body) = ProviderHttpSupport.buildMultipartBody(
            listOf(
                MultipartPart.file("image", filename, "image/png", pngBytes),
                MultipartPart.text("overwrite", "true"),
                MultipartPart.text("subfolder", "psd2live"),
            ),
        )
        val resp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create("$baseUrl/upload/image"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", contentType)
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build()
            },
            checkpoint = checkpoint,
        )
        if (resp.statusCode() !in 200..299) {
            throw AssetBridgeException(ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body()), httpStatus = resp.statusCode())
        }
        val obj = ProviderHttpSupport.parseJsonObject(resp.body())
        val name = obj["name"]?.jsonPrimitive?.contentOrNull
            ?: throw AssetBridgeException("ComfyUI /upload/image response missing 'name'")
        val subfolder = obj["subfolder"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return if (subfolder.isNotBlank()) "$subfolder/$name" else name
    }

    private fun connectWebSocket(
        client: HttpClient,
        baseUrl: String,
        clientId: String,
        headers: Map<String, String>,
        state: ComfyWsState,
    ): WebSocket? {
        val wsBase = when {
            baseUrl.startsWith("https://", ignoreCase = true) -> "wss://" + baseUrl.substring(8)
            baseUrl.startsWith("http://", ignoreCase = true) -> "ws://" + baseUrl.substring(7)
            else -> baseUrl
        }
        val wsUri = URI.create("$wsBase/ws?clientId=${URLEncoder.encode(clientId, StandardCharsets.UTF_8)}")
        val builder = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
        headers.forEach { (k, v) -> builder.header(k, v) }
        return runCatching {
            builder.buildAsync(wsUri, ComfyWsListener(state)).get(10, TimeUnit.SECONDS)
        }.onFailure {
            state.closedUnexpectedly.set(true)
        }.getOrNull()
    }

    private suspend fun submitPrompt(
        client: HttpClient,
        baseUrl: String,
        headers: Map<String, String>,
        workflow: JsonObject,
        clientId: String,
        checkpoint: () -> Unit,
    ): String {
        val payload = buildJsonObject {
            put("prompt", workflow)
            put("client_id", clientId)
        }.toString()
        val resp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create("$baseUrl/prompt"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build()
            },
            checkpoint = checkpoint,
        )
        if (resp.statusCode() !in 200..299) {
            throw AssetBridgeException(ProviderHttpSupport.errorMessageFromBody(resp.statusCode(), resp.body()), httpStatus = resp.statusCode())
        }
        val obj = ProviderHttpSupport.parseJsonObject(resp.body())
        return obj["prompt_id"]?.jsonPrimitive?.contentOrNull
            ?: throw AssetBridgeException("ComfyUI /prompt response missing 'prompt_id'")
    }

    private fun sendInterrupt(client: HttpClient, baseUrl: String, headers: Map<String, String>) {
        val req = HttpRequest.newBuilder(URI.create("$baseUrl/interrupt"))
            .timeout(Duration.ofSeconds(5))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        runBestEffort("ComfyUiProvider.sendInterrupt") { client.send(req, HttpResponse.BodyHandlers.discarding()) }
    }

    private data class ComfyImageRef(val filename: String, val subfolder: String, val type: String)

    private suspend fun fetchHistoryOutputsWithRetry(
        client: HttpClient,
        baseUrl: String,
        headers: Map<String, String>,
        promptId: String,
        checkpoint: () -> Unit,
    ): List<ComfyImageRef> {
        repeat(10) { attempt ->
            checkpoint()
            val images = fetchHistoryOutputs(client, baseUrl, headers, promptId, checkpoint)
            if (images.isNotEmpty()) return images
            if (attempt < 9) ProviderHttpSupport.sleepInterruptible(150L, checkpoint)
        }
        return emptyList()
    }

    private suspend fun fetchHistoryOutputs(
        client: HttpClient,
        baseUrl: String,
        headers: Map<String, String>,
        promptId: String,
        checkpoint: () -> Unit,
    ): List<ComfyImageRef> {
        val resp = ProviderHttpSupport.sendWithRetry(
            client = client,
            requestBuilder = {
                HttpRequest.newBuilder(URI.create("$baseUrl/history/${URLEncoder.encode(promptId, StandardCharsets.UTF_8)}"))
                    .timeout(Duration.ofSeconds(30))
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .GET()
                    .build()
            },
            checkpoint = checkpoint,
        )
        if (resp.statusCode() !in 200..299) return emptyList()
        val root = ProviderHttpSupport.parseJsonObject(resp.body())
        val entry = root[promptId] as? JsonObject ?: return emptyList()
        val outputs = entry["outputs"] as? JsonObject ?: return emptyList()
        val refs = mutableListOf<ComfyImageRef>()
        for ((_, nodeOut) in outputs) {
            val images = (nodeOut as? JsonObject)?.get("images") as? JsonArray ?: continue
            for (img in images) {
                val obj = img as? JsonObject ?: continue
                val filename = obj["filename"]?.jsonPrimitive?.contentOrNull ?: continue
                val subfolder = obj["subfolder"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: "output"
                refs += ComfyImageRef(filename, subfolder, type)
            }
        }
        return refs
    }

    private suspend fun downloadViewImage(
        client: HttpClient,
        baseUrl: String,
        headers: Map<String, String>,
        ref: ComfyImageRef,
        checkpoint: () -> Unit,
    ): ByteArray {
        val enc = { s: String -> URLEncoder.encode(s, StandardCharsets.UTF_8) }
        val url = "$baseUrl/view?filename=${enc(ref.filename)}&subfolder=${enc(ref.subfolder)}&type=${enc(ref.type)}"
        return ProviderHttpSupport.downloadBytes(client, url, headers = headers, checkpoint = checkpoint)
    }

    private class ComfyWsState(val onProgress: (Float, String) -> Unit) {
        val targetPromptId = AtomicReference<String?>(null)
        val error = AtomicReference<String?>(null)
        val closedUnexpectedly = AtomicReference(false)
        val done = CompletableFuture<Unit>()
    }

    private class ComfyWsListener(private val state: ComfyWsState) : WebSocket.Listener {
        private val buffer = StringBuilder()

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            buffer.append(data)
            if (last) {
                val text = buffer.toString()
                buffer.setLength(0)
                handleMessage(text)
            }
            webSocket.request(1)
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            state.closedUnexpectedly.set(true)
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String?): CompletionStage<*>? {
            if (!state.done.isDone) state.closedUnexpectedly.set(true)
            return null
        }

        private fun handleMessage(text: String) {
            val obj = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return
            val data = obj["data"] as? JsonObject ?: return
            val targetId = state.targetPromptId.get()
            val msgPromptId = data["prompt_id"]?.jsonPrimitive?.contentOrNull
            if (targetId != null && msgPromptId != null && msgPromptId != targetId) return

            when (type) {
                "progress" -> {
                    val value = data["value"]?.jsonPrimitive?.doubleOrNull ?: return
                    val max = data["max"]?.jsonPrimitive?.doubleOrNull?.takeIf { it > 0.0 } ?: return
                    val frac = (0.20 + 0.62 * (value / max).coerceIn(0.0, 1.0)).toFloat()
                    state.onProgress(frac, "ComfyUI step ${value.toInt()}/${max.toInt()}")
                }

                "executing" -> {
                    val node = data["node"]?.jsonPrimitive?.contentOrNull
                    if (node == null && (targetId == null || msgPromptId == targetId)) {
                        state.done.complete(Unit)
                    }
                }

                "execution_error" -> {
                    val exMsg = data["exception_message"]?.jsonPrimitive?.contentOrNull
                        ?: data["message"]?.jsonPrimitive?.contentOrNull
                        ?: "ComfyUI node execution failed"
                    state.error.set(exMsg)
                    state.done.complete(Unit)
                }
            }
        }
    }

    companion object {
        const val ID = "comfyui"
        const val DEFAULT_BASE_URL = "http://127.0.0.1:8188"
        const val PLACEHOLDER_IMAGE = "\$PSD2LIVE_IMAGE"
        const val PLACEHOLDER_ALPHA = "\$PSD2LIVE_ALPHA"
        const val PLACEHOLDER_SCALE = "\$PSD2LIVE_SCALE"
        const val PLACEHOLDER_PROMPT = "\$PSD2LIVE_PROMPT"
        const val PLACEHOLDER_SEED = "\$PSD2LIVE_SEED"

        /**
         * Injects `$PSD2LIVE_*` placeholders across all node inputs in an API-format ComfyUI workflow.
         * When no `$PSD2LIVE_IMAGE` placeholder is present, automatically patches the first `LoadImage` node.
         */
        fun injectWorkflowPlaceholders(
            workflow: JsonObject,
            imageName: String,
            alphaName: String? = null,
            scale: Int = 2,
            prompt: String = AssetBridgeConstants.DEFAULT_UPSCALE_PROMPT,
            seed: Long = 0L,
        ): JsonObject {
            var replacedImage = false

            fun transform(el: JsonElement): JsonElement = when (el) {
                is JsonPrimitive -> {
                    if (!el.isString) {
                        el
                    } else {
                        val content = el.content
                        when (content) {
                            PLACEHOLDER_IMAGE -> {
                                replacedImage = true
                                JsonPrimitive(imageName)
                            }
                            PLACEHOLDER_ALPHA -> JsonPrimitive(alphaName ?: imageName)
                            PLACEHOLDER_SCALE -> JsonPrimitive(scale)
                            PLACEHOLDER_PROMPT -> JsonPrimitive(prompt)
                            PLACEHOLDER_SEED -> JsonPrimitive(seed)
                            else -> {
                                var s = content
                                if (PLACEHOLDER_IMAGE in s) {
                                    replacedImage = true
                                    s = s.replace(PLACEHOLDER_IMAGE, imageName)
                                }
                                if (PLACEHOLDER_ALPHA in s && alphaName != null) {
                                    s = s.replace(PLACEHOLDER_ALPHA, alphaName)
                                }
                                if (PLACEHOLDER_SCALE in s) s = s.replace(PLACEHOLDER_SCALE, scale.toString())
                                if (PLACEHOLDER_PROMPT in s) s = s.replace(PLACEHOLDER_PROMPT, prompt)
                                if (PLACEHOLDER_SEED in s) s = s.replace(PLACEHOLDER_SEED, seed.toString())
                                JsonPrimitive(s)
                            }
                        }
                    }
                }
                is JsonArray -> JsonArray(el.map(::transform))
                is JsonObject -> JsonObject(el.mapValues { (_, v) -> transform(v) })
            }

            val transformed = transform(workflow).jsonObject
            if (replacedImage) return transformed

            // Fallback: inject into the first LoadImage node's inputs.image
            var patched = false
            val entries = LinkedHashMap<String, JsonElement>(transformed.size)
            for ((nodeId, nodeEl) in transformed) {
                val nodeObj = nodeEl as? JsonObject
                val classType = nodeObj?.get("class_type")?.jsonPrimitive?.contentOrNull
                val inputs = nodeObj?.get("inputs") as? JsonObject
                if (!patched && classType == "LoadImage" && inputs != null) {
                    val newInputs = JsonObject(inputs + ("image" to JsonPrimitive(imageName)))
                    entries[nodeId] = JsonObject(nodeObj + ("inputs" to newInputs))
                    patched = true
                } else {
                    entries[nodeId] = nodeEl
                }
            }
            return JsonObject(entries)
        }

        fun buildDefaultUpscaleWorkflow(upscaleModel: String): JsonObject = buildJsonObject {
            put("1", buildJsonObject {
                put("class_type", "LoadImage")
                put("inputs", buildJsonObject { put("image", PLACEHOLDER_IMAGE) })
            })
            put("2", buildJsonObject {
                put("class_type", "UpscaleModelLoader")
                put("inputs", buildJsonObject { put("model_name", upscaleModel) })
            })
            put("3", buildJsonObject {
                put("class_type", "ImageUpscaleWithModel")
                put("inputs", buildJsonObject {
                    put("upscale_model", JsonArray(listOf(JsonPrimitive("2"), JsonPrimitive(0))))
                    put("image", JsonArray(listOf(JsonPrimitive("1"), JsonPrimitive(0))))
                })
            })
            put("4", buildJsonObject {
                put("class_type", "SaveImage")
                put("inputs", buildJsonObject {
                    put("filename_prefix", "psd2live_out")
                    put("images", JsonArray(listOf(JsonPrimitive("3"), JsonPrimitive(0))))
                })
            })
        }
    }
}
