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
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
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
import io.github.psd2live.application.assetbridge.AssetBridgeProfilesState
import io.github.psd2live.application.assetbridge.MattingMethod
import io.github.psd2live.application.assetbridge.ModelCatalog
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
 * ComfyUI endpoints, Alpha/Matting defaults, and global network/mirror preferences.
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

	val editingProfile = ui.activeProfile
	val pid = editingProfile.providerId
	val providerDisplayName = tr(TextureEnhanceController.providerDisplayNameKey(pid))
	val friendlyProfileLabel = TextureEnhanceController.friendlyProfileName(editingProfile, providerDisplayName)

	// Merged "+" create-new-profile dropdown menu state
	var addMenuExpanded by remember { mutableStateOf(false) }

	// Provider -> Model -> Alpha / Matting drafts
	val providerModels = remember(pid) { ModelCatalog.forProvider(pid) }
	val resolvedInitialModel = remember(editingProfile) {
		controller.activeModelDescriptor(editingProfile) ?: providerModels.firstOrNull()
	}

	var nameDraft by remember(editingProfile) { mutableStateOf(friendlyProfileLabel) }
	var selectedModelIdDraft by remember(editingProfile) {
		mutableStateOf(resolvedInitialModel?.modelId.orEmpty())
	}
	var customModelDraft by remember(editingProfile) {
		mutableStateOf(controller.customModelText(editingProfile))
	}
	var mattingMethodDraft by remember(editingProfile) {
		mutableStateOf(controller.activeMattingMethod(editingProfile))
	}
	var mattingComfyUrlDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config.strVal("mattingComfyUrl").ifBlank { ComfyUiProvider.DEFAULT_BASE_URL })
	}
	var mattingComfyWorkflowDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config.strVal("mattingComfyWorkflowJson"))
	}
	var mattingHttpUrlDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config.strVal("mattingHttpUrl"))
	}
	var mattingHttpTokenDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config.strVal("mattingHttpToken"))
	}
	var mattingHttpAllowRemoteDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config["mattingHttpAllowRemote"]?.jsonPrimitive?.booleanOrNull ?: false)
	}
	var mattingCliExeDraft by remember(editingProfile) {
		mutableStateOf(editingProfile.config.strVal("mattingCliExecutable"))
	}
	var mattingCliArgsDraft by remember(editingProfile) {
		mutableStateOf(
			(editingProfile.config["mattingCliArgsTemplate"] as? JsonArray)?.toString()
				?: "[\"-i\", \"{input}\", \"-o\", \"{output}\"]",
		)
	}
	var mattingTokenVisible by remember(editingProfile.id) { mutableStateOf(false) }

	// Provider connection drafts
	var baseUrlDraft by remember(editingProfile) { mutableStateOf(editingProfile.config.strVal("baseUrl")) }
	var apiKeyDraft by remember(editingProfile) { mutableStateOf(editingProfile.config.strVal("apiKey")) }
	var tokenDraft by remember(editingProfile) { mutableStateOf(editingProfile.config.strVal("token")) }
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
			editingProfile.config.strVal("protocolFlavor")
				.ifBlank { editingProfile.config.strVal("endpointMode") }
				.ifBlank { editingProfile.config.strVal("modelMode") },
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
	var secretVisible by remember(editingProfile.id) { mutableStateOf(false) }
	var savedNotice by remember(editingProfile.id) { mutableStateOf(false) }

	// Global network settings draft
	var globalProxyDraft by remember(profilesState.httpProxy) { mutableStateOf(profilesState.httpProxy.orEmpty()) }
	var globalMirrorDraft by remember(profilesState.customMirrorPrefix) { mutableStateOf(profilesState.customMirrorPrefix.orEmpty()) }
	var networkSaved by remember(profilesState) { mutableStateOf(false) }

	val selectedModelDesc = providerModels.firstOrNull { it.modelId == selectedModelIdDraft }
		?: resolvedInitialModel
		?: providerModels.firstOrNull()
	val availableMattingMethods = remember(selectedModelDesc) { ModelCatalog.availableMattingMethods(selectedModelDesc) }
	val effectiveMattingDraft = mattingMethodDraft.takeIf { it in availableMattingMethods }
		?: selectedModelDesc?.defaultMattingMethod
		?: MattingMethod.ALPHA_SPLIT_BLEED

	fun buildDraftConfig(): JsonObject {
		val updates = LinkedHashMap<String, JsonElement?>()
		val effectiveModelId = if (selectedModelDesc?.isCustomEntry == true && customModelDraft.trim().isNotEmpty()) {
			customModelDraft.trim()
		} else {
			selectedModelDesc?.modelId ?: selectedModelIdDraft
		}

		when (pid) {
			BuiltInNcnnProvider.ID -> {
				val modelId = selectedModelDesc?.modelId ?: "realesrgan-x4plus-anime"
				val manifestModel = controller.installer.manifest.models.firstOrNull { it.id == modelId }
				val runtimeId = selectedModelDesc?.runtimeId ?: manifestModel?.runtimeId ?: BuiltInNcnnProvider.DEFAULT_RUNTIME_ID
				updates["runtimeId"] = JsonPrimitive(runtimeId)
				updates["modelId"] = JsonPrimitive(modelId)
				updates["modelName"] = JsonPrimitive(manifestModel?.modelName ?: modelId)
				updates["tileSize"] = JsonPrimitive(tileSizeDraft.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0)
				updates["executablePath"] = executableDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
			}
			ComfyUiProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { ComfyUiProvider.DEFAULT_BASE_URL })
				updates["modelId"] = JsonPrimitive(selectedModelDesc?.modelId ?: "seedvr2")
				if (selectedModelDesc?.isCustomEntry == true) {
					updates["upscaleModel"] = customModelDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				}
			}
			GeminiNanoBananaProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { GeminiNanoBananaProvider.DEFAULT_BASE_URL })
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["modelId"] = JsonPrimitive(effectiveModelId.ifBlank { GeminiNanoBananaProvider.DEFAULT_MODEL_ID })
				updates["endpointMode"] = JsonPrimitive(modeDraft.ifBlank { GeminiNanoBananaProvider.MODE_INTERACTIONS })
				updates["authMode"] = JsonPrimitive(authModeDraft.ifBlank { GeminiNanoBananaProvider.AUTH_X_GOOG })
			}
			OpenAiCompatProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { OpenAiCompatProvider.DEFAULT_BASE_URL })
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["modelId"] = JsonPrimitive(effectiveModelId.ifBlank { OpenAiCompatProvider.DEFAULT_MODEL_ID })
				updates["protocolFlavor"] = JsonPrimitive(modeDraft.ifBlank { OpenAiCompatProvider.FLAVOR_IMAGES_EDITS })
				updates["transparentBackground"] = JsonPrimitive(transparentBgDraft)
			}
			DashScopeProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { DashScopeProvider.CN_BASE_URL })
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				val resolvedId = selectedModelDesc?.modelId ?: "wanx2.1-imageedit"
				updates["modelId"] = JsonPrimitive(resolvedId)
				updates["modelMode"] = JsonPrimitive(TextureEnhanceController.dashScopeModeForModelId(resolvedId))
			}
			VolcengineArkProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { VolcengineArkProvider.CN_BASE_URL })
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["modelId"] = JsonPrimitive(effectiveModelId.ifBlank { VolcengineArkProvider.DEFAULT_MODEL_ID })
			}
			ServerlessQueueProvider.ID -> {
				updates["submitUrl"] = submitUrlDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["statusUrlTemplate"] = statusUrlDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["apiKey"] = apiKeyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["modelId"] = effectiveModelId.takeIf { it.isNotBlank() }?.let(::JsonPrimitive)
			}
			GenericCliProvider.ID -> {
				updates["executable"] = executableDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["modelId"] = JsonPrimitive(selectedModelDesc?.modelId ?: "custom_cli")
				updates["model"] = customModelDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["argsTemplate"] = parseArgsTemplateJson(argsTemplateDraft)
			}
			ExternalHttpBridgeProvider.ID -> {
				updates["baseUrl"] = JsonPrimitive(baseUrlDraft.trim().ifBlank { ExternalHttpBridgeProvider.DEFAULT_BASE_URL })
				updates["token"] = tokenDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["allowRemote"] = JsonPrimitive(allowRemoteDraft)
				updates["modelId"] = effectiveModelId.takeIf { it.isNotBlank() }?.let(::JsonPrimitive)
			}
		}

		// Explicit RGBA & Matting fields
		updates["mattingMethod"] = JsonPrimitive(effectiveMattingDraft.id)
		updates["alphaMode"] = JsonPrimitive(effectiveMattingDraft.toPrimaryAlphaHandlingMode().name)
		when (effectiveMattingDraft) {
			MattingMethod.EXTERNAL_COMFY_BIREFNET,
			MattingMethod.EXTERNAL_COMFY_RMBG2 -> {
				updates["mattingComfyUrl"] = mattingComfyUrlDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["mattingComfyWorkflowJson"] = mattingComfyWorkflowDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
			}
			MattingMethod.EXTERNAL_HTTP_MATTING -> {
				updates["mattingHttpUrl"] = mattingHttpUrlDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["mattingHttpToken"] = mattingHttpTokenDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["mattingHttpAllowRemote"] = JsonPrimitive(mattingHttpAllowRemoteDraft)
			}
			MattingMethod.EXTERNAL_CLI_MATTING -> {
				updates["mattingCliExecutable"] = mattingCliExeDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
				updates["mattingCliArgsTemplate"] = parseArgsTemplateJson(mattingCliArgsDraft)
			}
			else -> Unit
		}

		updates["httpProxy"] = profileProxyDraft.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
		return TextureEnhanceController.mergeConfig(editingProfile.config, updates)
	}

	SettingsSectionDescription(tr("settings.bridge.desc"))

	// 1. Merged single compact Profile bar (dropdown edits & activates immediately + inline "+" + Delete)
	SettingsGroup(tr("settings.bridge.group.profiles")) {
		SettingsRow(tr("settings.bridge.profileSelect")) {
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
				CompactDropdown(
					items = profiles,
					selectedItem = editingProfile,
					onItemSelected = { selected ->
						controller.selectProfile(selected.id)
						savedNotice = false
					},
					itemLabel = { p ->
						val typeLabel = tr(TextureEnhanceController.providerDisplayNameKey(p.providerId))
						val name = TextureEnhanceController.friendlyProfileName(p, typeLabel)
						if (name.equals(typeLabel, ignoreCase = true)) name else "$name · $typeLabel"
					},
					modifier = Modifier.weight(1f),
					menuMaxHeight = 260.dp,
				)
				Box {
					CompactButton(
						text = "+",
						onClick = { addMenuExpanded = true },
						height = 24.dp,
					)
					DropdownMenu(
						expanded = addMenuExpanded,
						onDismissRequest = { addMenuExpanded = false },
						modifier = Modifier
							.background(colors.panelElevated)
							.border(1.dp, colors.border, RoundedCornerShape(Corners.Control)),
					) {
						allProviders.forEach { prov ->
							val provLabel = tr(TextureEnhanceController.providerDisplayNameKey(prov.id))
							DropdownMenuItem(
								onClick = {
									addMenuExpanded = false
									val existingCount = profiles.count { it.providerId == prov.id }
									val newName = if (existingCount == 0) provLabel else "$provLabel #${existingCount + 1}"
									controller.createProfileForProvider(prov.id, newName, makeActive = true)
									savedNotice = false
								},
							) {
								Text(
									text = provLabel,
									style = typography.body.copy(fontSize = 11.5.sp),
									color = colors.textPrimary,
								)
							}
						}
					}
				}
				CompactButton(
					text = tr("settings.bridge.deleteProfile"),
					onClick = {
						controller.deleteProfile(editingProfile.id)
						savedNotice = false
					},
					enabled = profiles.size > 1 && editingProfile.id != AssetBridgeProfilesState.DEFAULT_BUILTIN_PROFILE_ID,
					height = 24.dp,
				)
			}
		}
	}

	// 2. Selected Profile configuration editor (Provider -> Model -> Alpha / Matting)
	SettingsGroup(title = tr("settings.bridge.group.editor", friendlyProfileLabel)) {
		SettingsRow(tr("settings.bridge.field.name")) {
			CompactTextField(nameDraft, { nameDraft = it; savedNotice = false }, Modifier.fillMaxWidth())
		}

		// Provider switcher (uses ensureProfileForProvider so any provider works immediately)
		SettingsRow(tr("settings.bridge.field.provider")) {
			val selectedProv = allProviders.firstOrNull { it.id == pid } ?: allProviders.first()
			CompactDropdown(
				items = allProviders,
				selectedItem = selectedProv,
				onItemSelected = { prov ->
					if (prov.id != pid) {
						controller.selectProvider(prov.id)
						savedNotice = false
					}
				},
				itemLabel = { tr(TextureEnhanceController.providerDisplayNameKey(it.id)) },
				modifier = Modifier.fillMaxWidth(),
				menuMaxHeight = 260.dp,
			)
		}

		// Curated Model picker driven by ModelCatalog + 1-line description
		if (selectedModelDesc != null && providerModels.isNotEmpty()) {
			SettingsRow(
				label = tr("enhance.model.label"),
				description = tr(selectedModelDesc.descriptionKey),
			) {
				CompactDropdown(
					items = providerModels,
					selectedItem = selectedModelDesc,
					onItemSelected = { model ->
						selectedModelIdDraft = model.modelId
						if (!mattingMethodDraft.isExternal) {
							mattingMethodDraft = model.defaultMattingMethod
						}
						savedNotice = false
					},
					itemLabel = { tr(it.displayNameKey) },
					modifier = Modifier.fillMaxWidth(),
					menuMaxHeight = 260.dp,
				)
			}
			if (selectedModelDesc.isCustomEntry) {
				SettingsRow(tr("enhance.model.customInput")) {
					CompactTextField(
						value = customModelDraft,
						onValueChange = { customModelDraft = it; savedNotice = false },
						placeholder = tr("enhance.model.customPlaceholder"),
						isMono = true,
						modifier = Modifier.fillMaxWidth(),
					)
				}
			}
		}

		// Explicit RGBA capability & Matting model selector
		val supportsRgba = selectedModelDesc?.supportsNativeRgba ?: false
		val recommendedMatting = selectedModelDesc?.defaultMattingMethod ?: MattingMethod.ALPHA_SPLIT_BLEED
		SettingsRow(
			label = tr("enhance.matting.label"),
			description = tr(effectiveMattingDraft.descriptionKey),
		) {
			Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
				Row(
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(6.dp),
				) {
					Box(
						Modifier
							.size(6.dp)
							.clip(CircleShape)
							.background(if (supportsRgba) colors.highlight else colors.warning),
					)
					Text(
						text = tr(if (supportsRgba) "enhance.matting.nativeRgbaYes" else "enhance.matting.nativeRgbaNo"),
						style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
						color = if (supportsRgba) colors.highlight else colors.textMuted,
					)
				}
				CompactDropdown(
					items = availableMattingMethods,
					selectedItem = effectiveMattingDraft,
					onItemSelected = { mattingMethodDraft = it; savedNotice = false },
					itemLabel = { m ->
						val label = tr(m.displayNameKey)
						if (m == recommendedMatting) "$label [${tr("enhance.matting.recommended")}]" else label
					},
					modifier = Modifier.fillMaxWidth(),
					menuMaxHeight = 240.dp,
				)
			}
		}

		// Dynamic external matting fields (1-2 fields only when an external matting model is selected)
		when (effectiveMattingDraft) {
			MattingMethod.EXTERNAL_COMFY_BIREFNET,
			MattingMethod.EXTERNAL_COMFY_RMBG2 -> {
				SettingsRow(tr("enhance.matting.field.comfyUrl")) {
					CompactTextField(
						value = mattingComfyUrlDraft,
						onValueChange = { mattingComfyUrlDraft = it; savedNotice = false },
						placeholder = ComfyUiProvider.DEFAULT_BASE_URL,
						isMono = true,
						modifier = Modifier.fillMaxWidth(),
					)
				}
				SettingsRow(
					label = tr("enhance.matting.field.comfyWorkflow"),
					description = tr("enhance.matting.field.comfyWorkflowHint"),
				) {
					CompactTextField(
						value = mattingComfyWorkflowDraft,
						onValueChange = { mattingComfyWorkflowDraft = it; savedNotice = false },
						isMono = true,
						modifier = Modifier.fillMaxWidth(),
					)
				}
			}

			MattingMethod.EXTERNAL_HTTP_MATTING -> {
				SettingsRow(tr("enhance.matting.field.httpUrl")) {
					CompactTextField(
						value = mattingHttpUrlDraft,
						onValueChange = { mattingHttpUrlDraft = it; savedNotice = false },
						placeholder = "http://127.0.0.1:8090/matting",
						isMono = true,
						modifier = Modifier.fillMaxWidth(),
					)
				}
				MaskedSecretRow(
					label = tr("enhance.matting.field.httpToken"),
					value = mattingHttpTokenDraft,
					visible = mattingTokenVisible,
					onValueChange = { mattingHttpTokenDraft = it; savedNotice = false },
					onToggleVisible = { mattingTokenVisible = !mattingTokenVisible },
				)
				SettingsRow(tr("enhance.matting.field.httpAllowRemote")) {
					CompactCheckbox(
						checked = mattingHttpAllowRemoteDraft,
						onCheckedChange = { mattingHttpAllowRemoteDraft = it; savedNotice = false },
						label = tr("settings.bridge.field.allowRemoteHint"),
					)
				}
			}

			MattingMethod.EXTERNAL_CLI_MATTING -> {
				SettingsRow(tr("enhance.matting.field.cliExe")) {
					CompactTextField(
						value = mattingCliExeDraft,
						onValueChange = { mattingCliExeDraft = it; savedNotice = false },
						isMono = true,
						modifier = Modifier.fillMaxWidth(),
					)
				}
				SettingsRow(tr("enhance.matting.field.cliArgs")) {
					CompactTextField(
						value = mattingCliArgsDraft,
						onValueChange = { mattingCliArgsDraft = it; savedNotice = false },
						isMono = true,
						modifier = Modifier.fillMaxWidth(),
					)
				}
			}

			else -> Unit
		}

		// Provider-specific connection parameters
		when (pid) {
			BuiltInNcnnProvider.ID -> {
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
						name = nameDraft.trim().ifBlank { friendlyProfileLabel },
						config = buildDraftConfig(),
					)
					controller.upsertProfile(updated, makeActive = true)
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
