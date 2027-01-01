/** Hierarchy keyboard navigation, relation trace gutter host, and draw-order ruler splitter. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.FrameInputBatcher
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ReferenceTarget
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.theme.LocalToolColors
import java.awt.Cursor
import kotlin.math.roundToInt

/** Handles keyboard shortcuts and tree navigation for the hierarchy view. */
internal fun handleHierarchyTreeKeyEvent(
	event: KeyEvent,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	model: RigPreviewModel,
	flatHierarchy: HierarchyFlatData,
	displayModel: HierarchyDisplayModel,
	deformerById: Map<String, Deformer>,
	drawableIdsByLayer: Map<String, List<String>>,
	modifierOwnership: HierarchyModifierOwnership,
	expandedMap: MutableMap<String, Boolean>,
	treeEditable: Boolean,
	onEnsureRowVisible: (Int) -> Unit,
	onRequestDeformerDelete: (String) -> Unit,
): Boolean {
	if (event.type != KeyEventType.KeyDown || state.keyCapture != null) return false

	fun clearSelection() {
		viewModel.selectReference(null)
		viewModel.selectDeformer(null)
		viewModel.selectLayer(null)
	}

	val action = state.keymap.match(event, ShortcutScope.CANVAS) ?: state.keymap.match(event, ShortcutScope.APP)
	return when (action) {
		ShortcutAction.SELECT_ALL -> {
			val allLayers = flatHierarchy.orderedMeshSelectIds
			if (allLayers.isNotEmpty()) viewModel.selectLayers(allLayers)
			true
		}
		ShortcutAction.INVERT_SELECTION -> {
			val currentSel = state.selectedLayerIds.ifEmpty { setOfNotNull(state.selectedLayerId) }
			val inverted = invertHierarchyLayerSelection(flatHierarchy.orderedMeshSelectIds, currentSel)
			if (inverted.isNotEmpty()) viewModel.selectLayers(inverted) else viewModel.selectLayer(null)
			true
		}
		ShortcutAction.PAINT_DESELECT -> {
			clearSelection()
			true
		}
		ShortcutAction.COPY -> {
			viewModel.copyObjects()
			true
		}
		ShortcutAction.CUT -> {
			if (treeEditable) viewModel.cutObjects()
			true
		}
		ShortcutAction.PASTE -> {
			if (treeEditable) {
				val def = state.selectedDeformerId?.let(deformerById::get)
				if (def != null) {
					val parentRef = "${if (def is Deformer.Warp) "warp" else "rotation"}:${def.id.raw}"
					viewModel.pasteObjects(parent = parentRef)
				} else {
					viewModel.pasteObjects()
				}
			}
			true
		}
		ShortcutAction.DELETE_SELECTION -> {
			if (!treeEditable) return true
			val defId = state.selectedDeformerId
			if (defId != null) {
				val defOwner = modifierOwnership.ownerOfDeformer(defId)
				if (defOwner != null) {
					viewModel.setErrorMessage(tr("canvas.hierarchy.modifierEditBlocked", defOwner.displayName))
				} else if (viewModel.deformerHasChildren(defId)) {
					onRequestDeformerDelete(defId)
				} else {
					viewModel.deleteSelectedObjects()
				}
			} else {
				viewModel.deleteSelectedObjects()
			}
			true
		}
		else -> when (event.key) {
			Key.Escape -> {
				clearSelection()
				true
			}
			Key.DirectionUp, Key.DirectionDown -> {
				val delta = if (event.key == Key.DirectionDown) 1 else -1
				if (event.isShiftPressed) {
					val ordered = flatHierarchy.orderedMeshSelectIds
					val nextLayer = stepHierarchyOrderedId(ordered, state.selectedLayerId, delta)
					if (nextLayer != null) {
						viewModel.selectLayerRange(ordered, nextLayer)
						val dId = drawableIdsByLayer[nextLayer]?.firstOrNull() ?: nextLayer
						displayModel.drawableIndexById[dId]?.let(onEnsureRowVisible)
					}
					true
				} else {
					val selectableRows = displayModel.rows.mapIndexedNotNull { rowIndex, disp ->
						when (disp) {
							is HierarchyDisplayRow.ReferenceItem,
							is HierarchyDisplayRow.DeformerItem,
							is HierarchyDisplayRow.BoneItem,
							is HierarchyDisplayRow.DrawableItem,
							-> rowIndex to disp
							is HierarchyDisplayRow.SurfaceSliceItem -> null
						}
					}
					if (selectableRows.isEmpty()) return true
					val curPos = selectableRows.indexOfFirst { (_, disp) ->
						when (disp) {
							is HierarchyDisplayRow.ReferenceItem -> when (val t = disp.reference.target) {
								is ReferenceTarget.Image -> state.selectedReferenceId == t.id
								is ReferenceTarget.Layer -> state.selectedLayerId == t.layerId
							}
							is HierarchyDisplayRow.DeformerItem -> disp.row.chain.deformers.any { it.id.raw == state.selectedDeformerId }
							is HierarchyDisplayRow.BoneItem -> state.selectedDeformerId == disp.row.bone.id.raw
							is HierarchyDisplayRow.DrawableItem -> state.selectedLayerId == drawableSelectId(model, disp.row.drawable)
							is HierarchyDisplayRow.SurfaceSliceItem -> false
						}
					}
					val nextPos = when {
						curPos < 0 -> if (delta > 0) 0 else selectableRows.lastIndex
						else -> (curPos + delta).coerceIn(0, selectableRows.lastIndex)
					}
					val (rowIndex, target) = selectableRows[nextPos]
					when (target) {
						is HierarchyDisplayRow.ReferenceItem -> when (val t = target.reference.target) {
							is ReferenceTarget.Image -> viewModel.selectReference(t.id)
							is ReferenceTarget.Layer -> viewModel.selectLayer(t.layerId)
						}
						is HierarchyDisplayRow.DeformerItem -> viewModel.selectDeformer(target.row.chain.tail.id.raw)
						is HierarchyDisplayRow.BoneItem -> viewModel.selectDeformer(target.row.bone.id.raw)
						is HierarchyDisplayRow.DrawableItem -> viewModel.selectLayer(drawableSelectId(model, target.row.drawable))
						is HierarchyDisplayRow.SurfaceSliceItem -> Unit
					}
					onEnsureRowVisible(rowIndex)
					true
				}
			}
			Key.DirectionRight, Key.DirectionLeft -> {
				val expand = event.key == Key.DirectionRight
				val defId = state.selectedDeformerId ?: return false
				val row = displayModel.rows.firstOrNull {
					(it is HierarchyDisplayRow.DeformerItem && it.row.chain.deformers.any { d -> d.id.raw == defId }) ||
						(it is HierarchyDisplayRow.BoneItem && it.row.bone.id.raw == defId)
				} ?: return false
				when (row) {
					is HierarchyDisplayRow.DeformerItem -> if (row.row.hasChildren) {
						row.row.chain.deformers.forEach { expandedMap[it.id.raw] = expand }
						true
					} else false
					is HierarchyDisplayRow.BoneItem -> if (row.row.hasChildren) {
						expandedMap[row.row.bone.id.raw] = expand
						true
					} else false
					else -> false
				}
			}
			else -> false
		}
	}
}

/** Right-side clickable relation traces gutter paired with its mask editing popover. */
@Composable
internal fun HierarchyRelationGutterHost(
	relations: HierarchyRelationIndex,
	drawables: List<Drawable>,
	drawableById: Map<String, Drawable>,
	focalDrawableIds: Set<String>,
	gutterRowMidYByDrawableId: HashMap<String, Float>,
	displayModel: HierarchyDisplayModel,
	flatHierarchy: HierarchyFlatData,
	scrollController: HierarchyScrollController,
	hoverPreviewHost: MutableState<HierarchyHoverPreview?>?,
	editable: Boolean,
	viewModel: PSD2LiveViewModel,
	onRevealDrawable: (String) -> Unit,
) {
	val density = LocalDensity.current
	val rowHeightPx = with(density) { TREE_ROW_HEIGHT_DP.dp.toPx() }
	val topPadPx = with(density) { 2.dp.toPx() }
	var gutterPopoverTarget by remember { mutableStateOf<Pair<String, Offset>?>(null) }
	var gutterCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

	Box(Modifier.fillMaxHeight().onGloballyPositioned { gutterCoords = it }) {
		HierarchyRelationGutter(
			relations = relations,
			rowMidYByDrawableId = gutterRowMidYByDrawableId,
			focalDrawableIds = focalDrawableIds,
			scrollOffset = {
				val scrollOff = scrollController.scrollOffset.toFloat()
				gutterRowMidYByDrawableId.clear()
				for ((drawableId, dispIdx) in displayModel.drawableIndexById) {
					gutterRowMidYByDrawableId[drawableId] = HierarchyFixedRowMath.rowMidY(dispIdx, topPadPx, rowHeightPx, scrollOff)
				}
				scrollController.scrollVersion xor flatHierarchy.layoutStamp
			},
			onMaskEdgeClick = { targetDrawableId, inverted, altPressed, clickPos ->
				hoverPreviewHost?.value = null
				if (altPressed && editable) {
					viewModel.setInvertMask(listOf(targetDrawableId), !inverted)
				} else {
					gutterPopoverTarget = targetDrawableId to clickPos
				}
			},
			onPairEdgeClick = { idA, idB ->
				hoverPreviewHost?.value = null
				viewModel.selectDrawables(listOf(idA, idB))
			},
			onHoverEdgeChange = { hover ->
				val host = hoverPreviewHost ?: return@HierarchyRelationGutter
				if (hover != null && gutterPopoverTarget == null) {
					val coords = gutterCoords?.takeIf { it.isAttached }
					if (coords != null) {
						host.value = HierarchyHoverPreview.Relation(
							hover = hover,
							relations = relations,
							centerYInRoot = coords.positionInRoot().y + hover.anchorY,
						)
					}
				} else if (host.value is HierarchyHoverPreview.Relation) {
					host.value = null
				}
			},
		)
		gutterPopoverTarget?.let { (targetId, pos) ->
			val targetDrawable = drawableById[targetId]
			if (targetDrawable != null) {
				Popup(
					alignment = Alignment.TopEnd,
					offset = IntOffset(-40, pos.y.roundToInt().coerceAtLeast(4)),
					onDismissRequest = { gutterPopoverTarget = null },
					properties = PopupProperties(focusable = true),
				) {
					DrawableMaskPopover(
						drawable = targetDrawable,
						binding = relations.maskBindingOf(targetId),
						allDrawables = drawables,
						relations = relations,
						editable = editable,
						onApplyMask = { maskId, replace, inv -> viewModel.applyClipMask(listOf(targetId), maskId, replace, inv) },
						onRemoveMask = { maskId -> viewModel.removeClipMask(targetId, maskId) },
						onSetInvert = { inv -> viewModel.setInvertMask(listOf(targetId), inv) },
						onClearMasks = { viewModel.clearClipMasks(listOf(targetId)) },
						onPickFromCanvas = { viewModel.beginClipMaskPick(targetId) },
						onRevealDrawable = onRevealDrawable,
						onDismiss = { gutterPopoverTarget = null },
					)
				}
			}
		}
	}
}

/** Resizable splitter handle between the hierarchy tree list and the draw-order ruler. */
@Composable
internal fun HierarchyRulerSplitter(
	treeRowCoords: LayoutCoordinates?,
	onWidthChange: (Float) -> Unit,
) {
	val colors = LocalToolColors.current
	val density = LocalDensity.current
	var rulerSplitterCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	val rulerBatchKey = remember { Any() }
	DisposableEffect(rulerBatchKey) {
		onDispose { FrameInputBatcher.cancelKey(rulerBatchKey) }
	}

	Box(
		modifier = Modifier
			.width(3.dp)
			.fillMaxHeight()
			.background(colors.divider)
			.onGloballyPositioned { rulerSplitterCoords = it }
			.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)))
			.pointerInput(density, treeRowCoords) {
				awaitEachGesture {
					val down = awaitFirstDown()
					val grabOffset = down.position.x
					try {
						while (true) {
							val event = awaitPointerEvent()
							val change = event.changes.firstOrNull { it.id == down.id } ?: break
							if (!change.pressed) break
							change.consume()
							val row = treeRowCoords
							val splitter = rulerSplitterCoords
							if (row != null && splitter != null && row.isAttached && splitter.isAttached) {
								val mouseInRow = row.localPositionOf(splitter, change.position)
								val mouseX = mouseInRow.x - grabOffset
								val rulerWidthPx = row.size.width - mouseX
								val widthVal = with(density) { rulerWidthPx.toDp() }.value
								FrameInputBatcher.setLatest(rulerBatchKey) {
									onWidthChange(widthVal)
								}
							}
						}
					} finally {
						FrameInputBatcher.flushKey(rulerBatchKey)
					}
				}
			},
	)
}
