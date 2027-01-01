/** Single-parameter and linked-pair row composables for the parameters panel and audition pads. */
package io.github.psd2live.ui.views

import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import io.github.psd2live.render.WindowGpu
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.ParameterKeyMarks
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.SliderKeyShape
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import java.awt.Cursor
import kotlin.math.abs
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.document.ParameterKind

@Composable
internal fun ParameterRowItem(
	param: Parameter,
	depth: Int,
	rowState: ParameterRowState,
	viewModel: PSD2LiveViewModel,
	keyMarks: ParameterKeyMarks?,
    related: Boolean,
    selectedKeys: List<Float>,
	nextSiblingParam: Parameter?,
	ringMode: Boolean = false,
	ringHeight: Dp = 86.dp,
	onToggleRingMode: () -> Unit = {},
	onRingHeightChange: (Dp) -> Unit = {},
	onRingHeightChangeFinished: (Dp) -> Unit = {},
	onLinkWith: (String) -> Unit,
	onSelectBoundObjects: () -> Unit,
	onKeyHover: (key: Float?, trackCoords: LayoutCoordinates?, localY: Float) -> Unit,
	onDragPress: (localPos: Offset, rowCoords: LayoutCoordinates) -> Unit,
	holeGpu: WindowGpu?,
	holePrefix: String,
	holeEnabled: Boolean,
	rowParentBgArgb: Int,
	isResizing: Boolean = false,
) {
	val colors = LocalToolColors.current
	val isLocked = param.id in rowState.locked
	val controlled = param.id.raw in LocalParameterPhysicsStatus.current.controlled
	val useHole = holeGpu != null && holeGpu.composited.value
	val binding = rememberParameterLiveBinding(param, rowState, viewModel, useHole)
	val slotVersion = binding.slotVersion
	val holeLayer = remember(holePrefix) { "$holePrefix:panel_holes" }
	val currentValue = binding.currentValue
	val changed = binding.changed.value
	val rowBgArgb = if (isLocked) compositeOverArgb(colors.selection.copy(alpha = 0.22f).toSkiaArgb(), rowParentBgArgb) else rowParentBgArgb
	val sliderMarks = remember(keyMarks) { keyMarks.toSliderMarks() }
	val rowCoords = remember { LayoutCoordsBox() }
	val canLink = nextSiblingParam != null &&
		param.kind != ParameterKind.BLEND_SHAPE &&
		nextSiblingParam.kind != ParameterKind.BLEND_SHAPE
	val showRingToggle = param.repeat
	val activeRing = showRingToggle && ringMode

	Row(
		modifier = Modifier
			.fillMaxWidth()
			.onGloballyPositioned { rowCoords.value = it }
			.background(if (isLocked) colors.selection.copy(alpha = 0.22f) else Color.Transparent)
			.padding(start = (2 + depth * ParamRowDepthIndent).dp, end = 0.dp, top = if (activeRing) 3.dp else 1.dp, bottom = if (activeRing) 3.dp else 1.dp)
			.height(if (activeRing) ringHeight else 30.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		// Cubism: faint single chain link to the left of the name.
		ParameterLinkSlot(
			linked = false,
			enabled = canLink,
			tooltip = tr("parameters.linkTooltip"),
			onClick = { nextSiblingParam?.let { onLinkWith(it.id.raw) } },
			modifier = Modifier.width(ParamRowLinkWidth),
		)
		Spacer(Modifier.width(ParamRowLinkSpacer))
		if (showRingToggle) {
			ParameterRingToggleSlot(
				active = activeRing,
				onClick = onToggleRingMode,
				modifier = Modifier.width(ParamRowLinkWidth),
			)
			Spacer(Modifier.width(ParamRowLinkSpacer))
		}
		EditableParameterName(
			param = param,
			depth = depth,
			locked = isLocked,
			value = currentValue,
			rowState = rowState,
			viewModel = viewModel,
			related = related,
			leadingExtraWidth = if (showRingToggle) ParamRowLinkWidth + ParamRowLinkSpacer else 0.dp,
			onSelectBoundObjects = onSelectBoundObjects,
		)
		ParameterNameDivider(pad = activeRing)
		if (activeRing) {
			Column(Modifier.weight(1f).fillMaxHeight()) {
				ParameterRingTrack(
					value = currentValue,
					enabled = !controlled,
					onValueChange = { viewModel.setParameterValueFromPanel(param.id, it) },
					valueRange = param.min..param.max,
					keyMarks = sliderMarks,
					highlightedKeys = selectedKeys,
					modifier = Modifier.weight(1f).fillMaxWidth(),
					thumbShape = if (param.kind == ParameterKind.BLEND_SHAPE) SliderKeyShape.Square else SliderKeyShape.Circle,
					onMiddleClick = onSelectBoundObjects,
					onHoverKey = onKeyHover,
					onGestureStart = viewModel::beginParameterScrub,
					onGestureEnd = viewModel::endParameterScrub,
					holeGpu = holeGpu,
					holeViewId = "$holePrefix:ring:${param.id.raw}",
					holeLayer = holeLayer,
					holeEnabled = holeEnabled,
					holeBgArgb = rowBgArgb,
					drawAlpha = if (controlled) 0.45f else 1f,
					slotVersion = slotVersion,
					isResizing = isResizing,
				)
				PadHeightHandle(ringHeight, onRingHeightChange, onRingHeightChangeFinished)
			}
		} else {
			ParameterTrack(
				value = currentValue,
				enabled = !controlled,
				repeat = param.repeat,
				onValueChange = { viewModel.setParameterValueFromPanel(param.id, it) },
				valueRange = param.min..param.max,
				keyMarks = sliderMarks,
	            highlightedKeys = selectedKeys,
				modifier = Modifier.weight(1f),
				thumbShape = if (param.kind == ParameterKind.BLEND_SHAPE) SliderKeyShape.Square else SliderKeyShape.Circle,
				onMiddleClick = onSelectBoundObjects,
				onHoverKey = onKeyHover,
				onGestureStart = viewModel::beginParameterScrub,
				onGestureEnd = viewModel::endParameterScrub,
				holeGpu = holeGpu,
				holeViewId = "$holePrefix:track:${param.id.raw}",
				holeLayer = holeLayer,
				holeEnabled = holeEnabled,
				holeBgArgb = rowBgArgb,
				drawAlpha = if (controlled) 0.45f else 1f,
				slotVersion = slotVersion,
				isResizing = isResizing,
			)
		}
		ParameterValueInput(
			param = param,
			value = currentValue,
			onValueChange = { viewModel.setParameterValueFromPanel(param.id, it) },
			holeGpu = holeGpu,
			holeViewId = "$holePrefix:val:${param.id.raw}",
			holeLayer = holeLayer,
			holeEnabled = holeEnabled,
		)
		Spacer(Modifier.width(ParamRowInputSpacer))
		CompactIconButton(
			onClick = { viewModel.resetParameter(param.id) },
			enabled = !controlled && (isLocked || changed),
			size = ParamRowResetWidth,
			tooltip = tr("parameters.resetTooltip"),
		) {
			IconReset(modifier = Modifier.size(8.dp), tint = if (isLocked) colors.accent else colors.textMuted)
		}
		ParameterDragHandle(onDragPress = onDragPress, rowCoords = rowCoords)
	}
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LinkedParameterPad(
	horizontal: Parameter,
	vertical: Parameter,
	padHeight: Dp,
	onPadHeightChange: (Dp) -> Unit,
	onPadHeightChangeFinished: (Dp) -> Unit,
	depth: Int,
	rowState: ParameterRowState,
	viewModel: PSD2LiveViewModel,
	horizontalKeys: ParameterKeyMarks?,
    highlightedX: List<Float>,
    highlightedY: List<Float>,
    relatedIds: Set<ParameterId>,
	verticalKeys: ParameterKeyMarks?,
	onUnlink: () -> Unit,
	onSelectBoundObjects: (List<ParameterId>) -> Unit,
	onKeyHover: (xKey: Float?, yKey: Float?, trackCoords: LayoutCoordinates?, localY: Float) -> Unit,
	onDragPress: (localPos: Offset, rowCoords: LayoutCoordinates) -> Unit,
	holeGpu: WindowGpu?,
	holePrefix: String,
	holeEnabled: Boolean,
	rowParentBgArgb: Int,
	isResizing: Boolean = false,
) {
	val colors = LocalToolColors.current
	val xLocked = horizontal.id in rowState.locked
	val yLocked = vertical.id in rowState.locked
	val xControlled = horizontal.id.raw in LocalParameterPhysicsStatus.current.controlled
	val yControlled = vertical.id.raw in LocalParameterPhysicsStatus.current.controlled
	val useHole = holeGpu != null && holeGpu.composited.value
	val xBinding = rememberParameterLiveBinding(horizontal, rowState, viewModel, useHole)
	val yBinding = rememberParameterLiveBinding(vertical, rowState, viewModel, useHole)
	val xSlotVersion = xBinding.slotVersion
	val ySlotVersion = yBinding.slotVersion
	val holeLayer = remember(holePrefix) { "$holePrefix:panel_holes" }
	val xValue = xBinding.currentValue
	val yValue = yBinding.currentValue
	val xChanged = xBinding.changed.value
	val yChanged = yBinding.changed.value
	val rowCoords = remember { LayoutCoordsBox() }

	Row(
		modifier = Modifier
			.fillMaxWidth()
			.onGloballyPositioned { rowCoords.value = it }
			.padding(start = (2 + depth * ParamRowDepthIndent).dp, end = 0.dp, top = 3.dp, bottom = 3.dp)
			.height(padHeight),
		verticalAlignment = Alignment.CenterVertically,
	) {
		// Cubism: tall interlocking two-chain link spanning both axis rows.
		ParameterLinkSlot(
			linked = true,
			enabled = true,
			tooltip = tr("parameters.unlinkTooltip"),
			onClick = onUnlink,
			tall = true,
			modifier = Modifier.width(ParamRowLinkWidth),
		)
		Spacer(Modifier.width(ParamRowLinkSpacer))
		Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
			EditableParameterName(horizontal, depth, xLocked, xValue, rowState, viewModel, horizontal.id in relatedIds) {
				onSelectBoundObjects(listOf(horizontal.id))
			}
			EditableParameterName(vertical, depth, yLocked, yValue, rowState, viewModel, vertical.id in relatedIds) {
				onSelectBoundObjects(listOf(vertical.id))
			}
		}
		ParameterNameDivider(pad = true)
		Column(Modifier.weight(1f).fillMaxHeight()) {
			ParameterPad2D(
				horizontal = horizontal,
				vertical = vertical,
				xValue = xValue,
				yValue = yValue,
				xLocked = xLocked || xControlled,
				yLocked = yLocked || yControlled,
				horizontalKeys = horizontalKeys,
	            highlightedX = highlightedX,
	            highlightedY = highlightedY,
				verticalKeys = verticalKeys,
				modifier = Modifier.weight(1f).fillMaxWidth(),
				onChange = { x, y ->
					val values = buildMap {
						if (!xLocked && !xControlled) put(horizontal.id, x)
						if (!yLocked && !yControlled) put(vertical.id, y)
					}
					viewModel.setParameterValuesFromPanel(values)
				},
				onMiddleClick = { onSelectBoundObjects(listOf(horizontal.id, vertical.id)) },
				onHoverKey = onKeyHover,
				onGestureStart = viewModel::beginParameterScrub,
				onGestureEnd = viewModel::endParameterScrub,
				holeGpu = holeGpu,
				holeViewId = "$holePrefix:pad:${horizontal.id.raw}:${vertical.id.raw}",
				holeLayer = holeLayer,
				holeEnabled = holeEnabled,
				holeBgArgb = rowParentBgArgb,
				drawAlpha = if (xControlled && yControlled) 0.45f else 1f,
				xSlotVersion = xSlotVersion,
				ySlotVersion = ySlotVersion,
				isResizing = isResizing,
			)
			PadHeightHandle(padHeight, onPadHeightChange, onPadHeightChangeFinished)
		}
		ParameterPairValueAndResetColumns(
			horizontal = horizontal,
			vertical = vertical,
			xValue = xValue,
			yValue = yValue,
			onXChange = { viewModel.setParameterValueFromPanel(horizontal.id, it) },
			onYChange = { viewModel.setParameterValueFromPanel(vertical.id, it) },
			xResetEnabled = !xControlled && (xLocked || xChanged),
			yResetEnabled = !yControlled && (yLocked || yChanged),
			onXReset = { viewModel.resetParameter(horizontal.id) },
			onYReset = { viewModel.resetParameter(vertical.id) },
			holeGpu = holeGpu,
			xHoleViewId = "$holePrefix:lval:${horizontal.id.raw}",
			yHoleViewId = "$holePrefix:lval:${vertical.id.raw}",
			holeLayer = holeLayer,
			holeEnabled = holeEnabled,
		)
		ParameterDragHandle(onDragPress = onDragPress, rowCoords = rowCoords)
	}
}

@Composable
internal fun ParameterPairValueAndResetColumns(
	horizontal: Parameter,
	vertical: Parameter,
	xValue: () -> Float,
	yValue: () -> Float,
	onXChange: (Float) -> Unit,
	onYChange: (Float) -> Unit,
	xResetEnabled: Boolean,
	yResetEnabled: Boolean,
	onXReset: () -> Unit,
	onYReset: () -> Unit,
	holeGpu: WindowGpu?,
	xHoleViewId: String?,
	yHoleViewId: String?,
	holeLayer: String? = null,
	holeEnabled: Boolean = false,
) {
	val colors = LocalToolColors.current
	Column(
		modifier = Modifier.width(ParamRowInputWidth),
		verticalArrangement = Arrangement.spacedBy(8.dp),
		horizontalAlignment = Alignment.End,
	) {
		ParameterValueInput(
			param = horizontal,
			value = xValue,
			onValueChange = onXChange,
			holeGpu = holeGpu,
			holeViewId = xHoleViewId,
			holeLayer = holeLayer,
			holeEnabled = holeEnabled,
		)
		ParameterValueInput(
			param = vertical,
			value = yValue,
			onValueChange = onYChange,
			holeGpu = holeGpu,
			holeViewId = yHoleViewId,
			holeLayer = holeLayer,
			holeEnabled = holeEnabled,
		)
	}
	Spacer(Modifier.width(ParamRowInputSpacer))
	Column(
		modifier = Modifier.width(ParamRowResetWidth),
		verticalArrangement = Arrangement.spacedBy(6.dp),
	) {
		CompactIconButton(
			onClick = onXReset,
			enabled = xResetEnabled,
			size = ParamRowResetWidth,
			tooltip = tr("parameters.resetTooltip"),
		) {
			IconReset(modifier = Modifier.size(8.dp), tint = colors.textMuted)
		}
		CompactIconButton(
			onClick = onYReset,
			enabled = yResetEnabled,
			size = ParamRowResetWidth,
			tooltip = tr("parameters.resetTooltip"),
		) {
			IconReset(modifier = Modifier.size(8.dp), tint = colors.textMuted)
		}
	}
}

/** The bar under a pad that drags its height, shared by the parameter panel and panels that pose their own pair. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PadHeightHandle(
	padHeight: Dp,
	onPadHeightChange: (Dp) -> Unit,
	onPadHeightChangeFinished: ((Dp) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val density = LocalDensity.current
	val currentPadHeight by rememberUpdatedState(padHeight)
	val changePadHeight by rememberUpdatedState(onPadHeightChange)
	val finishPadHeight by rememberUpdatedState(onPadHeightChangeFinished)
	val resizeCoords = remember { LayoutCoordsBox() }
	val resizeInteraction = remember { MutableInteractionSource() }
	val resizeHovered by resizeInteraction.collectIsHoveredAsState()
	var resizing by remember { mutableStateOf(false) }
	TooltipArea(tooltip = { ParameterTooltip(tr("parameters.padHeightTooltip")) }) {
		Box(
			Modifier.fillMaxWidth().height(ParamRowDividerWidth)
				.onGloballyPositioned { resizeCoords.value = it }
				.hoverable(resizeInteraction)
				.semantics { contentDescription = tr("parameters.padHeightTooltip") }
				.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.S_RESIZE_CURSOR)))
				.pointerInput(density) {
					awaitEachGesture {
						val down = awaitFirstDown()
						val splitter = resizeCoords.value ?: return@awaitEachGesture
						if (!splitter.isAttached) return@awaitEachGesture
						val startMouseY = splitter.positionInWindow().y + down.position.y
						val startHeight = currentPadHeight
						var latestHeight = startHeight
						var changed = false
						val padBatchKey = Any()
						down.consume()
						resizing = true
						try {
							while (true) {
								val event = awaitPointerEvent()
								val change = event.changes.firstOrNull { it.id == down.id } ?: break
								if (!change.pressed) break
								change.consume()
								if (splitter.isAttached) {
									val mouseY = splitter.positionInWindow().y + change.position.y
									val delta = with(density) { (mouseY - startMouseY).toDp() }
									val nextHeight = (startHeight + delta).coerceIn(64.dp, 320.dp)
									if (nextHeight != latestHeight) {
										latestHeight = nextHeight
										changed = true
										io.github.psd2live.render.FrameInputBatcher.setLatest(padBatchKey) {
											changePadHeight(nextHeight)
										}
									}
								}
							}
						} finally {
							io.github.psd2live.render.FrameInputBatcher.flushKey(padBatchKey)
							resizing = false
							if (changed) finishPadHeight?.invoke(latestHeight)
						}
					}
				},
			contentAlignment = Alignment.Center,
		) {
			Box(Modifier.fillMaxWidth().padding(horizontal = ParamTrackInsetHorizontal)
				.height(if (resizeHovered || resizing) 1.5.dp else 0.5.dp)
				.background(if (resizeHovered || resizing) colors.accent else colors.divider))
		}
	}
}

/**
 * A linked pair drawn exactly as the parameter panel draws one - names, pad, value boxes and resets, with the
 * pad height it keeps for the pair - for a panel that poses the pair itself (the interior audition) rather than
 * the model's pose. [onChange] receives parameter values.
 */
@Composable
internal fun ParameterPairPad(
	horizontal: Parameter,
	vertical: Parameter,
	xValue: () -> Float,
	yValue: () -> Float,
	enabled: Boolean,
	horizontalKeys: ParameterKeyMarks?,
	verticalKeys: ParameterKeyMarks?,
	onChange: (Float, Float) -> Unit,
	reverseY: Boolean = false,
) {
	val colors = LocalToolColors.current
	val windowGpu = rememberWindowGpu()
	val compositedPanel = windowGpu != null && windowGpu.composited.value
	val holePrefix = remember { "pairPad@${parameterHolePanelSeq.incrementAndGet()}" }
	val panelBgArgb = colors.panelBackground.toSkiaArgb()
	var padHeight by remember(horizontal.id, vertical.id) {
		mutableStateOf(AppSettings.parameterPadHeight(horizontal.id.raw, vertical.id.raw).dp)
	}
	val x by rememberUpdatedState(xValue)
	val y by rememberUpdatedState(yValue)
	val xChanged by remember(horizontal) { derivedStateOf { abs(x() - horizontal.default) > 0.001f } }
	val yChanged by remember(vertical) { derivedStateOf { abs(y() - vertical.default) > 0.001f } }
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.padding(start = ParamRowNameStart, top = 3.dp, bottom = 3.dp)
			.height(padHeight),
		verticalAlignment = Alignment.CenterVertically,
	) {
		val nameColumn = ParameterNameColumn(AppSettings.parameterNameWidth.dp, ParamRowNameWidthRange.start)
		Column(Modifier.parameterNameWidth(nameColumn), verticalArrangement = Arrangement.spacedBy(8.dp)) {
			ParameterName(horizontal)
			ParameterName(vertical)
		}
		ParameterNameDivider(pad = true)
		Column(Modifier.weight(1f).fillMaxHeight()) {
			ParameterPad2D(
				horizontal = horizontal,
				vertical = vertical,
				xValue = xValue,
				yValue = yValue,
				xLocked = !enabled,
				yLocked = !enabled,
				horizontalKeys = horizontalKeys,
				highlightedX = emptyList(),
				highlightedY = emptyList(),
				verticalKeys = verticalKeys,
				modifier = Modifier.weight(1f).fillMaxWidth(),
				onChange = { nextX, nextY ->
					onChange(nextX, nextY)
					windowGpu?.requestRedraw()
				},
				reverseY = reverseY,
				holeGpu = windowGpu,
				holeViewId = "$holePrefix:pad:${horizontal.id.raw}:${vertical.id.raw}",
				holeEnabled = compositedPanel,
				holeBgArgb = panelBgArgb,
				drawAlpha = if (enabled) 1f else 0.45f,
			)
			PadHeightHandle(
				padHeight = padHeight,
				onPadHeightChange = { padHeight = it },
				onPadHeightChangeFinished = {
					AppSettings.setParameterPadHeight(horizontal.id.raw, vertical.id.raw, it.value)
				},
			)
		}
		ParameterPairValueAndResetColumns(
			horizontal = horizontal,
			vertical = vertical,
			xValue = xValue,
			yValue = yValue,
			onXChange = { if (enabled) { onChange(it, yValue()); windowGpu?.requestRedraw() } },
			onYChange = { if (enabled) { onChange(xValue(), it); windowGpu?.requestRedraw() } },
			xResetEnabled = enabled && xChanged,
			yResetEnabled = enabled && yChanged,
			onXReset = { onChange(horizontal.default, yValue()); windowGpu?.requestRedraw() },
			onYReset = { onChange(xValue(), vertical.default); windowGpu?.requestRedraw() },
			holeGpu = windowGpu,
			xHoleViewId = "$holePrefix:val:${horizontal.id.raw}",
			yHoleViewId = "$holePrefix:val:${vertical.id.raw}",
			holeEnabled = compositedPanel,
		)
		Spacer(Modifier.width(ParamRowHandleWidth))
	}
}
