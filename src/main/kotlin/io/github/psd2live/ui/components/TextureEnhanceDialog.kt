package io.github.psd2live.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Divider
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.assetbridge.AssetBridgeConstants
import io.github.psd2live.application.assetbridge.AssetBridgeProfile
import io.github.psd2live.application.assetbridge.AssetBridgeProfilesState
import io.github.psd2live.application.assetbridge.AssetRuntimeInstaller
import io.github.psd2live.application.assetbridge.BridgeLogEntry
import io.github.psd2live.application.assetbridge.BridgeLogLevel
import io.github.psd2live.application.assetbridge.BridgeModelDescriptor
import io.github.psd2live.application.assetbridge.CustomRuleThreshold
import io.github.psd2live.application.assetbridge.EnhanceExecutionItemResult
import io.github.psd2live.application.assetbridge.EnhancePlanAction
import io.github.psd2live.application.assetbridge.EnhancePlanFlag
import io.github.psd2live.application.assetbridge.EnhancePlanItem
import io.github.psd2live.application.assetbridge.EnhanceRulePreset
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.application.assetbridge.ImageBridgeProvider
import io.github.psd2live.application.assetbridge.LargeImageAction
import io.github.psd2live.application.assetbridge.MattingMethod
import io.github.psd2live.application.assetbridge.ModelCatalog
import io.github.psd2live.application.assetbridge.RuntimeInstallPhase
import io.github.psd2live.application.assetbridge.RuntimeInstallProgress
import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.ExternalHttpBridgeProvider
import io.github.psd2live.application.assetbridge.providers.GenericCliProvider
import io.github.psd2live.application.assetbridge.providers.ServerlessQueueProvider
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.EnhanceBackdropMode
import io.github.psd2live.ui.state.EnhanceCompareMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.SettingsTopic
import io.github.psd2live.ui.state.TextureEnhanceController
import io.github.psd2live.ui.state.TextureEnhanceStage
import io.github.psd2live.ui.state.TextureEnhanceUiState
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.utils.rgbaImageBitmap
import io.github.psd2live.ui.views.InspectorSectionBox
import io.github.psd2live.ui.views.LocalAwtWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Unified Texture Upscaling & Asset Bridge dialog supporting:
 * 1) Clean Provider -> Model -> Alpha / Matting setup, hardware-guided 1-click install, and dry-run queue
 * 2) Cancelable background execution with live progress and real-time process log console
 * 3) Before/After comparator review (split slider / side-by-side, checkerboard/black/white backdrop,
 *    alignment drift warning badges, per-item apply & rebuild_mesh toggles) -> 1-step atomic history commit.
 */
@Composable
internal fun TextureEnhanceDialog(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
) {
	val controller = viewModel.textureEnhance
	val ui by controller.uiState.collectAsState()
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	val activeProfile = ui.activeProfile
	val activeProvider = controller.providerFor(activeProfile)
	val effectivePlan = ui.effectivePlan
	val validationErrors = remember(activeProfile, ui.runtimeInstalled, ui.profilesState) {
		controller.validateActiveProfile()
	}
	val canStart = ui.stage == TextureEnhanceStage.CONFIGURE &&
		effectivePlan.actionableItems.isNotEmpty() &&
		validationErrors.isEmpty() &&
		!ui.runtimeInstalling

	val approvedCount = ui.approvedResults.size
	val canApply = ui.stage == TextureEnhanceStage.REVIEW && approvedCount > 0 && !ui.committing

	ModalDialogFrame(
		fit = { maxW, maxH -> DpSize(minOf(1020.dp, maxW), minOf(780.dp, maxH)) },
		title = tr("enhance.dialog.title"),
		subtitle = tr("enhance.dialog.subtitle"),
		onDismiss = { viewModel.dismissTextureEnhance() },
		dismissible = ui.stage != TextureEnhanceStage.RUNNING && !ui.committing,
		scrollable = false,
		headerDivider = true,
		bodyPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
		bodySpacing = 8.dp,
		footerStart = {
			when (ui.stage) {
				TextureEnhanceStage.CONFIGURE -> {
					val summary = tr(
						"enhance.plan.summary",
						effectivePlan.actionableItems.size,
						effectivePlan.items.count { EnhancePlanFlag.CACHE_HIT in it.flags && it.enabled },
						effectivePlan.skippedItems.size,
					)
					Text(summary, style = typography.caption.copy(fontSize = 11.sp), color = colors.textMuted)
				}
				TextureEnhanceStage.RUNNING -> {
					Text(tr("enhance.running.cacheNote"), style = typography.caption.copy(fontSize = 10.5.sp), color = colors.textMuted)
				}
				TextureEnhanceStage.REVIEW -> {
					val driftCount = ui.results.count { r ->
						r.output?.warnings?.contains(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT) == true
					}
					if (driftCount > 0) {
						Text(
							tr("enhance.review.driftSummary", driftCount),
							style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
							color = colors.warning,
						)
					} else {
						Text(
							tr("enhance.review.selectedCount", approvedCount, ui.results.count { it.succeeded }),
							style = typography.caption.copy(fontSize = 11.sp),
							color = colors.textMuted,
						)
					}
				}
			}
		},
		footer = {
			when (ui.stage) {
				TextureEnhanceStage.CONFIGURE -> {
					CompactButton(tr("action.cancel"), onClick = { viewModel.dismissTextureEnhance() })
					CompactButton(
						text = tr("enhance.action.start", effectivePlan.actionableItems.size),
						onClick = { controller.startEnhance() },
						enabled = canStart,
						isPrimary = true,
					)
				}
				TextureEnhanceStage.RUNNING -> {
					CompactButton(tr("enhance.action.cancelRun"), onClick = { controller.cancelRun() })
				}
				TextureEnhanceStage.REVIEW -> {
					CompactButton(tr("enhance.action.back"), onClick = { controller.backToConfigure() }, enabled = !ui.committing)
					CompactButton(tr("enhance.action.discard"), onClick = { viewModel.dismissTextureEnhance() }, enabled = !ui.committing)
					CompactButton(
						text = if (ui.committing) tr("enhance.action.applying") else tr("enhance.action.applyAtomic", approvedCount),
						onClick = { viewModel.applyTextureEnhance() },
						enabled = canApply,
						isPrimary = true,
					)
				}
			}
		},
	) {
		when (ui.stage) {
			TextureEnhanceStage.CONFIGURE -> ConfigureStageView(
				state = state,
				ui = ui,
				controller = controller,
				provider = activeProvider,
				validationErrors = validationErrors,
				onOpenSettings = {
					viewModel.dismissTextureEnhance()
					viewModel.openSettings(SettingsTopic.ASSET_BRIDGE)
				},
			)
			TextureEnhanceStage.RUNNING -> RunningStageView(ui = ui, controller = controller)
			TextureEnhanceStage.REVIEW -> ReviewStageView(ui = ui, controller = controller)
		}
	}
}

@Composable
private fun ColumnScope.ConfigureStageView(
	state: PSD2LiveState,
	ui: TextureEnhanceUiState,
	controller: TextureEnhanceController,
	provider: ImageBridgeProvider?,
	validationErrors: List<String>,
	onOpenSettings: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val activeProfile = ui.activeProfile
	val effectivePlan = ui.effectivePlan
	val allProviders = remember(controller) { controller.registry.all() }
	val selectedProvider = allProviders.firstOrNull { it.id == activeProfile.providerId } ?: allProviders.first()
	val providerProfiles = remember(ui.profilesState.profiles, activeProfile.providerId) {
		ui.profilesState.profiles.filter { it.providerId == activeProfile.providerId }
	}
	val activeModel = remember(activeProfile) { controller.activeModelDescriptor(activeProfile) }
	val activeMatting = remember(activeProfile, ui.alphaModeOverride) { controller.activeMattingMethod(activeProfile) }

	// Unified top Provider + compact Preset bar
	Row(
		modifier = Modifier.fillMaxWidth(),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(Spacing.Margin),
	) {
		Text(
			tr("enhance.provider.label"),
			style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)
		CompactDropdown(
			items = allProviders,
			selectedItem = selectedProvider,
			onItemSelected = { controller.selectProvider(it.id) },
			itemLabel = { p -> tr(TextureEnhanceController.providerDisplayNameKey(p.id)) },
			modifier = Modifier.weight(1f),
			menuMaxHeight = 280.dp,
		)
		if (providerProfiles.size > 1) {
			CompactDropdown(
				items = providerProfiles,
				selectedItem = activeProfile,
				onItemSelected = { controller.selectProfile(it.id) },
				itemLabel = { p ->
					TextureEnhanceController.friendlyProfileName(p, tr(TextureEnhanceController.providerDisplayNameKey(p.providerId)))
				},
				modifier = Modifier.width(156.dp),
				menuMaxHeight = 220.dp,
			)
		}
		CompactButton(
			text = "+",
			onClick = {
				val baseLabel = tr(TextureEnhanceController.providerDisplayNameKey(activeProfile.providerId))
				val nextIdx = providerProfiles.size + 1
				controller.createProfileForProvider(activeProfile.providerId, "$baseLabel #$nextIdx", makeActive = true)
			},
			height = 24.dp,
		)
		if (providerProfiles.size > 1 && activeProfile.id != AssetBridgeProfilesState.DEFAULT_BUILTIN_PROFILE_ID) {
			CompactButton(
				text = tr("enhance.profile.deletePreset"),
				onClick = { controller.deleteProfile(activeProfile.id) },
				height = 24.dp,
			)
		}
		CompactButton(
			text = tr("enhance.provider.configureSettings"),
			onClick = onOpenSettings,
			height = 24.dp,
		)
	}

	if (ui.runError != null) {
		InlineBanner(text = ui.runError, color = colors.error, container = colors.errorContainer)
	}

	// Main split: left configuration column, right dry-run preview queue
	Row(
		modifier = Modifier.weight(1f).fillMaxWidth(),
		horizontalArrangement = Arrangement.spacedBy(10.dp),
	) {
		Column(
			modifier = Modifier
				.width(385.dp)
				.fillMaxHeight()
				.verticalScroll(rememberScrollState()),
			verticalArrangement = Arrangement.spacedBy(8.dp),
		) {
			// Step 2: Model & Provider setup card
			if (activeProfile.providerId == BuiltInNcnnProvider.ID) {
				LocalUpscalerSetupCard(
					ui = ui,
					activeModel = activeModel,
					controller = controller,
				)
			} else {
				ExternalProviderModelCard(
					ui = ui,
					profile = activeProfile,
					provider = provider,
					activeModel = activeModel,
					validationErrors = validationErrors,
					controller = controller,
					onOpenSettings = onOpenSettings,
				)
			}

			// Step 3: Explicit RGBA & Matting section
			AlphaAndMattingSection(
				profile = activeProfile,
				activeModel = activeModel,
				activeMatting = activeMatting,
				controller = controller,
			)

			// Scope & Rule section
			ScopeAndRuleSection(
				state = state,
				ui = ui,
				provider = provider,
				controller = controller,
			)
		}

		// Right pane: dry-run preview queue
		DryRunPreviewQueue(
			plan = effectivePlan,
			controller = controller,
			modifier = Modifier.weight(1f).fillMaxHeight(),
		)
	}

	// Live process log console (auto-expanded while downloading/installing or on install error)
	var logExpanded by remember { mutableStateOf(false) }
	LaunchedEffect(ui.runtimeInstalling, ui.runtimeInstallError) {
		if (ui.runtimeInstalling || ui.runtimeInstallError != null) {
			logExpanded = true
		}
	}
	ProcessLogConsole(
		logs = ui.logs,
		expanded = logExpanded,
		collapsible = true,
		onToggleExpanded = { logExpanded = !logExpanded },
		onCopy = { copyToClipboard(controller.formatLogsForClipboard()) },
		onClear = { controller.clearLogs() },
		consoleHeight = 112.dp,
	)
}

@Composable
private fun LocalUpscalerSetupCard(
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

		// Model picker (8 curated local models) + 1-line description
		if (selectedModel != null && catalogModels.isNotEmpty()) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Text(
					tr("enhance.model.label"),
					style = typography.caption.copy(fontSize = 10.5.sp),
					color = colors.textMuted,
					modifier = Modifier.width(68.dp),
				)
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
				Row(
					modifier = Modifier.fillMaxWidth(),
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(6.dp),
				) {
					Text(
						tr("enhance.ncnn.denoise"),
						style = typography.caption.copy(fontSize = 10.5.sp),
						color = colors.textMuted,
						modifier = Modifier.width(68.dp),
					)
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
				Row(
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(6.dp),
				) {
					Box(Modifier.size(7.dp).clip(CircleShape).background(colors.success))
					Text(
						text = tr("enhance.ncnn.statusReady", selectedModel?.let { tr(it.displayNameKey) }.orEmpty()),
						style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
						color = colors.textPrimary,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
					)
				}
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
					Column(
						modifier = Modifier
							.fillMaxWidth()
							.clip(RoundedCornerShape(Corners.Control))
							.background(colors.inputBackground.copy(alpha = 0.45f))
							.border(1.dp, colors.divider, RoundedCornerShape(Corners.Control))
							.padding(7.dp),
						verticalArrangement = Arrangement.spacedBy(6.dp),
					) {
						val mirrors = remember(controller.installer.manifest.mirrors, ui.profilesState.customMirrorPrefix) {
							buildList {
								ui.profilesState.customMirrorPrefix?.takeIf { it.isNotBlank() }?.let(::add)
								controller.installer.manifest.mirrors.forEach { if (it !in this) add(it) }
							}
						}
						if (mirrors.isNotEmpty()) {
							Row(
								modifier = Modifier.fillMaxWidth(),
								verticalAlignment = Alignment.CenterVertically,
								horizontalArrangement = Arrangement.spacedBy(6.dp),
							) {
								Text(
									tr("enhance.ncnn.mirror"),
									style = typography.caption.copy(fontSize = 10.sp),
									color = colors.textMuted,
									modifier = Modifier.width(56.dp),
								)
								CompactDropdown(
									items = mirrors,
									selectedItem = ui.selectedMirror.takeIf { it in mirrors } ?: mirrors.first(),
									onItemSelected = { controller.setSelectedMirror(it) },
									itemLabel = { it.removePrefix("https://").removePrefix("http://") },
									modifier = Modifier.weight(1f),
								)
							}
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
private fun ExternalProviderModelCard(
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
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Text(
					tr("enhance.model.label"),
					style = typography.caption.copy(fontSize = 10.5.sp),
					color = colors.textMuted,
					modifier = Modifier.width(76.dp),
				)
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
				Row(
					modifier = Modifier.fillMaxWidth(),
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(6.dp),
				) {
					Text(
						tr("enhance.model.customInput"),
						style = typography.caption.copy(fontSize = 10.5.sp),
						color = colors.textMuted,
						modifier = Modifier.width(76.dp),
					)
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

		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Text(
				text = tr(
					when {
						isCli -> "settings.bridge.field.executable"
						isServerless -> "settings.bridge.field.submitUrl"
						else -> "settings.bridge.field.baseUrl"
					},
				),
				style = typography.caption.copy(fontSize = 10.5.sp),
				color = colors.textMuted,
				modifier = Modifier.width(76.dp),
			)
			CompactTextField(
				value = baseUrl,
				onValueChange = { baseUrl = it },
				isMono = true,
				modifier = Modifier.weight(1f),
			)
		}

		if (needsSecret) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Text(
					text = tr(if (isExternalHttp) "settings.bridge.field.token" else "settings.bridge.field.apiKey"),
					style = typography.caption.copy(fontSize = 10.5.sp),
					color = colors.textMuted,
					modifier = Modifier.width(76.dp),
				)
				if (revealSecret || secretValue.isEmpty()) {
					CompactTextField(
						value = secretValue,
						onValueChange = { secretValue = it.trim() },
						placeholder = tr("settings.bridge.field.apiKeyPlaceholder"),
						isMono = true,
						modifier = Modifier.weight(1f),
					)
				} else {
					Text(
						text = "•".repeat(min(secretValue.length, 20).coerceAtLeast(8)),
						style = typography.monoSmall.copy(fontSize = 11.sp),
						color = colors.textPrimary,
						modifier = Modifier.weight(1f)
							.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
							.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
							.padding(horizontal = 6.dp, vertical = 4.dp),
						maxLines = 1,
					)
				}
				CompactButton(
					text = tr(if (revealSecret) "dialog.agent.token.hide" else "dialog.agent.token.show"),
					onClick = { revealSecret = !revealSecret },
					height = 22.dp,
				)
			}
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
private fun AlphaAndMattingSection(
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
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Box(
				Modifier
					.size(7.dp)
					.clip(CircleShape)
					.background(if (supportsRgba) colors.highlight else colors.warning),
			)
			Text(
				text = tr(if (supportsRgba) "enhance.matting.nativeRgbaYes" else "enhance.matting.nativeRgbaNo"),
				style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
				color = if (supportsRgba) colors.highlight else colors.textPrimary,
			)
		}

		// Matting method picker
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Text(
				text = tr("enhance.matting.label"),
				style = typography.caption.copy(fontSize = 10.5.sp),
				color = colors.textMuted,
				modifier = Modifier.width(84.dp),
			)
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
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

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

	Column(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(Corners.Control))
			.background(colors.inputBackground.copy(alpha = 0.45f))
			.border(1.dp, colors.divider, RoundedCornerShape(Corners.Control))
			.padding(7.dp),
		verticalArrangement = Arrangement.spacedBy(5.dp),
	) {
		when (method) {
			MattingMethod.EXTERNAL_COMFY_BIREFNET,
			MattingMethod.EXTERNAL_COMFY_RMBG2 -> {
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
					Text(
						tr("enhance.matting.field.comfyUrl"),
						style = typography.caption.copy(fontSize = 10.sp),
						color = colors.textMuted,
						modifier = Modifier.width(80.dp),
					)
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
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
					Text(
						tr("enhance.matting.field.comfyWorkflow"),
						style = typography.caption.copy(fontSize = 10.sp),
						color = colors.textMuted,
						modifier = Modifier.width(80.dp),
					)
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
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
					Text(
						tr("enhance.matting.field.httpUrl"),
						style = typography.caption.copy(fontSize = 10.sp),
						color = colors.textMuted,
						modifier = Modifier.width(80.dp),
					)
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
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
					Text(
						tr("enhance.matting.field.httpToken"),
						style = typography.caption.copy(fontSize = 10.sp),
						color = colors.textMuted,
						modifier = Modifier.width(80.dp),
					)
					if (showToken || httpToken.isEmpty()) {
						CompactTextField(
							value = httpToken,
							onValueChange = {
								val clean = it.trim()
								httpToken = clean
								onUpdate(mapOf("mattingHttpToken" to clean.takeIf { s -> s.isNotEmpty() }?.let(::JsonPrimitive)))
							},
							placeholder = tr("settings.bridge.field.apiKeyPlaceholder"),
							isMono = true,
							modifier = Modifier.weight(1f),
						)
					} else {
						Text(
							text = "•".repeat(min(httpToken.length, 18).coerceAtLeast(8)),
							style = typography.monoSmall.copy(fontSize = 10.5.sp),
							color = colors.textPrimary,
							modifier = Modifier.weight(1f)
								.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
								.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
								.padding(horizontal = 6.dp, vertical = 3.dp),
							maxLines = 1,
						)
					}
					CompactButton(
						text = tr(if (showToken) "dialog.agent.token.hide" else "dialog.agent.token.show"),
						onClick = { showToken = !showToken },
						height = 20.dp,
					)
				}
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
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
					Text(
						tr("enhance.matting.field.cliExe"),
						style = typography.caption.copy(fontSize = 10.sp),
						color = colors.textMuted,
						modifier = Modifier.width(80.dp),
					)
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
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
					Text(
						tr("enhance.matting.field.cliArgs"),
						style = typography.caption.copy(fontSize = 10.sp),
						color = colors.textMuted,
						modifier = Modifier.width(80.dp),
					)
					CompactTextField(
						value = cliArgs,
						onValueChange = { raw ->
							cliArgs = raw
							val parsed = runCatching { Json.parseToJsonElement(raw.trim()).jsonArray }
								.getOrElse {
									JsonArray(raw.trim().split(Regex("\\s+")).filter { s -> s.isNotEmpty() }.map(::JsonPrimitive))
								}
							onUpdate(mapOf("mattingCliArgsTemplate" to parsed))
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

@Composable
private fun RichInstallProgressPanel(
	progress: Float,
	status: String,
	detail: RuntimeInstallProgress?,
	onCancel: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val pct = (progress.coerceIn(0f, 1f) * 100f).roundToInt()
	val phaseText = detail?.let { tr(installPhaseKey(it.phase)) }
		?: status.ifBlank { tr("enhance.ncnn.installing") }

	Column(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(Corners.Control))
			.background(colors.inputBackground.copy(alpha = 0.55f))
			.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
			.padding(8.dp),
		verticalArrangement = Arrangement.spacedBy(5.dp),
	) {
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Text(
				text = phaseText,
				style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			Text(
				text = "$pct%",
				style = typography.monoSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
				color = colors.accent,
			)
			CompactButton(tr("action.cancel"), onClick = onCancel, height = 20.dp)
		}

		Box(
			modifier = Modifier
				.fillMaxWidth()
				.height(7.dp)
				.clip(RoundedCornerShape(4.dp))
				.background(colors.controlBackground),
		) {
			Box(
				modifier = Modifier
					.fillMaxHeight()
					.fillMaxWidth(progress.coerceIn(0f, 1f))
					.background(colors.accent),
			)
		}

		// Detailed live telemetry: bytes / total · speed · ETA · mirror
		val telemetry = buildList {
			if (detail != null && (detail.bytesDownloaded > 0L || detail.totalBytes > 0L)) {
				val downloadedStr = AssetRuntimeInstaller.formatBytes(detail.bytesDownloaded)
				val sizeStr = if (detail.totalBytes > 0L) "$downloadedStr / ${AssetRuntimeInstaller.formatBytes(detail.totalBytes)}" else downloadedStr
				add(sizeStr)
			}
			if (detail != null && detail.speedBytesPerSec > 0L) {
				add(AssetRuntimeInstaller.formatSpeed(detail.speedBytesPerSec))
			}
			val etaStr = TextureEnhanceController.formatEta(detail?.etaSeconds)
			if (etaStr.isNotEmpty()) {
				add(tr("enhance.local.eta", etaStr))
			}
			detail?.currentMirror?.takeIf { it.isNotBlank() }?.let(::add)
		}
		val subtitle = if (telemetry.isNotEmpty()) telemetry.joinToString(" · ") else status
		if (subtitle.isNotBlank()) {
			Text(
				text = subtitle,
				style = typography.monoSmall.copy(fontSize = 9.5.sp),
				color = colors.textMuted,
				maxLines = 2,
				overflow = TextOverflow.Ellipsis,
			)
		}
	}
}

@Composable
private fun ProcessLogConsole(
	logs: List<BridgeLogEntry>,
	expanded: Boolean,
	collapsible: Boolean,
	onToggleExpanded: () -> Unit,
	onCopy: () -> Unit,
	onClear: () -> Unit,
	consoleHeight: Dp = 120.dp,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val listState = rememberLazyListState()
	val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.ROOT) }
	var copiedFeedback by remember { mutableStateOf(false) }

	LaunchedEffect(logs.size, expanded) {
		if (expanded && logs.isNotEmpty()) {
			listState.scrollToItem(logs.lastIndex)
		}
	}
	LaunchedEffect(copiedFeedback) {
		if (copiedFeedback) {
			delay(1500)
			copiedFeedback = false
		}
	}

	Column(
		modifier = modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(Corners.Control))
			.background(colors.panelElevated)
			.border(1.dp, colors.border, RoundedCornerShape(Corners.Control)),
	) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.windowBackground.copy(alpha = 0.55f))
				.let { m -> if (collapsible) m.handCursor().clickable(onClick = onToggleExpanded) else m }
				.padding(horizontal = 8.dp, vertical = 4.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			val arrow = if (!collapsible) "" else if (expanded) "▾ " else "▸ "
			Text(
				text = "$arrow${tr("enhance.log.title", logs.size)}",
				style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
				modifier = Modifier.weight(1f),
			)
			CompactButton(
				text = tr(if (copiedFeedback) "enhance.log.copied" else "enhance.log.copy"),
				onClick = {
					onCopy()
					copiedFeedback = true
				},
				enabled = logs.isNotEmpty(),
				height = 20.dp,
			)
			CompactButton(
				text = tr("enhance.log.clear"),
				onClick = onClear,
				enabled = logs.isNotEmpty(),
				height = 20.dp,
			)
		}

		if (expanded) {
			Divider(color = colors.divider, thickness = 0.5.dp)
			Box(
				modifier = Modifier
					.fillMaxWidth()
					.height(consoleHeight)
					.background(colors.codeBackground)
					.padding(horizontal = 8.dp, vertical = 4.dp),
			) {
				if (logs.isEmpty()) {
					Text(
						text = tr("enhance.log.empty"),
						style = typography.monoSmall.copy(fontSize = 10.sp),
						color = colors.textMuted,
						modifier = Modifier.align(Alignment.CenterStart),
					)
				} else {
					LazyColumn(
						state = listState,
						modifier = Modifier.fillMaxSize(),
						verticalArrangement = Arrangement.spacedBy(2.dp),
					) {
						items(logs) { entry ->
							val lineColor = when (entry.level) {
								BridgeLogLevel.INFO -> colors.textMuted
								BridgeLogLevel.SUCCESS -> colors.success
								BridgeLogLevel.WARN -> colors.warning
								BridgeLogLevel.ERROR -> colors.error
							}
							val ts = timeFmt.format(Date(entry.timestampMs))
							Text(
								text = "[$ts] ${entry.message}",
								style = typography.monoSmall.copy(fontSize = 10.sp, lineHeight = 13.sp),
								color = lineColor,
							)
						}
					}
				}
			}
		}
	}
}

@Composable
private fun ScopeAndRuleSection(
	state: PSD2LiveState,
	ui: TextureEnhanceUiState,
	provider: ImageBridgeProvider?,
	controller: TextureEnhanceController,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val selectedLayerIds = remember(state.selectedLayerIds, state.selectedLayerId, state.deletedLayerIds) {
		(state.selectedLayerIds.ifEmpty { setOfNotNull(state.selectedLayerId) }) - state.deletedLayerIds
	}
	val currentScopeMaterials = (ui.scope as? EnhanceScope.Materials)?.materialIds.orEmpty()
	val allBitmapMaterialIds = remember(state.layout.materials) {
		state.layout.materials.items.mapTo(LinkedHashSet()) { it.id }
	}

	InspectorSectionBox(tr("enhance.rules.sectionTitle")) {
		// Scope chips
		Text(tr("enhance.scope.label"), style = typography.caption.copy(fontSize = 10.5.sp), color = colors.textMuted)
		Row(
			modifier = Modifier.fillMaxWidth(),
			horizontalArrangement = Arrangement.spacedBy(4.dp),
		) {
			CompactToggleChip(
				text = tr("enhance.scope.allBitmap"),
				selected = ui.scope is EnhanceScope.AllBitmapLayers,
				onToggle = { controller.setScope(EnhanceScope.AllBitmapLayers) },
				showCheckWhenSelected = false,
				modifier = Modifier.weight(1f),
			)
			val layerScopeIds = (ui.scope as? EnhanceScope.Layers)?.layerIds?.takeIf { it.isNotEmpty() } ?: selectedLayerIds
			CompactToggleChip(
				text = tr("enhance.scope.selectedLayers", layerScopeIds.size),
				selected = ui.scope is EnhanceScope.Layers,
				onToggle = { if (layerScopeIds.isNotEmpty()) controller.setScope(EnhanceScope.Layers(layerScopeIds)) },
				enabled = layerScopeIds.isNotEmpty(),
				showCheckWhenSelected = false,
				modifier = Modifier.weight(1f),
			)
			val matScopeIds = currentScopeMaterials.ifEmpty { allBitmapMaterialIds }
			CompactToggleChip(
				text = tr("enhance.scope.materials", matScopeIds.size),
				selected = ui.scope is EnhanceScope.Materials,
				onToggle = { if (matScopeIds.isNotEmpty()) controller.setScope(EnhanceScope.Materials(matScopeIds)) },
				enabled = matScopeIds.isNotEmpty(),
				showCheckWhenSelected = false,
				modifier = Modifier.weight(1f),
			)
		}

		// Preset dropdown
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Text(
				tr("enhance.rules.presetLabel"),
				style = typography.caption.copy(fontSize = 10.5.sp),
				color = colors.textMuted,
				modifier = Modifier.width(68.dp),
			)
			CompactDropdown(
				items = EnhanceRulePreset.entries,
				selectedItem = ui.ruleConfig.preset,
				onItemSelected = { controller.setRulePreset(it) },
				itemLabel = { tr(presetLabelKey(it)) },
				modifier = Modifier.weight(1f),
			)
		}

		// Custom threshold controls when CUSTOM_RULES selected
		if (ui.ruleConfig.preset == EnhanceRulePreset.CUSTOM_RULES) {
			val thresholds = ui.ruleConfig.customThresholds.sortedBy { it.maxLongEdge }
			val smallEdge = thresholds.getOrNull(0)?.maxLongEdge ?: 255
			val smallScale = thresholds.getOrNull(0)?.scale ?: 4
			val medEdge = thresholds.getOrNull(1)?.maxLongEdge ?: 1024
			val medScale = thresholds.getOrNull(1)?.scale ?: 2
			var smallText by remember(smallEdge) { mutableStateOf(smallEdge.toString()) }
			var medText by remember(medEdge) { mutableStateOf(medEdge.toString()) }

			fun commitThresholds(sEdge: Int, sScale: Int, mEdge: Int, mScale: Int) {
				val cleanSmall = sEdge.coerceIn(16, 4096)
				val cleanMed = mEdge.coerceIn(cleanSmall, 8192)
				controller.updateRuleConfig {
					it.copy(
						customThresholds = listOf(
							CustomRuleThreshold(cleanSmall, sScale),
							CustomRuleThreshold(cleanMed, mScale),
						),
					)
				}
			}

			Column(
				modifier = Modifier.fillMaxWidth()
					.background(colors.inputBackground.copy(alpha = 0.5f), RoundedCornerShape(Corners.Control))
					.border(1.dp, colors.divider, RoundedCornerShape(Corners.Control))
					.padding(6.dp),
				verticalArrangement = Arrangement.spacedBy(4.dp),
			) {
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
					Text("≤", style = typography.monoSmall, color = colors.textMuted)
					CompactTextField(
						value = smallText,
						onValueChange = { txt ->
							val digits = txt.filter(Char::isDigit).take(4)
							smallText = digits
							digits.toIntOrNull()?.takeIf { it >= 16 }?.let { commitThresholds(it, smallScale, medEdge, medScale) }
						},
						isMono = true,
						modifier = Modifier.width(64.dp),
					)
					Text("px →", style = typography.monoSmall, color = colors.textMuted)
					for (s in listOf(2, 4)) {
						CompactToggleChip("${s}×", smallScale == s, { commitThresholds(smallEdge, s, medEdge, medScale) }, showCheckWhenSelected = false)
					}
				}
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
					Text("≤", style = typography.monoSmall, color = colors.textMuted)
					CompactTextField(
						value = medText,
						onValueChange = { txt ->
							val digits = txt.filter(Char::isDigit).take(4)
							medText = digits
							digits.toIntOrNull()?.takeIf { it >= smallEdge }?.let { commitThresholds(smallEdge, smallScale, it, medScale) }
						},
						isMono = true,
						modifier = Modifier.width(64.dp),
					)
					Text("px →", style = typography.monoSmall, color = colors.textMuted)
					for (s in listOf(0, 1, 2, 4)) {
						CompactToggleChip(
							text = if (s == 0) tr("enhance.badge.skip") else "${s}×",
							selected = medScale == s,
							onToggle = { commitThresholds(smallEdge, smallScale, medEdge, s) },
							showCheckWhenSelected = false,
						)
					}
				}
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
					Text(tr("enhance.rules.largeAction"), style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted)
					CompactToggleChip(
						text = tr("enhance.badge.skip"),
						selected = ui.ruleConfig.largeImageAction == LargeImageAction.SKIP,
						onToggle = { controller.updateRuleConfig { it.copy(largeImageAction = LargeImageAction.SKIP) } },
						showCheckWhenSelected = false,
					)
					CompactToggleChip(
						text = "1×",
						selected = ui.ruleConfig.largeImageAction == LargeImageAction.ENHANCE_1X,
						onToggle = { controller.updateRuleConfig { it.copy(largeImageAction = LargeImageAction.ENHANCE_1X) } },
						showCheckWhenSelected = false,
					)
				}
			}
		}

		CompactCheckbox(
			checked = ui.ruleConfig.skipVectors,
			onCheckedChange = { skip -> controller.updateRuleConfig { it.copy(skipVectors = skip) } },
			label = tr("enhance.rules.skipSvg"),
		)
		CompactCheckbox(
			checked = ui.autoPackAtlas,
			onCheckedChange = { controller.setAutoPackAtlas(it) },
			label = tr("enhance.rules.autoPackAtlas"),
		)
		CompactCheckbox(
			checked = ui.preferMaterialReplace,
			onCheckedChange = { controller.setPreferMaterialReplace(it) },
			label = tr("enhance.rules.keepSharedMaterials"),
		)

		if (provider?.capabilities?.supportsCustomPrompt == true) {
			Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
				Text(tr("enhance.rules.customPrompt"), style = typography.caption.copy(fontSize = 10.5.sp), color = colors.textMuted)
				CompactTextField(
					value = ui.customPrompt,
					onValueChange = { controller.setCustomPrompt(it) },
					placeholder = tr("enhance.rules.customPromptPlaceholder"),
					modifier = Modifier.fillMaxWidth(),
				)
			}
		}
	}
}

@Composable
private fun DryRunPreviewQueue(
	plan: io.github.psd2live.application.assetbridge.EnhancePlan,
	controller: TextureEnhanceController,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val processable = plan.items.filter { it.action == EnhancePlanAction.PROCESS }
	val allEnabled = processable.isNotEmpty() && processable.all { it.enabled }

	Column(
		modifier = modifier
			.background(colors.panelElevated, RoundedCornerShape(Corners.Control))
			.border(1.dp, colors.border, RoundedCornerShape(Corners.Control)),
	) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.windowBackground.copy(alpha = 0.55f))
				.padding(horizontal = 8.dp, vertical = 5.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			CompactCheckbox(
				checked = allEnabled,
				onCheckedChange = { controller.setAllPlanItemsEnabled(it) },
				enabled = processable.isNotEmpty(),
			)
			Text(
				tr("enhance.queue.title", plan.actionableItems.size, plan.items.size),
				style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
				modifier = Modifier.weight(1f),
			)
			val mp = plan.estimatedOutputPixels / 1_000_000.0
			Text(
				tr("enhance.queue.estPixels", "%.1f".format(mp)),
				style = typography.monoSmall.copy(fontSize = 10.sp),
				color = colors.textMuted,
			)
		}
		Divider(color = colors.divider, thickness = 1.dp)

		if (plan.items.isEmpty()) {
			Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
				Text(tr("enhance.queue.empty"), style = typography.caption, color = colors.textMuted)
			}
		} else {
			LazyColumn(
				modifier = Modifier.fillMaxSize(),
				contentPadding = PaddingValues(vertical = 2.dp),
			) {
				items(plan.items, key = { it.itemKey }) { item ->
					DryRunPlanRow(item = item, onToggle = { controller.togglePlanItemEnabled(item.itemKey, it) })
					Divider(color = colors.divider.copy(alpha = 0.45f), thickness = 0.5.dp)
				}
			}
		}
	}
}

@Composable
private fun DryRunPlanRow(
	item: EnhancePlanItem,
	onToggle: (Boolean) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val toggleable = item.action == EnhancePlanAction.PROCESS

	Row(
		modifier = Modifier
			.fillMaxWidth()
			.padding(horizontal = 8.dp, vertical = 5.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(6.dp),
	) {
		CompactCheckbox(
			checked = item.enabled && toggleable,
			onCheckedChange = onToggle,
			enabled = toggleable,
		)
		Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
			Text(
				text = item.displayName,
				style = typography.body.copy(fontSize = 11.5.sp),
				color = if (item.enabled && toggleable) colors.textPrimary else colors.textMuted,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
			val dimsText = if (item.action == EnhancePlanAction.PROCESS || item.action == EnhancePlanAction.VECTOR_RERASTER) {
				"${item.sourceWidth}×${item.sourceHeight} → ${item.targetWidth}×${item.targetHeight} (${item.effectiveScale}×)"
			} else {
				"${item.sourceWidth}×${item.sourceHeight}"
			}
			Text(
				text = dimsText,
				style = typography.monoSmall.copy(fontSize = 10.sp),
				color = colors.textMuted,
				maxLines = 1,
			)
		}

		Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
			if (EnhancePlanFlag.SHARED_MATERIAL_DEDUPED in item.flags && item.layerIds.size > 1) {
				StatusPill(tr("enhance.badge.sharedLayers", item.layerIds.size), colors.accent, colors.accent.copy(alpha = 0.14f))
			}
			if (EnhancePlanFlag.CACHE_HIT in item.flags && item.enabled) {
				StatusPill(tr("enhance.badge.cached"), colors.highlight, colors.highlightContainer)
			}
			if (EnhancePlanFlag.CLAMPED_TO_16MP in item.flags) {
				StatusPill(tr("enhance.badge.clamped16mp"), colors.warning, colors.warning.copy(alpha = 0.16f))
			}
			when (item.action) {
				EnhancePlanAction.PROCESS -> if (!item.enabled) {
					StatusPill(tr("enhance.badge.unchecked"), colors.textMuted, colors.controlBackground)
				}
				EnhancePlanAction.SKIP_VECTOR -> StatusPill(tr("enhance.badge.skipSvg"), colors.textMuted, colors.controlBackground)
				EnhancePlanAction.SKIP_LARGE -> StatusPill(tr("enhance.badge.skipLarge"), colors.textMuted, colors.controlBackground)
				EnhancePlanAction.SKIP_REFERENCE -> StatusPill(tr("enhance.badge.skipRef"), colors.textMuted, colors.controlBackground)
				EnhancePlanAction.SKIP_EMPTY -> StatusPill(tr("enhance.badge.skipEmpty"), colors.textMuted, colors.controlBackground)
				EnhancePlanAction.SKIP_DISABLED -> StatusPill(tr("enhance.badge.skip"), colors.textMuted, colors.controlBackground)
				EnhancePlanAction.VECTOR_RERASTER -> StatusPill(tr("enhance.badge.svgRoute"), colors.accent, colors.accent.copy(alpha = 0.14f))
			}
		}
	}
}

@Composable
private fun ColumnScope.RunningStageView(
	ui: TextureEnhanceUiState,
	controller: TextureEnhanceController,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val progress = ui.progress
	var elapsedSec by remember(ui.runStartedAtMs) { mutableStateOf(0L) }
	LaunchedEffect(ui.runStartedAtMs) {
		while (true) {
			elapsedSec = ((System.currentTimeMillis() - ui.runStartedAtMs).coerceAtLeast(0L)) / 1000L
			delay(500)
		}
	}

	Column(
		modifier = Modifier.weight(1f).fillMaxWidth(),
		verticalArrangement = Arrangement.spacedBy(10.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
	) {
		Column(
			modifier = Modifier
				.widthIn(max = 640.dp)
				.fillMaxWidth()
				.background(colors.panelElevated, RoundedCornerShape(Corners.Panel))
				.border(1.dp, colors.border, RoundedCornerShape(Corners.Panel))
				.padding(16.dp),
			verticalArrangement = Arrangement.spacedBy(10.dp),
		) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				horizontalArrangement = Arrangement.SpaceBetween,
				verticalAlignment = Alignment.CenterVertically,
			) {
				Text(
					text = tr(
						"enhance.running.counter",
						progress?.completedCount ?: 0,
						progress?.totalCount ?: 0,
					),
					style = typography.title.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textPrimary,
				)
				val overall = (progress?.overallProgress ?: 0f).coerceIn(0f, 1f)
				Text(
					text = "${(overall * 100f).roundToInt()}% · ${elapsedSec}s",
					style = typography.monoSmall.copy(fontSize = 11.sp),
					color = colors.textMuted,
				)
			}

			val overall = (progress?.overallProgress ?: 0f).coerceIn(0f, 1f)
			Box(
				modifier = Modifier
					.fillMaxWidth()
					.height(8.dp)
					.clip(RoundedCornerShape(4.dp))
					.background(colors.controlBackground),
			) {
				Box(
					modifier = Modifier
						.fillMaxHeight()
						.fillMaxWidth(overall)
						.background(colors.accent),
				)
			}

			val itemLabel = progress?.currentDisplayName.orEmpty()
			if (itemLabel.isNotBlank()) {
				Text(
					text = tr("enhance.running.currentItem", itemLabel),
					style = typography.body.copy(fontSize = 11.5.sp),
					color = colors.textPrimary,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
			}
			val statusMsg = progress?.statusMessage.orEmpty()
			if (statusMsg.isNotBlank()) {
				Text(
					text = statusMsg,
					style = typography.caption.copy(fontSize = 10.5.sp),
					color = colors.textMuted,
					maxLines = 2,
					overflow = TextOverflow.Ellipsis,
				)
			}
		}

		// Live Process Log Console always visible during RUNNING stage
		ProcessLogConsole(
			logs = ui.logs,
			expanded = true,
			collapsible = false,
			onToggleExpanded = {},
			onCopy = { copyToClipboard(controller.formatLogsForClipboard()) },
			onClear = { controller.clearLogs() },
			consoleHeight = 280.dp,
			modifier = Modifier.weight(1f),
		)
	}
}

@Composable
private fun ColumnScope.ReviewStageView(
	ui: TextureEnhanceUiState,
	controller: TextureEnhanceController,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var compareMode by remember { mutableStateOf(EnhanceCompareMode.SPLIT) }
	var backdropMode by remember { mutableStateOf(EnhanceBackdropMode.CHECKERBOARD) }
	var splitFraction by remember { mutableStateOf(0.5f) }
	var zoom by remember { mutableStateOf(1f) }
	var logExpanded by remember { mutableStateOf(false) }

	val selectedResult = ui.results.firstOrNull { it.planItem.itemKey == ui.selectedReviewKey }
		?: ui.results.firstOrNull()

	if (ui.commitError != null) {
		InlineBanner(text = ui.commitError, color = colors.error, container = colors.errorContainer)
	}

	Row(
		modifier = Modifier.weight(1f).fillMaxWidth(),
		horizontalArrangement = Arrangement.spacedBy(10.dp),
	) {
		// Left list of processed items
		Column(
			modifier = Modifier
				.width(280.dp)
				.fillMaxHeight()
				.background(colors.panelElevated, RoundedCornerShape(Corners.Control))
				.border(1.dp, colors.border, RoundedCornerShape(Corners.Control)),
		) {
			Row(
				modifier = Modifier
					.fillMaxWidth()
					.background(colors.windowBackground.copy(alpha = 0.55f))
					.padding(horizontal = 8.dp, vertical = 5.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Text(
					tr("enhance.review.listTitle", ui.results.size),
					style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textPrimary,
				)
			}
			Divider(color = colors.divider, thickness = 1.dp)

			LazyColumn(modifier = Modifier.fillMaxSize()) {
				items(ui.results, key = { it.planItem.itemKey }) { result ->
					val isSelected = result.planItem.itemKey == selectedResult?.planItem?.itemKey
					val hasDrift = result.output?.warnings?.contains(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT) == true
					ReviewItemRow(
						result = result,
						selected = isSelected,
						hasDrift = hasDrift,
						applyChecked = result.planItem.itemKey in ui.applyItemKeys,
						rebuildMeshChecked = result.planItem.itemKey in ui.rebuildMeshItemKeys,
						onSelect = { controller.selectReviewItem(result.planItem.itemKey) },
						onToggleApply = { controller.setReviewItemApply(result.planItem.itemKey, it) },
						onToggleRebuildMesh = { controller.setReviewItemRebuildMesh(result.planItem.itemKey, it) },
					)
					Divider(color = colors.divider.copy(alpha = 0.45f), thickness = 0.5.dp)
				}
			}
		}

		// Right comparator canvas + controls
		Column(
			modifier = Modifier.weight(1f).fillMaxHeight(),
			verticalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				CompactToggleChip(
					text = tr("enhance.compare.split"),
					selected = compareMode == EnhanceCompareMode.SPLIT,
					onToggle = { compareMode = EnhanceCompareMode.SPLIT },
					showCheckWhenSelected = false,
				)
				CompactToggleChip(
					text = tr("enhance.compare.sideBySide"),
					selected = compareMode == EnhanceCompareMode.SIDE_BY_SIDE,
					onToggle = { compareMode = EnhanceCompareMode.SIDE_BY_SIDE },
					showCheckWhenSelected = false,
				)
				Spacer(Modifier.width(4.dp))
				CompactToggleChip(
					text = tr("enhance.backdrop.checker"),
					selected = backdropMode == EnhanceBackdropMode.CHECKERBOARD,
					onToggle = { backdropMode = EnhanceBackdropMode.CHECKERBOARD },
					showCheckWhenSelected = false,
				)
				CompactToggleChip(
					text = tr("enhance.backdrop.black"),
					selected = backdropMode == EnhanceBackdropMode.BLACK,
					onToggle = { backdropMode = EnhanceBackdropMode.BLACK },
					showCheckWhenSelected = false,
				)
				CompactToggleChip(
					text = tr("enhance.backdrop.white"),
					selected = backdropMode == EnhanceBackdropMode.WHITE,
					onToggle = { backdropMode = EnhanceBackdropMode.WHITE },
					showCheckWhenSelected = false,
				)
				Spacer(Modifier.weight(1f))
				for (z in listOf(1f, 2f, 4f)) {
					CompactToggleChip(
						text = if (z == 1f) tr("enhance.compare.fit") else "${z.toInt()}×",
						selected = zoom == z,
						onToggle = { zoom = z },
						showCheckWhenSelected = false,
					)
				}
			}

			Box(
				modifier = Modifier
					.weight(1f)
					.fillMaxWidth()
					.clip(RoundedCornerShape(Corners.Control))
					.border(1.dp, colors.border, RoundedCornerShape(Corners.Control)),
			) {
				val beforeRaster = selectedResult?.planItem?.raster
				val afterRaster = selectedResult?.output?.raster
				if (beforeRaster != null && afterRaster != null) {
					BeforeAfterComparatorCanvas(
						before = beforeRaster,
						after = afterRaster,
						compareMode = compareMode,
						backdropMode = backdropMode,
						splitFraction = splitFraction,
						zoom = zoom,
						onSplitChange = { splitFraction = it },
						modifier = Modifier.fillMaxSize(),
					)
				} else {
					Box(
						Modifier.fillMaxSize().background(colors.inputBackground),
						contentAlignment = Alignment.Center,
					) {
						Text(
							text = selectedResult?.error ?: tr("enhance.review.noPreview"),
							style = typography.caption,
							color = if (selectedResult?.error != null) colors.error else colors.textMuted,
						)
					}
				}
			}

			selectedResult?.output?.let { out ->
				val hasDrift = AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT in out.warnings
				Row(
					modifier = Modifier.fillMaxWidth(),
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(10.dp),
				) {
					Text(
						text = "${selectedResult.planItem.displayName}: ${selectedResult.planItem.sourceWidth}×${selectedResult.planItem.sourceHeight} → ${out.raster.width}×${out.raster.height}",
						style = typography.monoSmall.copy(fontSize = 10.5.sp),
						color = colors.textPrimary,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
						modifier = Modifier.weight(1f),
					)
					Text(
						text = tr(
							"enhance.review.alignmentMetrics",
							"%.1f".format(out.alignmentDriftPx),
							"%.2f".format(out.alignmentIoU),
						),
						style = typography.monoSmall.copy(fontSize = 10.sp),
						color = if (hasDrift) colors.warning else colors.textMuted,
					)
				}
			}
		}
	}

	ProcessLogConsole(
		logs = ui.logs,
		expanded = logExpanded,
		collapsible = true,
		onToggleExpanded = { logExpanded = !logExpanded },
		onCopy = { copyToClipboard(controller.formatLogsForClipboard()) },
		onClear = { controller.clearLogs() },
		consoleHeight = 112.dp,
	)
}

@Composable
private fun ReviewItemRow(
	result: EnhanceExecutionItemResult,
	selected: Boolean,
	hasDrift: Boolean,
	applyChecked: Boolean,
	rebuildMeshChecked: Boolean,
	onSelect: () -> Unit,
	onToggleApply: (Boolean) -> Unit,
	onToggleRebuildMesh: (Boolean) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Column(
		modifier = Modifier
			.fillMaxWidth()
			.background(if (selected) colors.selection else Color.Transparent)
			.handCursor()
			.clickable(onClick = onSelect)
			.padding(horizontal = 8.dp, vertical = 6.dp),
		verticalArrangement = Arrangement.spacedBy(3.dp),
	) {
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Text(
				text = result.planItem.displayName,
				style = typography.body.copy(fontSize = 11.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
				color = if (selected) colors.selectionText else colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			if (hasDrift) {
				StatusPill(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT, colors.warning, colors.warning.copy(alpha = 0.18f))
			} else if (result.output?.cacheHit == true) {
				StatusPill(tr("enhance.badge.cached"), colors.highlight, colors.highlightContainer)
			}
		}
		if (result.succeeded && result.output != null) {
			Text(
				text = "${result.planItem.sourceWidth}×${result.planItem.sourceHeight} → ${result.output.raster.width}×${result.output.raster.height}",
				style = typography.monoSmall.copy(fontSize = 10.sp),
				color = colors.textMuted,
			)
			Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
				CompactCheckbox(
					checked = applyChecked,
					onCheckedChange = onToggleApply,
					label = tr("enhance.review.applyItem"),
				)
				CompactCheckbox(
					checked = rebuildMeshChecked,
					onCheckedChange = onToggleRebuildMesh,
					enabled = applyChecked,
					label = tr("enhance.review.rebuildMesh"),
				)
			}
		} else {
			Text(
				text = result.error ?: tr("enhance.review.failed"),
				style = typography.caption.copy(fontSize = 10.sp),
				color = colors.error,
				maxLines = 2,
				overflow = TextOverflow.Ellipsis,
			)
		}
	}
}

@Composable
private fun BeforeAfterComparatorCanvas(
	before: LayerRaster,
	after: LayerRaster,
	compareMode: EnhanceCompareMode,
	backdropMode: EnhanceBackdropMode,
	splitFraction: Float,
	zoom: Float,
	onSplitChange: (Float) -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val beforeBmp by produceState<ImageBitmap?>(null, before) {
		value = withContext(Dispatchers.Default) { rgbaImageBitmap(before.width, before.height, before.rgba) }
	}
	val afterBmp by produceState<ImageBitmap?>(null, after) {
		value = withContext(Dispatchers.Default) { rgbaImageBitmap(after.width, after.height, after.rgba) }
	}
	var pan by remember(before, after, zoom) { mutableStateOf(Offset.Zero) }
	val splitState = remember { mutableStateOf(splitFraction) }
	splitState.value = splitFraction

	Box(modifier = modifier) {
		Canvas(
			modifier = Modifier
				.fillMaxSize()
				.pointerHoverIcon(
					if (compareMode == EnhanceCompareMode.SPLIT) {
						PointerIcon(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.E_RESIZE_CURSOR))
					} else {
						PointerIcon(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.MOVE_CURSOR))
					},
				)
				.pointerInput(compareMode, zoom) {
					detectDragGestures { change, dragAmount ->
						change.consume()
						if (compareMode == EnhanceCompareMode.SPLIT && size.width > 0) {
							val next = (change.position.x / size.width.toFloat()).coerceIn(0.02f, 0.98f)
							onSplitChange(next)
						} else if (zoom > 1f) {
							pan += dragAmount
						}
					}
				},
		) {
			drawComparatorBackdrop(backdropMode, colors.checkerLight, colors.checkerDark)
			val b = beforeBmp
			val a = afterBmp
			if (b == null || a == null) return@Canvas

			val pad = 16.dp.toPx()
			if (compareMode == EnhanceCompareMode.SPLIT) {
				val availW = (size.width - pad * 2f).coerceAtLeast(1f)
				val availH = (size.height - pad * 2f).coerceAtLeast(1f)
				val fitScale = min(availW / a.width.toFloat(), availH / a.height.toFloat()) * zoom
				val drawW = (a.width * fitScale).roundToInt().coerceAtLeast(1)
				val drawH = (a.height * fitScale).roundToInt().coerceAtLeast(1)
				val dstX = ((size.width - drawW) / 2f + pan.x).roundToInt()
				val dstY = ((size.height - drawH) / 2f + pan.y).roundToInt()
				val splitX = (size.width * splitState.value).coerceIn(0f, size.width)

				clipRect(left = 0f, top = 0f, right = splitX, bottom = size.height) {
					drawImage(
						image = b,
						dstOffset = IntOffset(dstX, dstY),
						dstSize = IntSize(drawW, drawH),
						filterQuality = FilterQuality.None,
					)
				}
				clipRect(left = splitX, top = 0f, right = size.width, bottom = size.height) {
					drawImage(
						image = a,
						dstOffset = IntOffset(dstX, dstY),
						dstSize = IntSize(drawW, drawH),
						filterQuality = if (zoom >= 2f) FilterQuality.None else FilterQuality.Low,
					)
				}
				drawLine(
					color = colors.accent,
					start = Offset(splitX, 0f),
					end = Offset(splitX, size.height),
					strokeWidth = 2.dp.toPx(),
				)
				val handleRadius = 8.dp.toPx()
				drawCircle(
					color = colors.accent,
					radius = handleRadius,
					center = Offset(splitX, size.height / 2f),
				)
				drawCircle(
					color = colors.accentText,
					radius = handleRadius * 0.42f,
					center = Offset(splitX, size.height / 2f),
				)
			} else {
				val halfW = size.width / 2f
				val availW = (halfW - pad * 1.5f).coerceAtLeast(1f)
				val availH = (size.height - pad * 2f).coerceAtLeast(1f)
				val fitScale = min(availW / a.width.toFloat(), availH / a.height.toFloat()) * zoom
				val drawW = (a.width * fitScale).roundToInt().coerceAtLeast(1)
				val drawH = (a.height * fitScale).roundToInt().coerceAtLeast(1)
				val y = ((size.height - drawH) / 2f + pan.y).roundToInt()

				clipRect(0f, 0f, halfW, size.height) {
					val lx = ((halfW - drawW) / 2f + pan.x).roundToInt()
					drawImage(b, dstOffset = IntOffset(lx, y), dstSize = IntSize(drawW, drawH), filterQuality = FilterQuality.None)
				}
				clipRect(halfW, 0f, size.width, size.height) {
					val rx = (halfW + (halfW - drawW) / 2f + pan.x).roundToInt()
					drawImage(a, dstOffset = IntOffset(rx, y), dstSize = IntSize(drawW, drawH), filterQuality = FilterQuality.Low)
				}
				drawLine(colors.divider, Offset(halfW, 0f), Offset(halfW, size.height), strokeWidth = 1.dp.toPx())
			}
		}

		ComparatorTag(tr("enhance.compare.before"), Modifier.align(Alignment.TopStart).padding(8.dp))
		ComparatorTag(tr("enhance.compare.after"), Modifier.align(Alignment.TopEnd).padding(8.dp))
	}
}

private fun DrawScope.drawComparatorBackdrop(mode: EnhanceBackdropMode, checkerLight: Color, checkerDark: Color) {
	when (mode) {
		EnhanceBackdropMode.BLACK -> drawRect(Color.Black)
		EnhanceBackdropMode.WHITE -> drawRect(Color.White)
		EnhanceBackdropMode.CHECKERBOARD -> {
			drawRect(checkerLight)
			val cell = 10.dp.toPx().coerceAtLeast(4f)
			var y = 0f
			var row = 0
			while (y < size.height) {
				var x = if (row % 2 == 0) 0f else cell
				while (x < size.width) {
					drawRect(
						color = checkerDark,
						topLeft = Offset(x, y),
						size = Size(minOf(cell, size.width - x), minOf(cell, size.height - y)),
					)
					x += cell * 2f
				}
				y += cell
				row++
			}
		}
	}
}

@Composable
private fun ComparatorTag(text: String, modifier: Modifier = Modifier) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Box(
		modifier = modifier
			.clip(RoundedCornerShape(Corners.Control))
			.background(colors.panelBackground.copy(alpha = 0.85f))
			.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
			.padding(horizontal = 6.dp, vertical = 2.dp),
	) {
		Text(text, style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold), color = colors.textPrimary)
	}
}

@Composable
private fun StatusPill(text: String, tint: Color, container: Color) {
	val typography = LocalToolTypography.current
	Box(
		modifier = Modifier
			.clip(RoundedCornerShape(3.dp))
			.background(container)
			.padding(horizontal = 5.dp, vertical = 1.dp),
	) {
		Text(
			text = text,
			style = typography.monoSmall.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Medium),
			color = tint,
			maxLines = 1,
		)
	}
}

@Composable
private fun InlineBanner(text: String, color: Color, container: Color) {
	val typography = LocalToolTypography.current
	Box(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(Corners.Control))
			.background(container)
			.border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(Corners.Control))
			.padding(horizontal = 8.dp, vertical = 6.dp),
	) {
		Text(text = text, style = typography.caption.copy(fontSize = 10.5.sp), color = color)
	}
}

private fun presetLabelKey(preset: EnhanceRulePreset): String = when (preset) {
	EnhanceRulePreset.SMART_TIERED -> "enhance.preset.smartTiered"
	EnhanceRulePreset.UNIFORM_2X -> "enhance.preset.uniform2x"
	EnhanceRulePreset.UNIFORM_4X -> "enhance.preset.uniform4x"
	EnhanceRulePreset.CUSTOM_RULES -> "enhance.preset.customRules"
}

private fun installPhaseKey(phase: RuntimeInstallPhase): String = when (phase) {
	RuntimeInstallPhase.DETECTING_HARDWARE -> "enhance.local.phase.detecting"
	RuntimeInstallPhase.PROBING_MIRROR -> "enhance.local.phase.probing"
	RuntimeInstallPhase.DOWNLOADING -> "enhance.local.phase.downloading"
	RuntimeInstallPhase.VERIFYING -> "enhance.local.phase.verifying"
	RuntimeInstallPhase.EXTRACTING -> "enhance.local.phase.extracting"
	RuntimeInstallPhase.DONE -> "enhance.local.phase.done"
	RuntimeInstallPhase.FAILED -> "enhance.local.phase.failed"
}

private fun copyToClipboard(text: String) {
	runCatching {
		Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
	}
}
