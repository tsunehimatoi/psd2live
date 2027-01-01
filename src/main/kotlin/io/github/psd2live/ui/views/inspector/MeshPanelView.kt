/**
 * Mesh settings dock panel for editing global defaults or per-ArtMesh overrides with live preview.
 */
package io.github.psd2live.ui.views

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillParameters
import io.github.psd2live.document.MeshFillRanges
import io.github.psd2live.core.MeshResolution
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.MeshUnits
import io.github.psd2live.i18n.tr
import io.github.psd2live.document.ComponentPalette
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.IconInfo
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Mesh settings dock tab: global defaults when nothing is selected; per-ArtMesh override
 * (live preview + OK / Cancel / Reset) when a drawable is selected.
 */
@Composable
internal fun MeshPanelView(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	modifier: Modifier = Modifier,
) {
	val isBusy = state.isAnalyzing || state.isGenerating
	val puppet = state.previewModel?.rig?.puppet
	val selectedLayerId = state.selectedLayerId
	val layerDrawableId = state.previewModel?.rig?.ownLayerIdByDrawableId?.entries
		?.firstOrNull { it.value == selectedLayerId }?.key
		?: selectedLayerId
	val selectedDrawable = puppet?.drawables?.firstOrNull {
		it.id.raw == layerDrawableId || it.id.raw == selectedLayerId
	}
	val layerId = selectedLayerId?.takeIf { selectedDrawable != null }
	var showHints by remember { mutableStateOf(false) }

	Column(
		modifier = modifier
			.fillMaxSize()
			.background(LocalToolColors.current.panelBackground),
	) {
		if (layerId == null || selectedDrawable == null) {
			GlobalMeshSettingsEditor(
				state = state,
				viewModel = viewModel,
				isBusy = isBusy,
				showHints = showHints,
				onToggleHints = { showHints = !showHints },
			)
		} else {
			SelectedMeshSettingsEditor(
				layerId = layerId,
				drawableName = selectedDrawable.name,
				isOverridden = state.meshOverrides.containsKey(layerId),
				defaultSettings = state.getDefaultMeshSettings(layerId),
				baselineSettings = state.getEffectiveMeshSettings(layerId),
				isBusy = isBusy,
				showHints = showHints,
				onToggleHints = { showHints = !showHints },
				viewModel = viewModel,
				reloadBaseline = { state.getEffectiveMeshSettings(layerId) },
				previewModel = state.previewModel,
				state = state,
			)
		}
	}
}

@Composable
internal fun MeshPanelInfoToggle(
	showHints: Boolean,
	onToggle: () -> Unit,
) {
	val colors = LocalToolColors.current
	PanelToolButton(
		label = "",
		showLabel = false,
		onClick = onToggle,
		enabled = true,
		active = showHints,
		tooltip = tr(if (showHints) "mesh.panel.hideHints" else "mesh.panel.showHints"),
	) {
		IconInfo(
			modifier = Modifier.size(11.dp),
			tint = if (showHints) colors.accent else colors.textMuted,
		)
	}
}

@Composable
private fun GlobalMeshSettingsEditor(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	isBusy: Boolean,
	showHints: Boolean,
	onToggleHints: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val settings = MeshSettings(
		outerMargin = state.meshOuterMargin,
		edgeMode = state.meshEdgeMode,
		edgeWidth = state.meshEdgeWidth,
		maxEdgeDistance = state.meshMaxEdgeDistance,
		interiorDensity = state.meshInteriorDensity,
		fillAlgorithm = state.meshFillAlgorithm,
		suppressBoundaryDiagonals = state.meshSuppressBoundaryDiagonals,
		fillParameters = state.meshFillParameters,
		wrap = state.meshWrap,
	)

	Column(modifier = Modifier.fillMaxSize()) {
		PanelToolbar(
			secondary = if (showHints) {
				{
					Text(
						text = tr("mesh.panel.globalHint"),
						style = typography.caption.copy(fontSize = 9.5.sp),
						color = colors.textMuted,
						modifier = Modifier.padding(horizontal = 4.dp),
					)
				}
			} else null,
		) {
			PanelToolbarTitle(tr("mesh.panel.globalTitle"), modifier = Modifier.padding(start = 4.dp).weight(1f))
			MeshPanelInfoToggle(showHints = showHints, onToggle = onToggleHints)
		}
		Column(
			modifier = Modifier
				.weight(1f)
				.fillMaxWidth()
				.verticalScroll(rememberScrollState())
				.padding(horizontal = 8.dp, vertical = 4.dp),
			verticalArrangement = Arrangement.spacedBy(4.dp),
		) {
			MeshSettingsFields(
				settings = settings,
				onChange = viewModel::setGlobalMeshSettings,
				enabled = !isBusy,
				showHints = showHints,
				onGestureStart = viewModel::beginEditorGesture,
				onGestureEnd = viewModel::endEditorGesture,
				onEditStart = { viewModel.beginEditorField("setGlobalMeshSettings.$it") },
				onEditEnd = { viewModel.endEditorField("setGlobalMeshSettings.$it") },
				advancedExtra = {
					MeshFormRow(label = tr("settings.alphaThreshold")) {
						CompactNumberSpinner(
							onEditStart = { viewModel.beginEditorField("setAlphaThreshold") },
							onEditEnd = { viewModel.endEditorField("setAlphaThreshold") },
							value = state.alphaThreshold.toDouble(),
							onValueChange = { viewModel.setAlphaThreshold(it.toInt()) },
							min = 0.0,
							max = 255.0,
							step = 1.0,
							decimals = 0,
							unit = tr("settings.unit.byte"),
							enabled = !isBusy,
							modifier = Modifier.weight(1f),
							height = 22.dp,
						)
					}
					if (showHints) Text(tr("mesh.settings.alphaThresholdHint"), style = typography.caption.copy(fontSize = 9.sp), color = colors.textMuted)
					CompactCheckbox(
						checked = state.meshAlphaCoverage,
						onCheckedChange = viewModel::setMeshAlphaCoverage,
						label = tr("mesh.settings.alphaCoverage"),
						enabled = !isBusy,
					)
					if (showHints) Text(tr("mesh.settings.alphaCoverageHint"), style = typography.caption.copy(fontSize = 9.sp), color = colors.textMuted)
					MeshUnitsToggle(state = state, viewModel = viewModel, enabled = !isBusy, showHints = showHints)
				},
			)
		}
	}
}

/** Whether mesh lengths follow the document's resolution; shows how many source pixels one unit is. */
@Composable
private fun MeshUnitsToggle(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	enabled: Boolean,
	showHints: Boolean,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val source = state.analysis?.source
	Text(
		tr("mesh.settings.unitsGroup"),
		style = typography.caption.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
		color = colors.textMuted,
	)
	CompactCheckbox(
		checked = state.meshUnits == MeshUnits.DOCUMENT,
		onCheckedChange = { viewModel.setMeshUnits(if (it) MeshUnits.DOCUMENT else MeshUnits.PIXELS) },
		label = tr("mesh.settings.unitsDocument"),
		enabled = enabled,
	)
	if (showHints || (source != null && state.meshUnits == MeshUnits.DOCUMENT)) {
		val scale = source?.let { MeshResolution.unitScale(state.meshUnits, it.widthPx, it.heightPx) } ?: 1f
		Text(
			if (showHints) tr("mesh.settings.unitsHint", MeshResolution.REFERENCE_SIDE.toString())
			else tr("mesh.settings.unitsScale", String.format(java.util.Locale.ROOT, "%.2f", scale)),
			style = typography.caption.copy(fontSize = 9.sp),
			color = colors.textMuted,
		)
	}
	CompactCheckbox(
		checked = state.meshTrace == io.github.psd2live.document.MeshTrace.TEXTURE,
		onCheckedChange = { viewModel.setMeshTrace(if (it) io.github.psd2live.document.MeshTrace.TEXTURE else io.github.psd2live.document.MeshTrace.CANVAS) },
		label = tr("mesh.settings.traceTexture"),
		enabled = enabled,
	)
	if (showHints) Text(tr("mesh.settings.traceHint", MeshResolution.MAX_DETAIL.toInt().toString()),
		style = typography.caption.copy(fontSize = 9.sp), color = colors.textMuted)
}

@Composable
private fun SelectedMeshSettingsEditor(
	layerId: String,
	drawableName: String,
	isOverridden: Boolean,
	defaultSettings: MeshSettings,
	baselineSettings: MeshSettings,
	isBusy: Boolean,
	showHints: Boolean,
	onToggleHints: () -> Unit,
	viewModel: PSD2LiveViewModel,
	reloadBaseline: () -> MeshSettings,
	previewModel: io.github.psd2live.core.RigPreviewModel?,
	state: io.github.psd2live.ui.state.PSD2LiveState,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var draft by remember(layerId, baselineSettings) { mutableStateOf(baselineSettings) }

	DisposableEffect(layerId) {
		onDispose { viewModel.cancelPartMeshSettingsPreview(layerId) }
	}

	Column(modifier = Modifier.fillMaxSize()) {
		PanelToolbar {
			val awtColor = ComponentPalette.strong(layerId)
			Box(
				modifier = Modifier
					.padding(start = 4.dp)
					.size(8.dp)
					.background(Color(awtColor.red, awtColor.green, awtColor.blue), RoundedCornerShape(2.dp)),
			)
			PanelToolbarTitle(drawableName, modifier = Modifier.weight(1f, fill = false))
			if (isOverridden) PanelToolbarText(tr("mesh.settings.overridden"), color = colors.accent)
			Spacer(Modifier.weight(1f))
			MeshPanelInfoToggle(showHints = showHints, onToggle = onToggleHints)
			if (isOverridden) {
				PanelResetButton(
					onClick = {
						viewModel.resetPartMeshSettings(layerId)
						draft = defaultSettings
					},
					enabled = !isBusy,
					tooltip = tr("canvas.hierarchy.resetItem"),
				)
			}
		}

		Column(
			modifier = Modifier
				.weight(1f)
				.fillMaxWidth()
				.verticalScroll(rememberScrollState())
				.padding(horizontal = 8.dp, vertical = 4.dp),
			verticalArrangement = Arrangement.spacedBy(4.dp),
		) {
			MeshSettingsFields(
				settings = draft,
				onChange = { next ->
					draft = next
					viewModel.previewPartMeshSettings(layerId, next)
				},
				enabled = !isBusy,
				showHints = showHints,
				advancedExtra = {
					MeshFormRow(label = tr("settings.alphaThreshold")) {
						CompactNumberSpinner(
							value = (draft.alphaThreshold ?: state.alphaThreshold).toDouble(),
							onValueChange = { value ->
								val next = draft.copy(alphaThreshold = value.toInt().coerceIn(0, 255))
								draft = next
								viewModel.previewPartMeshSettings(layerId, next)
							},
							min = 0.0,
							max = 255.0,
							step = 1.0,
							decimals = 0,
							unit = tr("settings.unit.byte"),
							enabled = !isBusy,
							modifier = Modifier.weight(1f),
							height = 22.dp,
						)
					}
					if (showHints) Text(tr("mesh.settings.alphaThresholdHint"), style = typography.caption.copy(fontSize = 9.sp), color = colors.textMuted)
					CompactCheckbox(
						checked = draft.alphaCoverage ?: state.meshAlphaCoverage,
						onCheckedChange = { enabled ->
							val next = draft.copy(alphaCoverage = enabled)
							draft = next
							viewModel.previewPartMeshSettings(layerId, next)
						},
						label = tr("mesh.settings.alphaCoverage"),
						enabled = !isBusy,
					)
					if (showHints) Text(tr("mesh.settings.alphaCoverageHint"), style = typography.caption.copy(fontSize = 9.sp), color = colors.textMuted)
				},
			)
		}

		// What the layer's mesh is now: its vertices, and the edge spacing in canvas units its settings give.
		val meshes = previewModel?.rig?.let { rig -> rig.puppet.drawables.filter { rig.layerIdByDrawableId[it.id.raw] == layerId } }.orEmpty()
		val unitScale = previewModel?.let { MeshResolution.unitScale(it.config, it.analysis.source) } ?: 1f
		Text(tr("mesh.settings.current", meshes.sumOf { it.mesh?.vertexCount ?: 0 }.toString(), "%.1f".format(draft.maxEdgeDistance * unitScale)),
			style = typography.caption.copy(fontSize = 9.sp), color = colors.textMuted, modifier = Modifier.padding(horizontal = 8.dp))
		val uncovered = remember(previewModel, layerId) { previewModel?.let { io.github.psd2live.core.MeshCoverage.uncovered(it, layerId) } }
		if (uncovered != null && uncovered >= 0.005f) Text(tr("mesh.settings.uncovered", "%.0f".format(uncovered * 100)),
			style = typography.caption.copy(fontSize = 9.sp), color = colors.warning, modifier = Modifier.padding(horizontal = 8.dp))
		// Or rebuild the inside along what the texture draws: creases, shading and pattern lines.
		meshes.firstOrNull { it.mesh != null }?.id?.raw?.let { mesh ->
			Box(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
				InspectorSectionBox(tr("mesh.structure.title")) {
					StructureMeshControls(viewModel, state, mesh, enabled = !isBusy)
				}
			}
		}
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.padding(horizontal = 8.dp, vertical = 8.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.SpaceBetween,
		) {
			CompactButton(
				text = tr("mesh.rebuild"),
				onClick = { viewModel.rebuildLayerMesh(layerId) },
				enabled = !isBusy,
				height = 24.dp,
			)
			Row(
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				CompactButton(
					text = tr("action.cancel"),
					onClick = {
						viewModel.cancelPartMeshSettingsPreview(layerId)
						draft = reloadBaseline()
					},
					enabled = !isBusy,
					height = 24.dp,
				)
				CompactButton(
					text = tr("action.ok"),
					onClick = { viewModel.confirmPartMeshSettingsPreview(layerId, draft) },
					isPrimary = true,
					enabled = !isBusy,
					height = 24.dp,
				)
			}
		}
	}
}

/**
 * Maps between dimensionless percentage budgets (higher = finer, 100% = proportional baseline)
 * and the durable [MeshSettings] spacing fields stored in documents.
 */
internal object MeshBudgetCodec {
	const val CONTOUR_BASE = 6.0f
	const val INTERIOR_BASE = 40.0f
	const val MIN_PERCENT = 20
	const val MAX_PERCENT = 400

	fun contourPercent(maxEdgeDistance: Float): Int =
		((CONTOUR_BASE / maxEdgeDistance.coerceIn(1.5f, 30f)) * 100f).roundToInt().coerceIn(MIN_PERCENT, MAX_PERCENT)

	fun maxEdgeDistance(percent: Int): Float =
		((CONTOUR_BASE / (percent.coerceIn(MIN_PERCENT, MAX_PERCENT) / 100f)) * 100f).roundToInt() / 100f

	fun interiorPercent(interiorDensity: Float): Int =
		((INTERIOR_BASE / interiorDensity.coerceIn(10f, 200f)) * 100f).roundToInt().coerceIn(MIN_PERCENT, MAX_PERCENT)

	fun interiorDensity(percent: Int): Float =
		((INTERIOR_BASE / (percent.coerceIn(MIN_PERCENT, MAX_PERCENT) / 100f)) * 100f).roundToInt() / 100f
}

private enum class MeshBudgetPreset(val labelKey: String, val contourPct: Int, val interiorPct: Int) {
	LIGHT("mesh.budget.preset.light", 65, 65),
	STANDARD("mesh.budget.preset.standard", 100, 100),
	FINE("mesh.budget.preset.fine", 150, 150),
}

@Composable
internal fun MeshSettingsFields(
	settings: MeshSettings,
	onChange: (MeshSettings) -> Unit,
	enabled: Boolean,
	showHints: Boolean,
	onGestureStart: () -> Unit = {},
	onGestureEnd: () -> Unit = {},
	onEditStart: (String) -> Unit = {},
	onEditEnd: (String) -> Unit = {},
	advancedExtra: (@Composable ColumnScope.() -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var showAdvanced by remember { mutableStateOf(false) }

	fun patch(
		outer: Float = settings.outerMargin,
		mode: MeshEdgeMode = settings.edgeMode,
		width: Float = settings.edgeWidth,
		edgeDistance: Float = settings.maxEdgeDistance,
		density: Float = settings.interiorDensity,
		suppressDiagonals: Boolean = settings.suppressBoundaryDiagonals,
		fillParams: MeshFillParameters = settings.fillParameters,
		wrap: Float = settings.wrap,
		alphaCoverage: Boolean? = settings.alphaCoverage,
		alphaThreshold: Int? = settings.alphaThreshold,
	) = onChange(
		settings.copy(
			outerMargin = outer,
			edgeMode = mode,
			edgeWidth = width,
			maxEdgeDistance = edgeDistance,
			interiorDensity = density,
			suppressBoundaryDiagonals = suppressDiagonals,
			fillParameters = fillParams,
			wrap = wrap,
			alphaCoverage = alphaCoverage,
			alphaThreshold = alphaThreshold,
		),
	)

	val contourPct = MeshBudgetCodec.contourPercent(settings.maxEdgeDistance)
	val interiorPct = MeshBudgetCodec.interiorPercent(settings.interiorDensity)

	Text(
		tr("mesh.budget.group"),
		style = typography.caption.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
		color = colors.textMuted,
	)
	Row(
		modifier = Modifier.fillMaxWidth(),
		horizontalArrangement = Arrangement.spacedBy(4.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		MeshBudgetPreset.entries.forEach { preset ->
			val active = abs(contourPct - preset.contourPct) <= 4 && abs(interiorPct - preset.interiorPct) <= 4
			CompactButton(
				text = tr(preset.labelKey),
				onClick = {
					patch(
						edgeDistance = MeshBudgetCodec.maxEdgeDistance(preset.contourPct),
						density = MeshBudgetCodec.interiorDensity(preset.interiorPct),
					)
				},
				isPrimary = active,
				enabled = enabled,
				height = 20.dp,
				modifier = Modifier.weight(1f),
			)
		}
	}
	MeshFormRow(label = tr("mesh.budget.contour")) {
		CompactSlider(
			value = contourPct.toFloat(),
			onValueChange = { patch(edgeDistance = MeshBudgetCodec.maxEdgeDistance(it.roundToInt())) },
			onValueChangeStarted = onGestureStart,
			onValueChangeFinished = onGestureEnd,
			valueRange = MeshBudgetCodec.MIN_PERCENT.toFloat()..MeshBudgetCodec.MAX_PERCENT.toFloat(),
			enabled = enabled,
			height = 14.dp,
			modifier = Modifier.weight(1f),
		)
		Spacer(Modifier.width(4.dp))
		CompactNumberSpinner(
			onEditStart = { onEditStart("maxEdgeDistance") },
			onEditEnd = { onEditEnd("maxEdgeDistance") },
			value = contourPct.toDouble(),
			onValueChange = { patch(edgeDistance = MeshBudgetCodec.maxEdgeDistance(it.roundToInt())) },
			min = MeshBudgetCodec.MIN_PERCENT.toDouble(),
			max = MeshBudgetCodec.MAX_PERCENT.toDouble(),
			step = 5.0,
			decimals = 0,
			unit = "%",
			enabled = enabled,
			modifier = Modifier.width(62.dp),
			height = 20.dp,
		)
	}
	if (showHints) {
		Text(
			tr("mesh.budget.contourHint"),
			style = typography.caption.copy(fontSize = 9.sp),
			color = colors.textMuted,
		)
	}
	MeshFormRow(label = tr("mesh.budget.interior")) {
		CompactSlider(
			value = interiorPct.toFloat(),
			onValueChange = { patch(density = MeshBudgetCodec.interiorDensity(it.roundToInt())) },
			onValueChangeStarted = onGestureStart,
			onValueChangeFinished = onGestureEnd,
			valueRange = MeshBudgetCodec.MIN_PERCENT.toFloat()..MeshBudgetCodec.MAX_PERCENT.toFloat(),
			enabled = enabled,
			height = 14.dp,
			modifier = Modifier.weight(1f),
		)
		Spacer(Modifier.width(4.dp))
		CompactNumberSpinner(
			onEditStart = { onEditStart("interiorDensity") },
			onEditEnd = { onEditEnd("interiorDensity") },
			value = interiorPct.toDouble(),
			onValueChange = { patch(density = MeshBudgetCodec.interiorDensity(it.roundToInt())) },
			min = MeshBudgetCodec.MIN_PERCENT.toDouble(),
			max = MeshBudgetCodec.MAX_PERCENT.toDouble(),
			step = 5.0,
			decimals = 0,
			unit = "%",
			enabled = enabled,
			modifier = Modifier.width(62.dp),
			height = 20.dp,
		)
	}
	if (showHints) {
		Text(
			tr("mesh.budget.interiorHint"),
			style = typography.caption.copy(fontSize = 9.sp),
			color = colors.textMuted,
		)
	}

	Text(
		tr("mesh.settings.shapeGroup"),
		style = typography.caption.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
		color = colors.textMuted,
	)
	CompactDropdown(
		items = MeshEdgeMode.entries,
		selectedItem = settings.edgeMode,
		onItemSelected = { patch(mode = it) },
		itemLabel = { tr("mesh.settings.edgeMode.${it.name}") },
		enabled = enabled,
		modifier = Modifier.fillMaxWidth(),
	)
	if (showHints) {
		Text(
			tr("mesh.settings.edgeModeHint.${settings.edgeMode.name}"),
			style = typography.caption.copy(fontSize = 9.sp),
			color = colors.textMuted,
		)
	}
	if (settings.edgeMode == MeshEdgeMode.SINGLE) {
		MeshFormRow(label = tr("settings.meshOuterMargin")) {
			CompactSlider(
				value = settings.outerMargin,
				onValueChange = { patch(outer = it) },
				onValueChangeStarted = onGestureStart,
				onValueChangeFinished = onGestureEnd,
				valueRange = 0f..32f,
				enabled = enabled,
				height = 14.dp,
				modifier = Modifier.weight(1f),
			)
			Spacer(Modifier.width(4.dp))
			CompactNumberSpinner(
				onEditStart = { onEditStart("outerMargin") },
				onEditEnd = { onEditEnd("outerMargin") },
				value = settings.outerMargin.toDouble(),
				onValueChange = { patch(outer = it.toFloat()) },
				min = 0.0,
				max = 32.0,
				step = 0.5,
				decimals = 1,
				unit = "",
				enabled = enabled,
				modifier = Modifier.width(62.dp),
				height = 20.dp,
			)
		}
	} else {
		MeshFormRow(label = tr("mesh.settings.edgeWidth")) {
			CompactSlider(
				value = settings.edgeWidth,
				onValueChange = { patch(width = it) },
				onValueChangeStarted = onGestureStart,
				onValueChangeFinished = onGestureEnd,
				valueRange = 0.5f..32f,
				enabled = enabled,
				height = 14.dp,
				modifier = Modifier.weight(1f),
			)
			Spacer(Modifier.width(4.dp))
			CompactNumberSpinner(
				onEditStart = { onEditStart("edgeWidth") },
				onEditEnd = { onEditEnd("edgeWidth") },
				value = settings.edgeWidth.toDouble(),
				onValueChange = { patch(width = it.toFloat()) },
				min = 0.5,
				max = 32.0,
				step = 0.5,
				decimals = 1,
				unit = "",
				enabled = enabled,
				modifier = Modifier.width(62.dp),
				height = 20.dp,
			)
		}
	}

	val toggleShape = RoundedCornerShape(Corners.Control)
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.padding(top = 4.dp)
			.clip(toggleShape)
			.clickable(
				interactionSource = remember { MutableInteractionSource() },
				indication = null,
				onClick = { showAdvanced = !showAdvanced },
			)
			.handCursor()
			.padding(vertical = 3.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(4.dp),
	) {
		Text(
			text = if (showAdvanced) "▾" else "▸",
			style = typography.monoSmall,
			color = colors.textMuted,
		)
		Text(
			text = tr("mesh.settings.advancedGroup"),
			style = typography.caption.copy(fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textMuted,
		)
	}
	AnimatedVisibility(
		visible = showAdvanced,
		enter = expandVertically(tween(Motion.Fold, easing = FastOutSlowInEasing)) +
			fadeIn(tween(Motion.Fade, easing = LinearOutSlowInEasing)),
		exit = shrinkVertically(tween(Motion.Instant, easing = FastOutLinearInEasing)) +
			fadeOut(tween(Motion.Instant, easing = FastOutLinearInEasing)),
	) {
		Column(
			modifier = Modifier.fillMaxWidth(),
			verticalArrangement = Arrangement.spacedBy(4.dp),
		) {
			val sl = settings.fillParameters.streamline
			val creasePct = (sl.creaseSensitivity.coerceIn(MeshFillRanges.creaseSensitivity) * 100f).roundToInt()
			MeshFormRow(label = tr("mesh.settings.creaseSensitivity")) {
				CompactSlider(
					value = creasePct.toFloat(),
					onValueChange = {
						val s = (it.roundToInt() / 100f).coerceIn(MeshFillRanges.creaseSensitivity)
						patch(fillParams = settings.fillParameters.copy(streamline = sl.copy(creaseSensitivity = s)))
					},
					onValueChangeStarted = onGestureStart,
					onValueChangeFinished = onGestureEnd,
					valueRange = 0f..250f,
					enabled = enabled,
					height = 14.dp,
					modifier = Modifier.weight(1f),
				)
				Spacer(Modifier.width(4.dp))
				CompactNumberSpinner(
					onEditStart = { onEditStart("creaseSensitivity") },
					onEditEnd = { onEditEnd("creaseSensitivity") },
					value = creasePct.toDouble(),
					onValueChange = {
						val s = (it.roundToInt() / 100f).coerceIn(MeshFillRanges.creaseSensitivity)
						patch(fillParams = settings.fillParameters.copy(streamline = sl.copy(creaseSensitivity = s)))
					},
					min = 0.0,
					max = 250.0,
					step = 10.0,
					decimals = 0,
					unit = "%",
					enabled = enabled,
					modifier = Modifier.width(62.dp),
					height = 20.dp,
				)
			}
			if (showHints) {
				Text(
					tr("mesh.settings.creaseSensitivityHint"),
					style = typography.caption.copy(fontSize = 9.sp),
					color = colors.textMuted,
				)
			}

			val edgeRatio = settings.fillParameters.poisson.edgeRatio.coerceIn(MeshFillRanges.edgeRatio)
			MeshFormRow(label = tr("mesh.settings.edgeRatio")) {
				CompactSlider(
					value = edgeRatio,
					onValueChange = {
						val r = (it * 20f).roundToInt() / 20f
						patch(fillParams = settings.fillParameters.copy(poisson = settings.fillParameters.poisson.copy(edgeRatio = r.coerceIn(MeshFillRanges.edgeRatio))))
					},
					onValueChangeStarted = onGestureStart,
					onValueChangeFinished = onGestureEnd,
					valueRange = MeshFillRanges.edgeRatio,
					enabled = enabled,
					height = 14.dp,
					modifier = Modifier.weight(1f),
				)
				Spacer(Modifier.width(4.dp))
				CompactNumberSpinner(
					onEditStart = { onEditStart("edgeRatio") },
					onEditEnd = { onEditEnd("edgeRatio") },
					value = edgeRatio.toDouble(),
					onValueChange = {
						patch(fillParams = settings.fillParameters.copy(poisson = settings.fillParameters.poisson.copy(edgeRatio = it.toFloat().coerceIn(MeshFillRanges.edgeRatio))))
					},
					min = MeshFillRanges.edgeRatio.start.toDouble(),
					max = MeshFillRanges.edgeRatio.endInclusive.toDouble(),
					step = 0.1,
					decimals = 2,
					unit = "",
					enabled = enabled,
					modifier = Modifier.width(62.dp),
					height = 20.dp,
				)
			}
			if (showHints) {
				Text(
					tr("mesh.settings.edgeRatioHint"),
					style = typography.caption.copy(fontSize = 9.sp),
					color = colors.textMuted,
				)
			}

			val sharpAngle = sl.sharpAngle.coerceIn(MeshFillRanges.sharpAngle)
			MeshFormRow(label = tr("mesh.settings.sharpAngle")) {
				CompactSlider(
					value = sharpAngle,
					onValueChange = {
						patch(fillParams = settings.fillParameters.copy(streamline = sl.copy(sharpAngle = it.roundToInt().toFloat().coerceIn(MeshFillRanges.sharpAngle))))
					},
					onValueChangeStarted = onGestureStart,
					onValueChangeFinished = onGestureEnd,
					valueRange = MeshFillRanges.sharpAngle,
					enabled = enabled,
					height = 14.dp,
					modifier = Modifier.weight(1f),
				)
				Spacer(Modifier.width(4.dp))
				CompactNumberSpinner(
					onEditStart = { onEditStart("sharpAngle") },
					onEditEnd = { onEditEnd("sharpAngle") },
					value = sharpAngle.toDouble(),
					onValueChange = {
						patch(fillParams = settings.fillParameters.copy(streamline = sl.copy(sharpAngle = it.toFloat().coerceIn(MeshFillRanges.sharpAngle))))
					},
					min = MeshFillRanges.sharpAngle.start.toDouble(),
					max = MeshFillRanges.sharpAngle.endInclusive.toDouble(),
					step = 2.0,
					decimals = 0,
					unit = "°",
					enabled = enabled,
					modifier = Modifier.width(62.dp),
					height = 20.dp,
				)
			}
			if (showHints) {
				Text(
					tr("mesh.settings.sharpAngleHint"),
					style = typography.caption.copy(fontSize = 9.sp),
					color = colors.textMuted,
				)
			}

			if (settings.edgeMode != MeshEdgeMode.SINGLE) {
				val bandRatio = sl.edgeBandStepRatio.coerceIn(MeshFillRanges.edgeBandStepRatio)
				MeshFormRow(label = tr("mesh.settings.edgeBandStepRatio")) {
					CompactSlider(
						value = bandRatio,
						onValueChange = {
							val r = (it * 20f).roundToInt() / 20f
							patch(fillParams = settings.fillParameters.copy(streamline = sl.copy(edgeBandStepRatio = r.coerceIn(MeshFillRanges.edgeBandStepRatio))))
						},
						onValueChangeStarted = onGestureStart,
						onValueChangeFinished = onGestureEnd,
						valueRange = MeshFillRanges.edgeBandStepRatio,
						enabled = enabled,
						height = 14.dp,
						modifier = Modifier.weight(1f),
					)
					Spacer(Modifier.width(4.dp))
					CompactNumberSpinner(
						onEditStart = { onEditStart("edgeBandStepRatio") },
						onEditEnd = { onEditEnd("edgeBandStepRatio") },
						value = bandRatio.toDouble(),
						onValueChange = {
							patch(fillParams = settings.fillParameters.copy(streamline = sl.copy(edgeBandStepRatio = it.toFloat().coerceIn(MeshFillRanges.edgeBandStepRatio))))
						},
						min = MeshFillRanges.edgeBandStepRatio.start.toDouble(),
						max = MeshFillRanges.edgeBandStepRatio.endInclusive.toDouble(),
						step = 0.1,
						decimals = 2,
						unit = "",
						enabled = enabled,
						modifier = Modifier.width(62.dp),
						height = 20.dp,
					)
				}
				if (showHints) {
					Text(
						tr("mesh.settings.edgeBandStepRatioHint"),
						style = typography.caption.copy(fontSize = 9.sp),
						color = colors.textMuted,
					)
				}
			}

			val maxVerts = sl.maxInteriorVertices.coerceIn(MeshFillRanges.maxInteriorVertices)
			MeshFormRow(label = tr("mesh.settings.maxInteriorVertices")) {
				CompactSlider(
					value = maxVerts.toFloat(),
					onValueChange = {
						val v = ((it / 50f).roundToInt() * 50).coerceIn(MeshFillRanges.maxInteriorVertices)
						patch(fillParams = settings.fillParameters.copy(streamline = sl.copy(maxInteriorVertices = v)))
					},
					onValueChangeStarted = onGestureStart,
					onValueChangeFinished = onGestureEnd,
					valueRange = MeshFillRanges.maxInteriorVertices.first.toFloat()..MeshFillRanges.maxInteriorVertices.last.toFloat(),
					enabled = enabled,
					height = 14.dp,
					modifier = Modifier.weight(1f),
				)
				Spacer(Modifier.width(4.dp))
				CompactNumberSpinner(
					onEditStart = { onEditStart("maxInteriorVertices") },
					onEditEnd = { onEditEnd("maxInteriorVertices") },
					value = maxVerts.toDouble(),
					onValueChange = {
						patch(fillParams = settings.fillParameters.copy(streamline = sl.copy(maxInteriorVertices = it.roundToInt().coerceIn(MeshFillRanges.maxInteriorVertices))))
					},
					min = MeshFillRanges.maxInteriorVertices.first.toDouble(),
					max = MeshFillRanges.maxInteriorVertices.last.toDouble(),
					step = 100.0,
					decimals = 0,
					unit = "",
					enabled = enabled,
					modifier = Modifier.width(62.dp),
					height = 20.dp,
				)
			}
			if (showHints) {
				Text(
					tr("mesh.settings.maxInteriorVerticesHint"),
					style = typography.caption.copy(fontSize = 9.sp),
					color = colors.textMuted,
				)
			}

			MeshFormRow(label = tr("mesh.settings.wrap")) {
				CompactSlider(
					value = settings.wrap,
					onValueChange = { patch(wrap = it) },
					onValueChangeStarted = onGestureStart,
					onValueChangeFinished = onGestureEnd,
					valueRange = io.github.psd2live.core.MeshWrap.range,
					enabled = enabled,
					height = 14.dp,
					modifier = Modifier.weight(1f),
				)
				Spacer(Modifier.width(4.dp))
				CompactNumberSpinner(
					onEditStart = { onEditStart("wrap") },
					onEditEnd = { onEditEnd("wrap") },
					value = settings.wrap.toDouble(),
					onValueChange = { patch(wrap = it.toFloat()) },
					min = io.github.psd2live.core.MeshWrap.range.start.toDouble(),
					max = io.github.psd2live.core.MeshWrap.range.endInclusive.toDouble(),
					step = 1.0,
					decimals = 1,
					unit = "",
					enabled = enabled,
					modifier = Modifier.width(62.dp),
					height = 20.dp,
				)
			}
			if (showHints) {
				Text(
					tr("mesh.settings.wrapHint"),
					style = typography.caption.copy(fontSize = 9.sp),
					color = colors.textMuted,
				)
			}
			CompactCheckbox(
				checked = settings.suppressBoundaryDiagonals,
				onCheckedChange = { patch(suppressDiagonals = it) },
				label = tr("mesh.settings.suppressBoundaryDiagonals"),
				enabled = enabled,
			)
			if (showHints) {
				Text(
					tr("mesh.settings.topologyHint"),
					style = typography.caption.copy(fontSize = 9.sp),
					color = colors.textMuted,
				)
			}
			advancedExtra?.invoke(this)
		}
	}
}

@Composable
internal fun MeshFormRow(
	label: String,
	content: @Composable RowScope.() -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(
		modifier = Modifier.fillMaxWidth(),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Text(
			text = label,
			style = typography.body.copy(fontSize = 10.5.sp),
			color = colors.textPrimary,
			modifier = Modifier.width(76.dp),
			textAlign = TextAlign.Right,
		)
		Spacer(Modifier.width(5.dp))
		content()
	}
}
