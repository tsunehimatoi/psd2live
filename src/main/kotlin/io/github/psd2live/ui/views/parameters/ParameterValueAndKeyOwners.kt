/** Parameter value input/editor, live snapshot binding state, and hovered key-owner popup. */
package io.github.psd2live.ui.views

import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import io.github.psd2live.render.WindowGpu
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.Rect as SkiaRect
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.ParameterKeyBoundComponent
import io.github.psd2live.ui.ParameterKeyOwner
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.ui.components.ArtMeshIcon
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconParameterLink
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconWarpDeformer
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlin.math.abs
import kotlin.math.roundToInt
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.ui.theme.handCursor

/** Hovered parameter key and the components bound at that key, for the left-side float panel. */
internal data class ParameterKeyOwnersHover(
	val keyLabel: String,
	val components: List<ParameterKeyBoundComponent>,
	val panelY: Float,
)

/**
 * The value box of a parameter row. It follows the live pose while a motion plays, so until it is clicked or
 * focused it is plain text in the field's frame: a text field composed again on every frame costs more than the
 * rest of the row. Focus (a click or Tab) swaps in the editable field with the exact value.
 */
@Composable
internal fun ParameterValueInput(
	param: Parameter,
	value: () -> Float,
	onValueChange: (Float) -> Unit,
	holeGpu: WindowGpu? = null,
	holeViewId: String? = null,
	holeLayer: String? = null,
	holeEnabled: Boolean = false,
) {
	val enabled = param.id.raw !in LocalParameterPhysicsStatus.current.controlled
	var editing by remember(param.id) { mutableStateOf(false) }
	if (editing) {
		ParameterValueEditor(param, value, enabled, onValueChange) { editing = false }
		return
	}
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val currentValue by rememberUpdatedState(value)
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val fieldModifier = Modifier.width(44.dp).height(18.dp)
		.semantics { contentDescription = param.name + " (" + param.id.raw + ")" }
		.background(colors.inputBackground, RoundedCornerShape(2.dp))
		.border(BorderStroke(1.dp, if (hovered && enabled) colors.borderHover else colors.border), RoundedCornerShape(2.dp))
		.hoverable(interaction, enabled)
		.onFocusChanged { if (it.isFocused && enabled) editing = true }
		.focusable(enabled, interaction)
		.pointerHoverIcon(if (enabled) PointerIcon.Text else PointerIcon.Default)
		.pointerInput(enabled) { if (enabled) detectTapGestures(onPress = { editing = true }) }
	val useHole = holeGpu != null && holeViewId != null && holeGpu.composited.value
	if (useHole) {
		val resources = remember { ParameterValueSkiaResources() }
		val inputBgArgb = colors.inputBackground.toSkiaArgb()
		val textColorArgb = (if (enabled) colors.textPrimary else colors.textDisabled).toSkiaArgb()
		val dirtyState = remember {
			object {
				var lastQuantized = Long.MIN_VALUE
				var lastBgArgb = 0
				var lastTextArgb = 0
			}
		}
		Box(modifier = fieldModifier) {
			LiveCompositedHole(
				modifier = Modifier.fillMaxSize().padding(horizontal = 2.dp, vertical = 1.5.dp),
				gpu = holeGpu,
				viewId = holeViewId,
				enabled = holeEnabled,
				layer = holeLayer,
				incrementalDirty = holeLayer != null,
				stale = if (holeLayer != null) {
					{
						val q = resources.painter.quantizedKey(currentValue())
						q != dirtyState.lastQuantized ||
							inputBgArgb != dirtyState.lastBgArgb ||
							textColorArgb != dirtyState.lastTextArgb
					}
				} else null,
				skipClipWhenUnclipped = true,
				closeables = resources,
				onFallbackDraw = {
					drawIntoCanvas { canvas ->
						resources.painter.draw(
							canvas = canvas.skiaCanvas,
							value = currentValue(),
							colorArgb = textColorArgb,
							xPadPx = 4f * density,
							widthPx = size.width,
							heightPx = size.height,
							density = density,
							fontScale = fontScale,
						)
					}
				},
				onSkiaDraw = { canvas, w, h, d, fs ->
					val v = currentValue()
					dirtyState.lastQuantized = resources.painter.quantizedKey(v)
					dirtyState.lastBgArgb = inputBgArgb
					dirtyState.lastTextArgb = textColorArgb
					resources.bgPaint.color = inputBgArgb
					canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
					resources.painter.draw(
						canvas = canvas,
						value = v,
						colorArgb = textColorArgb,
						xPadPx = 4f * d,
						widthPx = w,
						heightPx = h,
						density = d,
						fontScale = fs,
					)
				},
			)
		}
		return
	}
	val shown by remember(param.id) { derivedStateOf { formatParamValue(currentValue()) } }
	Box(
		modifier = fieldModifier.padding(horizontal = 6.dp),
		contentAlignment = Alignment.CenterStart,
	) {
		Text(
			text = shown,
			style = typography.mono.copy(color = if (enabled) colors.textPrimary else colors.textDisabled, fontSize = 11.5.sp),
			maxLines = 1,
			softWrap = false,
		)
	}
}

/** The value box being edited: focused as it appears, it commits on Enter or when focus leaves, then closes. */
@Composable
internal fun ParameterValueEditor(param: Parameter, value: () -> Float, enabled: Boolean, onValueChange: (Float) -> Unit, onClose: () -> Unit) {
	val enabledState by rememberUpdatedState(enabled)
	val focusManager = LocalFocusManager.current
	val focusRequester = remember { FocusRequester() }
	var focused by remember(param.id) { mutableStateOf(false) }
	var draft by remember(param.id) { mutableStateOf(value().toString()) }
	LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() }.onFailure { onClose() } }
	CompactTextField(
		value = draft,
		enabled = enabled,
		onValueChange = { draft = it },
		isMono = true,
		onCommit = { focusManager.clearFocus() },
		modifier = Modifier.width(44.dp)
			.semantics { contentDescription = param.name + " (" + param.id.raw + ")" }
			.focusRequester(focusRequester)
			.onFocusChanged { focus ->
				if (focused && !focus.isFocused) {
					if (enabledState) draft.replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }?.let {
						onValueChange(wrapParameterInputValue(it, param.min, param.max, param.repeat))
					}
					onClose()
				}
				focused = focus.isFocused
			},
		height = 18.dp,
	)
}

/**
 * What the canvases show for [param]: the slider being dragged, else the evaluated frame (animation, the pointer's
 * look, paused physics, or the open motion at the playhead), else the authored pose. Whichever canvas has focus,
 * the sliders move with the model. Reads [PSD2LiveViewModel.livePoseOf]; a row reads it where it shows it (the
 * track's and pad's draw, the value box's text, whether reset applies), so a live value redraws those parts only.
 */
internal fun liveValue(param: Parameter, rowState: ParameterRowState, viewModel: PSD2LiveViewModel): Float {
	viewModel.parameterScrubValueOf(param.id)?.let { return it }
	val document = rowState.authored[param.id] ?: param.default
	return viewModel.livePoseOf(param.id) ?: document
}

/**
 * What a parameter row reads of the state, each part a snapshot state of its own, so that a row composes only when
 * the locks or whether it can be edited change, and the authored pose (what a slider drag changes) reaches only the
 * places that read it in [liveValue].
 */
@Stable
internal class ParameterRowState(private val source: State<PSD2LiveState>) {
	val authored: Map<ParameterId, Float> by derivedStateOf(referentialEqualityPolicy()) { source.value.parameterValues }
	val locked: Set<ParameterId> by derivedStateOf { source.value.lockedParameters }
	val editable: Boolean by derivedStateOf { source.value.historySnapshot != null && !source.value.canvasEditBusy }
	/** Menu rows act only while the document can take edits and no analysis, generation or edit is in flight. */
	val menuEnabled: Boolean by derivedStateOf {
		val state = source.value
		state.historySnapshot != null && !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
	}
	/** The whole state, for the dialog a row opens. */
	val current: PSD2LiveState get() = source.value
}

internal class ParameterLiveBinding(
	val slotVersion: () -> Long,
	val currentValue: () -> Float,
	val changed: State<Boolean>,
)

@Composable
internal fun rememberParameterLiveBinding(
	param: Parameter,
	rowState: ParameterRowState,
	viewModel: PSD2LiveViewModel,
	useHole: Boolean,
): ParameterLiveBinding {
	val slot = remember(param.id, viewModel, rowState.current.previewModel) { viewModel.liveParameterSlotOf(param.id) }
	val slotVersion: () -> Long = remember(slot, viewModel) { { viewModel.liveParameterSlotVersion(slot) } }
	val currentValue: () -> Float = if (useHole) {
		remember(param, slot, viewModel) { { viewModel.liveParameterValueAtSlot(slot, param.id, param.default) } }
	} else {
		{ liveValue(param, rowState, viewModel) }
	}
	val changed = remember(param, useHole) {
		derivedStateOf {
			if (useHole) {
				val authoredVal = rowState.authored[param.id] ?: param.default
				abs(authoredVal - param.default) > 0.001f ||
					(viewModel.livePoseActive.value && param.id in viewModel.livePoseDrivenIds.value)
			} else {
				abs(liveValue(param, rowState, viewModel) - param.default) > 0.001f
			}
		}
	}
	return remember(slotVersion, currentValue, changed) {
		ParameterLiveBinding(slotVersion, currentValue, changed)
	}
}

internal fun formatParamValue(value: Float): String =
	if (abs(value) >= 10f) "%.1f".format(value) else "%.2f".format(value)

/**
 * Floating list of components keyed at the hovered parameter key, anchored just left of the parameter panel.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterKeyOwnersFloat(
	model: RigPreviewModel?,
	hover: ParameterKeyOwnersHover,
	selectedOwner: ParameterKeyOwner?,
	onHoverChange: (Boolean) -> Unit,
	onSelect: (ParameterKeyBoundComponent) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	val panelY = hover.panelY
	val positionProvider = remember(panelY, density) {
		object : PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: IntRect,
				windowSize: IntSize,
				layoutDirection: LayoutDirection,
				popupContentSize: IntSize,
			): IntOffset {
				val gap = with(density) { 8.dp.roundToPx() }
				val margin = with(density) { 6.dp.roundToPx() }
				val x = (anchorBounds.left - popupContentSize.width - gap)
					.coerceAtLeast(margin)
				val preferredY = anchorBounds.top + panelY.roundToInt() - popupContentSize.height / 2
				val y = preferredY.coerceIn(
					margin,
					(windowSize.height - popupContentSize.height - margin).coerceAtLeast(margin),
				)
				return IntOffset(x, y)
			}
		}
	}
	Popup(
		popupPositionProvider = positionProvider,
		properties = PopupProperties(focusable = false, clippingEnabled = false),
	) {
		Surface(
			color = colors.panelElevated,
			shape = RoundedCornerShape(6.dp),
			border = BorderStroke(1.dp, colors.border),
			elevation = 8.dp,
			modifier = Modifier
				.widthIn(min = 140.dp, max = 220.dp)
				.onPointerEvent(PointerEventType.Enter) { onHoverChange(true) }
				.onPointerEvent(PointerEventType.Exit) { onHoverChange(false) },
		) {
			Column(
				modifier = Modifier
					.padding(horizontal = 8.dp, vertical = 6.dp)
					.heightIn(max = 220.dp)
					.verticalScroll(rememberScrollState()),
				verticalArrangement = Arrangement.spacedBy(2.dp),
			) {
				Text(
					text = tr("parameters.keyOwnersTitle", hover.keyLabel),
					style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textMuted,
					maxLines = 2,
					overflow = TextOverflow.Ellipsis,
				)
				if (hover.components.isEmpty()) {
					Text(
						text = tr("parameters.keyOwnersEmpty"),
						style = typography.caption.copy(fontSize = 11.sp),
						color = colors.textDisabled,
						modifier = Modifier.padding(vertical = 4.dp),
					)
				} else {
					Text(
						text = tr("parameters.keyOwnersCount", hover.components.size),
						style = typography.caption.copy(fontSize = 9.sp),
						color = colors.textDisabled,
					)
					for (component in hover.components) {
						key(component.kind, component.id) {
							val selectable = component.kind == "mesh" || component.kind == "deformer"
							val selected = selectedOwner == component.owner
							val interaction = remember { MutableInteractionSource() }
							val rowHovered by interaction.collectIsHoveredAsState()
							Row(
								modifier = Modifier
									.fillMaxWidth()
									.background(
										when {
											selected -> colors.selection.copy(alpha = 0.45f)
											rowHovered && selectable -> colors.controlHover.copy(alpha = 0.55f)
											else -> Color.Transparent
										},
										RoundedCornerShape(3.dp),
									)
									.then(
										if (selectable) {
											Modifier
												.hoverable(interaction)
												.clickable(
													interactionSource = interaction,
													indication = null,
													onClick = { onSelect(component) },
												)
												.handCursor()
										} else Modifier.hoverable(interaction),
									)
									.padding(horizontal = 4.dp, vertical = 3.dp),
								verticalAlignment = Alignment.CenterVertically,
								horizontalArrangement = Arrangement.spacedBy(5.dp),
							) {
								ParameterKeyOwnerIcon(
									model = model,
									component = component,
									selected = selected,
									tint = if (selected) colors.accent else colors.textMuted,
								)
								Text(
									text = component.name,
									style = typography.body.copy(fontSize = 11.sp),
									color = if (selected) colors.accent else colors.textPrimary,
									maxLines = 1,
									overflow = TextOverflow.Ellipsis,
									modifier = Modifier.weight(1f),
								)
							}
						}
					}
				}
			}
		}
	}
}

@Composable
internal fun ParameterKeyOwnerIcon(
	model: RigPreviewModel?,
	component: ParameterKeyBoundComponent,
	selected: Boolean,
	tint: Color,
) {
	val modifier = Modifier.size(12.dp)
	when (component.kind) {
		"mesh" -> ArtMeshIcon(
			model = model,
			drawableId = component.id,
			size = 14.dp,
			selected = selected,
			fallbackTint = tint,
		)
		"deformer" -> when (component.subtype) {
			"rotation" -> IconRotationDeformer(tint = tint, modifier = modifier)
			else -> IconWarpDeformer(tint = tint, modifier = modifier)
		}
		"part" -> IconFolder(tint = tint, modifier = modifier)
		else -> IconParameterLink(linked = false, tint = tint, modifier = modifier)
	}
}

internal val parameterHolePanelSeq = AtomicLong(0L)

internal class ParameterValueSkiaResources : AutoCloseable {
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val painter = SkiaMonoValuePainter(fontSizeSp = 11.5f)

	override fun close() {
		painter.close()
		bgPaint.close()
	}
}
