package io.github.psd2live.ui.views

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import io.github.psd2live.render.WindowGpu
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.ParameterKeyBoundComponent
import io.github.psd2live.ui.ParameterKeyMarks
import io.github.psd2live.ui.ParameterKeyOwner
import io.github.psd2live.ui.ParameterMiddleClickTarget
import io.github.psd2live.ui.componentsForParameter
import io.github.psd2live.ui.componentsForParameters
import io.github.psd2live.ui.resolveParameterMiddleClickTarget
import io.github.psd2live.ui.components.ColorPickerPopupContent
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactMenuItem
import io.github.psd2live.ui.components.CompactMenuSection
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconDragHandle
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.ui.components.ArtMeshIcon
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconLock
import io.github.psd2live.ui.components.IconManualEdits
import io.github.psd2live.ui.components.IconParameterLink
import io.github.psd2live.ui.components.IconParameterRing
import io.github.psd2live.ui.components.IconPhysics
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconSelectedOnly
import io.github.psd2live.ui.components.IconTrash
import io.github.psd2live.ui.components.IconWarpDeformer
import io.github.psd2live.ui.components.InlineEditorRegions
import io.github.psd2live.ui.components.LocalInlineEditorRegions
import io.github.psd2live.ui.components.SliderKeyMark
import io.github.psd2live.ui.components.SliderKeyShape
import io.github.psd2live.ui.components.TreeContextMenu
import io.github.psd2live.ui.componentsAtParameterKey
import io.github.psd2live.ui.componentsAtParameterKeys
import io.github.psd2live.ui.selectedParameterOwner
import io.github.psd2live.ui.utils.DesktopUtils
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.views.texture.FloatingMenu
import io.github.psd2live.ui.views.tooloptions.CascadingContextMenu
import io.github.psd2live.ui.views.tooloptions.ContextMenuPopup
import io.github.psd2live.ui.views.tooloptions.contextMenuItems
import io.github.psd2live.ui.views.tooloptions.invokeMenuAction
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.ParameterLabelColor
import io.github.psd2live.ui.parameterKeyMarks
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import java.awt.Cursor
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import io.github.psd2live.rig.edit.materializedParameterTree
import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.theme.HandPointer

/** One visible row in the parameter panel (folder header, single slider, or combined 2D pad). */
internal sealed interface ParameterPanelRow {
	data class Folder(
		val group: ParameterNode.Group,
		val depth: Int,
		val open: Boolean,
		val parentGroupId: String?,
		val descendantGroupIds: Set<String>,
	) : ParameterPanelRow

	data class Single(
		val parameter: Parameter,
		val depth: Int,
		val parentGroupId: String?,
		val nextSiblingParam: Parameter?,
		val folderLabelColor: ParameterLabelColor = ParameterLabelColor.None,
	) : ParameterPanelRow

	data class Linked(
		val horizontal: Parameter,
		val vertical: Parameter,
		val depth: Int,
		val parentGroupId: String?,
		val folderLabelColor: ParameterLabelColor = ParameterLabelColor.None,
	) : ParameterPanelRow
}

private data class ParameterPhysicsStatus(
	val outputs: Set<String> = emptySet(),
	val controlled: Set<String> = emptySet(),
)

private val LocalParameterPhysicsStatus = compositionLocalOf { ParameterPhysicsStatus() }

/**
 * Puts input focus back on the parameter panel after a menu row has run, so a popped menu does not leave focus with
 * its dismissed popup (the canvas asks for its own focus the same way). Provided by [ParametersListView].
 */
private val LocalParameterPanelFocus = compositionLocalOf<() -> Unit> { {} }

/** Layout bounds of one parameter-panel row, in the drag container's local coordinates. */
internal data class ParamItemLayout(
	val key: String,
	val id: String,
	val kind: String,
	val name: String,
	val parentGroupId: String?,
	val isFolder: Boolean,
	val descendantGroupIds: Set<String>,
	val top: Float,
	val bottom: Float,
)

/**
 * Drop destination resolved while dragging — mirrors hierarchy-tree press→threshold→hit-test→release,
 * extended with before/after destinations for live sibling reorder previews.
 */
internal sealed interface ParamDropTarget {
	data object Root : ParamDropTarget
	data class Nest(val folderId: String, val folderName: String) : ParamDropTarget
	data class Before(
		val id: String,
		val kind: String,
		val parentGroupId: String?,
		val label: String,
	) : ParamDropTarget
	data class Append(val parentGroupId: String?, val label: String) : ParamDropTarget
}

/** Hovered parameter key and the components bound at that key, for the left-side float panel. */
private data class ParameterKeyOwnersHover(
	val keyLabel: String,
	val components: List<ParameterKeyBoundComponent>,
	val panelY: Float,
)

/** Hierarchy-tree-style drag state for the parameter panel. */
internal class ParameterDragState {
	var draggedItem by mutableStateOf<ParamItemLayout?>(null)
	var dropTarget by mutableStateOf<ParamDropTarget?>(null)
	var isDragging by mutableStateOf(false)
	var isPressed by mutableStateOf(false)
	var pressPos by mutableStateOf(Offset.Zero)
	var currentMousePos by mutableStateOf(Offset.Zero)
	/** True after a gesture that crossed the drag threshold — suppresses the following click. */
	var suppressClick by mutableStateOf(false)

	val draggedKey: String? get() = draggedItem?.key

	fun onPress(item: ParamItemLayout, pos: Offset) {
		draggedItem = item
		pressPos = pos
		currentMousePos = pos
		dropTarget = null
		isDragging = false
		isPressed = true
		suppressClick = false
	}

	fun onMove(pos: Offset, itemBounds: Collection<ParamItemLayout>) {
		if (!isPressed) return
		currentMousePos = pos
		if (!isDragging && (pos - pressPos).getDistance() > 4f) {
			isDragging = true
			suppressClick = true
		}
		if (!isDragging) return
		val dragged = draggedItem ?: return
		val ordered = itemBounds
			.filter { it.key != "ROOT" }
			.sortedBy { it.top }
		val hit = ordered.firstOrNull { pos.y >= it.top && pos.y <= it.bottom }
		dropTarget = resolveDropTarget(dragged, hit, ordered, pos.y, itemBounds)
	}

	fun onRelease(viewModel: PSD2LiveViewModel) = onRelease { item, target -> applyDrop(viewModel, item, target) }

	fun onRelease(commit: (ParamItemLayout, ParamDropTarget) -> Unit) {
		val item = draggedItem
		val target = dropTarget
		val wasDragging = isDragging
		if (wasDragging && item != null && target != null) {
			commit(item, target)
		}
		clear(keepSuppress = wasDragging)
	}

	fun clear(keepSuppress: Boolean = false) {
		draggedItem = null
		dropTarget = null
		isDragging = false
		isPressed = false
		pressPos = Offset.Zero
		currentMousePos = Offset.Zero
		if (!keepSuppress) suppressClick = false
	}
}

/** Shift sibling rows to expose the pending slot without changing hit-test coordinates. */
internal fun parameterDragShift(
	row: ParamItemLayout,
	drag: ParameterDragState,
	bounds: Collection<ParamItemLayout>,
): Float {
	val source = drag.draggedItem ?: return 0f
	val target = drag.dropTarget ?: return 0f
	if (source.isFolder || row.key == source.key) return 0f
	val measured = bounds.firstOrNull { it.key == row.key } ?: return 0f
	fun groupEnd(groupId: String?): Float? {
		if (groupId == null) return bounds.maxOfOrNull { it.bottom }
		val group = bounds.firstOrNull { it.id == groupId && it.isFolder }
		return bounds.filter {
			it.key == group?.key || it.parentGroupId == groupId || it.parentGroupId in group?.descendantGroupIds.orEmpty()
		}.maxOfOrNull { it.bottom }
	}
	val destination = when (target) {
		is ParamDropTarget.Before -> bounds.firstOrNull { it.id == target.id && it.kind == target.kind }?.top
		is ParamDropTarget.Nest -> if (source.parentGroupId == target.folderId) null else groupEnd(target.folderId)
		is ParamDropTarget.Append -> groupEnd(target.parentGroupId)
		ParamDropTarget.Root -> if (source.parentGroupId == null) null else groupEnd(null)
	} ?: return 0f
	val sourceBounds = bounds.firstOrNull { it.key == source.key } ?: source
	val height = sourceBounds.bottom - sourceBounds.top
	return when {
		destination <= sourceBounds.top && measured.top >= destination && measured.top < sourceBounds.top -> height
		destination >= sourceBounds.bottom && measured.top > sourceBounds.top && measured.top < destination -> -height
		else -> 0f
	}
}

private fun resolveDropTarget(
	dragged: ParamItemLayout,
	hit: ParamItemLayout?,
	ordered: List<ParamItemLayout>,
	y: Float,
	allBounds: Collection<ParamItemLayout>,
): ParamDropTarget? {
	if (hit == null) {
		val maxBottom = ordered.maxOfOrNull { it.bottom } ?: 0f
		val minTop = ordered.minOfOrNull { it.top } ?: 0f
		val overRoot = allBounds.any { it.key == "ROOT" && y >= it.top && y <= it.bottom }
		return if (overRoot || y > maxBottom || y < minTop - 4f) ParamDropTarget.Root else null
	}
	if (hit.key == dragged.key) return null
	// Block dropping a folder onto itself or any of its descendants (cycle prevention, same as hierarchy tree).
	if (dragged.isFolder && (hit.id == dragged.id || hit.id in dragged.descendantGroupIds ||
		hit.parentGroupId == dragged.id || hit.parentGroupId in dragged.descendantGroupIds)) return null

	val height = (hit.bottom - hit.top).coerceAtLeast(1f)
	val rel = ((y - hit.top) / height).coerceIn(0f, 1f)

	if (hit.isFolder) {
		return when {
			rel < 0.28f -> ParamDropTarget.Before(hit.id, hit.kind, hit.parentGroupId, hit.name)
			rel > 0.72f -> insertAfter(dragged, hit, ordered)
			else -> ParamDropTarget.Nest(hit.id, hit.name)
		}
	}

	return if (rel < 0.5f) {
		ParamDropTarget.Before(hit.id, hit.kind, hit.parentGroupId, hit.name)
	} else {
		insertAfter(dragged, hit, ordered)
	}
}

private fun insertAfter(
	dragged: ParamItemLayout,
	hit: ParamItemLayout,
	ordered: List<ParamItemLayout>,
): ParamDropTarget {
	val idx = ordered.indexOfFirst { it.key == hit.key }
	val next = ordered.getOrNull(idx + 1)
	return when {
		next == null -> ParamDropTarget.Append(hit.parentGroupId, hit.name)
		next.key == dragged.key -> {
			val afterDragged = ordered.getOrNull(idx + 2)
			when {
				afterDragged == null -> ParamDropTarget.Append(hit.parentGroupId, hit.name)
				afterDragged.parentGroupId == hit.parentGroupId ->
					ParamDropTarget.Before(afterDragged.id, afterDragged.kind, hit.parentGroupId, afterDragged.name)
				else -> ParamDropTarget.Append(hit.parentGroupId, hit.name)
			}
		}
		next.parentGroupId == hit.parentGroupId ->
			ParamDropTarget.Before(next.id, next.kind, hit.parentGroupId, next.name)
		else -> ParamDropTarget.Append(hit.parentGroupId, hit.name)
	}
}

private fun applyDrop(viewModel: PSD2LiveViewModel, item: ParamItemLayout, target: ParamDropTarget) {
	when (target) {
		is ParamDropTarget.Root -> {
			if (item.parentGroupId != null) {
				viewModel.moveParameterPanelNode(item.kind, item.id, null, null, null)
			}
		}
		is ParamDropTarget.Nest -> {
			if (item.parentGroupId != target.folderId) {
				viewModel.moveParameterPanelNode(item.kind, item.id, target.folderId, null, null)
			}
		}
		is ParamDropTarget.Before -> {
			if (item.id == target.id && item.kind == target.kind) return
			viewModel.moveParameterPanelNode(item.kind, item.id, target.parentGroupId, target.id, target.kind)
		}
		is ParamDropTarget.Append -> {
			viewModel.moveParameterPanelNode(item.kind, item.id, target.parentGroupId, null, null)
		}
	}
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParametersListView(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val model = state.previewModel
	val puppet = model?.rig?.puppet
	val allParameters = puppet?.parameters.orEmpty()
	val physicsGroups = remember(
		state.previewModel,
		state.rigEdits,
		state.physicsFrontHair,
		state.physicsBackHair,
		state.physicsEyeJelly,
		state.hairSimulationFront,
		state.hairSimulationBack,
	) { viewModel.physicsGroups(state) }
	val physicsOutputs = remember(physicsGroups) { physicsGroups.flatMapTo(HashSet()) { it.setting.outputParameters } }
	// Physics drives these sliders whenever a preview runs it, whichever canvas has focus.
	val physicsLive = state.previewLive && state.activeWorkspace.pose?.authoringPose != true && state.previewPhysicsActive
	val physicsControlled = remember(physicsLive, physicsGroups, state.lockedParameters) {
		if (physicsLive) physicsGroups.filter { it.active }
			.flatMapTo(HashSet()) { it.setting.outputParameters }
			.minus(state.lockedParameters.map { it.raw }) else emptySet()
	}
	val physicsStatus = remember(physicsOutputs, physicsControlled) { ParameterPhysicsStatus(physicsOutputs, physicsControlled) }
    var creatingParameter by remember { mutableStateOf(false) }
	var creatingUnderGroupId by remember { mutableStateOf<String?>(null) }
    if (creatingParameter && puppet != null) {
        ParameterDefinitionDialog(
			null,
			state,
			viewModel,
			parentGroupId = creatingUnderGroupId,
		) {
			creatingParameter = false
			creatingUnderGroupId = null
		}
    }
	val owner = remember(puppet, state.selectedLayerId, state.selectedDeformerId, model?.rig?.layerIdByDrawableId) {
        puppet?.selectedParameterOwner(state.selectedLayerId, state.selectedDeformerId, model.rig.ownLayerIdByDrawableId.orEmpty())
    }
    val keyMarksByParameter = remember(puppet) { puppet?.parameterKeyMarks().orEmpty() }
    val selectedKeyMarks = remember(puppet, owner) { if (owner == null) emptyMap() else puppet?.parameterKeyMarks(owner).orEmpty() }
    val relatedIds = selectedKeyMarks.keys
    var relatedOnly by remember { mutableStateOf(false) }
    val activeRelatedFilter = relatedOnly && owner != null
	val query = state.parameterSearchQuery.trim().lowercase()
	val latestState = rememberUpdatedState(state)
	val rowState = remember { ParameterRowState(latestState) }
	val windowGpu = rememberWindowGpu()
	val compositedPanel = windowGpu != null && windowGpu.composited.value
	val holePrefix = remember { "params@${parameterHolePanelSeq.incrementAndGet()}" }
	DisposableEffect(viewModel, compositedPanel) {
		if (!compositedPanel) onDispose {}
		else {
			val release = viewModel.registerCompositedParameterPanel()
			onDispose(release)
		}
	}
	val openOverrides = remember { mutableStateMapOf<String, Boolean>() }
	val padHeights = remember { mutableStateMapOf<Pair<ParameterId, ParameterId>, Dp>() }
	val ringModes = remember { mutableStateMapOf<ParameterId, Boolean>() }
	val ringHeights = remember { mutableStateMapOf<ParameterId, Dp>() }
	var renamingGroupId by remember { mutableStateOf<String?>(null) }
	var renameDraft by remember { mutableStateOf("") }
	var renameOriginal by remember { mutableStateOf("") }
	var renameSettled by remember { mutableStateOf(false) }
	var renamingSnapshotId by remember { mutableStateOf<String?>(null) }
	var folderMenuFor by remember { mutableStateOf<String?>(null) }
	var folderMenuOffset by remember { mutableStateOf(Offset.Zero) }
	val focusManager = LocalFocusManager.current
	// The panel itself takes focus back after a menu or dialog it opened from a row: the rows are pointer-driven,
	// so the panel root is the focus target of its own (as the canvas root is for the canvas).
	val panelFocus = remember { FocusRequester() }
	val restorePanelFocus: () -> Unit = remember(panelFocus) { { panelFocus.requestFocus() } }
	val renameEditorRegions = remember { InlineEditorRegions() }
	fun startFolderRename(groupId: String, name: String) {
		renamingGroupId = groupId
		renameDraft = name
		renameOriginal = name
		renameSettled = false
	}
	fun commitFolderRename() {
		if (renameSettled) return
		val id = renamingGroupId ?: return
		renameSettled = true
		val trimmed = renameDraft.trim()
		if (trimmed.isNotEmpty() && trimmed != renameOriginal) {
			viewModel.renameParameterGroup(id, trimmed)
		}
		renamingGroupId = null
	}
	fun cancelFolderRename() {
		if (renameSettled) return
		renameSettled = true
		renamingGroupId = null
	}

	val dragState = remember { ParameterDragState() }
	val dragPreview = rememberGraphicsLayer()
	// Plain HashMap rather than SnapshotStateMap: scrolling updates row Y bounds on every frame, and must never
	// invalidate composition scopes while not dragging.
	val itemBoundsMap = remember { HashMap<String, ParamItemLayout>() }
	val containerCoordinates = remember { LayoutCoordsBox() }
	var keyOwnersHover by remember { mutableStateOf<ParameterKeyOwnersHover?>(null) }
	var keyOwnersPopupHovered by remember { mutableStateOf(false) }
	var shownKeyOwnersHover by remember { mutableStateOf<ParameterKeyOwnersHover?>(null) }
	LaunchedEffect(keyOwnersHover, keyOwnersPopupHovered) {
		if (keyOwnersHover != null) {
			shownKeyOwnersHover = keyOwnersHover
		} else if (!keyOwnersPopupHovered) {
			delay(140)
			if (keyOwnersHover == null && !keyOwnersPopupHovered) {
				shownKeyOwnersHover = null
			}
		}
	}

	val layerIdByDrawableId = model?.rig?.layerIdByDrawableId.orEmpty()
	val drawableIdByLayerId = remember(layerIdByDrawableId) {
		layerIdByDrawableId.entries.associate { (drawableId, layerId) -> layerId to drawableId }
	}
	fun selectBoundComponent(component: ParameterKeyBoundComponent) {
		when (component.kind) {
			"mesh" -> viewModel.selectLayer(layerIdByDrawableId[component.id] ?: component.id)
			"deformer" -> viewModel.selectDeformer(component.id)
			else -> Unit
		}
	}
	fun selectParameterBoundObjects(parameterIds: List<ParameterId>) {
		val currentPuppet = latestState.value.previewModel?.rig?.puppet ?: return
		val bound = currentPuppet.componentsForParameters(parameterIds)
		if (bound.isEmpty()) return
		val cur = latestState.value
		val curLayerIds = cur.selectedLayerIds.ifEmpty { setOfNotNull(cur.selectedLayerId) }
		val curDrawableIds = curLayerIds.mapTo(HashSet()) { layerId -> drawableIdByLayerId[layerId] ?: layerId }
		when (val target = resolveParameterMiddleClickTarget(bound, cur.selectedDeformerId, curDrawableIds)) {
			is ParameterMiddleClickTarget.Deformer -> viewModel.selectDeformer(target.deformerId)
			is ParameterMiddleClickTarget.Drawables -> viewModel.selectDrawables(target.drawableIds)
			null -> Unit
		}
	}
	fun reportKeyHover(
		keyLabel: String,
		components: List<ParameterKeyBoundComponent>,
		trackCoords: LayoutCoordinates?,
		localY: Float,
	) {
		val parent = containerCoordinates.value
		if (trackCoords == null || parent == null || !trackCoords.isAttached || !parent.isAttached) {
			keyOwnersHover = null
			return
		}
		val panelY = parent.localPositionOf(trackCoords, Offset(0f, localY)).y
		keyOwnersHover = ParameterKeyOwnersHover(keyLabel, components, panelY)
	}
	fun clearKeyHover() {
		keyOwnersHover = null
	}

	val rows = remember(puppet, query, openOverrides.toMap(), activeRelatedFilter, relatedIds) {
		if (puppet == null) emptyList() else buildParameterPanelRows(puppet, query, openOverrides, if (activeRelatedFilter) relatedIds else null)
	}
	val listState = rememberLazyListState()

	var nameWidth by remember { mutableStateOf(AppSettings.parameterNameWidth.dp) }
	// The divider sits at one x for every row: deeper rows give their indent back out of the name column.
	val maxDepth = remember(rows) {
		rows.maxOfOrNull {
			when (it) {
				is ParameterPanelRow.Single -> it.depth
				is ParameterPanelRow.Linked -> it.depth
				is ParameterPanelRow.Folder -> 0
			}
		} ?: 0
	}
	val nameWidthRange = (ParamRowNameWidthRange.start + (maxDepth * ParamRowDepthIndent).dp).let { min ->
		min..maxOf(min, ParamRowNameWidthRange.endInclusive)
	}
	val nameColumn = ParameterNameColumn(nameWidth.coerceIn(nameWidthRange.start, nameWidthRange.endInclusive), nameWidthRange.start)
	val density = LocalDensity.current
	// What the column measures in a list this wide, where a narrow panel gives it less than its set width.
	fun shownNameWidth(listWidthPx: Float): Dp = nameColumn.widthIn(with(density) { listWidthPx.toDp() } - ParamListScrollbarWidth)
	fun dividerCenter(listWidthPx: Float): Float =
		with(density) { (ParamRowNameStart + shownNameWidth(listWidthPx) + ParamRowDividerWidth / 2).toPx() }
	val dividerHalfWidth = with(density) { (ParamRowDividerWidth / 2).toPx() }
	var dividerHovered by remember { mutableStateOf(false) }
	var dividerDrag by remember { mutableStateOf<NameDividerDrag?>(null) }
	val nameDividerBatchKey = remember { Any() }
	DisposableEffect(nameDividerBatchKey) {
		onDispose { io.github.psd2live.render.FrameInputBatcher.cancelKey(nameDividerBatchKey) }
	}
	CompositionLocalProvider(
		LocalParameterNameColumn provides nameColumn,
		LocalInlineEditorRegions provides renameEditorRegions,
		LocalParameterPhysicsStatus provides physicsStatus,
		LocalParameterPanelFocus provides restorePanelFocus,
	) {
	Column(
		modifier = Modifier
			.fillMaxSize()
			.focusRequester(panelFocus)
			.focusable()
			.onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) {
				if (renamingGroupId != null || renamingSnapshotId != null) renameEditorRegions.pressedInside = false
			}
			.onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Final) {
				if ((renamingGroupId != null || renamingSnapshotId != null) && !renameEditorRegions.pressedInside) {
					focusManager.clearFocus(force = true)
				}
			},
	) {
		val editable = puppet != null && state.historySnapshot != null && !state.canvasEditBusy
		// Labels appear in this order as the panel widens, each only once everything before it fits.
		val labels = listOf(tr("parameters.newParameterShort"), tr("parameters.newFolderShort"), tr("parameters.relatedOnly"))
		PanelToolbar(
			labels = labels,
			search = PanelSearch(state.parameterSearchQuery, viewModel::setParameterSearchQuery, tr("parameters.search")),
			secondary = { ParameterSnapshotBar(state, viewModel, renamingSnapshotId) { renamingSnapshotId = it } },
		) { labelsShown ->
			PanelToolButton(
				label = labels[0],
				showLabel = labelsShown > 0,
				onClick = {
					creatingUnderGroupId = null
					creatingParameter = true
				},
				enabled = editable,
				tooltip = tr("parameters.create"),
			) {
				IconAdd(modifier = Modifier.size(10.dp), tint = colors.textPrimary)
			}
			PanelToolButton(
				label = labels[1],
				showLabel = labelsShown > 1,
				onClick = { viewModel.createParameterGroup(tr("parameters.newFolderName")) },
				enabled = puppet != null,
				tooltip = tr("parameters.newFolder"),
			) {
				IconFolder(modifier = Modifier.size(12.dp), tint = colors.textPrimary)
			}
			PanelToolbarSeparator()
			PanelToolButton(
				label = labels[2],
				showLabel = labelsShown > 2,
				onClick = { relatedOnly = !relatedOnly },
				enabled = owner != null,
				active = activeRelatedFilter,
				tooltip = if (owner != null) tr("parameters.relatedOnly") + " · " + tr("parameters.relatedCount", relatedIds.size)
				else tr("parameters.relatedOnly"),
			) {
				IconSelectedOnly(
					tint = when {
						owner == null -> colors.textDisabled
						activeRelatedFilter -> colors.accent
						else -> colors.textMuted
					},
					modifier = Modifier.size(12.dp),
				)
			}
			Spacer(Modifier.weight(1f))
			RandomPoseButtons(state, viewModel, enabled = puppet != null)
			PanelToolbarSeparator()
			PanelExpandCollapseButtons(
				onExpandAll = { for (id in collectParameterGroupIds(puppet)) openOverrides[id] = true },
				onCollapseAll = { for (id in collectParameterGroupIds(puppet)) openOverrides[id] = false },
				enabled = puppet != null,
			)
			if (state.previewLive) {
				PanelIconButton(
					onClick = { viewModel.unlockAllParameters() },
					enabled = state.lockedParameters.isNotEmpty(),
					tooltip = tr("parameters.unlockAll") +
						if (state.lockedParameters.isNotEmpty()) " (${state.lockedParameters.size})" else "",
				) {
					IconLock(locked = false, modifier = Modifier.size(11.dp), tint = colors.textPrimary)
				}
			}
			PanelResetButton(onClick = { viewModel.resetAllParameters() }, enabled = allParameters.isNotEmpty(), tooltip = tr("parameters.resetAll"))
		}

		if (rows.isEmpty()) {
			Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
				Text(
					text = if (allParameters.isEmpty()) tr("parameters.empty") else if (activeRelatedFilter) tr("parameters.noRelated") else tr("parameters.noResults"),
					style = typography.caption.copy(fontSize = 11.sp),
					color = colors.textMuted,
					modifier = Modifier.padding(12.dp),
				)
			}
		} else {
				Box(
					modifier = Modifier
						.fillMaxSize()
						.onGloballyPositioned { containerCoordinates.value = it }
						// The name divider is one column through every row, so the list hovers and drags it
						// as a whole and the highlight runs unbroken across folders and row gaps.
						.onPointerEvent(PointerEventType.Move, pass = PointerEventPass.Initial) { event ->
							val change = event.changes.firstOrNull() ?: return@onPointerEvent
							val drag = dividerDrag
							if (drag != null) {
								val limit = nameColumn.copy(width = nameWidthRange.endInclusive)
									.widthIn(with(density) { size.width.toDp() } - ParamListScrollbarWidth)
								val wanted = drag.shownWidth + with(density) { (change.position.x - drag.x).toDp() }
								// At a narrow panel's limit a wider set width stays, for when the panel widens again.
								val next = if (wanted >= limit) maxOf(limit, drag.setWidth) else maxOf(wanted, nameWidthRange.start)
								io.github.psd2live.render.FrameInputBatcher.setLatest(nameDividerBatchKey) {
									if (nameWidth != next) nameWidth = next
								}
								change.consume()
							} else if (change.pressed || dragState.isPressed) {
								if (dividerHovered) dividerHovered = false
							} else if (abs(change.position.x - dividerCenter(size.width.toFloat())) > dividerHalfWidth) {
								if (dividerHovered) dividerHovered = false
							} else {
								val visibleItems = listState.layoutInfo.visibleItemsInfo
								var rowsBottom = 0f
								for (i in visibleItems.indices) {
									val bottom = (visibleItems[i].offset + visibleItems[i].size).toFloat()
									if (bottom > rowsBottom) rowsBottom = bottom
								}
								val nextHovered = rowsBottom > 0f && change.position.y <= rowsBottom
								if (dividerHovered != nextHovered) dividerHovered = nextHovered
							}
						}
						.onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) { event ->
							val change = event.changes.firstOrNull() ?: return@onPointerEvent
							if (dividerHovered && event.button == PointerButton.Primary) {
								dividerDrag = NameDividerDrag(change.position.x, shownNameWidth(size.width.toFloat()), nameColumn.width)
								change.consume()
							}
						}
						.onPointerEvent(PointerEventType.Release, pass = PointerEventPass.Initial) { event ->
							if (dividerDrag != null) {
								io.github.psd2live.render.FrameInputBatcher.flushKey(nameDividerBatchKey)
								dividerDrag = null
								AppSettings.parameterNameWidth = nameWidth.value
								event.changes.forEach { it.consume() }
							}
						}
						.onPointerEvent(PointerEventType.Exit) {
							if (dividerDrag == null) dividerHovered = false
						}
						.onPointerEvent(PointerEventType.Move) { event ->
							if (!dragState.isPressed) return@onPointerEvent
							val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
							dragState.onMove(pos, itemBoundsMap.values)
						}
						.onPointerEvent(PointerEventType.Release) { event ->
							if (event.button == PointerButton.Primary && dragState.isPressed) {
								dragState.onRelease(viewModel)
							}
						}
						.pointerHoverIcon(
							PointerIcon(
								when {
									dividerHovered || dividerDrag != null -> Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)
									dragState.isDragging -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
									else -> Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
								},
							),
							overrideDescendants = dividerHovered || dividerDrag != null,
						),
				) {
				LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(end = ParamListScrollbarWidth)) {
					items(
						items = rows,
						key = { row -> rowKey(row) },
						contentType = { row ->
							when (row) {
								is ParameterPanelRow.Folder -> "folder"
								is ParameterPanelRow.Single -> "single"
								is ParameterPanelRow.Linked -> "linked"
							}
						},
					) { row ->
						val key = rowKey(row)
						val layout = remember(row) { rowToLayout(row) }
						val folderTint = when (row) {
							is ParameterPanelRow.Single -> row.folderLabelColor.displayArgb()
							is ParameterPanelRow.Linked -> row.folderLabelColor.displayArgb()
							is ParameterPanelRow.Folder -> null
						}?.let { Color(it).copy(alpha = 0.10f) }
						val panelBgArgb = colors.panelBackground.toSkiaArgb()
						val folderBgArgb = folderTint?.let { compositeOverArgb(it.toSkiaArgb(), panelBgArgb) } ?: panelBgArgb
						val holeEnabled = compositedPanel && !dragState.isDragging


						Column(
								modifier = Modifier
									.fillMaxWidth()
                                    .background(folderTint ?: Color.Transparent)
									.parameterDragRow(layout, dragState, itemBoundsMap.values, dragPreview)

									.onGloballyPositioned { coords ->
										val parent = containerCoordinates.value
										if (parent != null && parent.isAttached && coords.isAttached) {
											val topLeft = parent.localPositionOf(coords, Offset.Zero)
											val top = topLeft.y
											val bottom = top + coords.size.height
											val prev = itemBoundsMap[key]
											if (prev == null ||
												abs(prev.top - top) > 0.05f ||
												abs(prev.bottom - bottom) > 0.05f ||
												prev.name != layout.name ||
												prev.parentGroupId != layout.parentGroupId ||
												prev.descendantGroupIds != layout.descendantGroupIds
											) {
												itemBoundsMap[key] = layout.copy(top = top, bottom = bottom)
											}
										}
									},
							) {
							Box(Modifier.fillMaxWidth()) {
								DisposableEffect(key) {
									onDispose { itemBoundsMap.remove(key) }
								}
								when (row) {
									is ParameterPanelRow.Folder -> {
										ParameterFolderRow(
											row = row,
											renaming = renamingGroupId == row.group.id.raw,
											renameDraft = renameDraft,
											onRenameDraft = { renameDraft = it },
											onStartRename = {
												startFolderRename(row.group.id.raw, row.group.name)
											},
											onCommitRename = { commitFolderRename() },
											onCancelRename = { cancelFolderRename() },
											onToggle = {
												if (dragState.suppressClick) {
													dragState.suppressClick = false
													return@ParameterFolderRow
												}
												openOverrides[row.group.id.raw] = !row.open
											},
											onDelete = { viewModel.deleteParameterGroup(row.group.id.raw) },
											onNewChildParameter = {
												openOverrides[row.group.id.raw] = true
												creatingUnderGroupId = row.group.id.raw
												creatingParameter = true
											},
											onNewChildFolder = {
												viewModel.createParameterGroup(tr("parameters.newFolderName"), row.group.id.raw)
											},
											onLabelColor = { color ->
												viewModel.setParameterGroupLabelColor(row.group.id.raw, color)
											},
											canCreateParameter = state.historySnapshot != null && !state.canvasEditBusy,
											menuOpen = folderMenuFor == row.group.id.raw,
											menuOffset = folderMenuOffset,
											onMenuOpenChange = { open, offset ->
												folderMenuFor = if (open) row.group.id.raw else null
												if (offset != null) folderMenuOffset = offset
											},
											onDragPress = { localPos, rowCoords ->
												val parent = containerCoordinates.value
												if (parent != null && rowCoords.isAttached && parent.isAttached) {
													val containerPos = parent.localPositionOf(rowCoords, localPos)
													val topLeft = parent.localPositionOf(rowCoords, Offset.Zero)
													dragState.onPress(
														layout.copy(
															top = topLeft.y,
															bottom = topLeft.y + rowCoords.size.height,
														),
														containerPos,
													)
												}
											},
										)
									}
									is ParameterPanelRow.Single -> {
										val isRing = row.parameter.repeat &&
											(ringModes[row.parameter.id] ?: AppSettings.parameterRingMode(row.parameter.id.raw))
										val ringHeight = ringHeights[row.parameter.id]
											?: AppSettings.parameterRingHeight(row.parameter.id.raw).dp
										ParameterRowItem(
											param = row.parameter,
											depth = row.depth,
											rowState = rowState,
											viewModel = viewModel,
											keyMarks = keyMarksByParameter[row.parameter.id],
                                            related = row.parameter.id in relatedIds,
                                            selectedKeys = selectedKeyMarks[row.parameter.id]?.allKeys.orEmpty(),
											nextSiblingParam = row.nextSiblingParam,
											ringMode = isRing,
											ringHeight = ringHeight,
											onToggleRingMode = {
												val next = !isRing
												ringModes[row.parameter.id] = next
												AppSettings.setParameterRingMode(row.parameter.id.raw, next)
											},
											onRingHeightChange = {
												ringHeights[row.parameter.id] = it
											},
											onRingHeightChangeFinished = {
												AppSettings.setParameterRingHeight(row.parameter.id.raw, it.value)
											},
											onLinkWith = { targetParamId ->
												viewModel.setParameterLink(row.parameter.id.raw, targetParamId, true)
											},
											onSelectBoundObjects = {
												selectParameterBoundObjects(listOf(row.parameter.id))
											},
											onKeyHover = { key, trackCoords, localY ->
												if (key == null || puppet == null) {
													clearKeyHover()
												} else {
													reportKeyHover(
														keyLabel = "${row.parameter.name} = ${formatAxisValue(key)}",
														components = puppet.componentsAtParameterKey(row.parameter.id, key),
														trackCoords = trackCoords,
														localY = localY,
													)
												}
											},
											onDragPress = { localPos, rowCoords ->
												val parent = containerCoordinates.value
												if (parent != null && rowCoords.isAttached && parent.isAttached) {
													val containerPos = parent.localPositionOf(rowCoords, localPos)
													val topLeft = parent.localPositionOf(rowCoords, Offset.Zero)
													dragState.onPress(
														layout.copy(
															top = topLeft.y,
															bottom = topLeft.y + rowCoords.size.height,
														),
														containerPos,
													)
												}
											},
											holeGpu = windowGpu,
											holePrefix = holePrefix,
											holeEnabled = holeEnabled,
											rowParentBgArgb = folderBgArgb,
											isResizing = dividerDrag != null,
										)
									}
									is ParameterPanelRow.Linked -> {
										LinkedParameterPad(
											horizontal = row.horizontal,
											vertical = row.vertical,
											padHeight = padHeights[row.horizontal.id to row.vertical.id]
												?: AppSettings.parameterPadHeight(row.horizontal.id.raw, row.vertical.id.raw).dp,
											onPadHeightChange = {
												padHeights[row.horizontal.id to row.vertical.id] = it
											},
											onPadHeightChangeFinished = {
												AppSettings.setParameterPadHeight(row.horizontal.id.raw, row.vertical.id.raw, it.value)
											},
											depth = row.depth,
											rowState = rowState,
											viewModel = viewModel,
											horizontalKeys = keyMarksByParameter[row.horizontal.id],
                                            highlightedX = selectedKeyMarks[row.horizontal.id]?.allKeys.orEmpty(),
                                            highlightedY = selectedKeyMarks[row.vertical.id]?.allKeys.orEmpty(),
                                            relatedIds = relatedIds,
											verticalKeys = keyMarksByParameter[row.vertical.id],
											onUnlink = {
												viewModel.setParameterLink(row.horizontal.id.raw, row.vertical.id.raw, false)
											},
											onSelectBoundObjects = { ids ->
												selectParameterBoundObjects(ids)
											},
											onKeyHover = { xKey, yKey, trackCoords, localY ->
												if (xKey == null || yKey == null || puppet == null) {
													clearKeyHover()
												} else {
													reportKeyHover(
														keyLabel = "${row.horizontal.name}=${formatAxisValue(xKey)} · ${row.vertical.name}=${formatAxisValue(yKey)}",
														components = puppet.componentsAtParameterKeys(
															listOf(row.horizontal.id to xKey, row.vertical.id to yKey),
														),
														trackCoords = trackCoords,
														localY = localY,
													)
												}
											},
											onDragPress = { localPos, rowCoords ->
												val parent = containerCoordinates.value
												if (parent != null && rowCoords.isAttached && parent.isAttached) {
													val containerPos = parent.localPositionOf(rowCoords, localPos)
													val topLeft = parent.localPositionOf(rowCoords, Offset.Zero)
													dragState.onPress(
														layout.copy(
															top = topLeft.y,
															bottom = topLeft.y + rowCoords.size.height,
														),
														containerPos,
													)
												}
											},
											holeGpu = windowGpu,
											holePrefix = holePrefix,
											holeEnabled = holeEnabled,
											rowParentBgArgb = folderBgArgb,
											isResizing = dividerDrag != null,
										)
									}
								}
							}
							Divider(color = colors.divider.copy(alpha = 0.4f), thickness = 0.5.dp)
						}
					}
				}

				// A faint line at rest shows the name column can be dragged wider; the accent while hovered or dragged.
				// Read `listState.layoutInfo` strictly inside DrawScope so scrolling updates the divider span at draw time
				// with zero recompositions.
				if (!dragState.isDragging) {
					val active = dividerHovered || dividerDrag != null
					val lineColor = if (active) colors.accent else colors.divider.copy(alpha = 0.6f)
					Canvas(Modifier.fillMaxSize()) {
						val visibleItems = listState.layoutInfo.visibleItemsInfo
						if (visibleItems.isEmpty()) return@Canvas
						var minTop = Float.POSITIVE_INFINITY
						var maxBottom = 0f
						for (i in visibleItems.indices) {
							val item = visibleItems[i]
							val top = item.offset.toFloat()
							val bottom = (item.offset + item.size).toFloat()
							if (top < minTop) minTop = top
							if (bottom > maxBottom) maxBottom = bottom
						}
						val rowsTop = minTop.coerceAtLeast(0f)
						val rowsBottom = maxBottom.coerceAtMost(size.height)
						if (rowsBottom > rowsTop) {
							val x = dividerCenter(size.width)
							drawLine(
								lineColor,
								Offset(x, rowsTop),
								Offset(x, rowsBottom),
								strokeWidth = (if (active) 1.5.dp else 1.dp).toPx(),
							)
						}
					}
				}

				VerticalScrollbar(
					adapter = rememberScrollbarAdapter(listState),
					modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(ParamListScrollbarWidth),
				)

				ParameterDragPreview(dragState, dragPreview)

				val hover = shownKeyOwnersHover
				if (hover != null) {
					ParameterKeyOwnersFloat(
						model = state.previewModel,
						hover = hover,
						selectedOwner = owner,
						onHoverChange = { keyOwnersPopupHovered = it },
						onSelect = { component ->
							selectBoundComponent(component)
							clearKeyHover()
							keyOwnersPopupHovered = false
							shownKeyOwnersHover = null
						},
					)
				}

				}
		}
	}
	}
}

private fun rowKey(row: ParameterPanelRow): String = when (row) {
	is ParameterPanelRow.Folder -> "g:${row.group.id.raw}"
	is ParameterPanelRow.Single -> "p:${row.parameter.id.raw}"
	is ParameterPanelRow.Linked -> "l:${row.horizontal.id.raw}"
}

private fun rowToLayout(row: ParameterPanelRow): ParamItemLayout = when (row) {
	is ParameterPanelRow.Folder -> ParamItemLayout(
		key = rowKey(row),
		id = row.group.id.raw,
		kind = "param_group",
		name = row.group.name,
		parentGroupId = row.parentGroupId,
		isFolder = true,
		descendantGroupIds = row.descendantGroupIds,
		top = 0f,
		bottom = 0f,
	)
	is ParameterPanelRow.Single -> ParamItemLayout(
		key = rowKey(row),
		id = row.parameter.id.raw,
		kind = "parameter",
		name = row.parameter.name,
		parentGroupId = row.parentGroupId,
		isFolder = false,
		descendantGroupIds = emptySet(),
		top = 0f,
		bottom = 0f,
	)
	is ParameterPanelRow.Linked -> ParamItemLayout(
		key = rowKey(row),
		id = row.horizontal.id.raw,
		kind = "parameter",
		name = "${row.horizontal.name} × ${row.vertical.name}",
		parentGroupId = row.parentGroupId,
		isFolder = false,
		descendantGroupIds = emptySet(),
		top = 0f,
		bottom = 0f,
	)
}

private fun collectDescendantGroupIds(group: ParameterNode.Group): Set<String> {
	val result = LinkedHashSet<String>()
	fun walk(nodes: List<ParameterNode>) {
		for (node in nodes) {
			if (node is ParameterNode.Group) {
				result += node.id.raw
				walk(node.children)
			}
		}
	}
	walk(group.children)
	return result
}

private fun collectParameterGroupIds(puppet: PuppetModel?): List<String> {
	if (puppet == null) return emptyList()
	val result = ArrayList<String>()
	fun walk(nodes: List<ParameterNode>) {
		for (node in nodes) {
			if (node is ParameterNode.Group) {
				result += node.id.raw
				walk(node.children)
			}
		}
	}
	walk(puppet.materializedParameterTree())
	return result
}

internal fun buildParameterPanelRows(
	puppet: PuppetModel,
	query: String,
	openOverrides: Map<String, Boolean>,
    relatedIds: Set<ParameterId>? = null,
): List<ParameterPanelRow> {
	val byId = puppet.parameters.associateBy { it.id }
	val linkByHorizontal = puppet.parameterLinks.associateBy { it.horizontal }
	val verticalIds = puppet.parameterLinks.map { it.vertical }.toSet()
	val rows = ArrayList<ParameterPanelRow>()
	val filtering = query.isNotEmpty() || relatedIds != null

	fun matches(parameter: Parameter): Boolean =
		(relatedIds == null || parameter.id in relatedIds) &&
            (query.isEmpty() || parameter.name.lowercase().contains(query) || parameter.id.raw.lowercase().contains(query))

	fun walk(nodes: List<ParameterNode>, depth: Int, parentGroupId: String?, parentLabelColor: ParameterLabelColor) {
		var index = 0
		while (index < nodes.size) {
			when (val node = nodes[index]) {
				is ParameterNode.Group -> {
					val open = filtering || (openOverrides[node.id.raw] ?: node.initiallyOpen)
					val childRowsStart = rows.size
					if (open || filtering) {
						walk(node.children, depth + 1, node.id.raw, node.labelColor)
					}
					val hasVisibleChildren = rows.size > childRowsStart ||
						(!filtering && node.children.isNotEmpty())
					val selfMatches = relatedIds == null && query.isNotEmpty() && node.name.lowercase().contains(query)
					if (!filtering || hasVisibleChildren || selfMatches) {
						rows.add(
							childRowsStart,
							ParameterPanelRow.Folder(
								group = node,
								depth = depth,
								open = open,
								parentGroupId = parentGroupId,
								descendantGroupIds = collectDescendantGroupIds(node),
							),
						)
					}
					index++
				}
				is ParameterNode.Param -> {
					if (node.id in verticalIds) {
						index++
						continue
					}
					val parameter = byId[node.id]
					if (parameter == null) {
						index++
						continue
					}
					val link = linkByHorizontal[node.id]
					val next = nodes.getOrNull(index + 1)
					if (link != null) {
						val vertical = byId[link.vertical]
						if (vertical != null && (matches(parameter) || matches(vertical))) {
							rows += ParameterPanelRow.Linked(
								horizontal = parameter,
								vertical = vertical,
								depth = depth,
								parentGroupId = parentGroupId,
								folderLabelColor = parentLabelColor,
							)
						}
						index++
						continue
					}
					val nextParam = (next as? ParameterNode.Param)?.let { byId[it.id] }
						?.takeIf { it.id !in verticalIds && it.id !in linkByHorizontal }
					if (matches(parameter)) {
						rows += ParameterPanelRow.Single(
							parameter = parameter,
							depth = depth,
							parentGroupId = parentGroupId,
							nextSiblingParam = nextParam,
							folderLabelColor = parentLabelColor,
						)
					}
					index++
				}
			}
		}
	}

	walk(puppet.materializedParameterTree(), 0, null, ParameterLabelColor.None)
	return rows
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterDragHandle(
	onDragPress: (localPos: Offset, rowCoords: LayoutCoordinates) -> Unit,
	rowCoords: LayoutCoordsBox,
	tint: Color = LocalToolColors.current.textMuted,
) {
	val handleCoords = remember { LayoutCoordsBox() }
	Box(
		modifier = Modifier
			.size(ParamRowHandleWidth)
			.onGloballyPositioned { handleCoords.value = it }
			.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)))
			.onPointerEvent(PointerEventType.Press) { event ->
				if (event.button != PointerButton.Primary) return@onPointerEvent
				val row = rowCoords.value ?: return@onPointerEvent
				val handle = handleCoords.value
				val localInHandle = event.changes.firstOrNull()?.position ?: Offset.Zero
				val localInRow = if (handle != null && handle.isAttached && row.isAttached) {
					row.localPositionOf(handle, localInHandle)
				} else {
					localInHandle
				}
				onDragPress(localInRow, row)
				event.changes.firstOrNull()?.consume()
			},
		contentAlignment = Alignment.Center,
	) {
		IconDragHandle(modifier = Modifier.size(11.dp), tint = tint)
	}
}
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterFolderRow(
	row: ParameterPanelRow.Folder,
	renaming: Boolean,
	renameDraft: String,
	onRenameDraft: (String) -> Unit,
	onStartRename: () -> Unit,
	onCommitRename: () -> Unit,
	onCancelRename: () -> Unit,
	onToggle: () -> Unit,
	onDelete: () -> Unit,
	onNewChildParameter: () -> Unit,
	onNewChildFolder: () -> Unit,
	onLabelColor: (ParameterLabelColor) -> Unit,
	canCreateParameter: Boolean,
	menuOpen: Boolean,
	menuOffset: Offset,
	onMenuOpenChange: (Boolean, Offset?) -> Unit,
	onDragPress: (localPos: Offset, rowCoords: LayoutCoordinates) -> Unit,
	showParameterTools: Boolean = true,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()
	val rowCoords = remember { LayoutCoordsBox() }
	val renameFocus = remember { FocusRequester() }
	var customColorOpen by remember { mutableStateOf(false) }
	var customDraftArgb by remember { mutableStateOf(0xFFB3D4FF.toInt()) }
	val density = LocalDensity.current
	LaunchedEffect(renaming) {
		if (renaming) runCatching { renameFocus.requestFocus() }
	}
	val labelArgb = row.group.labelColor.displayArgb()
	val labelTint = labelArgb?.let { Color(it).copy(alpha = if (isHovered) 0.34f else 0.20f) }
	val folderIconTint = labelArgb?.let { Color(it) } ?: colors.accent

	Row(
		modifier = Modifier
			.fillMaxWidth()
			.onGloballyPositioned { rowCoords.value = it }
			.background(
				labelTint
					?: when {
						isHovered -> colors.controlHover.copy(alpha = 0.55f)
						else -> colors.panelElevated.copy(alpha = 0.55f)
					},
			)
			.hoverable(interactionSource)
			.onPointerEvent(PointerEventType.Press) { event ->
				if (event.button == PointerButton.Secondary) {
					val clickPos = event.changes.firstOrNull()?.position ?: Offset.Zero
					onMenuOpenChange(true, clickPos)
					event.changes.firstOrNull()?.consume()
				}
			}
			.then(
				if (!renaming) {
					Modifier
						.handCursor()
						.clickable(
							interactionSource = interactionSource,
							indication = null,
							onClick = onToggle,
						)
				} else Modifier,
			)
			.padding(start = (4 + row.depth * ParamRowDepthIndent).dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		IconChevron(expanded = row.open, tint = colors.textMuted, modifier = Modifier.size(10.dp))
		Spacer(Modifier.width(4.dp))
		IconFolder(tint = folderIconTint, modifier = Modifier.size(12.dp))
		Spacer(Modifier.width(4.dp))
		if (renaming) {
			CompactTextField(
				value = renameDraft,
				onValueChange = onRenameDraft,
				modifier = Modifier
					.weight(1f)
					.focusRequester(renameFocus)
					.onPreviewKeyEvent { event ->
						if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
							onCancelRename()
							true
						} else {
							false
						}
					},
				height = 20.dp,
				selectAllOnFocus = true,
				endEditOnSettle = false,
				onCommit = onCommitRename,
				onFocusLost = onCommitRename,
			)
		} else {
			Text(
				text = row.group.name,
				style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
		}
		ParameterDragHandle(onDragPress = onDragPress, rowCoords = rowCoords)
	}

	ContextMenuPopup(
		expanded = menuOpen,
		press = menuOffset,
		onDismissRequest = { onMenuOpenChange(false, null) },
		width = 220.dp,
	) {
		section(row.group.name)
		action(tr("parameters.renameFolder"), icon = { IconManualEdits(Modifier.size(12.dp), it) }, onClick = { onMenuOpenChange(false, null); onStartRename() })
		if (showParameterTools && canCreateParameter) {
			action(tr("parameters.newChildParameter"), icon = { IconAdd(Modifier.size(12.dp), it) }, onClick = { onMenuOpenChange(false, null); onNewChildParameter() })
		}
		action(tr("parameters.newChildFolder"), icon = { IconFolder(Modifier.size(12.dp), it) }, onClick = { onMenuOpenChange(false, null); onNewChildFolder() })
		if (showParameterTools) {
			divider()
			submenu(id = "labelColor", label = tr("parameters.labelColor"), submenuWidth = 196.dp) {
				section(tr("parameters.labelColor"))
				row(highlight = false) {
					Row(
						modifier = Modifier
							.fillMaxWidth()
							.padding(horizontal = 8.dp, vertical = 4.dp),
						horizontalArrangement = Arrangement.spacedBy(4.dp),
						verticalAlignment = Alignment.CenterVertically,
					) {
						ParameterLabelSwatch(
							fill = Color.Transparent,
							border = colors.border,
							selected = row.group.labelColor is ParameterLabelColor.None,
							onClick = {
								onLabelColor(ParameterLabelColor.None)
								onMenuOpenChange(false, null)
							},
						)
						for (kind in ParameterLabelColor.Preset.Kind.entries) {
							val selected = (row.group.labelColor as? ParameterLabelColor.Preset)?.kind == kind
							ParameterLabelSwatch(
								fill = Color(kind.swatchArgb),
								border = if (selected) colors.accent else colors.border.copy(alpha = 0.5f),
								selected = selected,
								onClick = {
									onLabelColor(ParameterLabelColor.Preset(kind))
									onMenuOpenChange(false, null)
								},
							)
						}
					}
				}
				action(
					label = tr("parameters.labelColorCustom"),
					selected = row.group.labelColor is ParameterLabelColor.Custom,
					onClick = {
						customDraftArgb = labelArgb ?: 0xFFB3D4FF.toInt()
						onMenuOpenChange(false, null)
						customColorOpen = true
					},
				)
			}
		}
		divider()
		action(tr("parameters.deleteFolder"), danger = true, icon = { IconTrash(Modifier.size(12.dp), it) }, onClick = { onMenuOpenChange(false, null); onDelete() })
	}

	if (customColorOpen) {
		Popup(
			alignment = Alignment.TopStart,
			offset = IntOffset(0, with(density) { 24.dp.roundToPx() }),
			onDismissRequest = {
				onLabelColor(ParameterLabelColor.Custom(customDraftArgb or 0xFF000000.toInt()))
				customColorOpen = false
			},
			properties = PopupProperties(focusable = true),
		) {
			ColorPickerPopupContent(
				initialColor = customDraftArgb and 0x00FFFFFF,
				sampledColor = null,
				onColorChanged = { rgb ->
					customDraftArgb = rgb or 0xFF000000.toInt()
				},
				onDismiss = {
					onLabelColor(ParameterLabelColor.Custom(customDraftArgb or 0xFF000000.toInt()))
					customColorOpen = false
				},
			)
		}
	}
}

@Composable
private fun ParameterLabelSwatch(
	fill: Color,
	border: Color,
	selected: Boolean,
	onClick: () -> Unit,
) {
	Box(
		modifier = Modifier
			.size(16.dp)
			.background(fill, RoundedCornerShape(3.dp))
			.border(
				BorderStroke(if (selected) 1.5.dp else 1.dp, border),
				RoundedCornerShape(3.dp),
			)
			.clickable(onClick = onClick)
			.handCursor(),
	)
}

/** Cubism-style single-line name (no id clutter). */
@Composable
private fun ParameterName(param: Parameter, locked: Boolean = false, modifier: Modifier = Modifier) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val controlled = param.id.raw in LocalParameterPhysicsStatus.current.controlled
	Text(
		text = param.name,
		style = typography.body.copy(
			fontSize = 11.sp,
			fontWeight = if (locked) FontWeight.SemiBold else FontWeight.Normal,
		),
		color = if (controlled) colors.textDisabled else if (locked) colors.accent else colors.textPrimary,
		maxLines = 1,
		overflow = TextOverflow.Ellipsis,
		modifier = modifier,
	)
}

/**
 * The value box of a parameter row. It follows the live pose while a motion plays, so until it is clicked or
 * focused it is plain text in the field's frame: a text field composed again on every frame costs more than the
 * rest of the row. Focus (a click or Tab) swaps in the editable field with the exact value.
 */
@Composable
private fun ParameterValueInput(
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
		Box(
			modifier = Modifier.width(44.dp).height(18.dp)
				.semantics { contentDescription = param.name + " (" + param.id.raw + ")" }
				.background(colors.inputBackground, RoundedCornerShape(2.dp))
				.border(BorderStroke(1.dp, if (hovered && enabled) colors.borderHover else colors.border), RoundedCornerShape(2.dp))
				.hoverable(interaction, enabled)
				.onFocusChanged { if (it.isFocused && enabled) editing = true }
				.focusable(enabled, interaction)
				.pointerHoverIcon(if (enabled) PointerIcon.Text else PointerIcon.Default)
				.pointerInput(enabled) { if (enabled) detectTapGestures(onPress = { editing = true }) },
		) {
			LiveCompositedHole(
				modifier = Modifier.fillMaxSize().padding(horizontal = 2.dp, vertical = 1.5.dp),
				gpu = holeGpu,
				viewId = holeViewId!!,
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
							canvas = canvas.nativeCanvas,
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
		modifier = Modifier.width(44.dp).height(18.dp)
			.semantics { contentDescription = param.name + " (" + param.id.raw + ")" }
			.background(colors.inputBackground, RoundedCornerShape(2.dp))
			.border(BorderStroke(1.dp, if (hovered && enabled) colors.borderHover else colors.border), RoundedCornerShape(2.dp))
			.hoverable(interaction, enabled)
			.onFocusChanged { if (it.isFocused && enabled) editing = true }
			.focusable(enabled, interaction)
			.pointerHoverIcon(if (enabled) PointerIcon.Text else PointerIcon.Default)
			.pointerInput(enabled) { if (enabled) detectTapGestures(onPress = { editing = true }) }
			.padding(horizontal = 6.dp),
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
private fun ParameterValueEditor(param: Parameter, value: () -> Float, enabled: Boolean, onValueChange: (Float) -> Unit, onClose: () -> Unit) {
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

private val ParamRowLinkWidth = 12.dp
private val ParamRowLinkSpacer = 1.dp
private val ParamRowNameWidth = AppSettings.DEFAULT_PARAMETER_NAME_WIDTH.dp
private val ParamRowNameWidthRange = 24.dp..240.dp
private val ParamRowDividerWidth = 7.dp
private val ParamRowInputWidth = 44.dp
private val ParamRowInputSpacer = 2.dp
private val ParamRowResetWidth = 14.dp
private val ParamRowHandleWidth = 14.dp
private val ParamRowDepthIndent = 8
/** Where the name column starts in a depth-0 row: row padding, then the link slot. */
private val ParamRowNameStart = 2.dp + ParamRowLinkWidth + ParamRowLinkSpacer
/** What a row keeps beside its name and track: the divider, the value box, its reset and the drag handle. */
private val ParamRowFixedWidth = ParamRowDividerWidth + ParamRowInputWidth + ParamRowInputSpacer + ParamRowResetWidth + ParamRowHandleWidth
/** A track narrower than this is hard to aim at; the name column gives way to keep it. */
private val ParamTrackMinWidth = 48.dp
private val ParamListScrollbarWidth = 6.dp

/**
 * The narrowest parameters panel that still shows a usable track beside the shortest name column. The rows of
 * [folderDepth] nested folders are indented as many times, and the column is that much wider for the names in them.
 */
internal fun parametersPanelMinWidth(folderDepth: Int): Dp =
	ParamRowNameStart + ParamRowNameWidthRange.start + (folderDepth * ParamRowDepthIndent).dp + ParamRowFixedWidth +
		ParamTrackMinWidth + ParamListScrollbarWidth

/** How many folders deep the parameters of [puppet] go, whether or not the folders are open. */
internal fun parameterFolderDepth(puppet: PuppetModel?): Int {
	/** Null without a parameter below. */
	fun depth(nodes: List<ParameterNode>): Int? = nodes.mapNotNull { if (it is ParameterNode.Group) depth(it.children)?.plus(1) else 0 }.maxOrNull()
	return puppet?.let { depth(it.materializedParameterTree()) } ?: 0
}

private val ParamTrackInsetHorizontal = 6.dp
private val ParamPadInsetVertical = 14.dp
private val ParamKeyRadius = 2.8.dp
private val ParamThumbRadius = 4.8.dp

/**
 * Maps a raw slider fraction [rawFraction] (0 at min, 1 at max) to a parameter value.
 * For repeating parameters, values dragged strictly outside `[0, 1]` wrap continuously around the range
 * (e.g. `1.3` past the right end wraps to `0.3` from the left; `-0.3` wraps to `0.7`).
 */
internal fun mapParameterTrackPosition(
	rawFraction: Float,
	min: Float,
	max: Float,
	repeat: Boolean,
): Float {
	val span = max - min
	if (!rawFraction.isFinite() || !span.isFinite() || span <= 0f) return min
	val t = if (repeat && (rawFraction < 0f || rawFraction > 1f)) {
		val mod = rawFraction % 1f
		val wrapped = if (mod < 0f) mod + 1f else mod
		if (wrapped == 0f) 0f else wrapped
	} else {
		rawFraction.coerceIn(0f, 1f)
	}
	val result = (min + t * span).coerceIn(min, max)
	return if (result == 0f) 0f else result
}

/** Normalizes a typed numeric input value: wraps out-of-range values for repeating parameters, clamps otherwise. */
internal fun wrapParameterInputValue(
	value: Float,
	min: Float,
	max: Float,
	repeat: Boolean,
): Float {
	val span = max - min
	if (!value.isFinite() || !span.isFinite() || span <= 0f) return min
	if (!repeat || value in min..max) {
		val clamped = value.coerceIn(min, max)
		return if (clamped == 0f) 0f else clamped
	}
	val mod = (value - min) % span
	val wrapped = min + if (mod < 0f) mod + span else mod
	val bounded = wrapped.coerceIn(min, max)
	return if (bounded == 0f) 0f else bounded
}

/**
 * Cubism Parameter palette track: thin line + key dots (green when bound to selection, hollow otherwise) +
 * semantic current-value thumb (red for normal, purple for repeat; crisp square for blend shapes).
 * Left drag = free scrub (wraps past endpoints when [repeat]). Hover a key then right-click = snap to that key.
 * Middle-click = select bound object(s).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterTrack(
	/** Read where the track draws: a live value moves the thumb without composing the row again. */
	value: () -> Float,
	onValueChange: (Float) -> Unit,
	valueRange: ClosedFloatingPointRange<Float>,
	keyMarks: List<SliderKeyMark>,
    highlightedKeys: List<Float> = emptyList(),
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	repeat: Boolean = false,
	thumbShape: SliderKeyShape = SliderKeyShape.Circle,
	onMiddleClick: (() -> Unit)? = null,
	onHoverKey: ((key: Float?, trackCoords: LayoutCoordinates?, localY: Float) -> Unit)? = null,
	onGestureStart: () -> Unit = {},
	onGestureEnd: () -> Unit = {},
	holeGpu: WindowGpu? = null,
	holeViewId: String? = null,
	holeLayer: String? = null,
	holeEnabled: Boolean = false,
	holeBgArgb: Int = 0,
	drawAlpha: Float = 1f,
	slotVersion: (() -> Long)? = null,
	isResizing: Boolean = false,
) {
	val colors = LocalToolColors.current
	val changeValue by rememberUpdatedState(onValueChange)
	val hoverKeyCb by rememberUpdatedState(onHoverKey)
	val middleClickCb by rememberUpdatedState(onMiddleClick)
	val valueNow by rememberUpdatedState(value)
	val repeatNow by rememberUpdatedState(repeat)
	val span = (valueRange.endInclusive - valueRange.start).takeIf { it > 1e-6f } ?: 1f
	val marks = remember(keyMarks, valueRange) {
		keyMarks
			.filter { it.value >= valueRange.start - 1e-4f && it.value <= valueRange.endInclusive + 1e-4f }
			.distinctBy { it.value }
	}
	val markValues = remember(marks) { FloatArray(marks.size) { marks[it].value } }
	val marksState by rememberUpdatedState(marks)
	var hoverKey by remember { mutableStateOf<Float?>(null) }
	val trackCoords = remember { LayoutCoordsBox() }

	val insetDp = ParamTrackInsetHorizontal
	val keyRadiusDp = ParamKeyRadius
	val thumbRadiusDp = ParamThumbRadius

	fun xOf(width: Float, v: Float, inset: Float): Float {
		val usable = (width - 2f * inset).coerceAtLeast(1f)
		return inset + ((v - valueRange.start) / span).coerceIn(0f, 1f) * usable
	}

	fun valueOf(x: Float, width: Float, inset: Float): Float {
		val usable = (width - 2f * inset).coerceAtLeast(1f)
		return mapParameterTrackPosition((x - inset) / usable, valueRange.start, valueRange.endInclusive, repeatNow)
	}

	fun hitKey(x: Float, width: Float, inset: Float, radius: Float): Float? {
		var best: Float? = null
		var bestDist = radius
		for (mark in marksState) {
			val dist = abs(xOf(width, mark.value, inset) - x)
			if (dist <= bestDist) {
				bestDist = dist
				best = mark.value
			}
		}
		return best
	}

	val pointerModifier = modifier
		.height(28.dp)
		.onGloballyPositioned { trackCoords.value = it }
		.pointerHoverIcon(
			if (enabled) PointerIcon(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR))
			else PointerIcon.Default,
		)
		.onPointerEvent(PointerEventType.Move) { event ->
			if (!enabled) return@onPointerEvent
			if (event.changes.any { it.pressed }) {
				if (hoverKey != null) {
					hoverKey = null
					hoverKeyCb?.invoke(null, null, 0f)
				}
				return@onPointerEvent
			}
			val x = event.changes.firstOrNull()?.position?.x ?: return@onPointerEvent
			val inset = insetDp.toPx()
			val key = hitKey(x, size.width.toFloat(), inset, 10.dp.toPx())
			if (key != hoverKey) {
				hoverKey = key
				hoverKeyCb?.invoke(key, trackCoords.value, size.height * 0.62f)
			}
		}
		.onPointerEvent(PointerEventType.Exit) {
			hoverKey = null
			hoverKeyCb?.invoke(null, null, 0f)
		}
		.onPointerEvent(PointerEventType.Press) { event ->
			if (event.button == PointerButton.Tertiary) {
				middleClickCb?.invoke()
				event.changes.forEach { it.consume() }
				return@onPointerEvent
			}
			if (!enabled || event.button != PointerButton.Secondary) return@onPointerEvent
			val x = event.changes.firstOrNull()?.position?.x ?: return@onPointerEvent
			val inset = insetDp.toPx()
			val key = hitKey(x, size.width.toFloat(), inset, 10.dp.toPx()) ?: return@onPointerEvent
			changeValue(key)
			event.changes.forEach { it.consume() }
		}
		.pointerInput(valueRange, enabled) {
			if (!enabled) return@pointerInput
			val inset = insetDp.toPx()
			awaitEachGesture {
				val down = awaitFirstDown()
				if (currentEvent.button != null && currentEvent.button != PointerButton.Primary) {
					down.consume()
					do {
						val event = awaitPointerEvent()
						event.changes.forEach { it.consume() }
					} while (event.changes.any { it.pressed })
					return@awaitEachGesture
				}
				try {
					onGestureStart()
					val clickedKey = hitKey(down.position.x, size.width.toFloat(), inset, 7.dp.toPx())
					changeValue(clickedKey ?: valueOf(down.position.x, size.width.toFloat(), inset))
					down.consume()
					drag(down.id) { change ->
						change.consume()
						changeValue(valueOf(change.position.x, size.width.toFloat(), inset))
					}
				} finally {
					onGestureEnd()
				}
			}
		}

	val markHighlighted = remember(marks, highlightedKeys) {
		BooleanArray(marks.size) { idx ->
			val mv = marks[idx].value
			highlightedKeys.any { abs(it - mv) < EPS_KEY }
		}
	}
	val preparedMarks = remember(marks, markHighlighted, hoverKey) {
		buildPreparedTrackAxisMarks(marks, markHighlighted, hoverKey)
	}
	val resources = remember { DirectTrackSkiaResources() }
	DisposableEffect(resources) {
		onDispose { resources.close() }
	}
	val trackColorArgb = colors.textMuted.copy(alpha = 0.55f).toSkiaArgb()
	val keyStrokeArgb = parameterKeyStrokeArgb(colors)
	val panelBgArgb = colors.panelBackground.toSkiaArgb()
	val keyFillArgb = parameterKeyFillArgb(colors)
	val accentArgb = colors.accent.toSkiaArgb()
	val accentHaloArgb = colors.accent.copy(alpha = 0.22f).toSkiaArgb()
	val relatedKeyArgb = colors.paramRelatedKey.toSkiaArgb()
	val relatedHaloArgb = colors.paramRelatedKey.copy(alpha = 0.26f).toSkiaArgb()
	val normalThumbArgb = colors.paramThumb.toSkiaArgb()
	val repeatThumbArgb = colors.paramRepeatThumb.toSkiaArgb()
	val textMutedArgb = colors.textMuted.toSkiaArgb()
	val disabledArgb = colors.textDisabled.toSkiaArgb()

	fun paintTrack(
		canvas: org.jetbrains.skia.Canvas,
		width: Float,
		height: Float,
		d: Float,
		fs: Float,
		fillBg: Boolean,
		applyAlphaLayer: Boolean,
		currentVal: Float,
	) {
		resources.drawTrack(
			canvas = canvas,
			width = width,
			height = height,
			density = d,
			fontScale = fs,
			valueStart = valueRange.start,
			valueEnd = valueRange.endInclusive,
			span = span,
			currentValue = currentVal,
			enabled = enabled,
			thumbShape = thumbShape,
			isRepeat = repeat,
			marks = marks,
			markValues = markValues,
			markHighlighted = markHighlighted,
			preparedMarks = preparedMarks,
			hoverKey = hoverKey,
			insetDpValue = insetDp.value,
			keyRadiusDpValue = keyRadiusDp.value,
			thumbRadiusDpValue = thumbRadiusDp.value,
			fillBg = fillBg,
			holeBgArgb = holeBgArgb,
			applyAlphaLayer = applyAlphaLayer,
			drawAlpha = drawAlpha,
			trackColorArgb = trackColorArgb,
			keyStrokeArgb = keyStrokeArgb,
			panelBgArgb = panelBgArgb,
			keyFillArgb = keyFillArgb,
			accentArgb = accentArgb,
			accentHaloArgb = accentHaloArgb,
			relatedKeyArgb = relatedKeyArgb,
			relatedHaloArgb = relatedHaloArgb,
			normalThumbArgb = normalThumbArgb,
			repeatThumbArgb = repeatThumbArgb,
			textMutedArgb = textMutedArgb,
			disabledArgb = disabledArgb,
			gpu = holeGpu,
			isResizing = isResizing,
		)
	}

	if (holeGpu != null && holeViewId != null && holeGpu.composited.value) {
		val slotVersionNow by rememberUpdatedState(slotVersion)
		val visualStamp = remember(
			marks,
			highlightedKeys,
			hoverKey,
			enabled,
			repeat,
			drawAlpha,
			valueRange,
			thumbShape,
			holeBgArgb,
			accentArgb,
			relatedKeyArgb,
			normalThumbArgb,
			repeatThumbArgb,
			panelBgArgb,
			keyFillArgb,
			isResizing,
		) { Any() }
		val dirtyState = remember {
			object {
				var lastSlotVersion = Long.MIN_VALUE
				var lastValueBits = Int.MIN_VALUE
				var lastVisual: Any? = null
			}
		}
		LaunchedEffect(
			holeGpu,
			visualStamp,
		) {
			holeGpu.requestRedraw()
		}
		LiveCompositedHole(
			modifier = pointerModifier,
			gpu = holeGpu,
			viewId = holeViewId,
			enabled = holeEnabled,
			layer = holeLayer,
			incrementalDirty = holeLayer != null,
			stale = if (holeLayer != null) {
				{
					val verGetter = slotVersionNow
					val valueChanged = if (verGetter != null) {
						verGetter() != dirtyState.lastSlotVersion
					} else {
						valueNow().toRawBits() != dirtyState.lastValueBits
					}
					valueChanged || visualStamp !== dirtyState.lastVisual
				}
			} else null,
			skipClipWhenUnclipped = true,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					paintTrack(
						canvas = canvas.nativeCanvas,
						width = size.width,
						height = size.height,
						d = density,
						fs = fontScale,
						fillBg = false,
						applyAlphaLayer = true,
						currentVal = valueNow(),
					)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				val v = valueNow()
				dirtyState.lastSlotVersion = slotVersionNow?.invoke() ?: Long.MIN_VALUE
				dirtyState.lastValueBits = v.toRawBits()
				dirtyState.lastVisual = visualStamp
				paintTrack(
					canvas = canvas,
					width = w,
					height = h,
					d = d,
					fs = fs,
					fillBg = true,
					applyAlphaLayer = true,
					currentVal = v,
				)
			},
		)
		return
	}

	Canvas(modifier = pointerModifier.alpha(drawAlpha)) {
		drawIntoCanvas { canvas ->
			paintTrack(
				canvas = canvas.nativeCanvas,
				width = size.width,
				height = size.height,
				d = density,
				fs = fontScale,
				fillBg = false,
				applyAlphaLayer = false,
				currentVal = value(),
			)
		}
	}
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ParameterLinkSlot(
	linked: Boolean,
	enabled: Boolean,
	tooltip: String,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	tall: Boolean = false,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val content = @Composable {
		Box(
			modifier = modifier
				.size(width = ParamRowLinkWidth, height = if (tall) 36.dp else 16.dp)
				.hoverable(interaction)
				.clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
				.pointerHoverIcon(
					if (enabled) HandPointer
					else PointerIcon.Default,
				),
			contentAlignment = Alignment.Center,
		) {
			IconParameterLink(
				linked = linked,
				modifier = Modifier.size(width = 12.dp, height = if (tall) 24.dp else 16.dp),
				tint = when {
					!enabled -> colors.textDisabled.copy(alpha = 0.35f)
					linked -> if (hovered) colors.accentHover else colors.accent
					else -> if (hovered) colors.textPrimary else colors.textMuted.copy(alpha = 0.72f)
				},
			)
		}
	}
	TooltipArea(
		tooltip = { ParameterTooltip(tooltip) },
		delayMillis = Motion.TooltipDelay,
	) { content() }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ParameterRingToggleSlot(
	active: Boolean,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val tooltip = tr(if (active) "parameters.ringModeDisableTooltip" else "parameters.ringModeEnableTooltip")
	TooltipArea(
		tooltip = { ParameterTooltip(tooltip) },
		delayMillis = Motion.TooltipDelay,
	) {
		Box(
			modifier = modifier
				.size(width = ParamRowLinkWidth, height = 16.dp)
				.hoverable(interaction)
				.clickable(interactionSource = interaction, indication = null, onClick = onClick)
				.pointerHoverIcon(HandPointer),
			contentAlignment = Alignment.Center,
		) {
			IconParameterRing(
				active = active,
				modifier = Modifier.size(12.dp),
				tint = when {
					active -> colors.paramRepeatThumb
					hovered -> colors.textPrimary
					else -> colors.textMuted.copy(alpha = 0.78f)
				},
			)
		}
	}
}

/**
 * Circular 360° dial control for a repeating parameter: 12 o'clock is the min/max seam, clockwise covers the range.
 * Left drag rotates continuously around the ring across the seam; hover + right-click snaps to a key; middle-click
 * selects bound object(s).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterRingTrack(
	value: () -> Float,
	onValueChange: (Float) -> Unit,
	valueRange: ClosedFloatingPointRange<Float>,
	keyMarks: List<SliderKeyMark>,
	highlightedKeys: List<Float> = emptyList(),
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	thumbShape: SliderKeyShape = SliderKeyShape.Circle,
	onMiddleClick: (() -> Unit)? = null,
	onHoverKey: ((key: Float?, trackCoords: LayoutCoordinates?, localY: Float) -> Unit)? = null,
	onGestureStart: () -> Unit = {},
	onGestureEnd: () -> Unit = {},
	holeGpu: WindowGpu? = null,
	holeViewId: String? = null,
	holeLayer: String? = null,
	holeEnabled: Boolean = false,
	holeBgArgb: Int = 0,
	drawAlpha: Float = 1f,
	slotVersion: (() -> Long)? = null,
	isResizing: Boolean = false,
) {
	val colors = LocalToolColors.current
	val changeValue by rememberUpdatedState(onValueChange)
	val hoverKeyCb by rememberUpdatedState(onHoverKey)
	val middleClickCb by rememberUpdatedState(onMiddleClick)
	val valueNow by rememberUpdatedState(value)
	val span = (valueRange.endInclusive - valueRange.start).takeIf { it > 1e-6f } ?: 1f
	val marks = remember(keyMarks, valueRange) {
		val filtered = keyMarks
			.filter { it.value >= valueRange.start - 1e-4f && it.value <= valueRange.endInclusive + 1e-4f }
			.sortedBy { it.value }
		val dedup = ArrayList<SliderKeyMark>(filtered.size)
		for (mark in filtered) {
			if (dedup.none { parameterRingKeysMatch(it.value, mark.value, span) }) {
				dedup.add(mark)
			}
		}
		dedup
	}
	val markValues = remember(marks) { FloatArray(marks.size) { marks[it].value } }
	val marksState by rememberUpdatedState(marks)
	var hoverKey by remember { mutableStateOf<Float?>(null) }
	val ringCoords = remember { LayoutCoordsBox() }
	val keyRadiusDp = ParamKeyRadius
	val thumbRadiusDp = ParamThumbRadius

	fun hitKey(pos: Offset, width: Float, height: Float, density: Float, radiusPx: Float): Pair<Float, Float>? {
		val geom = computeParameterRingGeometry(width, height, density)
		var best: Pair<Float, Float>? = null
		var bestDist = radiusPx
		for (mark in marksState) {
			val theta = parameterRingAngle(mark.value, valueRange.start, valueRange.endInclusive)
			val mx = geom.cx + (cos(theta) * geom.radius).toFloat()
			val my = geom.cy + (sin(theta) * geom.radius).toFloat()
			val dist = hypot(mx - pos.x, my - pos.y)
			if (dist <= bestDist) {
				bestDist = dist
				best = mark.value to my
			}
		}
		return best
	}

	fun valueAt(pos: Offset, width: Float, height: Float, density: Float): Float? {
		val geom = computeParameterRingGeometry(width, height, density)
		val dx = pos.x - geom.cx
		val dy = pos.y - geom.cy
		if (hypot(dx, dy) < 2f * density) return null
		return parameterRingValueFromOffset(dx, dy, valueRange.start, valueRange.endInclusive)
	}

	val pointerModifier = modifier
		.onGloballyPositioned { ringCoords.value = it }
		.pointerHoverIcon(
			if (enabled) PointerIcon(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR))
			else PointerIcon.Default,
		)
		.onPointerEvent(PointerEventType.Move) { event ->
			if (!enabled) return@onPointerEvent
			if (event.changes.any { it.pressed }) {
				if (hoverKey != null) {
					hoverKey = null
					hoverKeyCb?.invoke(null, null, 0f)
				}
				return@onPointerEvent
			}
			val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
			val hit = hitKey(pos, size.width.toFloat(), size.height.toFloat(), density, 10.dp.toPx())
			val key = hit?.first
			if (key != hoverKey) {
				hoverKey = key
				hoverKeyCb?.invoke(key, ringCoords.value, hit?.second ?: (size.height * 0.5f))
			}
		}
		.onPointerEvent(PointerEventType.Exit) {
			hoverKey = null
			hoverKeyCb?.invoke(null, null, 0f)
		}
		.onPointerEvent(PointerEventType.Press) { event ->
			if (event.button == PointerButton.Tertiary) {
				middleClickCb?.invoke()
				event.changes.forEach { it.consume() }
				return@onPointerEvent
			}
			if (!enabled || event.button != PointerButton.Secondary) return@onPointerEvent
			val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
			val hit = hitKey(pos, size.width.toFloat(), size.height.toFloat(), density, 10.dp.toPx()) ?: return@onPointerEvent
			changeValue(hit.first)
			event.changes.forEach { it.consume() }
		}
		.pointerInput(valueRange, enabled) {
			if (!enabled) return@pointerInput
			awaitEachGesture {
				val down = awaitFirstDown()
				if (currentEvent.button != null && currentEvent.button != PointerButton.Primary) {
					down.consume()
					do {
						val event = awaitPointerEvent()
						event.changes.forEach { it.consume() }
					} while (event.changes.any { it.pressed })
					return@awaitEachGesture
				}
				try {
					onGestureStart()
					val clickedKey = hitKey(down.position, size.width.toFloat(), size.height.toFloat(), density, 7.dp.toPx())?.first
					(clickedKey ?: valueAt(down.position, size.width.toFloat(), size.height.toFloat(), density))?.let(changeValue)
					down.consume()
					drag(down.id) { change ->
						change.consume()
						valueAt(change.position, size.width.toFloat(), size.height.toFloat(), density)?.let(changeValue)
					}
				} finally {
					onGestureEnd()
				}
			}
		}

	val markHighlighted = remember(marks, highlightedKeys, span) {
		BooleanArray(marks.size) { idx ->
			val mv = marks[idx].value
			highlightedKeys.any { parameterRingKeysMatch(it, mv, span) }
		}
	}
	val preparedMarks = remember(marks, markHighlighted, hoverKey) {
		buildPreparedTrackAxisMarks(marks, markHighlighted, hoverKey)
	}
	val resources = remember { DirectRingSkiaResources() }
	DisposableEffect(resources) {
		onDispose { resources.close() }
	}
	val trackColorArgb = colors.textMuted.copy(alpha = 0.55f).toSkiaArgb()
	val keyStrokeArgb = parameterKeyStrokeArgb(colors)
	val panelBgArgb = colors.panelBackground.toSkiaArgb()
	val keyFillArgb = parameterKeyFillArgb(colors)
	val accentArgb = colors.accent.toSkiaArgb()
	val accentHaloArgb = colors.accent.copy(alpha = 0.22f).toSkiaArgb()
	val relatedKeyArgb = colors.paramRelatedKey.toSkiaArgb()
	val relatedHaloArgb = colors.paramRelatedKey.copy(alpha = 0.26f).toSkiaArgb()
	val repeatThumbArgb = colors.paramRepeatThumb.toSkiaArgb()
	val textMutedArgb = colors.textMuted.toSkiaArgb()
	val disabledArgb = colors.textDisabled.toSkiaArgb()

	fun paintRing(
		canvas: org.jetbrains.skia.Canvas,
		width: Float,
		height: Float,
		d: Float,
		fs: Float,
		fillBg: Boolean,
		applyAlphaLayer: Boolean,
		currentVal: Float,
	) {
		resources.drawRing(
			canvas = canvas,
			width = width,
			height = height,
			density = d,
			fontScale = fs,
			valueStart = valueRange.start,
			valueEnd = valueRange.endInclusive,
			span = span,
			currentValue = currentVal,
			enabled = enabled,
			thumbShape = thumbShape,
			marks = marks,
			markValues = markValues,
			markHighlighted = markHighlighted,
			preparedMarks = preparedMarks,
			hoverKey = hoverKey,
			keyRadiusDpValue = keyRadiusDp.value,
			thumbRadiusDpValue = thumbRadiusDp.value,
			fillBg = fillBg,
			holeBgArgb = holeBgArgb,
			applyAlphaLayer = applyAlphaLayer,
			drawAlpha = drawAlpha,
			trackColorArgb = trackColorArgb,
			keyStrokeArgb = keyStrokeArgb,
			panelBgArgb = panelBgArgb,
			keyFillArgb = keyFillArgb,
			accentArgb = accentArgb,
			accentHaloArgb = accentHaloArgb,
			relatedKeyArgb = relatedKeyArgb,
			relatedHaloArgb = relatedHaloArgb,
			repeatThumbArgb = repeatThumbArgb,
			textMutedArgb = textMutedArgb,
			disabledArgb = disabledArgb,
			gpu = holeGpu,
			isResizing = isResizing,
		)
	}

	if (holeGpu != null && holeViewId != null && holeGpu.composited.value) {
		val slotVersionNow by rememberUpdatedState(slotVersion)
		val visualStamp = remember(
			marks,
			highlightedKeys,
			hoverKey,
			enabled,
			drawAlpha,
			valueRange,
			thumbShape,
			holeBgArgb,
			accentArgb,
			relatedKeyArgb,
			repeatThumbArgb,
			panelBgArgb,
			keyFillArgb,
			isResizing,
		) { Any() }
		val dirtyState = remember {
			object {
				var lastSlotVersion = Long.MIN_VALUE
				var lastValueBits = Int.MIN_VALUE
				var lastVisual: Any? = null
			}
		}
		LaunchedEffect(holeGpu, visualStamp) {
			holeGpu.requestRedraw()
		}
		LiveCompositedHole(
			modifier = pointerModifier,
			gpu = holeGpu,
			viewId = holeViewId,
			enabled = holeEnabled,
			layer = holeLayer,
			incrementalDirty = holeLayer != null,
			stale = if (holeLayer != null) {
				{
					val verGetter = slotVersionNow
					val valueChanged = if (verGetter != null) {
						verGetter() != dirtyState.lastSlotVersion
					} else {
						valueNow().toRawBits() != dirtyState.lastValueBits
					}
					valueChanged || visualStamp !== dirtyState.lastVisual
				}
			} else null,
			skipClipWhenUnclipped = true,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					paintRing(
						canvas = canvas.nativeCanvas,
						width = size.width,
						height = size.height,
						d = density,
						fs = fontScale,
						fillBg = false,
						applyAlphaLayer = true,
						currentVal = valueNow(),
					)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				val v = valueNow()
				dirtyState.lastSlotVersion = slotVersionNow?.invoke() ?: Long.MIN_VALUE
				dirtyState.lastValueBits = v.toRawBits()
				dirtyState.lastVisual = visualStamp
				paintRing(
					canvas = canvas,
					width = w,
					height = h,
					d = d,
					fs = fs,
					fillBg = true,
					applyAlphaLayer = true,
					currentVal = v,
				)
			},
		)
		return
	}

	Canvas(modifier = pointerModifier.alpha(drawAlpha)) {
		drawIntoCanvas { canvas ->
			paintRing(
				canvas = canvas.nativeCanvas,
				width = size.width,
				height = size.height,
				d = density,
				fs = fontScale,
				fillBg = false,
				applyAlphaLayer = false,
				currentVal = value(),
			)
		}
	}
}

@Composable
internal fun ParameterTooltip(text: String) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	// A popup has its own layout root. Its text must not register with a SelectionContainer in the owner window.
	androidx.compose.foundation.text.selection.DisableSelection {
		Surface(
			color = colors.panelElevated,
			shape = RoundedCornerShape(3.dp),
			border = BorderStroke(1.dp, colors.border),
			elevation = 4.dp,
		) {
			Text(
				text = text,
				style = typography.caption.copy(fontSize = 10.sp),
				color = colors.textPrimary,
				modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
			)
		}
	}
}

/**
 * The name column: the [width] set for it at depth 0 (deeper rows are narrower by their indent so the divider lines
 * up), which a narrow panel takes from, down to [min], before the tracks lose their usable width.
 */
internal data class ParameterNameColumn(val width: Dp, val min: Dp) {
	/** The width shown in rows [rowWidth] wide. */
	fun widthIn(rowWidth: Dp): Dp =
		minOf(width, maxOf(min, rowWidth - ParamRowNameStart - ParamRowFixedWidth - ParamTrackMinWidth))
}

/** A press on the name divider at [x]: the name column's width as shown, and as set for a panel with room for it. */
private class NameDividerDrag(val x: Float, val shownWidth: Dp, val setWidth: Dp)

private val LocalParameterNameColumn = compositionLocalOf { ParameterNameColumn(ParamRowNameWidth, ParamRowNameWidthRange.start) }

/**
 * Sizes a name [indent] into [column]. Resolved while measuring, from the room the row has left, so resizing the
 * panel never recomposes the rows.
 */
internal fun Modifier.parameterNameWidth(column: ParameterNameColumn, indent: Dp = 0.dp): Modifier = layout { measurable, constraints ->
	val shown = if (constraints.hasBoundedWidth) column.widthIn(ParamRowNameStart + indent + constraints.maxWidth.toDp()) else column.width
	val width = (shown - indent).coerceAtLeast(8.dp).roundToPx()
	val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
	layout(width, placeable.height) { placeable.placeRelative(0, 0) }
}

/** Thin line between the names and the tracks; the list hovers and drags it for every row at once. */
@Composable
private fun ParameterNameDivider(pad: Boolean = false) {
	val colors = LocalToolColors.current
	Box(
		modifier = Modifier
			.width(ParamRowDividerWidth)
			.fillMaxHeight(),
		contentAlignment = Alignment.Center,
	) {
		Box(
			Modifier
				.width(0.5.dp)
				.then(if (pad) Modifier.fillMaxHeight().padding(
					top = ParamPadInsetVertical,
					bottom = ParamPadInsetVertical + ParamRowDividerWidth,
				) else Modifier.fillMaxHeight(0.7f))
				.background(colors.divider),
		)
	}
}

@Composable
private fun ParameterRowItem(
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
	val slot = remember(param.id, viewModel, rowState.current.previewModel) { viewModel.liveParameterSlotOf(param.id) }
	val slotVersion: () -> Long = remember(slot, viewModel) { { viewModel.liveParameterSlotVersion(slot) } }
	val holeLayer = remember(holePrefix) { "$holePrefix:panel_holes" }
	val currentValue: () -> Float = if (useHole) {
		remember(param, slot, viewModel) { { viewModel.liveParameterValueAtSlot(slot, param.id, param.default) } }
	} else {
		{ liveValue(param, rowState, viewModel) }
	}
	val changed by remember(param, useHole) {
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
private fun LinkedParameterPad(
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
	val xSlot = remember(horizontal.id, viewModel, rowState.current.previewModel) { viewModel.liveParameterSlotOf(horizontal.id) }
	val ySlot = remember(vertical.id, viewModel, rowState.current.previewModel) { viewModel.liveParameterSlotOf(vertical.id) }
	val xSlotVersion: () -> Long = remember(xSlot, viewModel) { { viewModel.liveParameterSlotVersion(xSlot) } }
	val ySlotVersion: () -> Long = remember(ySlot, viewModel) { { viewModel.liveParameterSlotVersion(ySlot) } }
	val holeLayer = remember(holePrefix) { "$holePrefix:panel_holes" }
	val xValue: () -> Float = if (useHole) {
		remember(horizontal, xSlot, viewModel) { { viewModel.liveParameterValueAtSlot(xSlot, horizontal.id, horizontal.default) } }
	} else {
		{ liveValue(horizontal, rowState, viewModel) }
	}
	val yValue: () -> Float = if (useHole) {
		remember(vertical, ySlot, viewModel) { { viewModel.liveParameterValueAtSlot(ySlot, vertical.id, vertical.default) } }
	} else {
		{ liveValue(vertical, rowState, viewModel) }
	}
	val xChanged by remember(horizontal, useHole) {
		derivedStateOf {
			if (useHole) {
				val authoredVal = rowState.authored[horizontal.id] ?: horizontal.default
				abs(authoredVal - horizontal.default) > 0.001f ||
					(viewModel.livePoseActive.value && horizontal.id in viewModel.livePoseDrivenIds.value)
			} else {
				abs(liveValue(horizontal, rowState, viewModel) - horizontal.default) > 0.001f
			}
		}
	}
	val yChanged by remember(vertical, useHole) {
		derivedStateOf {
			if (useHole) {
				val authoredVal = rowState.authored[vertical.id] ?: vertical.default
				abs(authoredVal - vertical.default) > 0.001f ||
					(viewModel.livePoseActive.value && vertical.id in viewModel.livePoseDrivenIds.value)
			} else {
				abs(liveValue(vertical, rowState, viewModel) - vertical.default) > 0.001f
			}
		}
	}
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
		Column(
			modifier = Modifier.width(ParamRowInputWidth),
			verticalArrangement = Arrangement.spacedBy(8.dp),
			horizontalAlignment = Alignment.End,
		) {
			ParameterValueInput(
				param = horizontal,
				value = xValue,
				onValueChange = { viewModel.setParameterValueFromPanel(horizontal.id, it) },
				holeGpu = holeGpu,
				holeViewId = "$holePrefix:lval:${horizontal.id.raw}",
				holeLayer = holeLayer,
				holeEnabled = holeEnabled,
			)
			ParameterValueInput(
				param = vertical,
				value = yValue,
				onValueChange = { viewModel.setParameterValueFromPanel(vertical.id, it) },
				holeGpu = holeGpu,
				holeViewId = "$holePrefix:lval:${vertical.id.raw}",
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
				onClick = { viewModel.resetParameter(horizontal.id) },
				enabled = !xControlled && (xLocked || xChanged),
				size = ParamRowResetWidth,
				tooltip = tr("parameters.resetTooltip"),
			) {
				IconReset(modifier = Modifier.size(8.dp), tint = colors.textMuted)
			}
			CompactIconButton(
				onClick = { viewModel.resetParameter(vertical.id) },
				enabled = !yControlled && (yLocked || yChanged),
				size = ParamRowResetWidth,
				tooltip = tr("parameters.resetTooltip"),
			) {
				IconReset(modifier = Modifier.size(8.dp), tint = colors.textMuted)
			}
		}
		ParameterDragHandle(onDragPress = onDragPress, rowCoords = rowCoords)
	}
}

/** The bar under a pad that drags its height, shared by the parameter panel and panels that pose their own pair. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PadHeightHandle(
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
		Column(
			modifier = Modifier.width(ParamRowInputWidth),
			verticalArrangement = Arrangement.spacedBy(8.dp),
			horizontalAlignment = Alignment.End,
		) {
			ParameterValueInput(
				param = horizontal,
				value = xValue,
				onValueChange = { if (enabled) { onChange(it, yValue()); windowGpu?.requestRedraw() } },
				holeGpu = windowGpu,
				holeViewId = "$holePrefix:val:${horizontal.id.raw}",
				holeEnabled = compositedPanel,
			)
			ParameterValueInput(
				param = vertical,
				value = yValue,
				onValueChange = { if (enabled) { onChange(xValue(), it); windowGpu?.requestRedraw() } },
				holeGpu = windowGpu,
				holeViewId = "$holePrefix:val:${vertical.id.raw}",
				holeEnabled = compositedPanel,
			)
		}
		Spacer(Modifier.width(ParamRowInputSpacer))
		Column(
			modifier = Modifier.width(ParamRowResetWidth),
			verticalArrangement = Arrangement.spacedBy(6.dp),
		) {
			CompactIconButton(
				onClick = { onChange(horizontal.default, yValue()); windowGpu?.requestRedraw() },
				enabled = enabled && xChanged,
				size = ParamRowResetWidth,
				tooltip = tr("parameters.resetTooltip"),
			) {
				IconReset(modifier = Modifier.size(8.dp), tint = colors.textMuted)
			}
			CompactIconButton(
				onClick = { onChange(xValue(), vertical.default); windowGpu?.requestRedraw() },
				enabled = enabled && yChanged,
				size = ParamRowResetWidth,
				tooltip = tr("parameters.resetTooltip"),
			) {
				IconReset(modifier = Modifier.size(8.dp), tint = colors.textMuted)
			}
		}
		Spacer(Modifier.width(ParamRowHandleWidth))
	}
}

/**
 * Cubism combined-parameter pad: dashed border, key grid, hollow key dots, live2d handle (blue with white core on-key).
 * Left drag free; hover key + right-click snaps to that intersection.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterPad2D(
	horizontal: Parameter,
	vertical: Parameter,
	/** Read where the pad draws and when a gesture needs them, like [ParameterTrack]'s value. */
	xValue: () -> Float,
	yValue: () -> Float,
	xLocked: Boolean,
	yLocked: Boolean,
	horizontalKeys: ParameterKeyMarks?,
    highlightedX: List<Float>,
    highlightedY: List<Float>,
	verticalKeys: ParameterKeyMarks?,
	modifier: Modifier,
	onChange: (Float, Float) -> Unit,
	onMiddleClick: (() -> Unit)? = null,
	onHoverKey: ((xKey: Float?, yKey: Float?, trackCoords: LayoutCoordinates?, localY: Float) -> Unit)? = null,
	onGestureStart: () -> Unit = {},
	onGestureEnd: () -> Unit = {},
    reverseY: Boolean = false,
	holeGpu: WindowGpu? = null,
	holeViewId: String? = null,
	holeLayer: String? = null,
	holeEnabled: Boolean = false,
	holeBgArgb: Int = 0,
	drawAlpha: Float = 1f,
	xSlotVersion: (() -> Long)? = null,
	ySlotVersion: (() -> Long)? = null,
	isResizing: Boolean = false,
) {
	val colors = LocalToolColors.current
    val reverseYNow by rememberUpdatedState(reverseY)
	val xKeyList = remember(horizontal, horizontalKeys, verticalKeys) {
		val rawX = horizontalKeys?.allKeys.orEmpty()
			.filter { it >= horizontal.min - 1e-4f && it <= horizontal.max + 1e-4f }
			.distinct().sorted()
		val hasY = verticalKeys?.allKeys.orEmpty().any { it >= vertical.min - 1e-4f && it <= vertical.max + 1e-4f }
		if (rawX.isEmpty() && hasY) listOf(horizontal.default.coerceIn(horizontal.min, horizontal.max)) else rawX
	}
	val yKeyList = remember(vertical, horizontalKeys, verticalKeys) {
		val rawY = verticalKeys?.allKeys.orEmpty()
			.filter { it >= vertical.min - 1e-4f && it <= vertical.max + 1e-4f }
			.distinct().sorted()
		val hasX = horizontalKeys?.allKeys.orEmpty().any { it >= horizontal.min - 1e-4f && it <= horizontal.max + 1e-4f }
		if (rawY.isEmpty() && hasX) listOf(vertical.default.coerceIn(vertical.min, vertical.max)) else rawY
	}
	val xKeyArray = remember(xKeyList) { xKeyList.toFloatArray() }
	val yKeyArray = remember(yKeyList) { yKeyList.toFloatArray() }
	val blendX = remember(horizontalKeys) { horizontalKeys?.blendKeys.orEmpty().toSet() }
	val blendY = remember(verticalKeys) { verticalKeys?.blendKeys.orEmpty().toSet() }

	val onChangeState by rememberUpdatedState(onChange)
	val hoverKeyCb by rememberUpdatedState(onHoverKey)
	val middleClickCb by rememberUpdatedState(onMiddleClick)
	val xLockedState by rememberUpdatedState(xLocked)
	val yLockedState by rememberUpdatedState(yLocked)
	val xRepeatNow by rememberUpdatedState(horizontal.repeat)
	val yRepeatNow by rememberUpdatedState(vertical.repeat)
	val xValueNow by rememberUpdatedState(xValue)
	val yValueNow by rememberUpdatedState(yValue)
	val xKeysState by rememberUpdatedState(xKeyList)
	val yKeysState by rememberUpdatedState(yKeyList)
	val hMin by rememberUpdatedState(horizontal.min)
	val hMax by rememberUpdatedState(horizontal.max)
	val vMin by rememberUpdatedState(vertical.min)
	val vMax by rememberUpdatedState(vertical.max)
	val padIsRepeat = horizontal.repeat || vertical.repeat
	val padThumbShape = if (horizontal.kind == ParameterKind.BLEND_SHAPE || vertical.kind == ParameterKind.BLEND_SHAPE) {
		SliderKeyShape.Square
	} else {
		SliderKeyShape.Circle
	}

	var hoverKey by remember { mutableStateOf<Pair<Float, Float>?>(null) }
	val padCoords = remember { LayoutCoordsBox() }

	// Same horizontal inset as ParameterTrack so the pad's x range lines up with the sliders above and below.
	val insetHorizontalDp = ParamTrackInsetHorizontal
	val insetVerticalDp = ParamPadInsetVertical
	val keyRadiusDp = ParamKeyRadius
	val thumbRadiusDp = ParamThumbRadius

	val padModifier = modifier
		.onGloballyPositioned { padCoords.value = it }
		.pointerHoverIcon(if (xLocked && yLocked) PointerIcon.Default
			else PointerIcon(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)))
		.onPointerEvent(PointerEventType.Move) { event ->
			if (event.changes.any { it.pressed }) {
				if (hoverKey != null) {
					hoverKey = null
					hoverKeyCb?.invoke(null, null, null, 0f)
				}
				return@onPointerEvent
			}
			val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
			val insetX = insetHorizontalDp.toPx()
			val insetY = insetVerticalDp.toPx()
			val w = (size.width - 2f * insetX).coerceAtLeast(1f)
			val h = (size.height - 2f * insetY).coerceAtLeast(1f)
			val spanX = (hMax - hMin).takeIf { it > 1e-4f } ?: 1f
			val spanY = (vMax - vMin).takeIf { it > 1e-4f } ?: 1f
			val hitR = 10.dp.toPx()
			var best: Pair<Float, Float>? = null
			var bestDist = hitR
			for (kx in xKeysState) for (ky in yKeysState) {
				val px = insetX + ((kx - hMin) / spanX).coerceIn(0f, 1f) * w
				val py = insetY + ((if(reverseYNow)ky-vMin else vMax-ky) / spanY).coerceIn(0f, 1f) * h
				val dist = hypot(px - pos.x, py - pos.y)
				if (dist <= bestDist) {
					bestDist = dist
					best = kx to ky
				}
			}
			if (best != hoverKey) {
				hoverKey = best
				if (best != null) {
					val py = insetY + ((if(reverseYNow)best.second-vMin else vMax-best.second) / spanY).coerceIn(0f, 1f) * h
					hoverKeyCb?.invoke(best.first, best.second, padCoords.value, py)
				} else {
					hoverKeyCb?.invoke(null, null, null, 0f)
				}
			}
		}
		.onPointerEvent(PointerEventType.Exit) {
			hoverKey = null
			hoverKeyCb?.invoke(null, null, null, 0f)
		}
		.onPointerEvent(PointerEventType.Press) { event ->
			if (event.button == PointerButton.Tertiary) {
				middleClickCb?.invoke()
				event.changes.forEach { it.consume() }
				return@onPointerEvent
			}
			if ((xLockedState && yLockedState) || event.button != PointerButton.Secondary) return@onPointerEvent
			val hit = hoverKey ?: return@onPointerEvent
			onChangeState(
				if (!xLockedState) hit.first else xValueNow(),
				if (!yLockedState) hit.second else yValueNow(),
			)
			event.changes.forEach { it.consume() }
		}
		.pointerInput(horizontal.id, vertical.id, xLocked && yLocked) {
			if (xLocked && yLocked) return@pointerInput
			val insetX = insetHorizontalDp.toPx()
			val insetY = insetVerticalDp.toPx()
			awaitEachGesture {
				val down = awaitFirstDown()
				if (currentEvent.button != null && currentEvent.button != PointerButton.Primary) {
					down.consume()
					do {
						val event = awaitPointerEvent()
						event.changes.forEach { it.consume() }
					} while (event.changes.any { it.pressed })
					return@awaitEachGesture
				}
				fun freeAt(pos: Offset) {
					val w = (size.width - 2f * insetX).coerceAtLeast(1f)
					val h = (size.height - 2f * insetY).coerceAtLeast(1f)
					val rawNx = (pos.x - insetX) / w
					val rawNy = (pos.y - insetY) / h
					val mappedX = mapParameterTrackPosition(rawNx, hMin, hMax, xRepeatNow)
					val mappedY = if (reverseYNow) {
						mapParameterTrackPosition(rawNy, vMin, vMax, yRepeatNow)
					} else {
						mapParameterTrackPosition(1f - rawNy, vMin, vMax, yRepeatNow)
					}
					onChangeState(
						if (!xLockedState) mappedX else xValueNow(),
						if (!yLockedState) mappedY else yValueNow(),
					)
				}
				try {
					onGestureStart()
					freeAt(down.position)
					down.consume()
					drag(down.id) { change ->
						change.consume()
						freeAt(change.position)
					}
				} finally {
					onGestureEnd()
				}
			}
		}

	val xLabelTexts = remember(xKeyArray) { Array(xKeyArray.size) { formatAxisValue(xKeyArray[it]) } }
	val yLabelTexts = remember(yKeyArray) { Array(yKeyArray.size) { formatAxisValue(yKeyArray[it]) } }
	val xKeyBlendFlags = remember(xKeyArray, blendX) { BooleanArray(xKeyArray.size) { xKeyArray[it] in blendX } }
	val yKeyBlendFlags = remember(yKeyArray, blendY) { BooleanArray(yKeyArray.size) { yKeyArray[it] in blendY } }
	val xKeyMatches = remember(xKeyArray, highlightedX) {
		BooleanArray(xKeyArray.size) { idx ->
			val kx = xKeyArray[idx]
			highlightedX.any { abs(it - kx) < EPS_KEY }
		}
	}
	val yKeyMatches = remember(yKeyArray, highlightedY) {
		BooleanArray(yKeyArray.size) { idx ->
			val ky = yKeyArray[idx]
			highlightedY.any { abs(it - ky) < EPS_KEY }
		}
	}
	val neutralX = remember(xKeyList, horizontal.default) { xKeyList.minByOrNull { abs(it - horizontal.default) } }
	val neutralY = remember(yKeyList, vertical.default) { yKeyList.minByOrNull { abs(it - vertical.default) } }

	val resources = remember { DirectPadSkiaResources() }
	DisposableEffect(resources) {
		onDispose { resources.close() }
	}
	val borderColorArgb = colors.textMuted.copy(alpha = 0.50f).toSkiaArgb()
	val gridColorArgb = colors.textMuted.copy(alpha = 0.40f).toSkiaArgb()
	val keyStrokeArgb = parameterKeyStrokeArgb(colors)
	val panelBgArgb = colors.panelBackground.toSkiaArgb()
	val keyFillArgb = parameterKeyFillArgb(colors)
	val accentArgb = colors.accent.toSkiaArgb()
	val accentHaloArgb = colors.accent.copy(alpha = 0.22f).toSkiaArgb()
	val relatedKeyArgb = colors.paramRelatedKey.toSkiaArgb()
	val relatedHaloArgb = colors.paramRelatedKey.copy(alpha = 0.26f).toSkiaArgb()
	val normalThumbArgb = colors.paramThumb.toSkiaArgb()
	val repeatThumbArgb = colors.paramRepeatThumb.toSkiaArgb()
	val textMutedArgb = colors.textMuted.toSkiaArgb()
	val disabledArgb = colors.textDisabled.toSkiaArgb()

	fun paintPad(
		canvas: org.jetbrains.skia.Canvas,
		width: Float,
		height: Float,
		d: Float,
		fs: Float,
		fillBg: Boolean,
		applyAlphaLayer: Boolean,
		curX: Float,
		curY: Float,
	) {
		resources.drawPad(
			canvas = canvas,
			width = width,
			height = height,
			density = d,
			fontScale = fs,
			hMin = horizontal.min,
			hMax = horizontal.max,
			vMin = vertical.min,
			vMax = vertical.max,
			xVal = curX,
			yVal = curY,
			xLocked = xLocked,
			yLocked = yLocked,
			isRepeat = padIsRepeat,
			thumbShape = padThumbShape,
			reverseY = reverseY,
			xKeyArray = xKeyArray,
			yKeyArray = yKeyArray,
			xLabelTexts = xLabelTexts,
			yLabelTexts = yLabelTexts,
			xKeyBlendFlags = xKeyBlendFlags,
			yKeyBlendFlags = yKeyBlendFlags,
			xKeyMatches = xKeyMatches,
			yKeyMatches = yKeyMatches,
			hasHiX = highlightedX.isNotEmpty(),
			hasHiY = highlightedY.isNotEmpty(),
			neutralX = neutralX,
			neutralY = neutralY,
			hoveredPair = hoverKey,
			insetHorizontalDpValue = insetHorizontalDp.value,
			insetVerticalDpValue = insetVerticalDp.value,
			keyRadiusDpValue = keyRadiusDp.value,
			thumbRadiusDpValue = thumbRadiusDp.value,
			fillBg = fillBg,
			holeBgArgb = holeBgArgb,
			applyAlphaLayer = applyAlphaLayer,
			drawAlpha = drawAlpha,
			borderColorArgb = borderColorArgb,
			gridColorArgb = gridColorArgb,
			keyStrokeArgb = keyStrokeArgb,
			panelBgArgb = panelBgArgb,
			keyFillArgb = keyFillArgb,
			accentArgb = accentArgb,
			accentHaloArgb = accentHaloArgb,
			relatedKeyArgb = relatedKeyArgb,
			relatedHaloArgb = relatedHaloArgb,
			normalThumbArgb = normalThumbArgb,
			repeatThumbArgb = repeatThumbArgb,
			textMutedArgb = textMutedArgb,
			disabledArgb = disabledArgb,
			gpu = holeGpu,
			isResizing = isResizing,
		)
	}

	if (holeGpu != null && holeViewId != null && holeGpu.composited.value) {
		val xSlotVerNow by rememberUpdatedState(xSlotVersion)
		val ySlotVerNow by rememberUpdatedState(ySlotVersion)
		val visualStamp = remember(
			xKeyList,
			yKeyList,
			highlightedX,
			highlightedY,
			hoverKey,
			xLocked,
			yLocked,
			padIsRepeat,
			padThumbShape,
			reverseY,
			drawAlpha,
			holeBgArgb,
			accentArgb,
			relatedKeyArgb,
			normalThumbArgb,
			repeatThumbArgb,
			panelBgArgb,
			keyFillArgb,
			isResizing,
		) { Any() }
		val dirtyState = remember {
			object {
				var lastXVer = Long.MIN_VALUE
				var lastYVer = Long.MIN_VALUE
				var lastXBits = Int.MIN_VALUE
				var lastYBits = Int.MIN_VALUE
				var lastVisual: Any? = null
			}
		}
		LaunchedEffect(
			holeGpu,
			visualStamp,
		) {
			holeGpu.requestRedraw()
		}
		LiveCompositedHole(
			modifier = padModifier,
			gpu = holeGpu,
			viewId = holeViewId,
			enabled = holeEnabled,
			layer = holeLayer,
			incrementalDirty = holeLayer != null,
			stale = if (holeLayer != null) {
				{
					val xv = xSlotVerNow
					val yv = ySlotVerNow
					val changed = if (xv != null && yv != null) {
						xv() != dirtyState.lastXVer || yv() != dirtyState.lastYVer
					} else {
						xValueNow().toRawBits() != dirtyState.lastXBits || yValueNow().toRawBits() != dirtyState.lastYBits
					}
					changed || visualStamp !== dirtyState.lastVisual
				}
			} else null,
			skipClipWhenUnclipped = true,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					paintPad(
						canvas = canvas.nativeCanvas,
						width = size.width,
						height = size.height,
						d = density,
						fs = fontScale,
						fillBg = false,
						applyAlphaLayer = true,
						curX = xValueNow(),
						curY = yValueNow(),
					)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				val cx = xValueNow()
				val cy = yValueNow()
				dirtyState.lastXVer = xSlotVerNow?.invoke() ?: Long.MIN_VALUE
				dirtyState.lastYVer = ySlotVerNow?.invoke() ?: Long.MIN_VALUE
				dirtyState.lastXBits = cx.toRawBits()
				dirtyState.lastYBits = cy.toRawBits()
				dirtyState.lastVisual = visualStamp
				paintPad(
					canvas = canvas,
					width = w,
					height = h,
					d = d,
					fs = fs,
					fillBg = true,
					applyAlphaLayer = true,
					curX = cx,
					curY = cy,
				)
			},
		)
		return
	}

	Canvas(modifier = padModifier.alpha(drawAlpha)) {
		drawIntoCanvas { canvas ->
			paintPad(
				canvas = canvas.nativeCanvas,
				width = size.width,
				height = size.height,
				d = density,
				fs = fontScale,
				fillBg = false,
				applyAlphaLayer = false,
				curX = xValue(),
				curY = yValue(),
			)
		}
	}
}


internal fun ParameterKeyMarks?.toSliderMarks(): List<SliderKeyMark> {
	if (this == null) return emptyList()
	return buildList {
		gridKeys.forEach { add(SliderKeyMark(it, SliderKeyShape.Circle)) }
		blendKeys.forEach { add(SliderKeyMark(it, SliderKeyShape.Square)) }
	}
}

private fun parameterKeyFillArgb(colors: ToolColors): Int = androidx.compose.ui.graphics.lerp(
	colors.panelBackground,
	if (colors.isDark) colors.textPrimary else Color.White,
	if (colors.isDark) 0.34f else 0.90f,
).toSkiaArgb()

private fun parameterKeyStrokeArgb(colors: ToolColors): Int = if (colors.isDark) {
	androidx.compose.ui.graphics.lerp(colors.textMuted, colors.textPrimary, 0.30f).toSkiaArgb()
} else {
	colors.textMuted.copy(alpha = 0.88f).toSkiaArgb()
}

/**
 * What the canvases show for [param]: the slider being dragged, else the evaluated frame (animation, the pointer's
 * look, paused physics, or the open motion at the playhead), else the authored pose. Whichever canvas has focus,
 * the sliders move with the model. Reads [PSD2LiveViewModel.livePoseOf]; a row reads it where it shows it (the
 * track's and pad's draw, the value box's text, whether reset applies), so a live value redraws those parts only.
 */
private fun liveValue(param: Parameter, rowState: ParameterRowState, viewModel: PSD2LiveViewModel): Float {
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
private class ParameterRowState(private val source: State<PSD2LiveState>) {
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

private fun formatParamValue(value: Float): String =
	if (abs(value) >= 10f) "%.1f".format(value) else "%.2f".format(value)

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
private fun EditableParameterName(
    param: Parameter,
    depth: Int,
    locked: Boolean,
    value: () -> Float,
    rowState: ParameterRowState,
    viewModel: PSD2LiveViewModel,
    related: Boolean,
    leadingExtraWidth: Dp = 0.dp,
    onSelectBoundObjects: () -> Unit = {},
) {
    // A click opens the definition, a right click the parameter's menu; the menu's dialog rows reuse the same
    // dialog with the state they need (properties, duplicate, delete confirmation).
    var dialogAction by remember(param.id) { mutableStateOf<ParameterDefinitionInitialAction?>(null) }
    var dialogFromMenu by remember(param.id) { mutableStateOf(false) }
    var menuOpen by remember(param.id) { mutableStateOf(false) }
    var menuAt by remember(param.id) { mutableStateOf(Offset.Zero) }
    val menuAnchor = remember { LayoutCoordsBox() }
    val nameCoordinates = remember { LayoutCoordsBox() }
    val restorePanelFocus = LocalParameterPanelFocus.current
    val editable = rowState.editable
    val menuEnabled = rowState.menuEnabled
    val physics = LocalParameterPhysicsStatus.current
    val physicsOutput = param.id.raw in physics.outputs
    val controlled = param.id.raw in physics.controlled
    val colors = LocalToolColors.current
    Box(Modifier.onGloballyPositioned { menuAnchor.value = it }) {
    TooltipArea(
        tooltip = { ParameterTooltip(param.name + if (physicsOutput) " · " +
            tr(if (controlled) "parameters.physicsControlled" else "parameters.physicsOutput") else "") },
        modifier = Modifier.parameterNameWidth(LocalParameterNameColumn.current, indent = (depth * ParamRowDepthIndent).dp + leadingExtraWidth),
        delayMillis = Motion.TooltipDelay,
    ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
    if (physicsOutput) {
        IconPhysics(active = controlled, modifier = Modifier.size(10.dp), tint = if (controlled) colors.textDisabled else colors.textMuted)
        Spacer(Modifier.width(2.dp))
    }
    ParameterName(
        param,
        locked = locked,
        modifier = Modifier
            .weight(1f)
            .onGloballyPositioned { nameCoordinates.value = it }
            .semantics {
                contentDescription = param.name + " — " + tr("parameters.properties") +
                    if (related) " — " + tr("parameters.related") else ""
            }
            .clickable(enabled = editable, onClickLabel = tr("parameters.properties")) {
                dialogFromMenu = false
                dialogAction = ParameterDefinitionInitialAction.PROPERTIES
            }
            .onPointerEvent(PointerEventType.Press) { event ->
                if (event.button == PointerButton.Tertiary) {
                    onSelectBoundObjects()
                    event.changes.forEach { it.consume() }
                    return@onPointerEvent
                }
                if (event.button == PointerButton.Secondary && editable) {
                    // The menu opens at the press: translate it from the name into the layout that holds the popup.
                    val click = event.changes.firstOrNull()?.position ?: Offset.Zero
                    val anchor = menuAnchor.value
                    val name = nameCoordinates.value
                    menuAt = if (anchor != null && name != null && anchor.isAttached && name.isAttached)
                        anchor.localPositionOf(name, click) else click
                    menuOpen = true
                    event.changes.forEach { it.consume() }
                }
            },
    )
    }
    }
    PressMenu(expanded = menuOpen, press = menuAt, onDismissRequest = { menuOpen = false }) {
        ParameterNameMenu(param, locked, menuEnabled, related, viewModel, value, close = { menuOpen = false }) { action ->
            menuOpen = false
            dialogFromMenu = true
            dialogAction = action
        }
    }
    }
    val openDialog = dialogAction
    if (openDialog != null) {
        ParameterDefinitionDialog(param, rowState.current, viewModel, lockValue = value(), initialAction = openDialog) {
            dialogAction = null
            // A dialog opened from the menu gives the panel its focus back once it closes; the click path keeps its
            // existing focus behavior.
            if (dialogFromMenu) {
                dialogFromMenu = false
                restorePanelFocus()
            }
        }
    }
}

/**
 * The parameter name's right-click menu: the actions the definition dialog also holds, next to the ones the panel can
 * do itself. Rows act only while [enabled] (the document is editable and no edit is in flight); an ordinary row hands
 * focus back to the panel, a row that opens the dialog leaves focus to it.
 */
@Composable
private fun ParameterNameMenu(
    param: Parameter,
    locked: Boolean,
    enabled: Boolean,
    /** Whether the selected mesh or deformer is keyed on [param]: only then can it be unbound. */
    related: Boolean,
    viewModel: PSD2LiveViewModel,
    currentValue: () -> Float,
    close: () -> Unit,
    openDialog: (ParameterDefinitionInitialAction) -> Unit,
) {
    val restorePanelFocus = LocalParameterPanelFocus.current
    fun act(action: () -> Unit) = invokeMenuAction(close, restorePanelFocus, action = action)
    fun showDialog(action: ParameterDefinitionInitialAction) =
        invokeMenuAction(close, restorePanelFocus, opensDialog = true) { openDialog(action) }

    val items = contextMenuItems {
        section(param.name.ifBlank { param.id.raw })
        action(tr("parameters.menu.properties"), enabled = enabled, onClick = { showDialog(ParameterDefinitionInitialAction.PROPERTIES) })
        action(tr("parameters.menu.reset"), enabled = enabled, icon = { IconReset(Modifier.size(12.dp), it) }, onClick = { act { viewModel.resetParameter(param.id) } })
        action(
            label = tr(if (locked) "parameters.menu.unlock" else "parameters.menu.lock"),
            enabled = enabled,
            selected = locked,
            icon = { IconLock(locked = locked, modifier = Modifier.size(12.dp), tint = it) },
            onClick = { act { viewModel.toggleParameterLock(param.id, currentValue()) } },
        )
        divider()
        action(tr("parameters.menu.duplicate"), enabled = enabled, onClick = { showDialog(ParameterDefinitionInitialAction.COPY) })
        action(tr("parameters.menu.copyId"), enabled = enabled, onClick = { act { DesktopUtils.copyToClipboard(param.id.raw) } })
        if (related) {
            action(
                label = tr("parameters.menu.unbind"),
                enabled = enabled,
                hint = tr("parameters.menu.unbindHint"),
                onClick = { act { viewModel.unbindParameterFromSelection(param.id) } },
            )
        }
        divider()
        action(tr("parameters.delete"), enabled = enabled, danger = true, icon = { IconTrash(Modifier.size(12.dp), it) }, onClick = { showDialog(ParameterDefinitionInitialAction.DELETE) })
    }

    CascadingContextMenu(items = items, width = 232.dp)
}

private fun ParameterNode.Group.containsParameter(ids: Set<ParameterId>): Boolean = children.any {
    when (it) {
        is ParameterNode.Param -> it.id in ids
        is ParameterNode.Group -> it.containsParameter(ids)
    }
}

/**
 * Floating list of components keyed at the hovered parameter key, anchored just left of the parameter panel.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ParameterKeyOwnersFloat(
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
private fun ParameterKeyOwnerIcon(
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

/**
 * The random pose: a press sets the unlocked parameters to random values to look for the combinations that break;
 * the menu beside it picks which parameters move and how far, and puts back the pose the first one replaced.
 */
@Composable
private fun RandomPoseButtons(state: PSD2LiveState, viewModel: PSD2LiveViewModel, enabled: Boolean) {
	val colors = LocalToolColors.current
	val canvasId = (viewModel.aidCanvas(state) ?: state.activeCanvas).id
	val keyLabel = state.keymap::labelFor
	var menu by remember { mutableStateOf(false) }
	val apply = { viewModel.applyRandomPose(canvasId) }
	val restore = viewModel.randomPose.restore?.takeIf { viewModel.randomPoseRestorable(it, state) }?.let { { viewModel.restoreRandomPose() } }
	PanelIconButton(onClick = apply, enabled = enabled,
		tooltip = tr("canvas.aids.random.apply") + (keyLabel(ShortcutAction.RANDOM_POSE)?.let { " ($it)" } ?: "")) {
		IconRandomPose(colors.textPrimary)
	}
	Box {
		PanelIconButton(onClick = { menu = !menu }, enabled = enabled, tooltip = tr("canvas.aids.random.settings")) {
			IconChevron(expanded = true, modifier = Modifier.size(10.dp))
		}
		FloatingMenu(expanded = menu, onDismiss = { menu = false }, width = 260.dp, alignment = Alignment.TopEnd) {
			RandomPoseMenuContent(viewModel.randomPose, viewModel.canvasEditorFor(canvasId).deformationParameterIds().size,
				apply, restore, keyLabel)
		}
	}
}

/** Shared by parameter and modifier rows: stable hit bounds, displaced siblings, and one recorded drag image. */
@Composable
internal fun Modifier.parameterDragRow(
    layout: ParamItemLayout,
    drag: ParameterDragState,
    bounds: Collection<ParamItemLayout>,
    preview: androidx.compose.ui.graphics.layer.GraphicsLayer,
    related: Boolean = false,
): Modifier {
    val colors = LocalToolColors.current
    if (!drag.isDragging) {
        return if (!related) this else drawWithContent {
            drawContent()
            drawRect(colors.accent, size = Size(2.dp.toPx(), size.height))
        }
    }
    val isDragged = drag.draggedKey == layout.key
    val shift by animateFloatAsState(
        targetValue = parameterDragShift(layout, drag, bounds),
        animationSpec = tween(Motion.Fade),
    )
    return drawWithContent {
        if (isDragged) {
            preview.record {
                drawRect(colors.panelElevated)
                this@drawWithContent.drawContent()
            }
        } else {
            translate(top = shift) {
                this@drawWithContent.drawContent()
                if (related) drawRect(colors.accent, size = Size(2.dp.toPx(), size.height))
            }
        }
    }
}

@Composable
internal fun BoxScope.ParameterDragPreview(drag: ParameterDragState, preview: androidx.compose.ui.graphics.layer.GraphicsLayer) {
    val item = drag.draggedItem ?: return
    if (drag.isDragging) Canvas(Modifier.matchParentSize()) {
        translate(top = item.top + drag.currentMousePos.y - drag.pressPos.y) { drawLayer(preview) }
    }
}

private val parameterHolePanelSeq = AtomicLong(0L)

private class ParameterValueSkiaResources : AutoCloseable {
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val painter = SkiaMonoValuePainter(fontSizeSp = 11.5f)

	override fun close() {
		painter.close()
		bgPaint.close()
	}
}
