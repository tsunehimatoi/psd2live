/**
 * Integration tests for all nine asset-bridge image providers, retry and cancellation
 * handling, NCNN argv construction, OOM tile fallback, and runner caching.
 */
package io.github.psd2live.application.assetbridge

import com.sun.net.httpserver.HttpServer
import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.DashScopeProvider
import io.github.psd2live.application.assetbridge.providers.ExternalHttpBridgeProvider
import io.github.psd2live.application.assetbridge.providers.GeminiNanoBananaProvider
import io.github.psd2live.application.assetbridge.providers.GenericCliProvider
import io.github.psd2live.application.assetbridge.providers.OpenAiCompatProvider
import io.github.psd2live.application.assetbridge.providers.ServerlessQueueProvider
import io.github.psd2live.application.assetbridge.providers.VolcengineArkProvider
import io.github.psd2live.document.art.LayerRaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Cross-platform mock CLI helper invoked via JVM ProcessBuilder in GenericCli & BuiltInNcnn tests. */
object MockAssetBridgeCliMain {
    @JvmStatic
    fun main(args: Array<String>) {
        var inPath: String? = null
        var outPath: String? = null
        var scale = 2
        var tile = 0
        var failTileAbove = -1
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "-i" -> inPath = args.getOrNull(++i)
                "-o" -> outPath = args.getOrNull(++i)
                "-s" -> scale = args.getOrNull(++i)?.toIntOrNull() ?: 2
                "-t" -> tile = args.getOrNull(++i)?.toIntOrNull() ?: 0
                "--fail-tile-above" -> failTileAbove = args.getOrNull(++i)?.toIntOrNull() ?: -1
            }
            i++
        }
        val envFailAbove = System.getenv("PSD2LIVE_MOCK_NCNN_FAIL_ABOVE")?.toIntOrNull() ?: failTileAbove
        if (envFailAbove >= 0 && (tile == 0 || tile > envFailAbove)) {
            System.err.println("vkAllocateMemory failed: out of memory (tile=$tile)")
            kotlin.system.exitProcess(1)
        }
        val inputBytes = Files.readAllBytes(Path.of(requireNotNull(inPath)))
        val src = AssetBridgeImageIo.decodeImage(inputBytes)
        val scaled = AlphaSafePipeline.scaleRaster(src, src.width * scale, src.height * scale)
        Files.write(Path.of(requireNotNull(outPath)), AssetBridgeImageIo.encodePng(scaled))
    }
}

@org.junit.jupiter.api.Tag("integration")
class AssetBridgeProvidersTest {
    private fun makeSampleRaster(w: Int = 16, h: Int = 16): LayerRaster {
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val o = (y * w + x) * 4
                if (x in 4 until (w - 4) && y in 4 until (h - 4)) {
                    rgba[o] = 200.toByte()
                    rgba[o + 1] = 100
                    rgba[o + 2] = 50
                    rgba[o + 3] = 255.toByte()
                }
            }
        }
        return LayerRaster(w, h, rgba)
    }

    private fun makeUpscaledPng(src: LayerRaster, scale: Int, opaqueRgbOnly: Boolean = false): ByteArray {
        val scaled = AlphaSafePipeline.scaleRaster(src, src.width * scale, src.height * scale)
        val raster = if (opaqueRgbOnly) AlphaSafePipeline.extractOpaqueRgb(scaled, bleedRadius = 4) else scaled
        return AssetBridgeImageIo.encodePng(raster)
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    @Test
    fun registryContainsAllNineProviders() {
        val registry = AssetBridgeRegistry()
        val ids = registry.all().map { it.id }.toSet()
        assertEquals(
            setOf(
                BuiltInNcnnProvider.ID,
                ComfyUiProvider.ID,
                GeminiNanoBananaProvider.ID,
                OpenAiCompatProvider.ID,
                DashScopeProvider.ID,
                VolcengineArkProvider.ID,
                ServerlessQueueProvider.ID,
                GenericCliProvider.ID,
                ExternalHttpBridgeProvider.ID,
            ),
            ids,
        )
    }

    @Test
    fun comfyUiPlaceholderInjectionAndHttpExecution() = runBlocking {
        // 1. Placeholder injection unit test
        val wf = buildJsonObject {
            put("1", buildJsonObject {
                put("class_type", "LoadImage")
                put("inputs", buildJsonObject { put("image", ComfyUiProvider.PLACEHOLDER_IMAGE) })
            })
            put("2", buildJsonObject {
                put("class_type", "CustomNode")
                put("inputs", buildJsonObject {
                    put("scale", ComfyUiProvider.PLACEHOLDER_SCALE)
                    put("prompt", ComfyUiProvider.PLACEHOLDER_PROMPT)
                    put("seed", ComfyUiProvider.PLACEHOLDER_SEED)
                })
            })
        }
        val injected = ComfyUiProvider.injectWorkflowPlaceholders(wf, "psd2live/a.png", scale = 4, prompt = "sharp", seed = 42L)
        assertEquals("psd2live/a.png", injected["1"]!!.jsonObject["inputs"]!!.jsonObject["image"]!!.jsonPrimitive.content)
        assertEquals("4", injected["2"]!!.jsonObject["inputs"]!!.jsonObject["scale"]!!.jsonPrimitive.content)
        assertEquals("42", injected["2"]!!.jsonObject["inputs"]!!.jsonObject["seed"]!!.jsonPrimitive.content)

        // Auto-detect LoadImage fallback without explicit placeholder
        val noPlaceholderWf = buildJsonObject {
            put("10", buildJsonObject {
                put("class_type", "LoadImage")
                put("inputs", buildJsonObject { put("image", "old.png") })
            })
        }
        val patched = ComfyUiProvider.injectWorkflowPlaceholders(noPlaceholderWf, "psd2live/auto.png")
        assertEquals("psd2live/auto.png", patched["10"]!!.jsonObject["inputs"]!!.jsonObject["image"]!!.jsonPrimitive.content)

        // 2. End-to-end mock HTTP server test (WS unavailable -> history fallback)
        val src = makeSampleRaster()
        val outPng = makeUpscaledPng(src, 2, opaqueRgbOnly = true)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/system_stats") { ex ->
                val resp = """{"system":{"comfyui_version":"0.3.10"}}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/upload/image") { ex ->
                ex.requestBody.readAllBytes()
                val resp = """{"name":"uploaded.png","subfolder":"psd2live","type":"input"}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/prompt") { ex ->
                ex.requestBody.readAllBytes()
                val resp = """{"prompt_id":"pid-123"}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/history/pid-123") { ex ->
                val resp = """{"pid-123":{"outputs":{"4":{"images":[{"filename":"out.png","subfolder":"","type":"output"}]}}}}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/view") { ex ->
                ex.responseHeaders.add("Content-Type", "image/png")
                ex.sendResponseHeaders(200, outPng.size.toLong())
                ex.responseBody.use { it.write(outPng) }
            }
            server.start()

            val provider = ComfyUiProvider()
            val config = buildJsonObject { put("baseUrl", "http://127.0.0.1:${server.address.port}") }
            assertTrue(provider.testConnection(config).isSuccess)
            val result = provider.execute(BridgeItemInput("layer_1", "Layer 1", src, targetScale = 2), config)
            assertEquals(32, result.raster.width)
            assertEquals(32, result.raster.height)
            // Corner must be transparent after SPLIT_RGB_ALPHA_BLEED recombination
            assertEquals(0, result.raster.rgba[3].toInt() and 0xFF)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun geminiSupportsInteractionsAndGenerateContentModes() = runBlocking {
        val src = makeSampleRaster()
        val outPng = makeUpscaledPng(src, 2)
        val seenApiKey = AtomicReference<String?>()
        val seenAuth = AtomicReference<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/v1beta/interactions") { ex ->
                seenApiKey.set(ex.requestHeaders.getFirst("x-goog-api-key"))
                ex.requestBody.readAllBytes()
                val resp = """{"outputs":[{"type":"image","mime_type":"image/png","data":"${b64(outPng)}"}]}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/v1beta/models/gemini-nano-banana-3:generateContent") { ex ->
                seenAuth.set(ex.requestHeaders.getFirst("Authorization"))
                ex.requestBody.readAllBytes()
                val resp = """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"image/png","data":"${b64(outPng)}"}}]}}]}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.start()
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val provider = GeminiNanoBananaProvider()

            val cfg1 = buildJsonObject {
                put("apiKey", "test-key-1")
                put("baseUrl", baseUrl)
                put("endpointMode", GeminiNanoBananaProvider.MODE_INTERACTIONS)
            }
            val res1 = provider.execute(BridgeItemInput("k1", "K1", src, targetScale = 2), cfg1)
            assertEquals("test-key-1", seenApiKey.get())
            assertEquals(32, res1.raster.width)

            val cfg2 = buildJsonObject {
                put("apiKey", "test-key-2")
                put("baseUrl", baseUrl)
                put("endpointMode", GeminiNanoBananaProvider.MODE_GENERATE_CONTENT)
                put("authMode", GeminiNanoBananaProvider.AUTH_BEARER)
            }
            val res2 = provider.execute(BridgeItemInput("k2", "K2", src, targetScale = 2), cfg2)
            assertEquals("Bearer test-key-2", seenAuth.get())
            assertEquals(32, res2.raster.width)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun openAiCompatHandlesB64UrlAnd429Retry() = runBlocking {
        val src = makeSampleRaster()
        val outPng = makeUpscaledPng(src, 2)
        val attempts = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val portRef = AtomicInteger(0)
            server.createContext("/v1/images/edits") { ex ->
                ex.requestBody.readAllBytes()
                val n = attempts.incrementAndGet()
                if (n == 1) {
                    val body = """{"error":{"message":"rate limited"}}""".encodeToByteArray()
                    ex.sendResponseHeaders(429, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                    return@createContext
                }
                val resp = if (n == 2) {
                    """{"data":[{"b64_json":"${b64(outPng)}"}]}"""
                } else {
                    """{"data":[{"url":"http://127.0.0.1:${portRef.get()}/img.png"}]}"""
                }.encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/img.png") { ex ->
                ex.responseHeaders.add("Content-Type", "image/png")
                ex.sendResponseHeaders(200, outPng.size.toLong())
                ex.responseBody.use { it.write(outPng) }
            }
            server.start()
            portRef.set(server.address.port)

            val provider = OpenAiCompatProvider()
            val cfg = buildJsonObject {
                put("apiKey", "sk-test")
                put("baseUrl", "http://127.0.0.1:${server.address.port}")
            }
            // First call hits 429 then retries and gets b64_json
            val r1 = provider.execute(BridgeItemInput("a", "A", src, targetScale = 2), cfg)
            assertEquals(2, attempts.get())
            assertEquals(32, r1.raster.width)

            // Second call gets url and downloads /img.png
            val r2 = provider.execute(BridgeItemInput("b", "B", src, targetScale = 2), cfg)
            assertEquals(32, r2.raster.width)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun openAiCompatSendsInputFidelityOnlyToModelsThatTakeIt() = runBlocking {
        val src = makeSampleRaster()
        val outPng = makeUpscaledPng(src, 2)
        val bodies = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/v1/images/edits") { ex ->
                bodies += String(ex.requestBody.readAllBytes(), Charsets.ISO_8859_1)
                val resp = """{"data":[{"b64_json":"${b64(outPng)}"}]}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.start()

            val provider = OpenAiCompatProvider()
            fun cfg(modelId: String?) = buildJsonObject {
                put("apiKey", "sk-test")
                put("baseUrl", "http://127.0.0.1:${server.address.port}")
                if (modelId != null) put("modelId", modelId)
            }
            provider.execute(BridgeItemInput("a", "A", src, targetScale = 2), cfg(null))
            provider.execute(BridgeItemInput("b", "B", src, targetScale = 2), cfg("gpt-image-2.6-flare"))
            provider.execute(BridgeItemInput("c", "C", src, targetScale = 2), cfg("relay-image-model"))

            assertEquals(3, bodies.size)
            // The default model, gpt-image-2.6-sunburst, and gpt-image-2.6-flare reject input_fidelity
            assertTrue(bodies[0].contains("gpt-image-2.6-sunburst"))
            assertFalse(bodies[0].contains("name=\"input_fidelity\""))
            assertFalse(bodies[1].contains("name=\"input_fidelity\""))
            // A model the catalog does not know keeps the old default
            assertTrue(bodies[2].contains("name=\"input_fidelity\"\r\n\r\nhigh"))
            assertTrue(bodies.all { it.contains("name=\"background\"") && it.contains("name=\"output_format\"") })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun dashScopePollsAsyncTaskAndPreservesAlpha() = runBlocking {
        val src = makeSampleRaster()
        val opaqueUpscaled = makeUpscaledPng(src, 2, opaqueRgbOnly = true)
        val polls = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val portRef = AtomicInteger(0)
            server.createContext("/api/v1/services/aigc/image2image/image-synthesis") { ex ->
                ex.requestBody.readAllBytes()
                val resp = """{"output":{"task_id":"task-wanx-1","task_status":"PENDING"}}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/api/v1/tasks/task-wanx-1") { ex ->
                val count = polls.incrementAndGet()
                val resp = if (count < 2) {
                    """{"output":{"task_id":"task-wanx-1","task_status":"RUNNING"}}"""
                } else {
                    """{"output":{"task_id":"task-wanx-1","task_status":"SUCCEEDED","results":[{"url":"http://127.0.0.1:${portRef.get()}/wanx.png"}]}}"""
                }.encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/wanx.png") { ex ->
                ex.sendResponseHeaders(200, opaqueUpscaled.size.toLong())
                ex.responseBody.use { it.write(opaqueUpscaled) }
            }
            server.start()
            portRef.set(server.address.port)

            val provider = DashScopeProvider()
            val cfg = buildJsonObject {
                put("apiKey", "ds-key")
                put("baseUrl", "http://127.0.0.1:${server.address.port}")
                put("pollIntervalMs", 15)
            }
            val result = provider.execute(BridgeItemInput("wanx", "Wanx", src, targetScale = 2), cfg)
            assertEquals(2, polls.get())
            assertEquals(32, result.raster.width)
            // Alpha was preserved by mandatory SPLIT_RGB_ALPHA_BLEED even though server returned opaque PNG
            assertEquals(0, result.raster.rgba[3].toInt() and 0xFF)
            assertEquals(255, result.raster.rgba[(16 * 32 + 16) * 4 + 3].toInt() and 0xFF)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun volcengineArkServerlessQueueAndExternalHttpBridge() = runBlocking {
        val src = makeSampleRaster()
        val outPng = makeUpscaledPng(src, 2)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val portRef = AtomicInteger(0)
            // Volcengine Ark
            server.createContext("/api/v3/images/generations") { ex ->
                ex.requestBody.readAllBytes()
                val resp = """{"data":[{"b64_json":"${b64(outPng)}"}]}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            // Serverless queue
            server.createContext("/queue/submit") { ex ->
                ex.requestBody.readAllBytes()
                val resp = """{"request_id":"req-9","status_url":"http://127.0.0.1:${portRef.get()}/queue/status/req-9","response_url":"http://127.0.0.1:${portRef.get()}/queue/result/req-9"}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/queue/status/req-9") { ex ->
                val resp = """{"status":"COMPLETED"}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/queue/result/req-9") { ex ->
                val resp = """{"image":{"url":"http://127.0.0.1:${portRef.get()}/queue/out.png"}}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/queue/out.png") { ex ->
                ex.sendResponseHeaders(200, outPng.size.toLong())
                ex.responseBody.use { it.write(outPng) }
            }
            // External HTTP bridge
            server.createContext("/health") { ex ->
                val resp = """{"name":"TestBridge","version":"1.0"}""".encodeToByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/process") { ex ->
                ex.requestBody.readAllBytes()
                ex.responseHeaders.add("Content-Type", "image/png")
                ex.sendResponseHeaders(200, outPng.size.toLong())
                ex.responseBody.use { it.write(outPng) }
            }
            server.start()
            portRef.set(server.address.port)
            val base = "http://127.0.0.1:${server.address.port}"

            val arkRes = VolcengineArkProvider().execute(
                BridgeItemInput("ark", "Ark", src, targetScale = 2),
                buildJsonObject { put("apiKey", "ark-key"); put("baseUrl", base) },
            )
            assertEquals(32, arkRes.raster.width)

            val queueRes = ServerlessQueueProvider().execute(
                BridgeItemInput("q", "Q", src, targetScale = 2),
                buildJsonObject {
                    put("apiKey", "fal-key")
                    put("submitUrl", "$base/queue/submit")
                    put("pollIntervalMs", 15)
                },
            )
            assertEquals(32, queueRes.raster.width)

            val extProvider = ExternalHttpBridgeProvider()
            // Loopback guard rejects remote URL with token unless allowRemote=true
            assertTrue(
                extProvider.validateConfig(
                    buildJsonObject { put("baseUrl", "https://example.com"); put("token", "secret") },
                ).isNotEmpty(),
            )
            val extCfg = buildJsonObject { put("baseUrl", base); put("token", "local-tok") }
            assertTrue(extProvider.testConnection(extCfg).isSuccess)
            val extRes = extProvider.execute(BridgeItemInput("ext", "Ext", src, targetScale = 2), extCfg)
            assertEquals(32, extRes.raster.width)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun genericCliAndBuiltInNcnnOomTileFallbackAndRunnerCache() = runBlocking {
        val javaBin = ProcessHandle.current().info().command().orElse("java")
        val classpath = System.getProperty("java.class.path")
        val src = makeSampleRaster()

        // 1. GenericCliProvider rejects control characters
        val cliProvider = GenericCliProvider()
        assertTrue(
            cliProvider.validateConfig(
                buildJsonObject {
                    put("executable", "tool\nmalicious")
                    put("argsTemplate", buildJsonArray { add(JsonPrimitive("{input}")); add(JsonPrimitive("{output}")) })
                },
            ).isNotEmpty(),
        )

        val tmpDir = Files.createTempDirectory("p2l-ncnn-mock-")
        try {
            // Use JVM @argfile with fast startup flags so child JVM mocks stay lightweight and under cmd line limits
            val argFile = tmpDir.resolve("cp.argfile")
            val escapedCp = classpath.replace("\\", "\\\\").replace("\"", "\\\"")
            Files.writeString(argFile, "-XX:TieredStopAtLevel=1\n-Xms32m\n-Xmx192m\n-cp\n\"$escapedCp\"\n")

            val cliConfig = buildJsonObject {
                put("executable", javaBin)
                put("argsTemplate", JsonArray(listOf(
                    JsonPrimitive("@${argFile.toAbsolutePath()}"),
                    JsonPrimitive(MockAssetBridgeCliMain::class.java.name),
                    JsonPrimitive("-i"),
                    JsonPrimitive("{input}"),
                    JsonPrimitive("-o"),
                    JsonPrimitive("{output}"),
                    JsonPrimitive("-s"),
                    JsonPrimitive("{scale}"),
                )))
            }
            val cliOut = cliProvider.execute(BridgeItemInput("cli", "CLI", src, targetScale = 2), cliConfig)
            assertEquals(32, cliOut.raster.width)
            assertEquals(0, cliOut.raster.rgba[3].toInt() and 0xFF)

            // 2. BuiltInNcnnProvider automatic tile OOM fallback (0 -> 256 -> 128)
            val isWindows = System.getProperty("os.name").lowercase().contains("win")
            val script = tmpDir.resolve(if (isWindows) "mock-ncnn.bat" else "mock-ncnn.sh")
            val content = if (isWindows) {
                "@echo off\r\n\"$javaBin\" \"@${argFile.toAbsolutePath()}\" ${MockAssetBridgeCliMain::class.java.name} --fail-tile-above 128 %*\r\n"
            } else {
                "#!/bin/sh\nexec \"$javaBin\" \"@${argFile.toAbsolutePath()}\" ${MockAssetBridgeCliMain::class.java.name} --fail-tile-above 128 \"\$@\"\n"
            }
            Files.writeString(script, content)
            script.toFile().setExecutable(true)

            val ncnn = BuiltInNcnnProvider()
            val ncnnCfg = buildJsonObject {
                put("runtimeId", "realesrgan-ncnn")
                put("modelId", "realesr-animevideov3")
                put("executablePath", script.toAbsolutePath().toString())
                put("tileSize", 0)
            }
            val ncnnOut = ncnn.execute(BridgeItemInput("ncnn", "NCNN", src, targetScale = 2), ncnnCfg)
            assertEquals(32, ncnnOut.raster.width)
            assertEquals("128", ncnnOut.providerMeta?.get("usedTileSize")?.jsonPrimitive?.content)

            // 3. AssetBridgeRunner caches completed result on second run
            val cache = AssetBridgeCache(cacheDir = tmpDir.resolve("cache"))
            val runner = AssetBridgeRunner(cache = cache)
            val profile = AssetBridgeProfile("p1", "Mock NCNN", BuiltInNcnnProvider.ID, ncnnCfg)
            val plan = EnhancePlanner.plan(
                listOf(EnhanceCandidate("item1", layerIds = listOf("l1"), displayName = "Item 1", width = 16, height = 16, raster = src)),
                EnhanceRuleConfig(preset = EnhanceRulePreset.UNIFORM_2X),
            )
            val run1 = runner.executePlan(plan, profile, useCache = true)
            assertEquals(1, run1.size)
            assertTrue(run1[0].succeeded)
            assertNotNull(run1[0].output)
            assertEquals(false, run1[0].output!!.cacheHit)
            assertTrue(runner.isCached(plan.items[0], profile))

            val run2 = runner.executePlan(plan, profile, useCache = true)
            assertTrue(run2[0].output!!.cacheHit)
        } finally {
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun httpRetryLoopPropagatesCoroutineCancellationImmediately() = runBlocking {
        val src = makeSampleRaster()
        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/v1/images/edits") { ex ->
                ex.requestBody.readAllBytes()
                hits.incrementAndGet()
                val body = """{"error":{"message":"rate limited"}}""".encodeToByteArray()
                ex.sendResponseHeaders(429, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()

            val provider = OpenAiCompatProvider()
            val cfg = buildJsonObject {
                put("apiKey", "sk-cancel-test")
                put("baseUrl", "http://127.0.0.1:${server.address.port}")
            }
            assertFailsWith<CancellationException> {
                provider.execute(
                    input = BridgeItemInput("c", "Cancel", src, targetScale = 2),
                    config = cfg,
                    checkpoint = {
                        if (hits.get() >= 1) throw CancellationException("cancelled during backoff")
                    },
                )
            }
            assertEquals(1, hits.get(), "sendWithRetry must rethrow CancellationException without extra retry attempts")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun builtInNcnnBuildsCorrectArgvAndResolvesRuntimeForAllThreeEngines() {
        val installer = AssetRuntimeInstaller()
        val provider = BuiltInNcnnProvider(installer)
        val fakeExe = Path.of("engine.exe")
        val fakeIn = Path.of("in.png")
        val fakeOut = Path.of("out.png")

        // Auto-resolves runtimeId from modelId
        assertEquals("waifu2x-ncnn", provider.resolveRuntimeId(buildJsonObject { put("modelId", "waifu2x-cunet") }))
        assertEquals("realcugan-ncnn", provider.resolveRuntimeId(buildJsonObject { put("modelId", "realcugan-pro") }))
        assertEquals("realesrgan-ncnn", provider.resolveRuntimeId(buildJsonObject { put("modelId", "realesrgan-x4plus") }))

        // Real-ESRGAN passes -n <modelName>
        val esrganArgv = provider.buildArgv(
            exe = fakeExe,
            inFile = fakeIn,
            outFile = fakeOut,
            scale = 4,
            tileSize = 0,
            modelDir = Path.of("models"),
            modelName = "realesrgan-x4plus",
            engineKind = BuiltInNcnnProvider.NcnnEngineKind.REALESRGAN,
            denoiseLevel = 0,
            gpuId = null,
            tta = false,
        )
        assertTrue(esrganArgv.contains("-n") && esrganArgv[esrganArgv.indexOf("-n") + 1] == "realesrgan-x4plus")

        // Real-CUGAN passes -n <denoiseLevel> and snaps pro/nose levels cleanly
        val proMeta = installer.manifest.models.first { it.id == "realcugan-pro" }
        val noseMeta = installer.manifest.models.first { it.id == "realcugan-nose" }
        assertEquals(3, provider.snapDenoiseLevel(2, proMeta))
        assertEquals(0, provider.snapDenoiseLevel(3, noseMeta))
        val cuganArgv = provider.buildArgv(
            exe = fakeExe,
            inFile = fakeIn,
            outFile = fakeOut,
            scale = 2,
            tileSize = 256,
            modelDir = Path.of("models-pro"),
            modelName = "models-pro",
            engineKind = BuiltInNcnnProvider.NcnnEngineKind.REALCUGAN,
            denoiseLevel = 3,
            gpuId = "0",
            tta = true,
        )
        assertEquals("3", cuganArgv[cuganArgv.indexOf("-n") + 1])
        assertEquals("0", cuganArgv[cuganArgv.indexOf("-g") + 1])
        assertTrue("-x" in cuganArgv)

        // Waifu2x supports 1x denoise and 2x upscale with -n <denoiseLevel>
        val waifuMeta = installer.manifest.models.first { it.id == "waifu2x-upconv7-anime" }
        assertEquals(1, provider.chooseNcnnScale(1, waifuMeta.nativeScale, waifuMeta.scales))
        assertEquals(2, provider.chooseNcnnScale(2, waifuMeta.nativeScale, waifuMeta.scales))
        val waifuArgv = provider.buildArgv(
            exe = fakeExe,
            inFile = fakeIn,
            outFile = fakeOut,
            scale = 1,
            tileSize = 64,
            modelDir = Path.of("models-upconv_7_anime_style_art_rgb"),
            modelName = "models-upconv_7_anime_style_art_rgb",
            engineKind = BuiltInNcnnProvider.NcnnEngineKind.WAIFU2X,
            denoiseLevel = 2,
            gpuId = null,
            tta = false,
        )
        assertEquals("1", waifuArgv[waifuArgv.indexOf("-s") + 1])
        assertEquals("2", waifuArgv[waifuArgv.indexOf("-n") + 1])
    }
}
