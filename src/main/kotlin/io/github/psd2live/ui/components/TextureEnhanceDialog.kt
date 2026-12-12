package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.geometry.Rect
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
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.assetbridge.AssetBridgeConstants
import io.github.psd2live.application.assetbridge.AssetBridgeProfile
import io.github.psd2live.application.assetbridge.CustomRuleThreshold
import io.github.psd2live.application.assetbridge.EnhanceExecutionItemResult
import io.github.psd2live.application.assetbridge.EnhancePlanAction
import io.github.psd2live.application.assetbridge.EnhancePlanFlag
import io.github.psd2live.application.assetbridge.EnhancePlanItem
import io.github.psd2live.application.assetbridge.EnhanceRulePreset
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.application.assetbridge.ImageBridgeProvider
import io.github.psd2live.application.assetbridge.LargeImageAction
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Unified Texture Upscaling & Asset Bridge dialog supporting:
 * 1) Configuration, provider/runtime setup, and dry-run preview queue
 * 2) Cancelable background execution with live progress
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
		fit = { maxW, maxH -> DpSize(minOf(980.dp, maxW), minOf(740.dp, maxH)) },
		title = tr("enhance.dialog.title"),
		subtitle = tr("enhance.dialog.subtitle"),
		onDismiss = { viewModel.dismissTextureEnhance() },
		dismissible = ui.stage != TextureEnhanceStage.RUNNING && !ui.committing,
		scrollable = false,
		headerDivider = true,
		bodyPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
		bodySpacing = 8.dp,
		titleTrailing = {
			PrivacyBadge(isLocal = activeProvider?.isLocal ?: true)
		},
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
			TextureEnhanceStage.RUNNING -> RunningStageView(ui = ui)
			TextureEnhanceStage.REVIEW -> ReviewStageView(ui = ui, controller = controller)
		}
	}
}

@Composable
private fun PrivacyBadge(isLocal: Boolean) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val tint = if (isLocal) colors.highlight else colors.warning
	val bg = if (isLocal) colors.highlightContainer else colors.warning.copy(alpha = 0.16f)
	Row(
		modifier = Modifier
			.clip(RoundedCornerShape(10.dp))
			.background(bg)
			.padding(horizontal = 8.dp, vertical = 3.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(5.dp),
	) {
		Box(Modifier.size(6.dp).clip(CircleShape).background(tint))
		Text(
			text = tr(if (isLocal) "enhance.privacy.local" else "enhance.privacy.cloud"),
			style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
			color = tint,
			maxLines = 1,
		)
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

	// Top Provider selector bar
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
			items = ui.profilesState.profiles,
			selectedItem = activeProfile,
			onItemSelected = { controller.selectProfile(it.id) },
			itemLabel = { p ->
				val typeLabel = tr(TextureEnhanceController.providerDisplayNameKey(p.providerId))
				if (p.name.equals(typeLabel, ignoreCase = true)) p.name else "${p.name} · $typeLabel"
			},
			modifier = Modifier.weight(1f),
			menuMaxHeight = 240.dp,
		)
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
				.width(350.dp)
				.fillMaxHeight()
				.verticalScroll(rememberScrollState()),
			verticalArrangement = Arrangement.spacedBy(8.dp),
		) {
			// Provider status / quick setup card
			if (activeProfile.providerId == BuiltInNcnnProvider.ID) {
				BuiltInNcnnStatusCard(ui = ui, controller = controller)
			} else {
				ExternalProviderQuickCard(
					ui = ui,
					profile = activeProfile,
					provider = provider,
					validationErrors = validationErrors,
					controller = controller,
					onOpenSettings = onOpenSettings,
				)
			}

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
}

@Composable
private fun BuiltInNcnnStatusCard(
	ui: TextureEnhanceUiState,
	controller: TextureEnhanceController,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val window = LocalAwtWindow.current
	val (runtimeId, artifact) = controller.activeBuiltinArtifact()
	val models = controller.installer.manifest.models
	val activeModel = controller.activeBuiltinModel() ?: models.firstOrNull()
	val denoiseLevel = ui.activeProfile.config["denoiseLevel"]?.jsonPrimitive?.intOrNull ?: 0
	val unpinnedSha = artifact?.sha256.isNullOrBlank()
	val approxMb = ((artifact?.estimatedBytes ?: 40_000_000L) / (1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)

	InspectorSectionBox(tr("enhance.ncnn.cardTitle")) {
		// Runtime readiness status row
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.SpaceBetween,
		) {
			Row(
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Box(
					Modifier.size(7.dp).clip(CircleShape)
						.background(if (ui.runtimeInstalled) colors.success else colors.warning),
				)
				Text(
					text = if (ui.runtimeInstalled) {
						tr("enhance.ncnn.statusReady", runtimeId)
					} else {
						tr("enhance.ncnn.statusMissing", runtimeId, approxMb)
					},
					style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
					color = if (ui.runtimeInstalled) colors.textPrimary else colors.warning,
				)
			}
			Text(
				text = "MIT / BSD-3",
				style = typography.monoSmall.copy(fontSize = 9.5.sp),
				color = colors.textMuted,
			)
		}

		// Model picker
		if (activeModel != null && models.isNotEmpty()) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Text(
					tr("enhance.ncnn.model"),
					style = typography.caption.copy(fontSize = 10.5.sp),
					color = colors.textMuted,
					modifier = Modifier.width(68.dp),
				)
				CompactDropdown(
					items = models,
					selectedItem = activeModel,
					onItemSelected = { controller.selectBuiltinModel(it.id) },
					itemLabel = { tr(it.displayNameKey) },
					modifier = Modifier.weight(1f),
				)
			}

			if (activeModel.supportsDenoise) {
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
					val levels = listOf(-1, 0, 1, 2, 3)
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

		// Install / Offline import controls when runtime is not installed
		if (!ui.runtimeInstalled) {
			Divider(color = colors.divider, thickness = 0.5.dp, modifier = Modifier.padding(vertical = 2.dp))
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
						style = typography.caption.copy(fontSize = 10.5.sp),
						color = colors.textMuted,
						modifier = Modifier.width(68.dp),
					)
					CompactDropdown(
						items = mirrors,
						selectedItem = ui.selectedMirror.takeIf { it in mirrors } ?: mirrors.first(),
						onItemSelected = { controller.setSelectedMirror(it) },
						itemLabel = { it.removePrefix("https://").removePrefix("http://") },
						modifier = Modifier.weight(1f),
						enabled = !ui.runtimeInstalling,
					)
				}
			}

			// Optional / required SHA-256 input when manifest digest is unpinned
			Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
				Text(
					text = tr(if (unpinnedSha) "enhance.ncnn.shaUnpinnedHint" else "enhance.ncnn.shaOptionalHint"),
					style = typography.caption.copy(fontSize = 10.sp, lineHeight = 13.sp),
					color = if (unpinnedSha) colors.warning else colors.textMuted,
				)
				CompactTextField(
					value = ui.offlineSha256,
					onValueChange = { controller.setOfflineSha256(it.trim()) },
					placeholder = tr("enhance.ncnn.shaPlaceholder"),
					isMono = true,
					enabled = !ui.runtimeInstalling,
					modifier = Modifier.fillMaxWidth(),
				)
			}

			if (ui.runtimeInstalling) {
				ProgressBarRow(
					progress = ui.runtimeInstallProgress,
					status = ui.runtimeInstallStatus.ifBlank { tr("enhance.ncnn.installing") },
					onCancel = { controller.cancelInstall() },
				)
			} else {
				Row(
					modifier = Modifier.fillMaxWidth(),
					horizontalArrangement = Arrangement.spacedBy(6.dp),
				) {
					CompactButton(
						text = tr("enhance.ncnn.installOneClick"),
						onClick = { controller.installActiveRuntime() },
						isPrimary = true,
						height = 24.dp,
						modifier = Modifier.weight(1f),
					)
					CompactButton(
						text = tr("enhance.ncnn.importOfflineZip"),
						onClick = {
							NativeFilePicker.chooseZipFile(window, tr("enhance.ncnn.importOfflineZip"))?.let { path ->
								controller.importOfflineRuntimeZip(Path.of(path))
							}
						},
						height = 24.dp,
						modifier = Modifier.weight(1f),
					)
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
private fun ExternalProviderQuickCard(
	ui: TextureEnhanceUiState,
	profile: AssetBridgeProfile,
	provider: ImageBridgeProvider?,
	validationErrors: List<String>,
	controller: TextureEnhanceController,
	onOpenSettings: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val pid = profile.providerId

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

	InspectorSectionBox(tr("enhance.quickConfig.title", profile.name)) {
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
			val updates = LinkedHashMap<String, kotlinx.serialization.json.JsonElement?>()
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
		// Header bar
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

		// Status badges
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
private fun RunningStageView(ui: TextureEnhanceUiState) {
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

	Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
		Column(
			modifier = Modifier
				.widthIn(max = 460.dp)
				.fillMaxWidth()
				.background(colors.panelElevated, RoundedCornerShape(Corners.Panel))
				.border(1.dp, colors.border, RoundedCornerShape(Corners.Panel))
				.padding(18.dp),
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
				Text(
					text = "${elapsedSec}s",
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
			// Comparator toolbar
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

			// Comparator viewport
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

			// Selected item metrics strip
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
	val typography = LocalToolTypography.current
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

				// Left side: Before (source pixels)
				clipRect(left = 0f, top = 0f, right = splitX, bottom = size.height) {
					drawImage(
						image = b,
						dstOffset = IntOffset(dstX, dstY),
						dstSize = IntSize(drawW, drawH),
						filterQuality = FilterQuality.None,
					)
				}
				// Right side: After (enhanced pixels)
				clipRect(left = splitX, top = 0f, right = size.width, bottom = size.height) {
					drawImage(
						image = a,
						dstOffset = IntOffset(dstX, dstY),
						dstSize = IntSize(drawW, drawH),
						filterQuality = if (zoom >= 2f) FilterQuality.None else FilterQuality.Low,
					)
				}
				// Divider line and grab handle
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
				// Side-by-side mode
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

		// Corner Before / After labels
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
private fun ProgressBarRow(
	progress: Float,
	status: String,
	onCancel: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Box(
				modifier = Modifier
					.weight(1f)
					.height(6.dp)
					.clip(RoundedCornerShape(3.dp))
					.background(colors.controlBackground),
			) {
				Box(
					modifier = Modifier
						.fillMaxHeight()
						.fillMaxWidth(progress.coerceIn(0f, 1f))
						.background(colors.accent),
				)
			}
			Text(
				"${(progress * 100f).roundToInt()}%",
				style = typography.monoSmall.copy(fontSize = 10.sp),
				color = colors.accent,
			)
			CompactButton(tr("action.cancel"), onClick = onCancel, height = 20.dp)
		}
		if (status.isNotBlank()) {
			Text(status, style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
		}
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
			.padding(horizontal = 8.dp, vertical = 5.dp),
	) {
		Text(text, style = typography.caption.copy(fontSize = 10.5.sp), color = color)
	}
}

private fun presetLabelKey(preset: EnhanceRulePreset): String = when (preset) {
	EnhanceRulePreset.SMART_TIERED -> "enhance.preset.smartTiered"
	EnhanceRulePreset.UNIFORM_2X -> "enhance.preset.uniform2x"
	EnhanceRulePreset.UNIFORM_4X -> "enhance.preset.uniform4x"
	EnhanceRulePreset.CUSTOM_RULES -> "enhance.preset.customRules"
}
