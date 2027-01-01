/**
 * Tests for the texture enhancement controller, provider/model/matting selection,
 * runtime installation, atomic commit batching, i18n keys, and workspace shortcuts.
 */
package io.github.psd2live.ui

import com.sun.net.httpserver.HttpServer
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDocumentPort
import io.github.psd2live.application.WorkspaceLayoutState
import io.github.psd2live.application.assetbridge.AssetBridgeCache
import io.github.psd2live.application.assetbridge.AssetBridgeConfigStore
import io.github.psd2live.application.assetbridge.AssetBridgeConstants
import io.github.psd2live.application.assetbridge.AssetBridgeProfile
import io.github.psd2live.application.assetbridge.AssetBridgeRegistry
import io.github.psd2live.application.assetbridge.AssetRuntimeInstaller
import io.github.psd2live.application.assetbridge.AssetTaskKind
import io.github.psd2live.application.assetbridge.BridgeCapabilities
import io.github.psd2live.application.assetbridge.BridgeItemInput
import io.github.psd2live.application.assetbridge.BridgeItemOutput
import io.github.psd2live.application.assetbridge.BridgeLogEntry
import io.github.psd2live.application.assetbridge.EnhancePlanAction
import io.github.psd2live.application.assetbridge.EnhancePlanFlag
import io.github.psd2live.application.assetbridge.EnhanceRulePreset
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.application.assetbridge.ExecutionMode
import io.github.psd2live.application.assetbridge.HardwareProfile
import io.github.psd2live.application.assetbridge.ImageBridgeProvider
import io.github.psd2live.application.assetbridge.MattingMethod
import io.github.psd2live.application.assetbridge.ModelCatalog
import io.github.psd2live.application.assetbridge.ModelEntry
import io.github.psd2live.application.assetbridge.PlatformArtifact
import io.github.psd2live.application.assetbridge.RuntimeEntry
import io.github.psd2live.application.assetbridge.RuntimeInstallPhase
import io.github.psd2live.application.assetbridge.RuntimeManifest
import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.DashScopeProvider
import io.github.psd2live.application.assetbridge.providers.GeminiNanoBananaProvider
import io.github.psd2live.application.assetbridge.providers.OpenAiCompatProvider
import io.github.psd2live.application.assetbridge.providers.VolcengineArkProvider
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceLayout
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.testing.MESSAGE_BUNDLES
import io.github.psd2live.testing.messageBundle
import io.github.psd2live.ui.state.AppPage
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.KeymapPreset
import io.github.psd2live.ui.state.LogLevel
import io.github.psd2live.ui.state.SettingsTopic
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.TEXTURE_ENHANCE_CONTENT
import io.github.psd2live.ui.state.TextureEnhanceController
import io.github.psd2live.ui.state.TextureEnhanceStage
import io.github.psd2live.ui.views.pageDockLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TextureEnhanceUiTest {

	private class StubSourceLayer(
		override val id: LayerId,
		override val name: String,
		override val raster: LayerRaster,
		override val order: Int = 0,
	) : SourceLayer {
		override val groupPath: String = ""
		override val bounds: LayerBounds = LayerBounds(0, 0, raster.width, raster.height)
		override val opacity: Float = 1f
		override val clipped: Boolean = false
		override val blend: LayerBlend = LayerBlend.Normal
	}

	private inner class FakeProvider(
		override val id: String = "fake_upscaler",
		override val isLocal: Boolean = true,
		val flagDriftForKey: String? = null,
	) : ImageBridgeProvider {
		var executeCount = 0

		override val capabilities: BridgeCapabilities = BridgeCapabilities(
			supportedTasks = setOf(AssetTaskKind.UPSCALE),
			supportedScales = setOf(1, 2, 4),
			supportsCustomPrompt = false,
			nativeAlpha = true,
			executionMode = ExecutionMode.LOCAL_CLI,
		)

		override fun validateConfig(config: JsonObject): List<String> = emptyList()

		override suspend fun testConnection(config: JsonObject): Result<String> = Result.success("Fake OK")

		override suspend fun execute(
			input: BridgeItemInput,
			config: JsonObject,
			onProgress: (Float, String) -> Unit,
			checkpoint: () -> Unit,
		): BridgeItemOutput {
			checkpoint()
			executeCount++
			val outW = input.resolvedTargetWidth
			val outH = input.resolvedTargetHeight
			val rgba = solidRgba(outW, outH, r = 90, g = 180, b = 240, a = 255)
			val hasDrift = flagDriftForKey != null && input.itemKey == flagDriftForKey
			return BridgeItemOutput(
				raster = LayerRaster(outW, outH, rgba),
				warnings = if (hasDrift) listOf(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT) else emptyList(),
				alignmentDriftPx = if (hasDrift) 4.2f else 0.1f,
				alignmentIoU = if (hasDrift) 0.81f else 0.99f,
			)
		}
	}

	private class RecordingDocumentPort : WorkspaceDocumentPort {
		data class Call(
			val state: String,
			val summary: String,
			val edits: List<WorkspaceDocumentOperation>,
			val author: MutationAuthor,
		)

		val calls = mutableListOf<Call>()

		override suspend fun applyDocumentEdits(
			state: String,
			summary: String,
			edits: List<WorkspaceDocumentOperation>,
			author: MutationAuthor,
		): WorkspaceMutationResult {
			calls += Call(state, summary, edits, author)
			return WorkspaceMutationResult(
				historyNodeId = "node-${calls.size}",
				revisionId = "rev-${calls.size}",
				summary = summary,
			)
		}

		override suspend fun previewDocumentEdits(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject =
			JsonObject(emptyMap())

		override suspend fun previewRegeneration(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject =
			JsonObject(emptyMap())
	}

	private fun fakeHardwareDetector(): suspend ((BridgeLogEntry) -> Unit) -> HardwareProfile = { onLog ->
		onLog(BridgeLogEntry.info("Probing fake GPU hardware..."))
		val profile = HardwareProfile(
			os = "windows",
			arch = "x86_64",
			gpuName = "NVIDIA GeForce RTX 4070",
			gpuVendor = "NVIDIA",
			vramMb = 12288,
			hasDiscreteGpu = true,
			cpuCores = 16,
			recommendedModelId = "realesrgan-x4plus-anime",
			recommendedTileSize = 0,
			summaryText = "NVIDIA GeForce RTX 4070 (12.0 GB VRAM) | 16 cores | windows/x86_64 | Vulkan -> realesrgan-x4plus-anime",
			vulkanLikelyAvailable = true,
		)
		onLog(BridgeLogEntry.success("Detected GPU: ${profile.gpuName}"))
		profile
	}

	private fun solidRgba(w: Int, h: Int, r: Int = 200, g: Int = 100, b: Int = 150, a: Int = 255): ByteArray {
		val out = ByteArray(w * h * 4)
		for (i in 0 until w * h) {
			val o = i * 4
			out[o] = r.toByte()
			out[o + 1] = g.toByte()
			out[o + 2] = b.toByte()
			out[o + 3] = a.toByte()
		}
		return out
	}

	private fun solidRaster(w: Int, h: Int): LayerRaster = LayerRaster(w, h, solidRgba(w, h))

	private val cachedSampleLayoutState: WorkspaceLayoutState by lazy { buildSampleLayoutState() }

	private fun sampleLayoutState(): WorkspaceLayoutState = cachedSampleLayoutState

	private fun buildSampleLayoutState(): WorkspaceLayoutState {
		val eyeRaster = solidRaster(120, 80)
		val faceRaster = solidRaster(400, 400)
		val svgRaster = solidRaster(200, 200)
		val largeRaster = solidRaster(1200, 900)

		val matEye = ImageAsset(id = AssetId("mat_eye"), name = "Eye Shared", folderId = null, kind = AssetKind.BITMAP, origin = AssetOrigin.USER_IMPORT, pixels = DirectRasterPixelData(eyeRaster))
		val matSvg = ImageAsset(id = AssetId("mat_svg"), name = "Ribbon SVG", folderId = null, kind = AssetKind.VECTOR, origin = AssetOrigin.USER_IMPORT, pixels = DirectRasterPixelData(svgRaster), svg = "<svg/>")
		val assets = AssetPool(assets = listOf(matEye, matSvg))
		val layerAssetIds = mapOf(
			"layer_eye_l" to AssetId("mat_eye"),
			"layer_eye_r" to AssetId("mat_eye"),
			"layer_ribbon" to AssetId("mat_svg"),
		)
		val layout = WorkspaceLayout()
		val layers = listOf(
			StubSourceLayer(LayerId("layer_eye_l"), "Eye L", eyeRaster, 0),
			StubSourceLayer(LayerId("layer_eye_r"), "Eye R", eyeRaster, 1),
			StubSourceLayer(LayerId("layer_face"), "Face", faceRaster, 2),
			StubSourceLayer(LayerId("layer_ribbon"), "Ribbon", svgRaster, 3),
			StubSourceLayer(LayerId("layer_bg"), "Large BG", largeRaster, 4),
		)
		return WorkspaceLayoutState(
			layout = layout,
			layers = layers,
			pendingLayerIds = emptySet(),
			canvasWidth = 2048,
			canvasHeight = 2048,
			assets = assets,
			layerAssetIds = layerAssetIds,
		)
	}

	@Test
	fun controllerPlansScopesPresetsSharedDeduplicationAndItemToggles() {
		val tmp = Files.createTempDirectory("psd2live-ui-enhance-test-")
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
		try {
			val store = AssetBridgeConfigStore(tmp.resolve("profiles.json"))
			val installer = AssetRuntimeInstaller(tmp.resolve("runtime"))
			val cache = AssetBridgeCache(tmp.resolve("cache"))
			val fakeProvider = FakeProvider()
			val registry = AssetBridgeRegistry(installer).apply { register(fakeProvider) }
			val controller = TextureEnhanceController(scope, store, installer, registry, cache, fakeHardwareDetector())

			val profile = AssetBridgeProfile("fake-1", "Fake Local", fakeProvider.id, JsonObject(emptyMap()))
			controller.upsertProfile(profile, makeActive = true)
			controller.openSession(sampleLayoutState(), enhanceScope = EnhanceScope.AllBitmapLayers)

			val plan = controller.uiState.value.effectivePlan
			// 5 layers -> mat_eye deduped across layer_eye_l & layer_eye_r -> 4 plan items
			assertEquals(4, plan.items.size)
			assertEquals(1, plan.dedupedCount)

			val byKey = plan.items.associateBy { it.itemKey }
			assertEquals(4, byKey.getValue("mat_eye").effectiveScale)
			assertTrue(EnhancePlanFlag.SHARED_MATERIAL_DEDUPED in byKey.getValue("mat_eye").flags)
			assertEquals(2, byKey.getValue("layer_face").effectiveScale)
			assertEquals(EnhancePlanAction.SKIP_VECTOR, byKey.getValue("mat_svg").action)
			assertEquals(EnhancePlanAction.SKIP_LARGE, byKey.getValue("layer_bg").action)
			assertEquals(2, plan.actionableItems.size)

			// Toggling one checkbox disables only that item
			controller.togglePlanItemEnabled("layer_face", false)
			assertEquals(1, controller.uiState.value.effectivePlan.actionableItems.size)
			assertEquals("mat_eye", controller.uiState.value.effectivePlan.actionableItems.single().itemKey)

			// Switching preset to UNIFORM_2X includes large bitmap layer
			controller.setAllPlanItemsEnabled(true)
			controller.setRulePreset(EnhanceRulePreset.UNIFORM_2X)
			assertEquals(3, controller.uiState.value.effectivePlan.actionableItems.size)

			// Switching scope to Materials targets only requested material IDs
			controller.setScope(EnhanceScope.Materials(setOf("mat_eye", "mat_svg")))
			assertEquals(2, controller.uiState.value.effectivePlan.items.size)
			assertEquals(1, controller.uiState.value.effectivePlan.actionableItems.size)
		} finally {
			scope.cancel()
			tmp.toFile().deleteRecursively()
		}
	}

	@Test
	fun providerModelMattingFlowWorksDirectlyWithoutManualProfileCreation() {
		val tmp = Files.createTempDirectory("psd2live-ui-provider-model-matting-")
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
		try {
			val store = AssetBridgeConfigStore(tmp.resolve("profiles.json"))
			val installer = AssetRuntimeInstaller(tmp.resolve("runtime"))
			val cache = AssetBridgeCache(tmp.resolve("cache"))
			val registry = AssetBridgeRegistry(installer)
			val controller = TextureEnhanceController(scope, store, installer, registry, cache, fakeHardwareDetector())

			// 1. Default is Local Upscaler with 8 models; switching to Real-CUGAN Pro updates runtimeId
			assertEquals(BuiltInNcnnProvider.ID, controller.uiState.value.activeProfile.providerId)
			assertEquals(8, ModelCatalog.forProvider(BuiltInNcnnProvider.ID).size)
			controller.selectModel("realcugan-pro")
			assertEquals("realcugan-pro", controller.activeModelDescriptor()?.modelId)
			assertEquals("realcugan-ncnn", controller.activeRuntimeId())
			assertEquals(MattingMethod.ALPHA_SPLIT_BLEED, controller.activeMattingMethod())

			// 2. Switching directly to OpenAI / Gemini / DashScope / Volcengine / ComfyUI auto-ensures profiles
			for (pid in listOf(OpenAiCompatProvider.ID, GeminiNanoBananaProvider.ID, DashScopeProvider.ID, VolcengineArkProvider.ID, ComfyUiProvider.ID)) {
				val ensured = controller.selectProvider(pid)
				assertEquals(pid, ensured.providerId)
				assertEquals(pid, controller.uiState.value.activeProfile.providerId)
			}

			// 3. DashScope model switching syncs native RGBA capability and default matting method
			controller.selectProvider(DashScopeProvider.ID)
			controller.selectModel("wanx2.1-imageedit")
			assertFalse(controller.activeModelDescriptor()!!.supportsNativeRgba)
			assertEquals(MattingMethod.ALPHA_SPLIT_BLEED, controller.activeMattingMethod())
			assertEquals(DashScopeProvider.MODE_WANX_SR, controller.uiState.value.activeProfile.config["modelMode"]?.jsonPrimitive?.contentOrNull)

			controller.selectModel("qwen-image-layered")
			assertTrue(controller.activeModelDescriptor()!!.supportsNativeRgba)
			assertEquals(MattingMethod.NATIVE_RGBA, controller.activeMattingMethod())
			assertEquals(DashScopeProvider.MODE_QWEN_LAYERED, controller.uiState.value.activeProfile.config["modelMode"]?.jsonPrimitive?.contentOrNull)

			// 4. Custom model entry preserves custom model text
			controller.selectProvider(OpenAiCompatProvider.ID)
			controller.selectModel("custom")
			assertTrue(controller.activeModelDescriptor()!!.isCustomEntry)
			controller.setCustomModelName("gpt-image-relay-v2")
			assertEquals("gpt-image-relay-v2", controller.customModelText())
			assertTrue(controller.activeModelDescriptor()!!.isCustomEntry)

			// 5. External matting selection validates config and updates mattingConfig
			controller.updateActiveProfileConfig(mapOf("apiKey" to JsonPrimitive("sk-valid-key")))
			controller.setMattingMethod(MattingMethod.EXTERNAL_HTTP_MATTING)
			assertEquals(MattingMethod.EXTERNAL_HTTP_MATTING, controller.activeMattingMethod())
			assertTrue(controller.validateActiveProfile().any { "URL" in it }, "Missing HTTP matting URL must fail validation")

			controller.updateMattingConfig(mapOf("mattingHttpUrl" to JsonPrimitive("http://127.0.0.1:8090/matting")))
			assertEquals(emptyList(), controller.validateActiveProfile())
			assertEquals("http://127.0.0.1:8090/matting", controller.activeMattingConfig()["url"]?.jsonPrimitive?.contentOrNull)

			// 6. Merged profile creation & deletion works cleanly
			val created = controller.createProfileForProvider(OpenAiCompatProvider.ID, "OpenAI Backup", makeActive = true)
			assertEquals(created.id, controller.uiState.value.activeProfile.id)
			controller.deleteProfile(created.id)
			assertNotEquals(created.id, controller.uiState.value.activeProfile.id)
		} finally {
			scope.cancel()
			tmp.toFile().deleteRecursively()
		}
	}

	@Test
	fun hardwareDetectionAndSecretRedactedAppLogForwardingWorkOnOpenSession() = runBlocking {
		val tmp = Files.createTempDirectory("psd2live-ui-hw-logs-")
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
		val emittedLogs = mutableListOf<Triple<String, LogLevel, String>>()
		try {
			val store = AssetBridgeConfigStore(tmp.resolve("profiles.json"))
			val installer = AssetRuntimeInstaller(tmp.resolve("runtime"))
			val cache = AssetBridgeCache(tmp.resolve("cache"))
			val registry = AssetBridgeRegistry(installer)
			val controller = TextureEnhanceController(
				scope,
				store,
				installer,
				registry,
				cache,
				fakeHardwareDetector(),
				emitAppLog = { message, level, tag ->
					synchronized(emittedLogs) {
						emittedLogs += Triple(message, level, tag)
					}
				},
			)

			controller.openSession(sampleLayoutState(), enhanceScope = EnhanceScope.AllBitmapLayers)

			val stateWithHw = withTimeout(5_000) {
				controller.uiState.first { it.hardwareProfile != null && !it.detectingHardware }
			}
			assertEquals("NVIDIA GeForce RTX 4070", stateWithHw.hardwareProfile?.gpuName)
			assertEquals("realesrgan-x4plus-anime", stateWithHw.hardwareProfile?.recommendedModelId)
			val hwSnapshot = synchronized(emittedLogs) { emittedLogs.toList() }
			assertTrue(hwSnapshot.any { "NVIDIA GeForce RTX 4070" in it.first && it.third == TextureEnhanceController.APP_LOG_TAG })

			// Secret redaction & severity mapping when forwarding to PSD2Live built-in logs
			controller.appendLog(BridgeLogEntry.info("Authorization: Bearer sk-super-secret-value-9999"))
			controller.appendLog(BridgeLogEntry.warn("Low disk space warning"))
			val afterSecret = synchronized(emittedLogs) { emittedLogs.toList() }
			assertFalse(afterSecret.any { "sk-super-secret-value-9999" in it.first })
			assertTrue(afterSecret.any { "<redacted>" in it.first && it.second == LogLevel.INFO })
			assertTrue(afterSecret.any { it.first == "Low disk space warning" && it.second == LogLevel.WARNING })
		} finally {
			scope.cancel()
			tmp.toFile().deleteRecursively()
		}
	}

	@Test
	fun oneClickAutoInstallWorksWithZeroSha256AndStreamsLiveProgressAndLogs() = runBlocking {
		val tmp = Files.createTempDirectory("psd2live-ui-install-test-")
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
		val platform = AssetRuntimeInstaller(tmp.resolve("probe")).detectCurrentPlatform()
		val exeName = if (platform.startsWith("windows")) "realesrgan-ncnn-vulkan.exe" else "realesrgan-ncnn-vulkan"
		val zipBytes = createTestRuntimeZip(exeName)

		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/runtime.zip") { exchange ->
			exchange.responseHeaders.add("Content-Type", "application/zip")
			exchange.sendResponseHeaders(200, zipBytes.size.toLong())
			exchange.responseBody.use { it.write(zipBytes) }
		}
		server.start()

		try {
			val port = server.address.port
			val manifest = RuntimeManifest(
				manifestVersion = 2,
				mirrors = listOf("http://127.0.0.1:$port"),
				runtimes = mapOf(
					"realesrgan-ncnn" to RuntimeEntry(
						version = "test",
						license = "MIT",
						platforms = mapOf(
							platform to PlatformArtifact(
								urls = listOf("/runtime.zip"),
								sha256 = "", // Intentionally unpinned: beginner 1-click install must NOT ask for SHA-256
								bytes = zipBytes.size.toLong(),
								estimatedBytes = zipBytes.size.toLong(),
								executable = exeName,
								includesModelsDir = "models",
							),
						),
					),
				),
				models = listOf(
					ModelEntry(
						id = "realesrgan-x4plus-anime",
						displayNameKey = "enhance.model.realesrganAnime",
						runtimeId = "realesrgan-ncnn",
						modelName = "realesrgan-x4plus-anime",
						modelSubdir = "models",
						license = "BSD-3-Clause",
						bundledInRuntime = true,
					),
				),
			)
			val store = AssetBridgeConfigStore(tmp.resolve("profiles.json"))
			val installer = AssetRuntimeInstaller(tmp.resolve("runtime"), manifest = manifest)
			val cache = AssetBridgeCache(tmp.resolve("cache"))
			val registry = AssetBridgeRegistry(installer)
			val emittedLogs = mutableListOf<Triple<String, LogLevel, String>>()
			val controller = TextureEnhanceController(
				scope,
				store,
				installer,
				registry,
				cache,
				fakeHardwareDetector(),
				emitAppLog = { message, level, tag ->
					synchronized(emittedLogs) {
						emittedLogs += Triple(message, level, tag)
					}
				},
			)

			assertFalse(controller.uiState.value.runtimeInstalled)

			controller.installActiveRuntime(customMirrorOverride = "")
			val finished = withTimeout(10_000) {
				controller.uiState.first { !it.runtimeInstalling && it.runtimeInstalled }
			}
			assertTrue(finished.runtimeInstalled)
			assertEquals(null, finished.runtimeInstallError)
			assertEquals(RuntimeInstallPhase.DONE, finished.runtimeInstallDetail?.phase)
			val installLogs = synchronized(emittedLogs) { emittedLogs.toList() }
			assertTrue(installLogs.any { ("1-click install" in it.first || "Runtime installed" in it.first) && it.third == TextureEnhanceController.APP_LOG_TAG })
		} finally {
			server.stop(0)
			scope.cancel()
			tmp.toFile().deleteRecursively()
		}
	}

	@Test
	fun profileSwitchingPersistsAndRedactsCredentialsLocally() {
		val tmp = Files.createTempDirectory("psd2live-ui-profiles-test-")
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
		try {
			val store = AssetBridgeConfigStore(tmp.resolve("profiles.json"))
			val installer = AssetRuntimeInstaller(tmp.resolve("runtime"))
			val cache = AssetBridgeCache(tmp.resolve("cache"))
			val registry = AssetBridgeRegistry(installer)
			val controller = TextureEnhanceController(scope, store, installer, registry, cache, fakeHardwareDetector())

			// Default active profile is Built-in Local Upscaler
			assertEquals(BuiltInNcnnProvider.ID, controller.uiState.value.activeProfile.providerId)

			// Create and switch to a cloud profile with secret API key
			val cloudProfile = AssetBridgeProfile(
				id = "openai-work",
				name = "OpenAI Work",
				providerId = OpenAiCompatProvider.ID,
				config = buildJsonObject {
					put("baseUrl", "https://api.openai.com")
					put("apiKey", "sk-secret-test-token-123456")
					put("modelId", "gpt-image-2.6-sunburst")
				},
			)
			controller.upsertProfile(cloudProfile, makeActive = true)
			controller.updateGlobalNetwork("http://127.0.0.1:7890", "https://ghfast.top/https://github.com")

			assertEquals("openai-work", controller.uiState.value.activeProfile.id)
			assertEquals("http://127.0.0.1:7890", controller.uiState.value.profilesState.httpProxy)

			// Effective profile inherits global proxy when not overridden per-profile
			val effective = controller.effectiveProfileForExecution(controller.uiState.value.activeProfile)
			assertEquals("http://127.0.0.1:7890", effective.config["httpProxy"]?.jsonPrimitive?.contentOrNull)

			// Redaction masks apiKey
			val redacted = AssetBridgeConfigStore.redactConfig(effective.config)
			assertEquals("<redacted>", redacted["apiKey"]?.jsonPrimitive?.contentOrNull)
			assertNotEquals("sk-secret-test-token-123456", redacted.toString())

			// Deleting active profile falls back cleanly to default profile
			controller.deleteProfile("openai-work")
			assertEquals(BuiltInNcnnProvider.ID, controller.uiState.value.activeProfile.providerId)
		} finally {
			scope.cancel()
			tmp.toFile().deleteRecursively()
		}
	}

	@Test
	fun executeReviewAndAtomicCommitProducesSingleHistoryBatch() = runBlocking {
		val tmp = Files.createTempDirectory("psd2live-ui-commit-test-")
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
		try {
			val store = AssetBridgeConfigStore(tmp.resolve("profiles.json"))
			val installer = AssetRuntimeInstaller(tmp.resolve("runtime"))
			val cache = AssetBridgeCache(tmp.resolve("cache"))
			val fakeProvider = FakeProvider(flagDriftForKey = "layer_face")
			val registry = AssetBridgeRegistry(installer).apply { register(fakeProvider) }
			val emittedLogs = mutableListOf<Triple<String, LogLevel, String>>()
			val controller = TextureEnhanceController(
				scope,
				store,
				installer,
				registry,
				cache,
				fakeHardwareDetector(),
				emitAppLog = { message, level, tag ->
					synchronized(emittedLogs) {
						emittedLogs += Triple(message, level, tag)
					}
				},
			)

			val profile = AssetBridgeProfile("fake-1", "Fake Local", fakeProvider.id, JsonObject(emptyMap()))
			controller.upsertProfile(profile, makeActive = true)
			controller.openSession(sampleLayoutState(), enhanceScope = EnhanceScope.AllBitmapLayers)

			// Run enhancement and await transition to REVIEW stage
			controller.startEnhance()
			val reviewState = withTimeout(10_000) {
				controller.uiState.first { it.stage == TextureEnhanceStage.REVIEW }
			}
			assertEquals(2, reviewState.results.size)
			assertEquals(2, fakeProvider.executeCount)
			assertTrue(reviewState.results.all { it.succeeded })
			val batchLogs = synchronized(emittedLogs) { emittedLogs.toList() }
			assertTrue(batchLogs.any { "Batch complete" in it.first && it.third == TextureEnhanceController.APP_LOG_TAG })

			// Drift warning propagated to review state
			val faceResult = reviewState.results.first { it.planItem.itemKey == "layer_face" }
			assertTrue(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT in faceResult.output!!.warnings)

			// User enables rebuildMesh on layer_face, keeps both applied, and commits atomically
			controller.setReviewItemRebuildMesh("layer_face", true)
			controller.setAutoPackAtlas(true)
			controller.setPreferMaterialReplace(true)

			val port = RecordingDocumentPort()
			val commitResult = controller.commitApproved(port, documentState = "state-1", summary = "Enhanced 2 textures")
			assertTrue(commitResult.isSuccess)
			assertEquals(1, port.calls.size, "Must commit as a single atomic workspace edit batch (1 history node)")

			val batch = port.calls.single()
			assertEquals("state-1", batch.state)
			// Expect: material_replace_image(mat_eye), layer_replace_image(layer_face, rebuild_mesh=true), atlas_pack
			assertEquals(listOf("material_replace_image", "layer_replace_image", "atlas_pack"), batch.edits.map { it.operation })
			assertEquals("mat_eye", batch.edits[0].request["id"]?.jsonPrimitive?.contentOrNull)
			assertEquals(false, batch.edits[0].request["rebuild_mesh"]?.jsonPrimitive?.booleanOrNull)
			assertEquals("layer_face", batch.edits[1].request["layer_id"]?.jsonPrimitive?.contentOrNull)
			assertEquals(true, batch.edits[1].request["rebuild_mesh"]?.jsonPrimitive?.booleanOrNull)
		} finally {
			scope.cancel()
			tmp.toFile().deleteRecursively()
		}
	}

	@Test
	fun modelCatalogAndMattingI18nKeysAreCompleteAndFreeOfNcnnAndShaJargon() {
		val expectedLocalNames = mapOf(
			"Messages" to "Local Upscale Models",
			"Messages_zh_CN" to "本地超分模型",
			"Messages_ja" to "ローカル超解像モデル",
			"Messages_ko" to "로컬 초해상도 모델",
		)
		val obsoleteKeys = listOf(
			"enhance.privacy.local",
			"enhance.privacy.cloud",
			"enhance.ncnn.shaUnpinnedHint",
			"enhance.ncnn.shaOptionalHint",
			"enhance.ncnn.shaPlaceholder",
			"settings.bridge.setActive",
			"settings.bridge.addProfile",
			"enhance.log.title",
			"enhance.log.empty",
			"enhance.log.copy",
			"enhance.log.clear",
		)

		for (bundleName in MESSAGE_BUNDLES) {
			val props = messageBundle(bundleName)
			assertEquals(expectedLocalNames[bundleName], props.getProperty("enhance.provider.builtinNcnn"), bundleName)
			assertNotNull(props.getProperty("enhance.page.tab")?.takeIf { it.isNotBlank() }, "$bundleName missing enhance.page.tab")
			assertNotNull(props.getProperty("enhance.page.backToEditor")?.takeIf { it.isNotBlank() }, "$bundleName missing enhance.page.backToEditor")

			for (obsolete in obsoleteKeys) {
				assertEquals(null, props.getProperty(obsolete), "$bundleName must not contain obsolete key $obsolete")
			}
			for (model in ModelCatalog.all()) {
				assertNotNull(props.getProperty(model.displayNameKey)?.takeIf { it.isNotBlank() }, "$bundleName missing ${model.displayNameKey}")
				assertNotNull(props.getProperty(model.descriptionKey)?.takeIf { it.isNotBlank() }, "$bundleName missing ${model.descriptionKey}")
			}
			for (method in MattingMethod.entries) {
				assertNotNull(props.getProperty(method.displayNameKey)?.takeIf { it.isNotBlank() }, "$bundleName missing ${method.displayNameKey}")
				assertNotNull(props.getProperty(method.descriptionKey)?.takeIf { it.isNotBlank() }, "$bundleName missing ${method.descriptionKey}")
			}
			// Ensure no user-facing NCNN jargon leaks into enhance.* or settings.bridge.* values
			for (key in props.stringPropertyNames()) {
				if (key.startsWith("enhance.") || key.startsWith("settings.bridge.") || key == "settings.files.data.upscaleRuntime") {
					val value = props.getProperty(key)
					assertFalse("NCNN" in value.uppercase(), "$bundleName key $key must not contain NCNN jargon: $value")
				}
			}
		}
	}

	@Test
	fun textureEnhancePageIsRegisteredInWorkspaceDockLayout() {
		assertTrue(AppPage.TEXTURE_ENHANCE in AppPage.entries)
		assertEquals(setOf(TEXTURE_ENHANCE_CONTENT), pageDockLayout(AppPage.TEXTURE_ENHANCE).allModules().toSet())
	}

	@Test
	fun shortcutCtrlUAndAssetBridgeSettingsTopicAreRegisteredWithoutCollisions() {
		assertTrue(SettingsTopic.ASSET_BRIDGE in SettingsTopic.entries)
		assertEquals("settings.bridge.title", SettingsTopic.ASSET_BRIDGE.labelKey)

		for (preset in KeymapPreset.entries) {
			val keymap = Keymap.of(preset)
			assertEquals("Ctrl+U", keymap.labelFor(ShortcutAction.TEXTURE_ENHANCE))
			val bindings = keymap.bindingsFor(ShortcutAction.TEXTURE_ENHANCE)
			assertFalse(bindings.isEmpty())
			for (binding in bindings) {
				assertEquals(emptyList(), keymap.conflictsFor(ShortcutAction.TEXTURE_ENHANCE, binding))
			}
		}
	}

	private fun createTestRuntimeZip(executableName: String): ByteArray {
		val baos = ByteArrayOutputStream()
		ZipOutputStream(baos).use { zos ->
			zos.putNextEntry(ZipEntry(executableName))
			zos.write("fake-exe".toByteArray())
			zos.closeEntry()
			zos.putNextEntry(ZipEntry("models/realesrgan-x4plus-anime.bin"))
			zos.write("fake-weights".toByteArray())
			zos.closeEntry()
		}
		return baos.toByteArray()
	}
}
