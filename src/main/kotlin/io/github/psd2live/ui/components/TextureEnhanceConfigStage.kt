/**
 * Configuration stage view for the texture enhance workspace page, including provider selection,
 * scope and rule presets, and the dry-run preview queue.
 */
package io.github.psd2live.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.assetbridge.AssetBridgeProfilesState
import io.github.psd2live.application.assetbridge.CustomRuleThreshold
import io.github.psd2live.application.assetbridge.EnhancePlan
import io.github.psd2live.application.assetbridge.EnhancePlanAction
import io.github.psd2live.application.assetbridge.EnhancePlanFlag
import io.github.psd2live.application.assetbridge.EnhancePlanItem
import io.github.psd2live.application.assetbridge.EnhanceRulePreset
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.application.assetbridge.ImageBridgeProvider
import io.github.psd2live.application.assetbridge.LargeImageAction
import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.TextureEnhanceController
import io.github.psd2live.ui.state.TextureEnhanceUiState
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.views.InspectorSectionBox

@Composable
internal fun ColumnScope.ConfigureStageView(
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
	val selectedLayerIds = remember(state.selectedLayerIds, state.selectedLayerId) {
		state.selectedLayerIds.ifEmpty { setOfNotNull(state.selectedLayerId) }
	}
	val currentScopeMaterials = (ui.scope as? EnhanceScope.Materials)?.materialIds.orEmpty()
	val allBitmapMaterialIds = remember(state.assets) {
		state.assets.userAssets().mapTo(LinkedHashSet()) { it.id.raw }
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
		CompactDropdownRow(
			label = tr("enhance.rules.presetLabel"),
			options = EnhanceRulePreset.entries,
			selected = ui.ruleConfig.preset,
			onSelected = { controller.setRulePreset(it) },
			itemLabel = { tr(presetLabelKey(it)) },
			labelWidth = 68.dp,
			labelAlign = TextAlign.Start,
		)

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

			EnhanceSubCard(padding = 6.dp, spacing = 4.dp, backgroundAlpha = 0.5f) {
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
	plan: EnhancePlan,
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

private fun presetLabelKey(preset: EnhanceRulePreset): String = when (preset) {
	EnhanceRulePreset.SMART_TIERED -> "enhance.preset.smartTiered"
	EnhanceRulePreset.UNIFORM_2X -> "enhance.preset.uniform2x"
	EnhanceRulePreset.UNIFORM_4X -> "enhance.preset.uniform4x"
	EnhanceRulePreset.CUSTOM_RULES -> "enhance.preset.customRules"
}
