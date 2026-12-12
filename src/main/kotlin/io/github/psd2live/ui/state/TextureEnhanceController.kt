package io.github.psd2live.ui.state

import io.github.psd2live.application.WorkspaceDocumentPort
import io.github.psd2live.application.WorkspaceImageFit
import io.github.psd2live.application.WorkspaceLayoutState
import io.github.psd2live.application.assetbridge.AlphaHandlingMode
import io.github.psd2live.application.assetbridge.AssetBridgeCache
import io.github.psd2live.application.assetbridge.AssetBridgeCommitter
import io.github.psd2live.application.assetbridge.AssetBridgeConfigStore
import io.github.psd2live.application.assetbridge.AssetBridgeProfile
import io.github.psd2live.application.assetbridge.AssetBridgeProfilesState
import io.github.psd2live.application.assetbridge.AssetBridgeRegistry
import io.github.psd2live.application.assetbridge.AssetBridgeRunner
import io.github.psd2live.application.assetbridge.AssetBridgeSecrets
import io.github.psd2live.application.assetbridge.AssetRuntimeInstaller
import io.github.psd2live.application.assetbridge.AssetTaskKind
import io.github.psd2live.application.assetbridge.BridgeLogEntry
import io.github.psd2live.application.assetbridge.BridgeModelDescriptor
import io.github.psd2live.application.assetbridge.EnhanceBatchProgress
import io.github.psd2live.application.assetbridge.EnhanceCommitItem
import io.github.psd2live.application.assetbridge.EnhanceExecutionItemResult
import io.github.psd2live.application.assetbridge.EnhancePlan
import io.github.psd2live.application.assetbridge.EnhancePlanAction
import io.github.psd2live.application.assetbridge.EnhancePlanner
import io.github.psd2live.application.assetbridge.EnhanceRuleConfig
import io.github.psd2live.application.assetbridge.EnhanceRulePreset
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.application.assetbridge.HardwareDetector
import io.github.psd2live.application.assetbridge.HardwareProfile
import io.github.psd2live.application.assetbridge.ImageBridgeProvider
import io.github.psd2live.application.assetbridge.MattingMethod
import io.github.psd2live.application.assetbridge.MattingPostProcessor
import io.github.psd2live.application.assetbridge.ModelCatalog
import io.github.psd2live.application.assetbridge.ModelEntry
import io.github.psd2live.application.assetbridge.PlatformArtifact
import io.github.psd2live.application.assetbridge.RuntimeInstallProgress
import io.github.psd2live.application.assetbridge.VectorRerasterCommitItem
import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.DashScopeProvider
import io.github.psd2live.application.assetbridge.providers.ExternalHttpBridgeProvider
import io.github.psd2live.application.assetbridge.providers.GeminiNanoBananaProvider
import io.github.psd2live.application.assetbridge.providers.GenericCliProvider
import io.github.psd2live.application.assetbridge.providers.OpenAiCompatProvider
import io.github.psd2live.application.assetbridge.providers.ServerlessQueueProvider
import io.github.psd2live.application.assetbridge.providers.VolcengineArkProvider
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext

/** Visual step inside [io.github.psd2live.ui.components.TextureEnhanceDialog]. */
internal enum class TextureEnhanceStage {
	CONFIGURE,
	RUNNING,
	REVIEW,
}

/** Backdrop style for the before/after comparator (to inspect anime lineart & alpha fringes). */
internal enum class EnhanceBackdropMode {
	CHECKERBOARD,
	BLACK,
	WHITE,
}

/** Comparator display mode. */
internal enum class EnhanceCompareMode {
	SPLIT,
	SIDE_BY_SIDE,
}

/** Complete UI state for the unified Texture Upscaling / Asset Bridge workflow. */
internal data class TextureEnhanceUiState(
	val profilesState: AssetBridgeProfilesState = AssetBridgeProfilesState(),
	val selectedProfileId: String = AssetBridgeProfilesState.DEFAULT_BUILTIN_PROFILE_ID,
	val scope: EnhanceScope = EnhanceScope.AllBitmapLayers,
	val ruleConfig: EnhanceRuleConfig = EnhanceRuleConfig(),
	val autoPackAtlas: Boolean = true,
	val packByMesh: Boolean = true,
	val preferMaterialReplace: Boolean = true,
	val customPrompt: String = "",
	val alphaModeOverride: AlphaHandlingMode? = null,
	val useCache: Boolean = true,
	val plan: EnhancePlan = EnhancePlan(emptyList(), 0, 0),
	val disabledItemKeys: Set<String> = emptySet(),
	val stage: TextureEnhanceStage = TextureEnhanceStage.CONFIGURE,
	val progress: EnhanceBatchProgress? = null,
	val runStartedAtMs: Long = 0L,
	val runError: String? = null,
	val results: List<EnhanceExecutionItemResult> = emptyList(),
	val selectedReviewKey: String? = null,
	val applyItemKeys: Set<String> = emptySet(),
	val rebuildMeshItemKeys: Set<String> = emptySet(),
	val hardwareProfile: HardwareProfile? = null,
	val detectingHardware: Boolean = false,
	val runtimeInstalled: Boolean = false,
	val runtimeInstalling: Boolean = false,
	val runtimeInstallProgress: Float = 0f,
	val runtimeInstallStatus: String = "",
	val runtimeInstallDetail: RuntimeInstallProgress? = null,
	val runtimeInstallError: String? = null,
	val selectedMirror: String = "",
	val testingConnection: Boolean = false,
	val connectionStatus: String? = null,
	val connectionOk: Boolean? = null,
	val committing: Boolean = false,
	val commitError: String? = null,
	val logs: List<BridgeLogEntry> = emptyList(),
) {
	val activeProfile: AssetBridgeProfile
		get() = profilesState.profiles.firstOrNull { it.id == selectedProfileId }
			?: profilesState.profiles.firstOrNull { it.id == profilesState.activeProfileId }
			?: profilesState.profiles.first()

	val effectivePlan: EnhancePlan
		get() = plan.copy(
			items = plan.items.map { item ->
				if (item.itemKey in disabledItemKeys) item.copy(enabled = false) else item
			},
		)

	val approvedResults: List<EnhanceExecutionItemResult>
		get() = results.filter { it.succeeded && it.planItem.itemKey in applyItemKeys }
}

/**
 * UI-layer controller for the Asset Bridge & Local Upscaling dialog and Settings topic.
 *
 * All hardware probing, planning, network calls, 1-click runtime installation, inference,
 * external matting, and atomic document commits execute on background dispatchers and never block the GUI thread.
 */
internal class TextureEnhanceController(
	private val scope: CoroutineScope,
	val configStore: AssetBridgeConfigStore = AssetBridgeConfigStore(),
	val installer: AssetRuntimeInstaller = AssetRuntimeInstaller(),
	val registry: AssetBridgeRegistry = AssetBridgeRegistry(installer),
	val cache: AssetBridgeCache = AssetBridgeCache(),
	private val hardwareDetector: suspend ((BridgeLogEntry) -> Unit) -> HardwareProfile = { onLog ->
		HardwareDetector.detect(onLog = onLog)
	},
) {
	val runner: AssetBridgeRunner = AssetBridgeRunner(registry, cache)

	private val _uiState = MutableStateFlow(initialState())
	val uiState: StateFlow<TextureEnhanceUiState> = _uiState.asStateFlow()

	private var currentLayoutState: WorkspaceLayoutState? = null
	private var currentExtraTags: Map<String, Set<String>> = emptyMap()
	private var runJob: Job? = null
	private var installJob: Job? = null
	private var testJob: Job? = null
	private var hardwareJob: Job? = null

	private fun initialState(): TextureEnhanceUiState {
		val loaded = configStore.load()
		val active = loaded.profiles.firstOrNull { it.id == loaded.activeProfileId }
			?: loaded.profiles.first()
		val defaultMirror = loaded.customMirrorPrefix?.takeIf { it.isNotBlank() }
			?: installer.manifest.mirrors.firstOrNull().orEmpty()
		return TextureEnhanceUiState(
			profilesState = loaded,
			selectedProfileId = active.id,
			selectedMirror = defaultMirror,
			runtimeInstalled = isProfileRuntimeInstalled(active),
		)
	}

	/** Appends a secret-redacted log entry to the bounded in-UI process console. */
	fun appendLog(entry: BridgeLogEntry) {
		val clean = entry.sanitized()
		_uiState.update { cur ->
			val next = if (cur.logs.size >= MAX_LOG_ENTRIES) {
				cur.logs.drop(cur.logs.size - MAX_LOG_ENTRIES + 1) + clean
			} else {
				cur.logs + clean
			}
			cur.copy(logs = next)
		}
	}

	fun clearLogs() {
		_uiState.update { it.copy(logs = emptyList()) }
	}

	fun formatLogsForClipboard(): String {
		val fmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
		return _uiState.value.logs.joinToString("\n") { entry ->
			val ts = fmt.format(Date(entry.timestampMs))
			"[$ts] [${entry.level.name}] ${entry.message}"
		}
	}

	/** Probes local GPU / VRAM / CPU hardware asynchronously and emits progress logs. */
	fun detectHardware(force: Boolean = false) {
		val cur = _uiState.value
		if (!force && (cur.hardwareProfile != null || cur.detectingHardware)) return
		hardwareJob?.cancel()
		_uiState.update { it.copy(detectingHardware = true) }
		hardwareJob = scope.launch {
			try {
				val profile = hardwareDetector(::appendLog)
				_uiState.update { state ->
					state.copy(hardwareProfile = profile, detectingHardware = false)
				}
			} catch (cancel: CancellationException) {
				_uiState.update { it.copy(detectingHardware = false) }
				throw cancel
			} catch (e: Exception) {
				appendLog(BridgeLogEntry.warn("Hardware detection failed: ${AssetBridgeSecrets.redact(e.message ?: e::class.simpleName.orEmpty())}"))
				_uiState.update { it.copy(detectingHardware = false) }
			}
		}
	}

	/** Reloads profiles from disk (e.g., after returning from Settings). */
	fun reloadProfiles() {
		val loaded = configStore.load()
		_uiState.update { cur ->
			val activeId = if (loaded.profiles.any { it.id == cur.selectedProfileId }) cur.selectedProfileId
			else loaded.activeProfileId ?: loaded.profiles.first().id
			val profile = loaded.profiles.firstOrNull { it.id == activeId } ?: loaded.profiles.first()
			val mirror = cur.selectedMirror.ifBlank {
				loaded.customMirrorPrefix?.takeIf { it.isNotBlank() }
					?: installer.manifest.mirrors.firstOrNull().orEmpty()
			}
			cur.copy(
				profilesState = loaded,
				selectedProfileId = profile.id,
				selectedMirror = mirror,
				runtimeInstalled = isProfileRuntimeInstalled(profile),
			)
		}
		refreshPlan()
	}

	/** Opens a fresh enhance session for [enhanceScope] against the current workspace layout snapshot. */
	fun openSession(
		layoutState: WorkspaceLayoutState,
		extraLayerTags: Map<String, Set<String>> = emptyMap(),
		enhanceScope: EnhanceScope = EnhanceScope.AllBitmapLayers,
	) {
		cancelRun()
		currentLayoutState = layoutState
		currentExtraTags = extraLayerTags
		val loaded = configStore.load()
		val active = loaded.profiles.firstOrNull { it.id == loaded.activeProfileId }
			?: loaded.profiles.first()
		val defaultMirror = loaded.customMirrorPrefix?.takeIf { it.isNotBlank() }
			?: installer.manifest.mirrors.firstOrNull().orEmpty()
		_uiState.update { cur ->
			cur.copy(
				profilesState = loaded,
				selectedProfileId = active.id,
				scope = enhanceScope,
				stage = TextureEnhanceStage.CONFIGURE,
				disabledItemKeys = emptySet(),
				progress = null,
				runError = null,
				results = emptyList(),
				selectedReviewKey = null,
				applyItemKeys = emptySet(),
				rebuildMeshItemKeys = emptySet(),
				runtimeInstalled = isProfileRuntimeInstalled(active),
				runtimeInstallError = null,
				runtimeInstallDetail = null,
				selectedMirror = defaultMirror,
				connectionStatus = null,
				connectionOk = null,
				committing = false,
				commitError = null,
			)
		}
		refreshPlan()
		detectHardware(force = false)
	}

	/** Updates the workspace snapshot used for planning without resetting user rule selections. */
	fun updateWorkspaceSnapshot(
		layoutState: WorkspaceLayoutState,
		extraLayerTags: Map<String, Set<String>> = emptyMap(),
	) {
		currentLayoutState = layoutState
		currentExtraTags = extraLayerTags
		refreshPlan()
	}

	/**
	 * Immediately switches to [providerId] using [AssetBridgeConfigStore.ensureProfileForProvider],
	 * auto-creating a default profile when the user hasn't configured one yet.
	 */
	fun selectProvider(providerId: String): AssetBridgeProfile {
		val ensured = configStore.ensureProfileForProvider(providerId, setActive = true)
		val next = configStore.load()
		_uiState.update { cur ->
			cur.copy(
				profilesState = next,
				selectedProfileId = ensured.id,
				alphaModeOverride = null,
				runtimeInstalled = isProfileRuntimeInstalled(ensured),
				runtimeInstallError = null,
				runtimeInstallDetail = null,
				connectionStatus = null,
				connectionOk = null,
				runError = null,
			)
		}
		refreshPlan()
		return ensured
	}

	/** Creates a fresh custom preset for [providerId] and optionally activates it immediately. */
	fun createProfileForProvider(
		providerId: String,
		name: String,
		makeActive: Boolean = true,
	): AssetBridgeProfile {
		val existingIds = configStore.load().profiles.mapTo(HashSet()) { it.id }
		val id = newProfileId(providerId, existingIds)
		val base = AssetBridgeProfilesState.defaultProfileForProvider(providerId)
		val created = base.copy(
			id = id,
			name = name.trim().ifBlank { base.name },
			isDefault = false,
		)
		upsertProfile(created, makeActive = makeActive)
		return created
	}

	fun selectProfile(profileId: String) {
		val loaded = configStore.load()
		if (loaded.profiles.none { it.id == profileId }) return
		val next = configStore.setActiveProfile(profileId)
		val profile = next.profiles.first { it.id == profileId }
		_uiState.update { cur ->
			cur.copy(
				profilesState = next,
				selectedProfileId = profileId,
				alphaModeOverride = null,
				runtimeInstalled = isProfileRuntimeInstalled(profile),
				runtimeInstallError = null,
				runtimeInstallDetail = null,
				connectionStatus = null,
				connectionOk = null,
				runError = null,
			)
		}
		refreshPlan()
	}

	fun setScope(enhanceScope: EnhanceScope) {
		_uiState.update { it.copy(scope = enhanceScope, disabledItemKeys = emptySet(), runError = null) }
		refreshPlan()
	}

	fun setRulePreset(preset: EnhanceRulePreset) {
		_uiState.update { cur ->
			cur.copy(ruleConfig = cur.ruleConfig.copy(preset = preset), runError = null)
		}
		refreshPlan()
	}

	fun updateRuleConfig(transform: (EnhanceRuleConfig) -> EnhanceRuleConfig) {
		_uiState.update { cur ->
			cur.copy(ruleConfig = transform(cur.ruleConfig), runError = null)
		}
		refreshPlan()
	}

	fun setAutoPackAtlas(enabled: Boolean) {
		_uiState.update { it.copy(autoPackAtlas = enabled) }
	}

	fun setPreferMaterialReplace(enabled: Boolean) {
		_uiState.update { it.copy(preferMaterialReplace = enabled) }
	}

	fun setCustomPrompt(prompt: String) {
		_uiState.update { it.copy(customPrompt = prompt) }
	}

	fun setAlphaModeOverride(mode: AlphaHandlingMode?) {
		_uiState.update { it.copy(alphaModeOverride = mode) }
		refreshPlan()
	}

	fun togglePlanItemEnabled(itemKey: String, enabled: Boolean) {
		_uiState.update { cur ->
			val next = if (enabled) cur.disabledItemKeys - itemKey else cur.disabledItemKeys + itemKey
			cur.copy(disabledItemKeys = next)
		}
	}

	fun setAllPlanItemsEnabled(enabled: Boolean) {
		_uiState.update { cur ->
			val next = if (enabled) emptySet()
			else cur.plan.items.filter { it.action == EnhancePlanAction.PROCESS }.mapTo(LinkedHashSet()) { it.itemKey }
			cur.copy(disabledItemKeys = next)
		}
	}

	fun setSelectedMirror(mirror: String) {
		_uiState.update { it.copy(selectedMirror = mirror) }
	}

	/** Resolves the active [BridgeModelDescriptor] for [profile] from [ModelCatalog]. */
	fun activeModelDescriptor(profile: AssetBridgeProfile = _uiState.value.activeProfile): BridgeModelDescriptor? {
		val providerModels = ModelCatalog.forProvider(profile.providerId)
		if (providerModels.isEmpty()) return null
		val rawId = profile.config["modelId"]?.jsonPrimitive?.contentOrNull?.trim()
			?: when (profile.providerId) {
				DashScopeProvider.ID -> dashScopeModelIdForMode(profile.config["modelMode"]?.jsonPrimitive?.contentOrNull)
				GenericCliProvider.ID -> profile.config["model"]?.jsonPrimitive?.contentOrNull?.trim()
				else -> null
			}
		if (!rawId.isNullOrEmpty()) {
			ModelCatalog.find(profile.providerId, rawId)?.let { return it }
			providerModels.firstOrNull { it.isCustomEntry }?.let { return it }
		}
		return ModelCatalog.defaultForProvider(profile.providerId)
	}

	/** Returns the custom model string when the active model is a custom entry. */
	fun customModelText(profile: AssetBridgeProfile = _uiState.value.activeProfile): String {
		val desc = activeModelDescriptor(profile) ?: return ""
		if (!desc.isCustomEntry) return ""
		val raw = when (profile.providerId) {
			ComfyUiProvider.ID -> profile.config["upscaleModel"]?.jsonPrimitive?.contentOrNull
				?: profile.config["modelId"]?.jsonPrimitive?.contentOrNull
			GenericCliProvider.ID -> profile.config["model"]?.jsonPrimitive?.contentOrNull
				?: profile.config["modelId"]?.jsonPrimitive?.contentOrNull
			else -> profile.config["modelId"]?.jsonPrimitive?.contentOrNull
		}.orEmpty().trim()
		return if (raw.equals(desc.modelId, ignoreCase = true)) "" else raw
	}

	/** Selects any curated model from [ModelCatalog] for the active profile and syncs RGBA/matting defaults. */
	fun selectModel(modelId: String) {
		val active = _uiState.value.activeProfile
		val descriptor = ModelCatalog.find(active.providerId, modelId) ?: return
		val updates = LinkedHashMap<String, JsonElement?>()
		updates["modelId"] = JsonPrimitive(descriptor.modelId)

		when (active.providerId) {
			BuiltInNcnnProvider.ID -> {
				val manifestModel = installer.manifest.models.firstOrNull { it.id == descriptor.modelId }
				val runtimeId = descriptor.runtimeId ?: manifestModel?.runtimeId ?: BuiltInNcnnProvider.DEFAULT_RUNTIME_ID
				updates["runtimeId"] = JsonPrimitive(runtimeId)
				updates["modelName"] = JsonPrimitive(manifestModel?.modelName ?: descriptor.modelId)
			}
			DashScopeProvider.ID -> {
				updates["modelMode"] = JsonPrimitive(dashScopeModeForModelId(descriptor.modelId))
			}
			ComfyUiProvider.ID -> {
				if (descriptor.modelId == "spandrel_anime" && active.config["upscaleModel"] == null) {
					updates["upscaleModel"] = JsonPrimitive("RealESRGAN_x4plus_anime_6B.pth")
				}
			}
			GenericCliProvider.ID -> {
				if (descriptor.isCustomEntry && active.config["model"] == null) {
					updates["model"] = null
				}
			}
		}

		// Sync default matting method so Native RGBA vs non-RGBA models always use a valid method
		val currentMatting = MattingMethod.resolveFromConfig(active.config)
		val nextMatting = when {
			currentMatting != null && currentMatting.isExternal -> currentMatting
			else -> descriptor.defaultMattingMethod
		}
		updates["mattingMethod"] = JsonPrimitive(nextMatting.id)
		updates["alphaMode"] = JsonPrimitive(nextMatting.toPrimaryAlphaHandlingMode().name)

		val merged = mergeConfig(active.config, updates)
		upsertProfile(active.copy(config = merged), makeActive = true)
	}

	/** Updates custom model name / identifier when an `isCustomEntry` descriptor is selected. */
	fun setCustomModelName(customName: String) {
		val active = _uiState.value.activeProfile
		val desc = activeModelDescriptor(active) ?: return
		val trimmed = customName.trim()
		val updates = LinkedHashMap<String, JsonElement?>()
		when (active.providerId) {
			ComfyUiProvider.ID -> {
				updates["modelId"] = JsonPrimitive(desc.modelId)
				updates["upscaleModel"] = trimmed.takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
			}
			GenericCliProvider.ID -> {
				updates["modelId"] = JsonPrimitive(desc.modelId)
				updates["model"] = trimmed.takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
			}
			else -> {
				updates["modelId"] = JsonPrimitive(trimmed.ifEmpty { desc.modelId })
			}
		}
		val merged = mergeConfig(active.config, updates)
		upsertProfile(active.copy(config = merged), makeActive = true)
	}

	/** Backwards-compatible wrapper for selecting a local built-in model. */
	fun selectBuiltinModel(modelId: String) {
		if (_uiState.value.activeProfile.providerId != BuiltInNcnnProvider.ID) return
		selectModel(modelId)
	}

	/** Updates denoise level (-1..3) for models supporting denoise (e.g. Real-CUGAN / Waifu2x). */
	fun setBuiltinDenoiseLevel(level: Int) {
		val active = _uiState.value.activeProfile
		if (active.providerId != BuiltInNcnnProvider.ID) return
		val merged = mergeConfig(active.config, mapOf("denoiseLevel" to JsonPrimitive(level.coerceIn(-1, 3))))
		upsertProfile(active.copy(config = merged), makeActive = true)
	}

	/** Resolves the effective [MattingMethod] for [profile] respecting the active model's native RGBA capability. */
	fun activeMattingMethod(profile: AssetBridgeProfile = _uiState.value.activeProfile): MattingMethod {
		val model = activeModelDescriptor(profile)
		val configured = MattingMethod.resolveFromConfig(profile.config)
		val available = ModelCatalog.availableMattingMethods(model)
		if (configured != null && configured in available) return configured
		val alphaOverride = _uiState.value.alphaModeOverride
		if (alphaOverride != null) {
			val mapped = MattingMethod.fromAlphaHandlingMode(alphaOverride)
			if (mapped in available) return mapped
		}
		return model?.defaultMattingMethod ?: MattingMethod.ALPHA_SPLIT_BLEED
	}

	/** Updates the active profile's [MattingMethod] and persists it cleanly. */
	fun setMattingMethod(method: MattingMethod) {
		val active = _uiState.value.activeProfile
		val merged = mergeConfig(
			active.config,
			mapOf(
				"mattingMethod" to JsonPrimitive(method.id),
				"alphaMode" to JsonPrimitive(method.toPrimaryAlphaHandlingMode().name),
			),
		)
		_uiState.update { it.copy(alphaModeOverride = null, runError = null) }
		upsertProfile(active.copy(config = merged), makeActive = true)
	}

	/**
	 * Extracts a clean standalone matting config object for [profile] (including global proxy fallback),
	 * without leaking the primary provider's unrelated `baseUrl`, `executable`, or `model` into external matting.
	 */
	fun activeMattingConfig(
		profile: AssetBridgeProfile = _uiState.value.activeProfile,
		state: AssetBridgeProfilesState = _uiState.value.profilesState,
	): JsonObject {
		val isolated = LinkedHashMap<String, JsonElement>()
		profile.config["matting"]?.let { isolated["matting"] = it }
		for ((k, v) in profile.config) {
			if (k.startsWith("matting") && k != "mattingMethod") {
				isolated[k] = v
			}
		}
		if (profile.providerId == ComfyUiProvider.ID && "mattingComfyUrl" !in isolated) {
			profile.config["baseUrl"]?.let { isolated["mattingComfyUrl"] = it }
		}
		val proxy = profile.config["mattingHttpProxy"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
			?: profile.config["httpProxy"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
			?: state.httpProxy?.trim()?.takeIf { it.isNotEmpty() }
		if (proxy != null) {
			isolated["httpProxy"] = JsonPrimitive(proxy)
		}
		return MattingPostProcessor.extractMattingConfig(JsonObject(isolated))
	}

	/** Updates flat matting config keys (`mattingComfyUrl`, `mattingHttpUrl`, etc.) on the active profile. */
	fun updateMattingConfig(updates: Map<String, JsonElement?>) {
		updateActiveProfileConfig(updates)
	}

	/** Quick-saves inline edits to the currently selected profile's config. */
	fun updateActiveProfileConfig(updates: Map<String, JsonElement?>) {
		val active = _uiState.value.activeProfile
		val merged = mergeConfig(active.config, updates)
		upsertProfile(active.copy(config = merged), makeActive = true)
	}

	/** Creates or updates [profile] in [AssetBridgeConfigStore] (credentials stay strictly local). */
	fun upsertProfile(profile: AssetBridgeProfile, makeActive: Boolean = false): AssetBridgeProfilesState {
		var saved = configStore.upsertProfile(profile)
		if (makeActive) {
			saved = configStore.setActiveProfile(profile.id)
		}
		_uiState.update { cur ->
			val nextSelected = if (makeActive) profile.id else cur.selectedProfileId
			val active = saved.profiles.firstOrNull { it.id == nextSelected } ?: saved.profiles.first()
			cur.copy(
				profilesState = saved,
				selectedProfileId = active.id,
				runtimeInstalled = isProfileRuntimeInstalled(active),
				connectionStatus = null,
				connectionOk = null,
			)
		}
		refreshPlan()
		return saved
	}

	fun deleteProfile(profileId: String): AssetBridgeProfilesState {
		val saved = configStore.deleteProfile(profileId)
		val active = saved.profiles.firstOrNull { it.id == saved.activeProfileId } ?: saved.profiles.first()
		_uiState.update { cur ->
			cur.copy(
				profilesState = saved,
				selectedProfileId = active.id,
				runtimeInstalled = isProfileRuntimeInstalled(active),
				connectionStatus = null,
				connectionOk = null,
			)
		}
		refreshPlan()
		return saved
	}

	fun updateGlobalNetwork(httpProxy: String?, customMirrorPrefix: String?) {
		val current = configStore.load()
		val next = current.copy(
			httpProxy = httpProxy?.trim()?.takeIf { it.isNotEmpty() },
			customMirrorPrefix = customMirrorPrefix?.trim()?.takeIf { it.isNotEmpty() },
		)
		configStore.save(next)
		_uiState.update { cur ->
			cur.copy(
				profilesState = next,
				selectedMirror = next.customMirrorPrefix ?: cur.selectedMirror,
			)
		}
	}

	/** Recomputes the dry-run [EnhancePlan] synchronously with cache-hit checks including matting config. */
	fun refreshPlan() {
		val layoutState = currentLayoutState ?: return
		val snapshot = _uiState.value
		val profile = effectiveProfileForExecution(snapshot.activeProfile, snapshot.profilesState)
		val provider = registry.get(profile.providerId)
		val mattingMethod = activeMattingMethod(profile)
		val mattingConfig = if (mattingMethod.isExternal) activeMattingConfig(profile, snapshot.profilesState) else null
		val plan = EnhancePlanner.planFromLayoutState(
			state = layoutState,
			scope = snapshot.scope,
			config = snapshot.ruleConfig,
			capabilities = provider?.capabilities,
			extraLayerTags = currentExtraTags,
			cacheHitCheck = { item ->
				if (snapshot.useCache) {
					runner.isCached(
						item = item,
						profile = profile,
						alphaModeOverride = snapshot.alphaModeOverride,
						mattingMethod = mattingMethod,
						mattingConfig = mattingConfig,
					)
				} else {
					false
				}
			},
		)
		_uiState.update { it.copy(plan = plan) }
	}

	/** Returns current platform artifact metadata for the active local upscaler runtime. */
	fun activeBuiltinArtifact(): Pair<String, PlatformArtifact?> {
		val runtimeId = activeRuntimeId(_uiState.value.activeProfile)
		val platform = installer.detectCurrentPlatform()
		return runtimeId to installer.manifest.runtimes[runtimeId]?.platforms?.get(platform)
	}

	fun activeBuiltinModel(): ModelEntry? {
		val active = _uiState.value.activeProfile
		val modelId = active.config["modelId"]?.jsonPrimitive?.contentOrNull
			?: defaultModelIdForRuntime(activeRuntimeId(active))
		return installer.manifest.models.firstOrNull { it.id == modelId }
			?: installer.manifest.models.firstOrNull()
	}

	fun activeRuntimeId(profile: AssetBridgeProfile = _uiState.value.activeProfile): String {
		val modelId = profile.config["modelId"]?.jsonPrimitive?.contentOrNull
		if (!modelId.isNullOrBlank()) {
			installer.runtimeIdForModel(modelId)?.let { return it }
		}
		return profile.config["runtimeId"]?.jsonPrimitive?.contentOrNull ?: BuiltInNcnnProvider.DEFAULT_RUNTIME_ID
	}

	fun isProfileRuntimeInstalled(profile: AssetBridgeProfile): Boolean {
		if (profile.providerId != BuiltInNcnnProvider.ID) return true
		val exeOverride = profile.config["executablePath"]?.jsonPrimitive?.contentOrNull
		if (!exeOverride.isNullOrBlank()) {
			return runCatching { java.nio.file.Files.isRegularFile(Path.of(exeOverride)) }.getOrDefault(false)
		}
		val runtimeId = activeRuntimeId(profile)
		val modelId = profile.config["modelId"]?.jsonPrimitive?.contentOrNull
		return installer.isRuntimeInstalled(runtimeId) &&
			(modelId.isNullOrBlank() || installer.isModelInstalled(modelId))
	}

	fun providerFor(profile: AssetBridgeProfile = _uiState.value.activeProfile): ImageBridgeProvider? =
		registry.get(profile.providerId)

	fun validateActiveProfile(): List<String> {
		val snapshot = _uiState.value
		val profile = effectiveProfileForExecution(snapshot.activeProfile, snapshot.profilesState)
		val provider = registry.get(profile.providerId) ?: return listOf("Unknown provider: ${profile.providerId}")
		val errors = provider.validateConfig(profile.config).toMutableList()
		if (profile.providerId == BuiltInNcnnProvider.ID && !isProfileRuntimeInstalled(profile)) {
			errors += "Local upscaler model is not installed yet"
		}
		val mattingMethod = activeMattingMethod(profile)
		if (mattingMethod.isExternal) {
			val mattingConfig = activeMattingConfig(profile, snapshot.profilesState)
			errors += runner.mattingPostProcessor.validateConfig(mattingMethod, mattingConfig)
		}
		return errors
	}

	/** Tests connectivity for an arbitrary [providerId] and [config] off the UI thread. */
	fun testConnection(
		providerId: String,
		config: JsonObject,
		onResult: ((Result<String>) -> Unit)? = null,
	) {
		testJob?.cancel()
		val mergedConfig = withGlobalProxy(config, _uiState.value.profilesState.httpProxy)
		_uiState.update { it.copy(testingConnection = true, connectionStatus = null, connectionOk = null) }
		appendLog(BridgeLogEntry.info("Testing connection for provider '$providerId'..."))
		testJob = scope.launch {
			val result = withContext(Dispatchers.IO) {
				val provider = registry.get(providerId)
				if (provider == null) Result.failure(IllegalArgumentException("Unknown provider: $providerId"))
				else provider.testConnection(mergedConfig)
			}
			val msg = result.fold(
				onSuccess = { it },
				onFailure = { AssetBridgeSecrets.redact(it.message ?: it::class.simpleName.orEmpty()) },
			)
			appendLog(if (result.isSuccess) BridgeLogEntry.success("Connection OK: $msg") else BridgeLogEntry.error("Connection failed: $msg"))
			_uiState.update {
				it.copy(
					testingConnection = false,
					connectionStatus = msg,
					connectionOk = result.isSuccess,
				)
			}
			onResult?.invoke(result)
		}
	}

	/** Starts 1-click download & installation for the active local model on Dispatchers.IO (zero manual SHA-256). */
	fun installActiveRuntime(customMirrorOverride: String? = null) {
		installJob?.cancel()
		val snapshot = _uiState.value
		val modelId = activeBuiltinModel()?.id ?: defaultModelIdForRuntime(activeRuntimeId(snapshot.activeProfile))
		val mirror = (customMirrorOverride ?: snapshot.selectedMirror).trim().takeIf { it.isNotEmpty() }
		val proxy = snapshot.profilesState.httpProxy
		_uiState.update {
			it.copy(
				runtimeInstalling = true,
				runtimeInstallProgress = 0f,
				runtimeInstallStatus = "",
				runtimeInstallDetail = null,
				runtimeInstallError = null,
			)
		}
		installJob = scope.launch {
			try {
				withContext(Dispatchers.IO) {
					val job = coroutineContext[Job]
					installer.installForModel(
						modelId = modelId,
						proxyUrl = proxy,
						customMirrorPrefix = mirror,
						onProgress = { frac, msg ->
							_uiState.update { cur ->
								cur.copy(runtimeInstallProgress = frac.coerceIn(0f, 1f), runtimeInstallStatus = msg)
							}
						},
						onInstallProgress = { detail ->
							_uiState.update { cur ->
								cur.copy(
									runtimeInstallProgress = detail.progress.coerceIn(0f, 1f),
									runtimeInstallStatus = detail.message,
									runtimeInstallDetail = detail,
								)
							}
						},
						onLog = ::appendLog,
						checkpoint = {
							if (job?.isActive == false) throw CancellationException("Runtime installation cancelled")
						},
					)
				}
				_uiState.update { cur ->
					cur.copy(
						runtimeInstalling = false,
						runtimeInstalled = isProfileRuntimeInstalled(cur.activeProfile),
						runtimeInstallProgress = 1f,
						runtimeInstallError = null,
					)
				}
				refreshPlan()
			} catch (cancel: CancellationException) {
				appendLog(BridgeLogEntry.warn("Download/installation cancelled by user"))
				_uiState.update { cur ->
					cur.copy(
						runtimeInstalling = false,
						runtimeInstallProgress = 0f,
						runtimeInstallStatus = "",
						runtimeInstallDetail = null,
					)
				}
				throw cancel
			} catch (e: Exception) {
				val redacted = AssetBridgeSecrets.redact(e.message ?: e::class.simpleName.orEmpty())
				_uiState.update { cur ->
					cur.copy(
						runtimeInstalling = false,
						runtimeInstallError = redacted,
					)
				}
			}
		}
	}

	/** Imports an offline runtime ZIP with automatic manifest verification & Zip-Slip guard on Dispatchers.IO. */
	fun importOfflineRuntimeZip(zipPath: Path) {
		installJob?.cancel()
		val snapshot = _uiState.value
		val runtimeId = activeRuntimeId(snapshot.activeProfile)
		_uiState.update {
			it.copy(
				runtimeInstalling = true,
				runtimeInstallProgress = 0.2f,
				runtimeInstallStatus = zipPath.fileName.toString(),
				runtimeInstallDetail = null,
				runtimeInstallError = null,
			)
		}
		installJob = scope.launch {
			try {
				withContext(Dispatchers.IO) {
					val job = coroutineContext[Job]
					installer.importOfflineRuntimeZip(
						runtimeId = runtimeId,
						zipPath = zipPath,
						onInstallProgress = { detail ->
							_uiState.update { cur ->
								cur.copy(
									runtimeInstallProgress = detail.progress.coerceIn(0f, 1f),
									runtimeInstallStatus = detail.message,
									runtimeInstallDetail = detail,
								)
							}
						},
						onLog = ::appendLog,
						checkpoint = {
							if (job?.isActive == false) throw CancellationException("Offline import cancelled")
						},
					)
				}
				_uiState.update { cur ->
					cur.copy(
						runtimeInstalling = false,
						runtimeInstalled = isProfileRuntimeInstalled(cur.activeProfile),
						runtimeInstallProgress = 1f,
						runtimeInstallError = null,
					)
				}
				refreshPlan()
			} catch (cancel: CancellationException) {
				appendLog(BridgeLogEntry.warn("Offline import cancelled by user"))
				_uiState.update { cur ->
					cur.copy(runtimeInstalling = false, runtimeInstallProgress = 0f, runtimeInstallDetail = null)
				}
				throw cancel
			} catch (e: Exception) {
				_uiState.update { cur ->
					cur.copy(
						runtimeInstalling = false,
						runtimeInstallError = AssetBridgeSecrets.redact(e.message ?: e::class.simpleName.orEmpty()),
					)
				}
			}
		}
	}

	fun cancelInstall() {
		installJob?.cancel()
		installJob = null
		_uiState.update { it.copy(runtimeInstalling = false, runtimeInstallDetail = null) }
	}

	/** Starts cancelable batch enhancement on [Dispatchers.Default] and transitions to REVIEW on completion. */
	fun startEnhance() {
		runJob?.cancel()
		val snapshot = _uiState.value
		val effectivePlan = snapshot.effectivePlan
		if (effectivePlan.actionableItems.isEmpty()) return
		val profile = effectiveProfileForExecution(snapshot.activeProfile, snapshot.profilesState)
		val prompt = snapshot.customPrompt.trim().takeIf { it.isNotEmpty() }
		val mattingMethod = activeMattingMethod(profile)
		val mattingConfig = if (mattingMethod.isExternal) activeMattingConfig(profile, snapshot.profilesState) else null

		_uiState.update {
			it.copy(
				stage = TextureEnhanceStage.RUNNING,
				runStartedAtMs = System.currentTimeMillis(),
				progress = EnhanceBatchProgress(0, effectivePlan.actionableItems.size, null, null, 0f, ""),
				runError = null,
				results = emptyList(),
				commitError = null,
			)
		}

		runJob = scope.launch {
			try {
				val results = withContext(Dispatchers.Default) {
					val job = coroutineContext[Job]
					runner.executePlan(
						plan = effectivePlan,
						profile = profile,
						task = AssetTaskKind.UPSCALE,
						alphaModeOverride = snapshot.alphaModeOverride,
						prompt = prompt,
						useCache = snapshot.useCache,
						mattingMethod = mattingMethod,
						mattingConfig = mattingConfig,
						onProgress = { p ->
							_uiState.update { cur -> cur.copy(progress = p) }
						},
						onLog = ::appendLog,
						checkpoint = {
							if (job?.isActive == false) throw CancellationException("Enhancement cancelled")
						},
					)
				}
				coroutineContext.ensureActive()
				val succeededKeys = results.filter { it.succeeded }.mapTo(LinkedHashSet()) { it.planItem.itemKey }
				val firstKey = results.firstOrNull { it.succeeded }?.planItem?.itemKey
					?: results.firstOrNull()?.planItem?.itemKey
				_uiState.update { cur ->
					cur.copy(
						stage = TextureEnhanceStage.REVIEW,
						results = results,
						selectedReviewKey = firstKey,
						applyItemKeys = succeededKeys,
						rebuildMeshItemKeys = emptySet(),
					)
				}
			} catch (cancel: CancellationException) {
				_uiState.update { cur ->
					cur.copy(stage = TextureEnhanceStage.CONFIGURE, progress = null)
				}
				refreshPlan()
				throw cancel
			} catch (e: Exception) {
				_uiState.update { cur ->
					cur.copy(
						stage = TextureEnhanceStage.CONFIGURE,
						progress = null,
						runError = AssetBridgeSecrets.redact(e.message ?: e::class.simpleName.orEmpty()),
					)
				}
				refreshPlan()
			}
		}
	}

	fun cancelRun() {
		runJob?.cancel()
		runJob = null
		if (_uiState.value.stage == TextureEnhanceStage.RUNNING) {
			_uiState.update { it.copy(stage = TextureEnhanceStage.CONFIGURE, progress = null) }
			refreshPlan()
		}
	}

	fun backToConfigure() {
		_uiState.update { it.copy(stage = TextureEnhanceStage.CONFIGURE, commitError = null) }
		refreshPlan()
	}

	fun selectReviewItem(itemKey: String) {
		_uiState.update { it.copy(selectedReviewKey = itemKey) }
	}

	fun setReviewItemApply(itemKey: String, apply: Boolean) {
		_uiState.update { cur ->
			val next = if (apply) cur.applyItemKeys + itemKey else cur.applyItemKeys - itemKey
			cur.copy(applyItemKeys = next)
		}
	}

	fun setReviewItemRebuildMesh(itemKey: String, rebuild: Boolean) {
		_uiState.update { cur ->
			val next = if (rebuild) cur.rebuildMeshItemKeys + itemKey else cur.rebuildMeshItemKeys - itemKey
			cur.copy(rebuildMeshItemKeys = next)
		}
	}

	/** Builds the list of [EnhanceCommitItem]s approved by the user in REVIEW stage. */
	fun buildApprovedCommitItems(fit: WorkspaceImageFit = WorkspaceImageFit.STRETCH): List<EnhanceCommitItem> {
		val snapshot = _uiState.value
		return snapshot.approvedResults.mapNotNull { result ->
			val output = result.output ?: return@mapNotNull null
			EnhanceCommitItem(
				itemKey = result.planItem.itemKey,
				materialId = result.planItem.materialId,
				layerIds = result.planItem.layerIds,
				raster = output.raster,
				fit = fit,
				rebuildMesh = result.planItem.itemKey in snapshot.rebuildMeshItemKeys,
			)
		}
	}

	/** Commits all user-approved items atomically via [AssetBridgeCommitter.commitAtomic] (1 history step). */
	suspend fun commitApproved(
		documentPort: WorkspaceDocumentPort,
		documentState: String,
		summary: String? = null,
		fit: WorkspaceImageFit = WorkspaceImageFit.STRETCH,
		author: MutationAuthor = MutationAuthor.USER,
	): Result<WorkspaceMutationResult> {
		val snapshot = _uiState.value
		val commitItems = buildApprovedCommitItems(fit)
		val vectorItems = snapshot.effectivePlan.vectorRerasterItems.mapNotNull { item ->
			val matId = item.materialId ?: return@mapNotNull null
			VectorRerasterCommitItem(matId, item.targetWidth, item.targetHeight)
		}
		if (commitItems.isEmpty() && vectorItems.isEmpty()) {
			return Result.failure(IllegalStateException("No approved items to commit"))
		}
		val effectiveSummary = summary ?: "Enhanced ${commitItems.size + vectorItems.size} texture(s)"
		_uiState.update { it.copy(committing = true, commitError = null) }
		return try {
			val result = withContext(Dispatchers.Default) {
				AssetBridgeCommitter.commitAtomic(
					documentPort = documentPort,
					state = documentState,
					items = commitItems,
					vectorRerasterItems = vectorItems,
					summary = effectiveSummary,
					autoPackAtlas = snapshot.autoPackAtlas,
					packByMesh = snapshot.packByMesh,
					preferMaterialReplace = snapshot.preferMaterialReplace,
					author = author,
				)
			}
			appendLog(BridgeLogEntry.success("Committed ${commitItems.size + vectorItems.size} item(s) atomically"))
			_uiState.update { it.copy(committing = false, commitError = null) }
			Result.success(result)
		} catch (cancel: CancellationException) {
			_uiState.update { it.copy(committing = false) }
			throw cancel
		} catch (e: Exception) {
			val redacted = AssetBridgeSecrets.redact(e.message ?: e::class.simpleName.orEmpty())
			appendLog(BridgeLogEntry.error("Commit failed: $redacted"))
			_uiState.update { it.copy(committing = false, commitError = redacted) }
			Result.failure(e)
		}
	}

	/** Returns the active profile augmented with global HTTP proxy when not overridden per-profile. */
	internal fun effectiveProfileForExecution(
		profile: AssetBridgeProfile,
		state: AssetBridgeProfilesState = _uiState.value.profilesState,
	): AssetBridgeProfile = profile.copy(config = withGlobalProxy(profile.config, state.httpProxy))

	private fun withGlobalProxy(config: JsonObject, globalProxy: String?): JsonObject {
		val hasLocalProxy = !config["httpProxy"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
		val proxy = globalProxy?.trim()?.takeIf { it.isNotEmpty() }
		return if (hasLocalProxy || proxy == null) config
		else mergeConfig(config, mapOf("httpProxy" to JsonPrimitive(proxy)))
	}

	companion object {
		const val MAX_LOG_ENTRIES = 500

		fun defaultModelIdForRuntime(runtimeId: String): String = when {
			runtimeId.contains("realcugan", ignoreCase = true) -> "realcugan-se"
			runtimeId.contains("waifu2x", ignoreCase = true) -> "waifu2x-cunet"
			else -> "realesrgan-x4plus-anime"
		}

		fun dashScopeModeForModelId(modelId: String): String = when (modelId.lowercase()) {
			"qwen-image-layered" -> DashScopeProvider.MODE_QWEN_LAYERED
			"qwen-image-edit", "qwen-image-2.0-pro" -> DashScopeProvider.MODE_QWEN_EDIT
			else -> DashScopeProvider.MODE_WANX_SR
		}

		fun dashScopeModelIdForMode(mode: String?): String = when (mode?.lowercase()) {
			DashScopeProvider.MODE_QWEN_LAYERED -> "qwen-image-layered"
			DashScopeProvider.MODE_QWEN_EDIT -> "qwen-image-edit"
			else -> "wanx2.1-imageedit"
		}

		fun formatEta(etaSeconds: Long?): String {
			if (etaSeconds == null || etaSeconds < 0L) return ""
			return when {
				etaSeconds < 60L -> "${etaSeconds}s"
				etaSeconds < 3600L -> "${etaSeconds / 60L}m ${etaSeconds % 60L}s"
				else -> "${etaSeconds / 3600L}h ${(etaSeconds % 3600L) / 60L}m"
			}
		}

		/** Friendly profile display name that hides legacy "Built-in NCNN (Local)" jargon. */
		fun friendlyProfileName(profile: AssetBridgeProfile, localizedProviderName: String): String {
			val raw = profile.name.trim()
			if (profile.id == AssetBridgeProfilesState.DEFAULT_BUILTIN_PROFILE_ID &&
				(raw.isEmpty() || raw.contains("ncnn", ignoreCase = true))
			) {
				return localizedProviderName
			}
			return raw.ifEmpty { localizedProviderName }
		}

		/** Builds a sensible default config template when creating a new profile for [providerId]. */
		fun defaultConfigForProvider(providerId: String): JsonObject =
			AssetBridgeProfilesState.defaultProfileForProvider(providerId).config

		fun mergeConfig(base: JsonObject, updates: Map<String, JsonElement?>): JsonObject {
			val map = LinkedHashMap<String, JsonElement>(base)
			for ((k, v) in updates) {
				if (v == null) map.remove(k) else map[k] = v
			}
			return JsonObject(map)
		}

		/** Builds a [WorkspaceLayoutState] + semantic tag map from the live [PSD2LiveState]. */
		fun layoutStateFromUi(state: PSD2LiveState): Pair<WorkspaceLayoutState, Map<String, Set<String>>>? {
			val source = state.previewModel?.analysis?.source ?: state.analysis?.source ?: return null
			val layoutState = WorkspaceLayoutState(
				layout = state.layout,
				layers = source.layers,
				pendingLayerIds = state.layout.generation.pendingLayerIds,
				deletedLayerIds = state.deletedLayerIds,
				canvasWidth = source.widthPx,
				canvasHeight = source.heightPx,
			)
			val semanticTags = state.layerOverrides.mapValues { (_, ov) ->
				buildSet {
					add(ov.tag.canonicalName.lowercase())
					add(ov.tag.name.lowercase())
					add(ov.tag.group.name.lowercase())
				}
			}
			return layoutState to semanticTags
		}

		fun providerDisplayNameKey(providerId: String): String = when (providerId) {
			BuiltInNcnnProvider.ID -> "enhance.provider.builtinNcnn"
			ComfyUiProvider.ID -> "enhance.provider.comfyui"
			GeminiNanoBananaProvider.ID -> "enhance.provider.gemini"
			OpenAiCompatProvider.ID -> "enhance.provider.openai"
			DashScopeProvider.ID -> "enhance.provider.dashscope"
			VolcengineArkProvider.ID -> "enhance.provider.volcengine"
			ServerlessQueueProvider.ID -> "enhance.provider.serverless"
			GenericCliProvider.ID -> "enhance.provider.genericCli"
			ExternalHttpBridgeProvider.ID -> "enhance.provider.externalHttp"
			else -> "enhance.provider.unknown"
		}

		fun newProfileId(providerId: String, existingIds: Set<String>): String {
			val base = providerId.replace('_', '-')
			return generateSequence(1) { it + 1 }
				.map { idx -> "$base-$idx" }
				.first { it !in existingIds }
		}
	}
}
