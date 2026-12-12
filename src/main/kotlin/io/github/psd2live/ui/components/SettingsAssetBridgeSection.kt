package io.github.psd2live.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.assetbridge.AlphaHandlingMode
import io.github.psd2live.application.assetbridge.AssetBridgeProfile
import io.github.psd2live.application.assetbridge.AssetBridgeProfilesState
import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.DashScopeProvider
import io.github.psd2live.application.assetbridge.providers.ExternalHttpBridgeProvider
import io.github.psd2live.application.assetbridge.providers.GeminiNanoBananaProvider
import io.github.psd2live.application.assetbridge.providers.GenericCliProvider
import io.github.psd2live.application.assetbridge.providers.OpenAiCompatProvider
import io.github.psd2live.application.assetbridge.providers.ServerlessQueueProvider
import io.github.psd2live.application.assetbridge.providers.VolcengineArkProvider
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TextureEnhanceController
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.min

private const val SECRET_MASK_MIN = 12
private const val SECRET_MASK_MAX = 24

/**
 * Settings topic for managing local/cloud Asset Bridge provider profiles, masked credentials,
 * ComfyUI endpoints, and global network/mirror preferences.
 *
 * All credentials are stored strictly in `~/.psd2live/asset-bridge-profiles.json` with
 * user-only permissions and never enter `.psd2live` project archives.
 */
@Composable
internal fun SettingsAssetBridgeSection(viewModel: PSD2LiveViewModel) {
	val controller = viewModel.textureEnhance
	val ui by controller.uiState.collectAsState()
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	LaunchedEffect(Unit) { controller.reloadProfiles() }

	val profilesState = ui.profilesState
	val profiles = profilesState.profiles
	val allProviders = remember { controller.registry.all() }

	var editingProfileId by remember(profilesState) {
		mutableStateOf(
			profiles.firstOrNull { it.id == ui.selectedProfileId }?.id
				?: profiles.first().id,
		)
	}
	val editingProfile = profiles.firstOrNull { it.id == editingProfileId } ?: profiles.first()
	val editingProvider = controller.registry.get(editingProfile.providerId)

	// New profile provider picker
	var newProviderId by remember { mutableStateOf(ComfyUiProvider.ID) }

	// Draft fields for the selected profile
	var nameDraft by remember(editingProfile) { mutableStateOf(editingProfile.name) }
	var baseUrlDraft by remember(editingProfile) { mutableStateOf(editingProfile.config.strVal("baseUrl")) }
	var apiKeyDraft by remember(editingProfile) { mutableStateOf(editingProfile.config.strVal("apiKey")) }
	var tokenDraft by remember(editingProfile) { mutableStateOf(editingProfile.config.strVal("token")) }
	var modelIdDraft by remember(editingProfile) {
		mutableStateOf(
			editingProfile.config.strVal("modelId")
				.ifBlank { editingProfile.config.strVal("upscaleModel") }
				.ifBlank { editingProfile.config.strVal("model") },
		)
	}
	var runtimeIdDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config.strVal("runtimeId").ifBlank { BuiltInNcnnProvider.DEFAULT_RUNTIME_ID })
	}
	var tileSizeDraft by remember(editingProfile) {
		mutableStateOf((editingProfile.config["tileSize"]?.jsonPrimitive?.intOrNull ?: 0).toString())
	}
	var executableDraft by remember(editingProfile) {
		mutableStateOf(
			editingProfile.config.strVal("executable")
				.ifBlank { editingProfile.config.strVal("executablePath") },
		)
	}
	var argsTemplateDraft by remember(editingProfile) {
		mutableStateOf(formatArgsTemplate(editingProfile.config["argsTemplate"]))
	}
	var submitUrlDraft by remember(editingProfile) { mutableStateOf(editingProfile.config.strVal("submitUrl")) }
	var statusUrlDraft by remember(editingProfile) { mutableStateOf(editingProfile.config.strVal("statusUrlTemplate")) }
	var modeDraft by remember(editingProfile) {
		mutableStateOf(
			editingProfile.config.strVal("modelMode")
				.ifBlank { editingProfile.config.strVal("protocolFlavor") }
				.ifBlank { editingProfile.config.strVal("endpointMode") },
		)
	}
	var authModeDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config.strVal("authMode").ifBlank { GeminiNanoBananaProvider.AUTH_X_GOOG })
	}
	var transparentBgDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config["transparentBackground"]?.jsonPrimitive?.booleanOrNull ?: true)
	}
	var allowRemoteDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config["allowRemote"]?.jsonPrimitive?.booleanOrNull ?: false)
	}
	var profileProxyDraft by remember(editingProfile) { mutableStateOf(editingProfile.config.strVal("httpProxy")) }
	var alphaModeDraft by remember(editingProfile) {
		mutableStateOf(
			editingProfile.config.strVal("alphaMode")
				.takeIf { it.isNotBlank() }
				?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() },
		)
	}
	var secretVisible by remember(editingProfile.id) { mutableStateOf(false) }
	var savedNotice by remember(editingProfile.id) { mutableStateOf(false) }

	// Global network settings draft
	var globalProxyDraft by remember(profilesState.httpProxy) { mutableStateOf(profilesState.httpProxy.orEmpty()) }
	var globalMirrorDraft by remember(profilesState.customMirrorPrefix) { mutableStateOf(profilesState.customMirrorPrefix.orEmpty()) }
	var networkSaved by remember(profilesState) { mutableStateOf(false) }

	fun buildDraftConfig(): JsonObject {
		val updates = LinkedHashMap<String, JsonElement?>()
		val pid = editingProfile.providerId
		when (pid) {
			BuiltInNcnnProvider.ID -> {
				updates["runtimeId"] = JsonPrimitive(runtimeIdDraft.ifBlank { BuiltInNcnnProvider.DEFAULT_RUNTIME_ID })
				updates["modelId"] = modelIdDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["tileSize"] = JsonPrimitive(tileSizeDraft.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0)
				updates["executablePath"] = executableDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
			}
			ComfyUiProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { ComfyUiProvider.DEFAULT_BASE_URL })
				updates["upscaleModel"] = modelIdDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
			}
			GeminiNanoBananaProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { GeminiNanoBananaProvider.DEFAULT_BASE_URL })
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["modelId"] = JsonPrimitive(modelIdDraft.trim().ifBlank { GeminiNanoBananaProvider.DEFAULT_MODEL_ID })
				updates["endpointMode"] = JsonPrimitive(modeDraft.ifBlank { GeminiNanoBananaProvider.MODE_INTERACTIONS })
				updates["authMode"] = JsonPrimitive(authModeDraft.ifBlank { GeminiNanoBananaProvider.AUTH_X_GOOG })
			}
			OpenAiCompatProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { OpenAiCompatProvider.DEFAULT_BASE_URL })
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["modelId"] = JsonPrimitive(modelIdDraft.trim().ifBlank { OpenAiCompatProvider.DEFAULT_MODEL_ID })
				updates["protocolFlavor"] = JsonPrimitive(modeDraft.ifBlank { OpenAiCompatProvider.FLAVOR_IMAGES_EDITS })
				updates["transparentBackground"] = JsonPrimitive(transparentBgDraft)
			}
			DashScopeProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { DashScopeProvider.CN_BASE_URL })
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["modelMode"] = JsonPrimitive(modeDraft.ifBlank { DashScopeProvider.MODE_WANX_SR })
			}
			VolcengineArkProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { VolcengineArkProvider.CN_BASE_URL })
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["modelId"] = JsonPrimitive(modelIdDraft.trim().ifBlank { VolcengineArkProvider.DEFAULT_MODEL_ID })
			}
			ServerlessQueueProvider.ID -> {
				updates["submitUrl"] = submitUrlDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["statusUrlTemplate"] = statusUrlDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
			}
			GenericCliProvider.ID -> {
				updates["executable"] = executableDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["model"] = modelIdDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["argsTemplate"] = parseArgsTemplateJson(argsTemplateDraft)
			}
			ExternalHttpBridgeProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { ExternalHttpBridgeProvider.DEFAULT_BASE_URL })
				updates["token"] = tokenDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["allowRemote"] = JsonPrimitive(allowRemoteDraft)
			}
		}
		updates["httpProxy"] = profileProxyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
		updates["alphaMode"] = alphaModeDraft?.let { JsonPrimitive(it.name) }
		return TextureEnhanceController.mergeConfig(editingProfile.config, updates)
	}

	SettingsSectionDescription(tr("settings.bridge.desc"))

	// 1. Saved Profiles selector & creation
	SettingsGroup(tr("settings.bridge.group.profiles")) {
		SettingsRow(tr("settings.bridge.profileSelect")) {
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
				CompactDropdown(
					items = profiles,
					selectedItem = editingProfile,
					onItemSelected = {
						editingProfileId = it.id
						savedNotice = false
					},
					itemLabel = { p ->
						val activeMark = if (p.id == profilesState.activeProfileId) " ★" else ""
						"${p.name} (${tr(TextureEnhanceController.providerDisplayNameKey(p.providerId))})$activeMark"
					},
					modifier = Modifier.weight(1f),
					menuMaxHeight = 240.dp,
				)
				CompactButton(
					text = tr("settings.bridge.setActive"),
					onClick = { controller.selectProfile(editingProfile.id) },
					enabled = editingProfile.id != profilesState.activeProfileId,
					height = 24.dp,
				)
			}
		}

		SettingsRow(tr("settings.bridge.addProfile")) {
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
				CompactDropdown(
					items = allProviders,
					selectedItem = allProviders.firstOrNull { it.id == newProviderId } ?: allProviders.first(),
					onItemSelected = { newProviderId = it.id },
					itemLabel = { p ->
						val tag = tr(if (p.isLocal) "enhance.privacy.localShort" else "enhance.privacy.cloudShort")
						"${tr(TextureEnhanceController.providerDisplayNameKey(p.id))} [$tag]"
					},
					modifier = Modifier.weight(1f),
					menuMaxHeight = 260.dp,
				)
				CompactButton(
					text = tr("settings.bridge.create"),
					onClick = {
						val id = TextureEnhanceController.newProfileId(newProviderId, profiles.mapTo(HashSet()) { it.id })
						val created = AssetBridgeProfile(
							id = id,
							name = tr(TextureEnhanceController.providerDisplayNameKey(newProviderId)),
							providerId = newProviderId,
							config = TextureEnhanceController.defaultConfigForProvider(newProviderId),
						)
						controller.upsertProfile(created, makeActive = false)
						editingProfileId = created.id
						savedNotice = false
					},
					height = 24.dp,
				)
				CompactButton(
					text = tr("settings.bridge.deleteProfile"),
					onClick = {
						val next = controller.deleteProfile(editingProfile.id)
						editingProfileId = next.activeProfileId ?: next.profiles.first().id
					},
					enabled = profiles.size > 1 && editingProfile.id != AssetBridgeProfilesState.DEFAULT_BUILTIN_PROFILE_ID,
					height = 24.dp,
				)
			}
		}
	}

	// 2. Selected Profile configuration editor
	SettingsGroup(
		title = tr("settings.bridge.group.editor", editingProfile.name),
		actions = {
			val isLocal = editingProvider?.isLocal ?: true
			val tint = if (isLocal) colors.highlight else colors.warning
			val bg = if (isLocal) colors.highlightContainer else colors.warning.copy(alpha = 0.16f)
			Row(
				modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(bg).padding(horizontal = 8.dp, vertical = 2.dp),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(4.dp),
			) {
				Box(Modifier.size(5.dp).clip(CircleShape).background(tint))
				Text(
					tr(if (isLocal) "enhance.privacy.local" else "enhance.privacy.cloud"),
					style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
					color = tint,
				)
			}
		},
	) {
		SettingsRow(tr("settings.bridge.field.name")) {
			CompactTextField(nameDraft, { nameDraft = it; savedNotice = false }, Modifier.fillMaxWidth())
		}

		when (editingProfile.providerId) {
			BuiltInNcnnProvider.ID -> {
				val runtimes = remember { controller.installer.manifest.runtimes.keys.toList() }
				if (runtimes.isNotEmpty()) {
					SettingsRow(tr("settings.bridge.field.runtime")) {
						CompactDropdown(
							items = runtimes,
							selectedItem = runtimeIdDraft.takeIf { it in runtimes } ?: runtimes.first(),
							onItemSelected = { runtimeIdDraft = it; savedNotice = false },
							modifier = Modifier.fillMaxWidth(),
						)
					}
				}
				val models = remember { controller.installer.manifest.models }
				if (models.isNotEmpty()) {
					SettingsRow(tr("enhance.ncnn.model")) {
						val selected = models.firstOrNull { it.id == modelIdDraft } ?: models.first()
						CompactDropdown(
							items = models,
							selectedItem = selected,
							onItemSelected = {
								modelIdDraft = it.id
								runtimeIdDraft = it.runtimeId
								savedNotice = false
							},
							itemLabel = { tr(it.displayNameKey) },
							modifier = Modifier.fillMaxWidth(),
						)
					}
				}
				SettingsRow(tr("settings.bridge.field.tileSize"), description = tr("settings.bridge.field.tileSizeHint")) {
					CompactTextField(
						tileSizeDraft,
						{ tileSizeDraft = it.filter(Char::isDigit).take(4); savedNotice = false },
						Modifier.width(96.dp),
						isMono = true,
					)
				}
				SettingsRow(tr("settings.bridge.field.executableOverride")) {
					CompactTextField(executableDraft, { executableDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
			}

			ComfyUiProvider.ID -> {
				SettingsRow(tr("settings.bridge.field.comfyAddress")) {
					CompactTextField(
						baseUrlDraft,
						{ baseUrlDraft = it; savedNotice = false },
						Modifier.fillMaxWidth(),
						placeholder = ComfyUiProvider.DEFAULT_BASE_URL,
						isMono = true,
					)
				}
				SettingsRow(tr("settings.bridge.field.modelId")) {
					CompactTextField(modelIdDraft, { modelIdDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
			}

			GeminiNanoBananaProvider.ID -> {
				MaskedSecretRow(
					label = tr("settings.bridge.field.apiKey"),
					value = apiKeyDraft,
					visible = secretVisible,
					onValueChange = { apiKeyDraft = it; savedNotice = false },
					onToggleVisible = { secretVisible = !secretVisible },
				)
				SettingsRow(tr("settings.bridge.field.baseUrl")) {
					CompactTextField(baseUrlDraft, { baseUrlDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				SettingsRow(tr("settings.bridge.field.modelId")) {
					CompactTextField(modelIdDraft, { modelIdDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				SettingsRow(tr("settings.bridge.field.endpointMode")) {
					val modes = listOf(GeminiNanoBananaProvider.MODE_INTERACTIONS, GeminiNanoBananaProvider.MODE_GENERATE_CONTENT)
					CompactDropdown(
						items = modes,
						selectedItem = modeDraft.takeIf { it in modes } ?: modes.first(),
						onItemSelected = { modeDraft = it; savedNotice = false },
						modifier = Modifier.fillMaxWidth(),
					)
				}
				SettingsRow(tr("settings.bridge.field.authMode")) {
					val authModes = listOf(GeminiNanoBananaProvider.AUTH_X_GOOG, GeminiNanoBananaProvider.AUTH_BEARER)
					CompactDropdown(
						items = authModes,
						selectedItem = authModeDraft.takeIf { it in authModes } ?: authModes.first(),
						onItemSelected = { authModeDraft = it; savedNotice = false },
						modifier = Modifier.fillMaxWidth(),
					)
				}
			}

			OpenAiCompatProvider.ID -> {
				MaskedSecretRow(
					label = tr("settings.bridge.field.apiKey"),
					value = apiKeyDraft,
					visible = secretVisible,
					onValueChange = { apiKeyDraft = it; savedNotice = false },
					onToggleVisible = { secretVisible = !secretVisible },
				)
				SettingsRow(tr("settings.bridge.field.baseUrl")) {
					CompactTextField(baseUrlDraft, { baseUrlDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				SettingsRow(tr("settings.bridge.field.modelId")) {
					CompactTextField(modelIdDraft, { modelIdDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				SettingsRow(tr("settings.bridge.field.protocolFlavor")) {
					val flavors = listOf(OpenAiCompatProvider.FLAVOR_IMAGES_EDITS, OpenAiCompatProvider.FLAVOR_CHAT_COMPLETIONS)
					CompactDropdown(
						items = flavors,
						selectedItem = modeDraft.takeIf { it in flavors } ?: flavors.first(),
						onItemSelected = { modeDraft = it; savedNotice = false },
						modifier = Modifier.fillMaxWidth(),
					)
				}
				SettingsRow(tr("settings.bridge.field.transparentBg")) {
					CompactCheckbox(transparentBgDraft, { transparentBgDraft = it; savedNotice = false }, label = tr("settings.bridge.field.transparentBgHint"))
				}
			}

			DashScopeProvider.ID -> {
				MaskedSecretRow(
					label = tr("settings.bridge.field.apiKey"),
					value = apiKeyDraft,
					visible = secretVisible,
					onValueChange = { apiKeyDraft = it; savedNotice = false },
					onToggleVisible = { secretVisible = !secretVisible },
				)
				SettingsRow(tr("settings.bridge.field.baseUrl")) {
					CompactTextField(baseUrlDraft, { baseUrlDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				SettingsRow(tr("settings.bridge.field.modelMode")) {
					val modes = listOf(
						DashScopeProvider.MODE_WANX_SR,
						DashScopeProvider.MODE_WANX_EDIT,
						DashScopeProvider.MODE_QWEN_EDIT,
						DashScopeProvider.MODE_QWEN_LAYERED,
					)
					CompactDropdown(
						items = modes,
						selectedItem = modeDraft.takeIf { it in modes } ?: modes.first(),
						onItemSelected = { modeDraft = it; savedNotice = false },
						modifier = Modifier.fillMaxWidth(),
					)
				}
			}

			VolcengineArkProvider.ID -> {
				MaskedSecretRow(
					label = tr("settings.bridge.field.apiKey"),
					value = apiKeyDraft,
					visible = secretVisible,
					onValueChange = { apiKeyDraft = it; savedNotice = false },
					onToggleVisible = { secretVisible = !secretVisible },
				)
				SettingsRow(tr("settings.bridge.field.baseUrl")) {
					CompactTextField(baseUrlDraft, { baseUrlDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				SettingsRow(tr("settings.bridge.field.modelId")) {
					CompactTextField(modelIdDraft, { modelIdDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
			}

			ServerlessQueueProvider.ID -> {
				MaskedSecretRow(
					label = tr("settings.bridge.field.apiKey"),
					value = apiKeyDraft,
					visible = secretVisible,
					onValueChange = { apiKeyDraft = it; savedNotice = false },
					onToggleVisible = { secretVisible = !secretVisible },
				)
				SettingsRow(tr("settings.bridge.field.submitUrl")) {
					CompactTextField(submitUrlDraft, { submitUrlDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				SettingsRow(tr("settings.bridge.field.statusUrl")) {
					CompactTextField(statusUrlDraft, { statusUrlDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
			}

			GenericCliProvider.ID -> {
				SettingsRow(tr("settings.bridge.field.executable")) {
					CompactTextField(executableDraft, { executableDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				SettingsRow(tr("settings.bridge.field.argsTemplate"), description = tr("settings.bridge.field.argsTemplateHint")) {
					CompactTextField(argsTemplateDraft, { argsTemplateDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				SettingsRow(tr("settings.bridge.field.modelId")) {
					CompactTextField(modelIdDraft, { modelIdDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
			}

			ExternalHttpBridgeProvider.ID -> {
				SettingsRow(tr("settings.bridge.field.baseUrl")) {
					CompactTextField(baseUrlDraft, { baseUrlDraft = it; savedNotice = false }, Modifier.fillMaxWidth(), isMono = true)
				}
				MaskedSecretRow(
					label = tr("settings.bridge.field.token"),
					value = tokenDraft,
					visible = secretVisible,
					onValueChange = { tokenDraft = it; savedNotice = false },
					onToggleVisible = { secretVisible = !secretVisible },
				)
				SettingsRow(tr("settings.bridge.field.allowRemote")) {
					CompactCheckbox(allowRemoteDraft, { allowRemoteDraft = it; savedNotice = false }, label = tr("settings.bridge.field.allowRemoteHint"))
				}
			}
		}

		// Common profile fields: alpha handling & per-profile proxy
		SettingsRow(tr("settings.bridge.field.alphaMode")) {
			val options: List<AlphaHandlingMode?> = listOf(null) + AlphaHandlingMode.entries
			CompactDropdown(
				items = options,
				selectedItem = alphaModeDraft,
				onItemSelected = { alphaModeDraft = it; savedNotice = false },
				itemLabel = { mode -> mode?.name ?: tr("settings.bridge.field.alphaAuto") },
				modifier = Modifier.fillMaxWidth(),
			)
		}
		SettingsRow(tr("settings.bridge.field.profileProxy")) {
			CompactTextField(
				profileProxyDraft,
				{ profileProxyDraft = it; savedNotice = false },
				Modifier.fillMaxWidth(),
				placeholder = tr("settings.bridge.field.proxyPlaceholder"),
				isMono = true,
			)
		}

		// Action row: Test Connection + Save Profile
		Row(
			modifier = Modifier.fillMaxWidth().padding(start = SettingsLabelWidth, top = 4.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			CompactButton(
				text = tr(if (ui.testingConnection) "settings.bridge.testing" else "settings.bridge.testConnection"),
				onClick = { controller.testConnection(editingProfile.providerId, buildDraftConfig()) },
				enabled = !ui.testingConnection,
				height = 24.dp,
			)
			Spacer(Modifier.weight(1f))
			if (savedNotice) {
				Text(
					"✓ ${tr("settings.bridge.saved")}",
					style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
					color = colors.highlight,
				)
			}
			CompactButton(
				text = tr("settings.bridge.saveProfile"),
				onClick = {
					val updated = editingProfile.copy(
						name = nameDraft.trim().ifBlank { editingProfile.name },
						config = buildDraftConfig(),
					)
					controller.upsertProfile(updated, makeActive = editingProfile.id == profilesState.activeProfileId)
					savedNotice = true
				},
				isPrimary = true,
				height = 24.dp,
			)
		}

		ui.connectionStatus?.let { msg ->
			SettingsHint(msg, color = if (ui.connectionOk == true) colors.success else colors.error)
		}
		SettingsHint(tr("settings.bridge.credentialNotice", controller.configStore.filePath.toString()))
	}

	// 3. Global Network & Mirror preferences
	SettingsGroup(tr("settings.bridge.group.network")) {
		SettingsRow(tr("settings.bridge.field.globalProxy"), description = tr("settings.bridge.field.globalProxyHint")) {
			CompactTextField(
				globalProxyDraft,
				{ globalProxyDraft = it; networkSaved = false },
				Modifier.fillMaxWidth(),
				placeholder = tr("settings.bridge.field.proxyPlaceholder"),
				isMono = true,
			)
		}
		SettingsRow(tr("settings.bridge.field.mirrorPrefix"), description = tr("settings.bridge.field.mirrorPrefixHint")) {
			CompactTextField(
				globalMirrorDraft,
				{ globalMirrorDraft = it; networkSaved = false },
				Modifier.fillMaxWidth(),
				placeholder = "https://ghfast.top/https://github.com",
				isMono = true,
			)
		}
		Row(
			modifier = Modifier.fillMaxWidth().padding(start = SettingsLabelWidth, top = 2.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(8.dp),
		) {
			CompactButton(
				text = tr("settings.bridge.saveNetwork"),
				onClick = {
					controller.updateGlobalNetwork(globalProxyDraft, globalMirrorDraft)
					networkSaved = true
				},
				height = 24.dp,
			)
			if (networkSaved) {
				Text(
					"✓ ${tr("settings.bridge.saved")}",
					style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
					color = colors.highlight,
				)
			}
		}
	}
}

@Composable
private fun MaskedSecretRow(
	label: String,
	value: String,
	visible: Boolean,
	onValueChange: (String) -> Unit,
	onToggleVisible: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	SettingsRow(label) {
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
			if (visible || value.isEmpty()) {
				CompactTextField(
					value = value,
					onValueChange = { onValueChange(it.trim()) },
					placeholder = tr("settings.bridge.field.apiKeyPlaceholder"),
					isMono = true,
					modifier = Modifier.weight(1f),
				)
			} else {
				Text(
					text = "•".repeat(min(value.length, SECRET_MASK_MAX).coerceAtLeast(SECRET_MASK_MIN)),
					style = typography.monoSmall.copy(fontSize = 11.sp),
					color = colors.textPrimary,
					maxLines = 1,
					overflow = TextOverflow.Clip,
					modifier = Modifier.weight(1f)
						.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
						.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
						.padding(horizontal = 6.dp, vertical = 4.dp),
				)
			}
			CompactButton(
				text = tr(if (visible) "dialog.agent.token.hide" else "dialog.agent.token.show"),
				onClick = onToggleVisible,
				height = 24.dp,
			)
		}
	}
}

private fun JsonObject.strVal(key: String): String =
	this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

private fun formatArgsTemplate(el: JsonElement?): String {
	val arr = el as? JsonArray ?: return "[\"-i\", \"{input}\", \"-o\", \"{output}\", \"-s\", \"{scale}\"]"
	return arr.toString()
}

private fun parseArgsTemplateJson(raw: String): JsonElement {
	val trimmed = raw.trim()
	return runCatching { Json.parseToJsonElement(trimmed).jsonArray }
		.getOrElse {
			val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
			JsonArray(tokens.map(::JsonPrimitive))
		}
}
