/**
 * Integration tests for the provider model catalog, profile auto-creation,
 * external HTTP/ComfyUI/CLI matting pipelines, and log secret redaction.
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Mock CLI matting helper that outputs a clean centered-square RGBA PNG matte. */
object MockMattingCliMain {
    @JvmStatic
    fun main(args: Array<String>) {
        var inPath: String? = null
        var outPath: String? = null
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "-i" -> inPath = args.getOrNull(++i)
                "-o" -> outPath = args.getOrNull(++i)
            }
            i++
        }
        val src = AssetBridgeImageIo.decodeImage(Files.readAllBytes(Path.of(requireNotNull(inPath))))
        val w = src.width
        val h = src.height
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val o = (y * w + x) * 4
                val inside = x in (w / 4) until (w * 3 / 4) && y in (h / 4) until (h * 3 / 4)
                if (inside) {
                    rgba[o] = 255.toByte()
                    rgba[o + 1] = 255.toByte()
                    rgba[o + 2] = 255.toByte()
                    rgba[o + 3] = 255.toByte()
                }
            }
        }
        Files.write(Path.of(requireNotNull(outPath)), AssetBridgeImageIo.encodePng(LayerRaster(w, h, rgba)))
    }
}

@org.junit.jupiter.api.Tag("integration")
class ModelCatalogAndMattingTest {
    private fun makeTestRaster(w: Int = 12, h: Int = 12): LayerRaster {
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val o = (y * w + x) * 4
                if (x in (w / 4) until (w * 3 / 4) && y in (h / 4) until (h * 3 / 4)) {
                    rgba[o] = 220.toByte()
                    rgba[o + 1] = 120
                    rgba[o + 2] = 60
                    rgba[o + 3] = 255.toByte()
                }
            }
        }
        return LayerRaster(w, h, rgba)
    }

    /** Fake primary provider that outputs an opaque RGB image (simulating non-RGBA super-res / generative model). */
    private class OpaqueRgbFakeProvider : ImageBridgeProvider {
        override val id: String = "fake_opaque_rgb"
        override val isLocal: Boolean = true
        override val capabilities: BridgeCapabilities = BridgeCapabilities(
            supportedTasks = setOf(AssetTaskKind.UPSCALE),
            supportedScales = setOf(1, 2, 4),
            nativeAlpha = false,
            executionMode = ExecutionMode.LOCAL_CLI,
        )

        override fun validateConfig(config: JsonObject): List<String> = emptyList()
        override suspend fun testConnection(config: JsonObject): Result<String> = Result.success("ok")
        override suspend fun execute(
            input: BridgeItemInput,
            config: JsonObject,
            onProgress: (Float, String) -> Unit,
            checkpoint: () -> Unit,
        ): BridgeItemOutput {
            val w = input.resolvedTargetWidth
            val h = input.resolvedTargetHeight
            val rgba = ByteArray(w * h * 4)
            for (p in 0 until w * h) {
                val o = p * 4
                rgba[o] = 180.toByte()
                rgba[o + 1] = 90
                rgba[o + 2] = 45
                rgba[o + 3] = 255.toByte() // Fully opaque RGB everywhere
            }
            return BridgeItemOutput(LayerRaster(w, h, rgba))
        }
    }

    @Test
    fun catalogCoversAllNineProvidersAndMatchesBundledLocalManifest() {
        val registry = AssetBridgeRegistry()
        val allProviderIds = registry.all().map { it.id }.toSet()
        assertEquals(allProviderIds, ModelCatalog.providerIds())

        val manifestModelIds = AssetRuntimeInstaller.loadBundledManifest().models.map { it.id }
        val catalogBuiltinIds = ModelCatalog.forProvider(BuiltInNcnnProvider.ID).map { it.modelId }
        assertEquals(manifestModelIds, catalogBuiltinIds)
        assertTrue(ModelCatalog.forProvider(BuiltInNcnnProvider.ID).all { !it.supportsNativeRgba && it.defaultMattingId == MattingMethod.ALPHA_SPLIT_BLEED.id })

        // Spot-check key cloud models & native RGBA flags
        assertTrue(ModelCatalog.find(GeminiNanoBananaProvider.ID, "gemini-nano-banana-3")!!.supportsNativeRgba)
        assertTrue(ModelCatalog.find(OpenAiCompatProvider.ID, "gpt-image-2.6-sunburst")!!.supportsNativeRgba)
        assertEquals("gpt-image-2.6-sunburst", ModelCatalog.defaultForProvider(OpenAiCompatProvider.ID)!!.modelId)
        assertFalse(ModelCatalog.find(DashScopeProvider.ID, "wanx2.1-imageedit")!!.supportsNativeRgba)
        assertEquals(MattingMethod.CHROMA_KEY_DESPILL.id, ModelCatalog.find(DashScopeProvider.ID, "qwen-image-edit")!!.defaultMattingId)
        assertTrue(ModelCatalog.find(DashScopeProvider.ID, "qwen-image-layered")!!.supportsNativeRgba)
        assertTrue(ModelCatalog.find(VolcengineArkProvider.ID, "seedream-5-5-261028")!!.supportsNativeRgba)
        assertFalse(ModelCatalog.find(VolcengineArkProvider.ID, "seedream-5-0-pro-260628")!!.supportsNativeRgba)
        assertNotNull(ModelCatalog.find(ComfyUiProvider.ID, "seedvr2"))
        assertNotNull(ModelCatalog.find(ServerlessQueueProvider.ID, "seedvr2-cloud"))
        assertNotNull(ModelCatalog.find(GenericCliProvider.ID, "custom_cli"))
        assertNotNull(ModelCatalog.find(ExternalHttpBridgeProvider.ID, "default_bridge"))

        // Matting method applicability filtering
        assertTrue(MattingMethod.NATIVE_RGBA in MattingMethod.applicableFor(supportsNativeRgba = true))
        assertFalse(MattingMethod.NATIVE_RGBA in MattingMethod.applicableFor(supportsNativeRgba = false))
        assertTrue(MattingMethod.EXTERNAL_COMFY_BIREFNET.requiresExternalConfig)
        assertTrue(MattingMethod.EXTERNAL_COMFY_RMBG2.requiresExternalConfig)
        assertTrue(MattingMethod.EXTERNAL_HTTP_MATTING.requiresExternalConfig)
        assertTrue(MattingMethod.EXTERNAL_CLI_MATTING.requiresExternalConfig)
    }

    @Test
    fun configStoreEnsureProfileForProviderAutoCreatesAllNineWithoutDuplicates() {
        val tmpDir = Files.createTempDirectory("p2l-config-store-")
        try {
            val store = AssetBridgeConfigStore(filePath = tmpDir.resolve("profiles.json"))
            val allProviderIds = AssetBridgeRegistry().all().map { it.id }

            for (pid in allProviderIds) {
                val p1 = store.ensureProfileForProvider(pid)
                assertEquals(pid, p1.providerId)
                assertEquals(p1.id, store.activeProfile().id)
                val p2 = store.ensureProfileForProvider(pid)
                assertEquals(p1.id, p2.id, "Repeated ensureProfileForProvider must reuse existing profile")
            }
            assertEquals(allProviderIds.size, store.listProfiles().size)
        } finally {
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun runnerValidatesExternalMattingConfigUpfrontAndExecutesHttpComfyAndCliMatting() = runBlocking {
        val src = makeTestRaster(12, 12)
        val tmpDir = Files.createTempDirectory("p2l-matting-test-")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            // Prepare a 24x24 grayscale matte (opaque alpha=255, white center, black corners)
            val matteW = 24
            val matteH = 24
            val grayRgba = ByteArray(matteW * matteH * 4)
            val rgbaMatte = ByteArray(matteW * matteH * 4)
            for (y in 0 until matteH) {
                for (x in 0 until matteW) {
                    val o = (y * matteW + x) * 4
                    val inside = x in 6 until 18 && y in 6 until 18
                    val v: Byte = if (inside) 255.toByte() else 0
                    grayRgba[o] = v; grayRgba[o + 1] = v; grayRgba[o + 2] = v; grayRgba[o + 3] = 255.toByte()
                    rgbaMatte[o] = v; rgbaMatte[o + 1] = v; rgbaMatte[o + 2] = v; rgbaMatte[o + 3] = v
                }
            }
            val grayMattePng = AssetBridgeImageIo.encodePng(LayerRaster(matteW, matteH, grayRgba))
            val rgbaMattePng = AssetBridgeImageIo.encodePng(LayerRaster(matteW, matteH, rgbaMatte))

            // 1. Mock HTTP matting endpoint returning JSON mask_base64 (grayscale matte)
            server.createContext("/matting") { ex ->
                ex.requestBody.readAllBytes()
                val b64 = Base64.getEncoder().encodeToString(grayMattePng)
                val body = """{"mask_base64":"$b64"}""".encodeToByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            // 2. Mock ComfyUI endpoints for BiRefNet / RMBG-2.0 returning RGBA matte PNG
            server.createContext("/upload/image") { ex ->
                ex.requestBody.readAllBytes()
                val body = """{"name":"in.png","subfolder":"psd2live","type":"input"}""".encodeToByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/prompt") { ex ->
                ex.requestBody.readAllBytes()
                val body = """{"prompt_id":"mat-1"}""".encodeToByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/history/mat-1") { ex ->
                val body = """{"mat-1":{"outputs":{"3":{"images":[{"filename":"matte.png","subfolder":"","type":"output"}]}}}}""".encodeToByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/view") { ex ->
                ex.responseHeaders.add("Content-Type", "image/png")
                ex.sendResponseHeaders(200, rgbaMattePng.size.toLong())
                ex.responseBody.use { it.write(rgbaMattePng) }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"

            val fakeProvider = OpaqueRgbFakeProvider()
            val registry = AssetBridgeRegistry(providers = listOf(fakeProvider))
            val runner = AssetBridgeRunner(registry = registry, cache = AssetBridgeCache(tmpDir.resolve("cache")))
            val plan = EnhancePlanner.plan(
                listOf(EnhanceCandidate("item1", layerIds = listOf("l1"), displayName = "Hair", width = 12, height = 12, raster = src)),
                EnhanceRuleConfig(preset = EnhanceRulePreset.UNIFORM_2X),
            )
            val profile = AssetBridgeProfile("p1", "Fake RGB", fakeProvider.id)

            // Upfront validation failure for unconfigured HTTP matting
            assertFailsWith<AssetBridgeException> {
                runner.executePlan(
                    plan = plan,
                    profile = profile,
                    useCache = false,
                    mattingMethod = MattingMethod.EXTERNAL_HTTP_MATTING,
                    mattingConfig = buildJsonObject {},
                )
            }

            // A. EXTERNAL_HTTP_MATTING with grayscale matte -> merges Straight RGBA & zeroes transparent RGB
            val httpLogs = mutableListOf<BridgeLogEntry>()
            val httpResults = runner.executePlan(
                plan = plan,
                profile = profile,
                useCache = true,
                mattingMethod = MattingMethod.EXTERNAL_HTTP_MATTING,
                mattingConfig = buildJsonObject { put("url", "$base/matting") },
                onLog = { httpLogs += it },
            )
            assertEquals(1, httpResults.size)
            val httpOut = httpResults[0].output!!
            assertEquals(24, httpOut.raster.width)
            // Corner pixel (0,0) must have alpha == 0 AND RGB == (0, 0, 0)
            assertEquals(0, httpOut.raster.rgba[0].toInt() and 0xFF)
            assertEquals(0, httpOut.raster.rgba[1].toInt() and 0xFF)
            assertEquals(0, httpOut.raster.rgba[2].toInt() and 0xFF)
            assertEquals(0, httpOut.raster.rgba[3].toInt() and 0xFF)
            // Center pixel (12,12) must retain primary provider's RGB (180, 90, 45) with alpha == 255
            val center = (12 * 24 + 12) * 4
            assertEquals(180, httpOut.raster.rgba[center].toInt() and 0xFF)
            assertEquals(90, httpOut.raster.rgba[center + 1].toInt() and 0xFF)
            assertEquals(45, httpOut.raster.rgba[center + 2].toInt() and 0xFF)
            assertEquals(255, httpOut.raster.rgba[center + 3].toInt() and 0xFF)
            assertEquals(MattingMethod.EXTERNAL_HTTP_MATTING.id, httpOut.providerMeta?.get("mattingMethod")?.jsonPrimitive?.content)
            assertTrue(httpLogs.any { "external_http_matting" in it.message })

            // B. EXTERNAL_COMFY_BIREFNET via mock ComfyUI
            val comfyResults = runner.executePlan(
                plan = plan,
                profile = profile,
                useCache = false,
                mattingMethod = MattingMethod.EXTERNAL_COMFY_BIREFNET,
                mattingConfig = buildJsonObject { put("comfyBaseUrl", base) },
            )
            val comfyOut = comfyResults[0].output!!
            assertEquals(0, comfyOut.raster.rgba[3].toInt() and 0xFF)
            assertEquals(0, comfyOut.raster.rgba[0].toInt() and 0xFF)
            assertEquals(255, comfyOut.raster.rgba[center + 3].toInt() and 0xFF)
            assertEquals(MattingMethod.EXTERNAL_COMFY_BIREFNET.id, comfyOut.providerMeta?.get("mattingMethod")?.jsonPrimitive?.content)

            // C. EXTERNAL_CLI_MATTING via lightweight mock JVM CLI
            val javaBin = ProcessHandle.current().info().command().orElse("java")
            val argFile = tmpDir.resolve("cp.argfile")
            val escapedCp = System.getProperty("java.class.path").replace("\\", "\\\\").replace("\"", "\\\"")
            Files.writeString(argFile, "-XX:TieredStopAtLevel=1\n-Xms32m\n-Xmx192m\n-cp\n\"$escapedCp\"\n")

            val cliResults = runner.executePlan(
                plan = plan,
                profile = profile,
                useCache = false,
                mattingMethod = MattingMethod.EXTERNAL_CLI_MATTING,
                mattingConfig = buildJsonObject {
                    put("executable", javaBin)
                    put(
                        "argsTemplate",
                        JsonArray(
                            listOf(
                                JsonPrimitive("@${argFile.toAbsolutePath()}"),
                                JsonPrimitive(MockMattingCliMain::class.java.name),
                                JsonPrimitive("-i"),
                                JsonPrimitive("{input}"),
                                JsonPrimitive("-o"),
                                JsonPrimitive("{output}"),
                            ),
                        ),
                    )
                },
            )
            val cliOut = cliResults[0].output!!
            assertEquals(0, cliOut.raster.rgba[3].toInt() and 0xFF)
            assertEquals(0, cliOut.raster.rgba[0].toInt() and 0xFF)
            assertEquals(255, cliOut.raster.rgba[center + 3].toInt() and 0xFF)
            assertEquals(MattingMethod.EXTERNAL_CLI_MATTING.id, cliOut.providerMeta?.get("mattingMethod")?.jsonPrimitive?.content)

            // D. Verify BridgeLogEntry redacts secrets cleanly
            val entry = BridgeLogEntry.error("Failed auth: Authorization: Bearer sk-super-secret-12345678")
            assertFalse("sk-super-secret" in entry.message)
            assertTrue("<redacted>" in entry.message)
        } finally {
            server.stop(0)
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
