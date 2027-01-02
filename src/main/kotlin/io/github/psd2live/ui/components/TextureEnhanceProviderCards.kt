/**
 * Provider, model, alpha/matting, and external matting configuration cards rendered inside the
 * texture enhance configuration stage.
 */
package io.github.psd2live.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.assetbridge.AssetBridgeProfile
import io.github.psd2live.application.assetbridge.BridgeModelDescriptor
import io.github.psd2live.application.assetbridge.ImageBridgeProvider
import io.github.psd2live.application.assetbridge.MattingMethod
import io.github.psd2live.application.assetbridge.ModelCatalog
import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.ExternalHttpBridgeProvider
import io.github.psd2live.application.assetbridge.providers.GenericCliProvider
import io.github.psd2live.application.assetbridge.providers.ServerlessQueueProvider
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.TextureEnhanceController
import io.github.psd2live.ui.state.TextureEnhanceUiState
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.views.InspectorSectionBox
import io.github.psd2live.ui.views.LocalAwtWindow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.math.roundToInt

private val CLI_ARGS_SPLIT_REGEX = Regex("\\s+")

@Composable
internal fun LocalUpscalerSetupCard(
	ui: TextureEnhanceUiState,
	activeModel: BridgeModelDescriptor?,
	controller: TextureEnhanceController,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val window = LocalAwtWindow.current
	val (_, artifact) = controller.activeBuiltinArtifact()
	val catalogModels = remember { ModelCatalog.forProvider(BuiltInNcnnProvider.ID) }
	val selectedModel = activeModel ?: catalogModels.firstOrNull()
	val manifestModel = selectedModel?.let { sel -> controller.installer.manifest.models.firstOrNull { it.id == sel.modelId } }
	val denoiseLevel = ui.activeProfile.config["denoiseLevel"]?.jsonPrimitive?.intOrNull ?: 0
	val approxMb = ((artifact?.estimatedBytes ?: artifact?.bytes?.takeIf { it > 0L } ?: 45_000_000L) / (1024.0 * 1024.0))
		.roundToInt()
		.coerceAtLeast(1)

	var showAdvancedDownload by remember { mutableStateOf(false) }

	InspectorSectionBox(tr("enhance.local.cardTitle")) {
		// 1-line friendly hardware summary
		val hw = ui.hardwareProfile
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.clip(RoundedCornerShape(Corners.Control))
				.background(colors.inputBackground.copy(alpha = 0.65f))
				.border(1.dp, colors.divider, RoundedCornerShape(Corners.Control))
				.padding(horizontal = 7.dp, vertical = 5.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			if (ui.detectingHardware && hw == null) {
				Text(
					text = tr("enhance.local.hwDetecting"),
					style = typography.caption.copy(fontSize = 10.sp),
					color = colors.textMuted,
					modifier = Modifier.weight(1f),
				)
			} else if (hw != null) {
				val vramSuffix = if (hw.vramMb >= 1024) " (${String.format("%.1f GB", hw.vramMb / 1024.0)})"
				else if (hw.vramMb > 0) " (${hw.vramMb} MB)" else ""
				val recDesc = ModelCatalog.find(BuiltInNcnnProvider.ID, hw.recommendedModelId)
				val recName = recDesc?.let { tr(it.displayNameKey) } ?: hw.recommendedModelId
				Text(
					text = tr("enhance.local.hwSummary", "${hw.gpuName}$vramSuffix", hw.cpuCores, recName),
					style = typography.caption.copy(fontSize = 10.sp, lineHeight = 13.sp),
					color = colors.textPrimary,
					maxLines = 2,
					overflow = TextOverflow.Ellipsis,
					modifier = Modifier.weight(1f),
				)
				if (selectedModel != null && !selectedModel.modelId.equals(hw.recommendedModelId, ignoreCase = true)) {
					CompactButton(
						text = tr("enhance.local.useRecommended"),
						onClick = { controller.selectModel(hw.recommendedModelId) },
						height = 20.dp,
					)
				}
			}
		}

		// Model picker (curated local models) + 1-line description
		if (selectedModel != null && catalogModels.isNotEmpty()) {
			CompactFormRow(label = tr("enhance.model.label"), labelWidth = 68.dp, labelAlign = TextAlign.Start) {
				CompactDropdown(
					items = catalogModels,
					selectedItem = selectedModel,
					onItemSelected = { controller.selectModel(it.modelId) },
					itemLabel = { tr(it.displayNameKey) },
					modifier = Modifier.weight(1f),
					menuMaxHeight = 260.dp,
				)
			}
			Text(
				text = tr(selectedModel.descriptionKey),
				style = typography.caption.copy(fontSize = 10.sp, lineHeight = 13.sp),
				color = colors.textMuted,
			)

			if (selectedModel.supportsDenoise) {
				val levels = manifestModel?.supportedDenoiseLevels?.takeIf { it.isNotEmpty() } ?: listOf(-1, 0, 1, 2, 3)
				CompactFormRow(label = tr("enhance.ncnn.denoise"), labelWidth = 68.dp, labelAlign = TextAlign.Start) {
					Row(
						modifier = Modifier.weight(1f),
						horizontalArrangement = Arrangement.spacedBy(3.dp),
					) {
						for (lvl in levels) {
							CompactToggleChip(
								text = if (lvl == -1) tr("enhance.ncnn.denoiseConservative") else lvl.toString(),
								selected = denoiseLevel == lvl,
								onToggle = { controller.setBuiltinDenoiseLevel(lvl) },
								showCheckWhenSelected = false,
								modifier = Modifier.weight(1f),
							)
						}
					}
				}
			}
		}

		// Readiness status or beginner 1-click auto-setup
		if (ui.runtimeInstalled) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.SpaceBetween,
			) {
				Text(
					text = tr("enhance.ncnn.statusReady", selectedModel?.let { tr(it.displayNameKey) }.orEmpty()),
					style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
					color = colors.success,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
					modifier = Modifier.weight(1f),
				)
				Text(
					text = "MIT / BSD-3",
					style = typography.monoSmall.copy(fontSize = 9.5.sp),
					color = colors.textMuted,
				)
			}
		} else {
			Divider(color = colors.divider, thickness = 0.5.dp, modifier = Modifier.padding(vertical = 2.dp))
			if (ui.runtimeInstalling) {
				RichInstallProgressPanel(
					progress = ui.runtimeInstallProgress,
					status = ui.runtimeInstallStatus,
					detail = ui.runtimeInstallDetail,
					onCancel = { controller.cancelInstall() },
				)
			} else {
				// Single prominent 1-click beginner install CTA
				CompactButton(
					text = tr("enhance.local.installAutoBtn", approxMb),
					onClick = { controller.installActiveRuntime(customMirrorOverride = "") },
					isPrimary = true,
					height = 28.dp,
					modifier = Modifier.fillMaxWidth(),
				)

				// Collapsed advanced download options (manual mirror + offline ZIP; zero SHA-256)
				Row(
					modifier = Modifier
						.fillMaxWidth()
						.handCursor()
						.clickable { showAdvancedDownload = !showAdvancedDownload }
						.padding(vertical = 2.dp),
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(4.dp),
				) {
					Text(
						text = "${tr("enhance.local.advancedDownload")} ${if (showAdvancedDownload) "▾" else "▸"}",
						style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
						color = colors.textMuted,
					)
				}

				if (showAdvancedDownload) {
					EnhanceSubCard(spacing = 6.dp) {
						val mirrors = remember(controller.installer.manifest.mirrors, ui.profilesState.customMirrorPrefix) {
							buildList {
								ui.profilesState.customMirrorPrefix?.takeIf { it.isNotBlank() }?.let(::add)
								controller.installer.manifest.mirrors.forEach { if (it !in this) add(it) }
							}
						}
						if (mirrors.isNotEmpty()) {
							CompactDropdownRow(
								label = tr("enhance.ncnn.mirror"),
								options = mirrors,
								selected = ui.selectedMirror.takeIf { it in mirrors } ?: mirrors.first(),
								onSelected = { controller.setSelectedMirror(it) },
								itemLabel = { it.removePrefix("https://").removePrefix("http://") },
								labelWidth = 56.dp,
								labelAlign = TextAlign.Start,
							)
						}
						Row(
							modifier = Modifier.fillMaxWidth(),
							horizontalArrangement = Arrangement.spacedBy(6.dp),
						) {
							CompactButton(
								text = tr("enhance.ncnn.importOfflineZip"),
								onClick = {
									NativeFilePicker.chooseZipFile(window, tr("enhance.ncnn.importOfflineZip"))?.let { path ->
										controller.importOfflineRuntimeZip(Path.of(path))
									}
								},
								height = 22.dp,
								modifier = Modifier.weight(1f),
							)
						}
					}
				}
			}

			ui.runtimeInstallError?.let { err ->
				Text(
					text = err,
					style = typography.caption.copy(fontSize = 10.sp, lineHeight = 13.sp),
					color = colors.error,
				)
			}
		}
	}
}

@Composable
internal fun ExternalProviderModelCard(
	ui: TextureEnhanceUiState,
	profile: AssetBridgeProfile,
	provider: ImageBridgeProvider?,
	activeModel: BridgeModelDescriptor?,
	validationErrors: List<String>,
	controller: TextureEnhanceController,
	onOpenSettings: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val pid = profile.providerId
	val providerModels = remember(pid) { ModelCatalog.forProvider(pid) }
	val selectedModel = activeModel ?: providerModels.firstOrNull()

	var customModelDraft by remember(profile.id, profile.config) {
		mutableStateOf(controller.customModelText(profile))
	}
	var baseUrl by remember(profile.id, profile.config) {
		mutableStateOf(
			profile.config["baseUrl"]?.jsonPrimitive?.contentOrNull
				?: profile.config["submitUrl"]?.jsonPrimitive?.contentOrNull
				?: profile.config["executable"]?.jsonPrimitive?.contentOrNull
				?: "",
		)
	}
	var secretValue by remember(profile.id, profile.config) {
		mutableStateOf(
			profile.config["apiKey"]?.jsonPrimitive?.contentOrNull
				?: profile.config["token"]?.jsonPrimitive?.contentOrNull
				?: "",
		)
	}
	var revealSecret by remember(profile.id) { mutableStateOf(false) }

	val isCli = pid == GenericCliProvider.ID
	val isComfy = pid == ComfyUiProvider.ID
	val isExternalHttp = pid == ExternalHttpBridgeProvider.ID
	val isServerless = pid == ServerlessQueueProvider.ID
	val needsSecret = !isCli && !isComfy
	val friendlyName = TextureEnhanceController.friendlyProfileName(profile, tr(TextureEnhanceController.providerDisplayNameKey(pid)))

	InspectorSectionBox(tr("enhance.quickConfig.title", friendlyName)) {
		// Curated model picker + 1-line description
		if (selectedModel != null && providerModels.isNotEmpty()) {
			CompactFormRow(label = tr("enhance.model.label"), labelWidth = 76.dp, labelAlign = TextAlign.Start) {
				CompactDropdown(
					items = providerModels,
					selectedItem = selectedModel,
					onItemSelected = { controller.selectModel(it.modelId) },
					itemLabel = { tr(it.displayNameKey) },
					modifier = Modifier.weight(1f),
					menuMaxHeight = 240.dp,
				)
			}
			Text(
				text = tr(selectedModel.descriptionKey),
				style = typography.caption.copy(fontSize = 10.sp, lineHeight = 13.sp),
				color = colors.textMuted,
			)
			if (selectedModel.isCustomEntry) {
				CompactFormRow(label = tr("enhance.model.customInput"), labelWidth = 76.dp, labelAlign = TextAlign.Start) {
					CompactTextField(
						value = customModelDraft,
						onValueChange = {
							customModelDraft = it
							controller.setCustomModelName(it)
						},
						placeholder = tr("enhance.model.customPlaceholder"),
						isMono = true,
						modifier = Modifier.weight(1f),
					)
				}
			}
		}

		CompactFormRow(
			label = tr(
				when {
					isCli -> "settings.bridge.field.executable"
					isServerless -> "settings.bridge.field.submitUrl"
					else -> "settings.bridge.field.baseUrl"
				},
			),
			labelWidth = 76.dp,
			labelAlign = TextAlign.Start,
		) {
			CompactTextField(
				value = baseUrl,
				onValueChange = { baseUrl = it },
				isMono = true,
				modifier = Modifier.weight(1f),
			)
		}

		if (needsSecret) {
			EnhanceSecretFieldRow(
				label = tr(if (isExternalHttp) "settings.bridge.field.token" else "settings.bridge.field.apiKey"),
				labelWidth = 76.dp,
				value = secretValue,
				revealed = revealSecret,
				onToggleReveal = { revealSecret = !revealSecret },
				onValueChange = { secretValue = it },
			)
		}

		val buildQuickConfig = {
			val updates = LinkedHashMap<String, JsonElement?>()
			val urlKey = when {
				isCli -> "executable"
				isServerless -> "submitUrl"
				else -> "baseUrl"
			}
			updates[urlKey] = baseUrl.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
			if (needsSecret) {
				val secretKey = if (isExternalHttp) "token" else "apiKey"
				updates[secretKey] = secretValue.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
			}
			TextureEnhanceController.mergeConfig(profile.config, updates)
		}

		Row(
			modifier = Modifier.fillMaxWidth(),
			horizontalArrangement = Arrangement.spacedBy(6.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			CompactButton(
				text = tr("settings.bridge.saveProfile"),
				onClick = {
					controller.upsertProfile(profile.copy(config = buildQuickConfig()), makeActive = true)
				},
				height = 22.dp,
			)
			CompactButton(
				text = tr(if (ui.testingConnection) "settings.bridge.testing" else "settings.bridge.testConnection"),
				onClick = {
					val cfg = buildQuickConfig()
					controller.upsertProfile(profile.copy(config = cfg), makeActive = true)
					controller.testConnection(pid, cfg)
				},
				enabled = !ui.testingConnection,
				height = 22.dp,
			)
			Spacer(Modifier.weight(1f))
			Text(
				text = tr("enhance.quickConfig.fullSettings"),
				style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
				color = colors.accent,
				modifier = Modifier.handCursor().clickable(onClick = onOpenSettings),
			)
		}

		if (ui.connectionStatus != null) {
			Text(
				text = ui.connectionStatus,
				style = typography.caption.copy(fontSize = 10.sp),
				color = if (ui.connectionOk == true) colors.success else colors.error,
			)
		} else if (validationErrors.isNotEmpty()) {
			Text(
				text = validationErrors.first(),
				style = typography.caption.copy(fontSize = 10.sp),
				color = colors.warning,
			)
		} else if (provider?.isLocal == false) {
			Text(
				text = tr("enhance.privacy.cloudNotice"),
				style = typography.caption.copy(fontSize = 10.sp, lineHeight = 13.sp),
				color = colors.textMuted,
			)
		}
	}
}

@Composable
internal fun AlphaAndMattingSection(
	profile: AssetBridgeProfile,
	activeModel: BridgeModelDescriptor?,
	activeMatting: MattingMethod,
	controller: TextureEnhanceController,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val supportsRgba = activeModel?.supportsNativeRgba ?: false
	val methods = remember(activeModel) { ModelCatalog.availableMattingMethods(activeModel) }
	val recommendedMethod = activeModel?.defaultMattingMethod ?: MattingMethod.ALPHA_SPLIT_BLEED

	InspectorSectionBox(tr("enhance.matting.sectionTitle")) {
		// Clear native RGBA capability status line
		Text(
			text = tr(if (supportsRgba) "enhance.matting.nativeRgbaYes" else "enhance.matting.nativeRgbaNo"),
			style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
			color = if (supportsRgba) colors.highlight else colors.warning,
		)

		// Matting method picker
		CompactFormRow(label = tr("enhance.matting.label"), labelWidth = 84.dp, labelAlign = TextAlign.Start) {
			CompactDropdown(
				items = methods,
				selectedItem = activeMatting.takeIf { it in methods } ?: methods.first(),
				onItemSelected = { controller.setMattingMethod(it) },
				itemLabel = { m ->
					val base = tr(m.displayNameKey)
					if (m == recommendedMethod) "$base [${tr("enhance.matting.recommended")}]" else base
				},
				modifier = Modifier.weight(1f),
				menuMaxHeight = 240.dp,
			)
		}

		Text(
			text = tr(activeMatting.descriptionKey),
			style = typography.caption.copy(fontSize = 10.sp, lineHeight = 13.sp),
			color = colors.textMuted,
		)

		// Dynamic external matting fields (only shown when an external matting model is chosen)
		if (activeMatting.isExternal) {
			ExternalMattingFields(
				profile = profile,
				method = activeMatting,
				onUpdate = { controller.updateMattingConfig(it) },
			)
		}
	}
}

@Composable
internal fun ExternalMattingFields(
	profile: AssetBridgeProfile,
	method: MattingMethod,
	onUpdate: (Map<String, JsonElement?>) -> Unit,
) {
	var comfyUrl by remember(profile.id, profile.config) {
		mutableStateOf(profile.config["mattingComfyUrl"]?.jsonPrimitive?.contentOrNull ?: ComfyUiProvider.DEFAULT_BASE_URL)
	}
	var comfyWorkflow by remember(profile.id, profile.config) {
		mutableStateOf(profile.config["mattingComfyWorkflowJson"]?.jsonPrimitive?.contentOrNull.orEmpty())
	}
	var httpUrl by remember(profile.id, profile.config) {
		mutableStateOf(profile.config["mattingHttpUrl"]?.jsonPrimitive?.contentOrNull.orEmpty())
	}
	var httpToken by remember(profile.id, profile.config) {
		mutableStateOf(profile.config["mattingHttpToken"]?.jsonPrimitive?.contentOrNull.orEmpty())
	}
	var httpAllowRemote by remember(profile.id, profile.config) {
		mutableStateOf(profile.config["mattingHttpAllowRemote"]?.jsonPrimitive?.booleanOrNull ?: false)
	}
	var showToken by remember(profile.id) { mutableStateOf(false) }
	var cliExe by remember(profile.id, profile.config) {
		mutableStateOf(profile.config["mattingCliExecutable"]?.jsonPrimitive?.contentOrNull.orEmpty())
	}
	var cliArgs by remember(profile.id, profile.config) {
		mutableStateOf(
			(profile.config["mattingCliArgsTemplate"] as? JsonArray)?.toString()
				?: "[\"-i\", \"{input}\", \"-o\", \"{output}\"]",
		)
	}

	EnhanceSubCard {
		when (method) {
			MattingMethod.EXTERNAL_COMFY_BIREFNET,
			MattingMethod.EXTERNAL_COMFY_RMBG2 -> {
				CompactFormRow(label = tr("enhance.matting.field.comfyUrl"), labelWidth = 80.dp, labelAlign = TextAlign.Start) {
					CompactTextField(
						value = comfyUrl,
						onValueChange = {
							comfyUrl = it
							onUpdate(mapOf("mattingComfyUrl" to it.trim().takeIf { s -> s.isNotEmpty() }?.let(::JsonPrimitive)))
						},
						placeholder = ComfyUiProvider.DEFAULT_BASE_URL,
						isMono = true,
						modifier = Modifier.weight(1f),
					)
				}
				CompactFormRow(label = tr("enhance.matting.field.comfyWorkflow"), labelWidth = 80.dp, labelAlign = TextAlign.Start) {
					CompactTextField(
						value = comfyWorkflow,
						onValueChange = {
							comfyWorkflow = it
							onUpdate(mapOf("mattingComfyWorkflowJson" to it.trim().takeIf { s -> s.isNotEmpty() }?.let(::JsonPrimitive)))
						},
						placeholder = tr("enhance.matting.field.comfyWorkflowHint"),
						isMono = true,
						modifier = Modifier.weight(1f),
					)
				}
			}

			MattingMethod.EXTERNAL_HTTP_MATTING -> {
				CompactFormRow(label = tr("enhance.matting.field.httpUrl"), labelWidth = 80.dp, labelAlign = TextAlign.Start) {
					CompactTextField(
						value = httpUrl,
						onValueChange = {
							httpUrl = it
							onUpdate(mapOf("mattingHttpUrl" to it.trim().takeIf { s -> s.isNotEmpty() }?.let(::JsonPrimitive)))
						},
						placeholder = "http://127.0.0.1:8090/matting",
						isMono = true,
						modifier = Modifier.weight(1f),
					)
				}
				EnhanceSecretFieldRow(
					label = tr("enhance.matting.field.httpToken"),
					labelWidth = 80.dp,
					value = httpToken,
					revealed = showToken,
					onToggleReveal = { showToken = !showToken },
					onValueChange = { clean ->
						httpToken = clean
						onUpdate(mapOf("mattingHttpToken" to clean.takeIf { s -> s.isNotEmpty() }?.let(::JsonPrimitive)))
					},
					maxMaskDots = 18,
					toggleHeight = 20.dp,
					labelFontSizeSp = 10f,
				)
				CompactCheckbox(
					checked = httpAllowRemote,
					onCheckedChange = {
						httpAllowRemote = it
						onUpdate(mapOf("mattingHttpAllowRemote" to JsonPrimitive(it)))
					},
					label = tr("enhance.matting.field.httpAllowRemote"),
				)
			}

			MattingMethod.EXTERNAL_CLI_MATTING -> {
				CompactFormRow(label = tr("enhance.matting.field.cliExe"), labelWidth = 80.dp, labelAlign = TextAlign.Start) {
					CompactTextField(
						value = cliExe,
						onValueChange = {
							cliExe = it
							onUpdate(mapOf("mattingCliExecutable" to it.trim().takeIf { s -> s.isNotEmpty() }?.let(::JsonPrimitive)))
						},
						isMono = true,
						modifier = Modifier.weight(1f),
					)
				}
				CompactFormRow(label = tr("enhance.matting.field.cliArgs"), labelWidth = 80.dp, labelAlign = TextAlign.Start) {
					CompactTextField(
						value = cliArgs,
						onValueChange = { raw ->
							cliArgs = raw
							onUpdate(mapOf("mattingCliArgsTemplate" to parseCliArgsTemplate(raw)))
						},
						isMono = true,
						modifier = Modifier.weight(1f),
					)
				}
			}

			else -> Unit
		}
	}
}

private fun parseCliArgsTemplate(raw: String): JsonArray {
	val trimmed = raw.trim()
	return try {
		Json.parseToJsonElement(trimmed).jsonArray
	} catch (_: SerializationException) {
		splitCliArgsFallback(trimmed)
	} catch (_: IllegalArgumentException) {
		splitCliArgsFallback(trimmed)
	}
}

private fun splitCliArgsFallback(trimmed: String): JsonArray =
	JsonArray(trimmed.split(CLI_ARGS_SPLIT_REGEX).filter { it.isNotEmpty() }.map(::JsonPrimitive))
