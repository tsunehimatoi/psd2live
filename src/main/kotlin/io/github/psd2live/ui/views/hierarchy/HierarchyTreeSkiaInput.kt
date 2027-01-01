/** Pointer interaction helpers, drag-and-drop resolution, and active overlay state for the Skia hierarchy tree. */
package io.github.psd2live.ui.views

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed as isPrimaryButtonPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ReferenceTarget
import io.github.psd2live.ui.state.isPrimaryPressed
import kotlin.math.roundToInt

/** Non-snapshot hover tracking so sweeping the pointer never triggers Compose tree recomposition. */
internal class HierarchyHoverBox {
	var rowIndex: Int = -1
	var segmentId: String? = null
	var version: Int = 0
}

/** Non-snapshot version tracker for asynchronous thumbnail batch arrivals. */
internal class HierarchyThumbBox {
	var version: Int = 0
}

/** Non-snapshot version snapshot used by [LiveCompositedHole] to detect stale frames. */
internal class HierarchyDirtyState {
	var lastScrollVer: Int = -1
	var lastHoverVer: Int = -1
	var lastThumbVer: Int = -1
	var lastVisual: Any? = null
}

/** Tracks an active drag-scrub gesture across visibility eye icons. */
internal class HierarchyEyeScrubState {
	var active: Boolean = false
	var targetVisible: Boolean = true
	var lastRowIndex: Int = -1
	val visitedKeys = HashSet<String>()

	fun begin(rowKey: String, rowIndex: Int, nextVisible: Boolean) {
		active = true
		targetVisible = nextVisible
		lastRowIndex = rowIndex
		visitedKeys.clear()
		visitedKeys.add(rowKey)
	}

	fun end() {
		active = false
		lastRowIndex = -1
		visitedKeys.clear()
	}
}

internal sealed class ActiveTreeOverlay {
	data class ReferenceContextMenu(val ref: ReferenceRow, val offset: Offset) : ActiveTreeOverlay()
	data class DeformerContextMenu(val row: HierarchyFlatRow.DeformerRow, val focusDeformer: Deformer, val offset: Offset) : ActiveTreeOverlay()
	data class DrawableContextMenu(
		val drawable: Drawable,
		val layerId: String?,
		val actualParentDeformer: String?,
		val reference: ReferenceRow?,
		val selectionCount: Int,
		val offset: Offset,
	) : ActiveTreeOverlay()
	data class MaskPopover(val drawable: Drawable, val offset: Offset) : ActiveTreeOverlay()
	data class DrawOrderOverlay(val drawable: Drawable, val targetId: String, val offset: Offset) : ActiveTreeOverlay()
}

internal fun currentHierarchyRowVisibility(
	row: HierarchyDisplayRow,
	model: RigPreviewModel,
	state: PSD2LiveState,
): Boolean? = when (row) {
	is HierarchyDisplayRow.ReferenceItem -> row.reference.visible
	is HierarchyDisplayRow.DeformerItem -> row.row.chain.deformers.all { state.isDeformerVisible(it.id.raw) }
	is HierarchyDisplayRow.DrawableItem -> {
		val isCopy = row.row.drawable.id.raw in model.rig.seeThroughCopies
		val layerId = if (isCopy) null else model.rig.ownLayerIdByDrawableId[row.row.drawable.id.raw]
		layerId?.let { state.isLayerVisible(it) }
	}
	is HierarchyDisplayRow.BoneItem,
	is HierarchyDisplayRow.SurfaceSliceItem,
	-> null
}

internal fun applyHierarchyRowsVisibilityBatch(
	rowsToApply: List<HierarchyDisplayRow>,
	visible: Boolean,
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
) {
	if (rowsToApply.isEmpty()) return
	val layerUpdates = LinkedHashMap<String, Boolean>()
	val deformerUpdates = LinkedHashMap<String, Boolean>()
	for (r in rowsToApply) {
		when (r) {
			is HierarchyDisplayRow.ReferenceItem -> {
				if (r.reference.visible != visible) viewModel.setReferenceVisible(r.reference.target, visible)
			}
			is HierarchyDisplayRow.DeformerItem -> {
				for (def in r.row.chain.deformers) {
					if (state.isDeformerVisible(def.id.raw) != visible) {
						deformerUpdates[def.id.raw] = visible
					}
				}
			}
			is HierarchyDisplayRow.DrawableItem -> {
				val isCopy = r.row.drawable.id.raw in model.rig.seeThroughCopies
				val layerId = if (isCopy) null else model.rig.ownLayerIdByDrawableId[r.row.drawable.id.raw]
				if (layerId != null && state.isLayerVisible(layerId) != visible) {
					layerUpdates[layerId] = visible
				}
			}
			is HierarchyDisplayRow.BoneItem,
			is HierarchyDisplayRow.SurfaceSliceItem,
			-> Unit
		}
	}
	if (layerUpdates.isNotEmpty()) viewModel.setLayersVisibility(layerUpdates)
	if (deformerUpdates.isNotEmpty()) viewModel.setDeformersVisibility(deformerUpdates)
}

internal fun hierarchyItemLayoutForRow(
	rows: List<HierarchyDisplayRow>,
	rowIdx: Int,
	localX: Float,
	activeTopPadPx: Float,
	rowHeightPx: Float,
	scrollOffsetPx: Float,
	model: RigPreviewModel,
	state: PSD2LiveState,
	painter: HierarchySkiaPainter,
): ItemLayoutInfo? {
	if (rowIdx !in rows.indices) return null
	val top = HierarchyFixedRowMath.rowTopY(rowIdx, activeTopPadPx, rowHeightPx, scrollOffsetPx)
	val bottom = top + rowHeightPx
	return when (val item = rows[rowIdx]) {
		is HierarchyDisplayRow.DeformerItem -> {
			val chain = item.row.chain
			val head = chain.head
			val tail = chain.tail
			val selInChain = chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }?.id?.raw ?: tail.id.raw
			val segId = painter.hitMetricsOf(item.key)?.resolveSegment(localX, selInChain) ?: selInChain
			ItemLayoutInfo(
				id = head.id.raw,
				targetId = tail.id.raw,
				selectId = segId,
				name = chain.displayName,
				isDeformer = true,
				currentParentId = effectiveParent(head.id.raw, head.parent?.raw, state.hierarchyParentOverrides),
				top = top,
				bottom = bottom,
			)
		}
		is HierarchyDisplayRow.BoneItem -> {
			val bone = item.row.bone
			ItemLayoutInfo(
				id = bone.id.raw,
				targetId = bone.id.raw,
				selectId = bone.id.raw,
				name = bone.name,
				isDeformer = true,
				currentParentId = bone.parent,
				top = top,
				bottom = bottom,
			)
		}
		is HierarchyDisplayRow.DrawableItem -> {
			val d = item.row.drawable
			val isCopy = d.id.raw in model.rig.seeThroughCopies
			val ownLayerId = model.rig.ownLayerIdByDrawableId[d.id.raw]
			val layerId = if (isCopy) null else ownLayerId
			val itemId = layerId ?: d.id.raw
			ItemLayoutInfo(
				id = itemId,
				targetId = itemId,
				selectId = itemId,
				name = d.name,
				isDeformer = false,
				currentParentId = effectiveParent(d.id.raw, d.parentDeformerId?.raw, state.hierarchyParentOverrides),
				top = top,
				bottom = bottom,
				objectId = d.id.raw,
			)
		}
		else -> null
	}
}

internal fun hierarchyVisibleDragBoundsSnapshot(
	rows: List<HierarchyDisplayRow>,
	includeRoot: Boolean,
	topPadPx: Float,
	rootBannerHeightPx: Float,
	viewportHeightPx: Float,
	rowHeightPx: Float,
	scrollOffsetPx: Float,
	model: RigPreviewModel,
	state: PSD2LiveState,
	painter: HierarchySkiaPainter,
): List<ItemLayoutInfo> {
	val activeTopPad = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, includeRoot)
	val vis = HierarchyFixedRowMath.visibleRange(viewportHeightPx, rows.size, activeTopPad, rowHeightPx, scrollOffsetPx)
	val list = ArrayList<ItemLayoutInfo>(vis.count() + 1)
	if (includeRoot) {
		list.add(
			ItemLayoutInfo(
				id = "ROOT",
				targetId = "ROOT",
				selectId = "ROOT",
				name = tr("canvas.hierarchy.root"),
				isDeformer = true,
				currentParentId = null,
				top = 0f,
				bottom = rootBannerHeightPx,
			),
		)
	}
	for (i in vis) {
		hierarchyItemLayoutForRow(rows, i, 0f, activeTopPad, rowHeightPx, scrollOffsetPx, model, state, painter)?.let(list::add)
	}
	return list
}

internal fun handleHierarchyPointerMove(
	event: PointerEvent,
	rows: List<HierarchyDisplayRow>,
	topPadPx: Float,
	rootBannerHeightPx: Float,
	viewportHeightPx: Float,
	rowHeightPx: Float,
	scrollController: HierarchyScrollController,
	eyeScrub: HierarchyEyeScrubState,
	hoverBox: HierarchyHoverBox,
	treeDragState: TreeDragState,
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	painter: HierarchySkiaPainter,
	relations: HierarchyRelationIndex,
	drawableById: Map<String, Drawable>,
	modifierOwnership: HierarchyModifierOwnership,
	rowDepthByObjectId: Map<String, Int>,
	editable: Boolean,
	viewportCoords: LayoutCoordinates?,
	hoverPreviewHost: androidx.compose.runtime.MutableState<HierarchyHoverPreview?>?,
	onHoveringOrderNumberChanged: (Boolean) -> Unit,
	requestViewportRedraw: () -> Unit,
) {
	val pos = event.changes.firstOrNull()?.position ?: return
	val scrollOff = scrollController.offsetPx.toFloat()
	if (eyeScrub.active) {
		if (!event.buttons.isPrimaryButtonPressed) {
			eyeScrub.end()
			return
		}
		val scrubTopPad = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, isDragging = false)
		val idx = HierarchyFixedRowMath.rowIndexAt(pos.y, rows.size, scrubTopPad, rowHeightPx, scrollOff)
		val range = resolveEyeScrubRowRange(eyeScrub.lastRowIndex, idx, rows.size)
		if (!range.isEmpty()) {
			val newlyVisited = ArrayList<HierarchyDisplayRow>()
			for (i in range) {
				val candidate = rows[i]
				if (eyeScrub.visitedKeys.add(candidate.key)) newlyVisited += candidate
			}
			eyeScrub.lastRowIndex = idx
			applyHierarchyRowsVisibilityBatch(newlyVisited, eyeScrub.targetVisible, model, state, viewModel)
		}
		event.changes.forEach { it.consume() }
		return
	}
	if (treeDragState.isPressed) {
		val willDrag = treeDragState.isDragging || (pos - treeDragState.pressPos).getDistance() > 4f
		treeDragState.onMove(
			pos = pos,
			itemBounds = hierarchyVisibleDragBoundsSnapshot(
				rows, willDrag, topPadPx, rootBannerHeightPx, viewportHeightPx, rowHeightPx, scrollOff, model, state, painter,
			),
			deformers = model.rig.puppet.deformers,
			parentOverrides = state.hierarchyParentOverrides,
			relations = relations,
			altPressed = event.keyboardModifiers.isAltPressed,
			canClipTarget = { id ->
				val d = drawableById[id]
				val lId = model.rig.layerIdByDrawableId[id]
				d != null && d.mesh != null &&
					!modifierOwnership.isModifierGeneratedMesh(id) &&
					(lId == null || lId !in state.layout.referenceLayerIds)
			},
			modifierOwnership = modifierOwnership,
			rowDepthByObjectId = rowDepthByObjectId,
		)
		requestViewportRedraw()
		return
	}
	if (scrollController.isScrollActive) return
	val hoverTopPad = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, isDragging = false)
	val idx = HierarchyFixedRowMath.rowIndexAt(pos.y, rows.size, hoverTopPad, rowHeightPx, scrollOff)
	val row = rows.getOrNull(idx)
	val hoverHit = row?.let { painter.hitMetricsOf(it.key) }
	val onOrderNum = editable && row is HierarchyDisplayRow.DrawableItem &&
		!modifierOwnership.isModifierGeneratedMesh(row.row.drawable.id.raw) &&
		hoverHit != null && hoverHit.drawOrderLeft >= 0f && pos.x in hoverHit.drawOrderLeft..hoverHit.drawOrderRight
	onHoveringOrderNumberChanged(onOrderNum)
	val segId = if (row is HierarchyDisplayRow.DeformerItem) {
		val fallback = row.row.chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }?.id?.raw ?: row.row.chain.tail.id.raw
		hoverHit?.resolveSegment(pos.x, fallback) ?: fallback
	} else null
	if (hoverBox.rowIndex != idx || hoverBox.segmentId != segId) {
		hoverBox.rowIndex = idx
		hoverBox.segmentId = segId
		hoverBox.version++
		requestViewportRedraw()
		when (row) {
			is HierarchyDisplayRow.DeformerItem -> {
				if (hoverPreviewHost?.value is HierarchyHoverPreview.Mesh) hoverPreviewHost.value = null
				viewModel.setHoveredItem(layerId = null, deformerId = segId)
			}
			is HierarchyDisplayRow.DrawableItem -> {
				val d = row.row.drawable
				val isCopy = d.id.raw in model.rig.seeThroughCopies
				val layerId = if (isCopy) null else model.rig.ownLayerIdByDrawableId[d.id.raw]
				val itemId = layerId ?: d.id.raw
				viewModel.setHoveredItem(layerId = itemId, deformerId = null)
				if (viewportCoords != null && viewportCoords.isAttached && d.mesh != null) {
					val midY = HierarchyFixedRowMath.rowMidY(idx, topPadPx, rowHeightPx, scrollOff)
					hoverPreviewHost?.value = HierarchyHoverPreview.Mesh(d.id.raw, viewportCoords.positionInRoot().y + midY)
				}
			}
			else -> {
				if (hoverPreviewHost?.value is HierarchyHoverPreview.Mesh) hoverPreviewHost.value = null
				if (state.hoveredLayerId != null || state.hoveredDeformerId != null) {
					viewModel.setHoveredItem(null, null)
				}
			}
		}
	}
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun handleHierarchyPointerPress(
	event: PointerEvent,
	rows: List<HierarchyDisplayRow>,
	topPadPx: Float,
	rootBannerHeightPx: Float,
	rowHeightPx: Float,
	scrollOffsetPx: Float,
	treeDragState: TreeDragState,
	eyeScrub: HierarchyEyeScrubState,
	expandedMap: MutableMap<String, Boolean>,
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	painter: HierarchySkiaPainter,
	skeletonEditor: CanvasEditor,
	modifierOwnership: HierarchyModifierOwnership,
	editable: Boolean,
	hoverPreviewHost: androidx.compose.runtime.MutableState<HierarchyHoverPreview?>?,
	onOpenOverlay: (ActiveTreeOverlay) -> Unit,
) {
	val pos = event.changes.firstOrNull()?.position ?: return
	if (hoverPreviewHost?.value is HierarchyHoverPreview.Mesh) hoverPreviewHost.value = null
	val pressTopPad = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, treeDragState.isDragging)
	val idx = HierarchyFixedRowMath.rowIndexAt(pos.y, rows.size, pressTopPad, rowHeightPx, scrollOffsetPx)
	val row = rows.getOrNull(idx) ?: return
	val hit = painter.hitMetricsOf(row.key)

	if (event.button == PointerButton.Secondary) {
		treeDragState.clear()
		when (row) {
			is HierarchyDisplayRow.ReferenceItem -> {
				when (val t = row.reference.target) {
					is ReferenceTarget.Image -> if (state.selectedReferenceId != t.id) viewModel.selectReference(t.id)
					is ReferenceTarget.Layer -> if (state.selectedLayerId != t.layerId) viewModel.selectLayer(t.layerId)
				}
				onOpenOverlay(ActiveTreeOverlay.ReferenceContextMenu(row.reference, pos))
				event.changes.forEach { it.consume() }
			}
			is HierarchyDisplayRow.DeformerItem -> {
				val chain = row.row.chain
				val fallback = chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }?.id?.raw ?: chain.tail.id.raw
				val segId = hit?.resolveSegment(pos.x, fallback) ?: fallback
				if (state.selectedDeformerId != segId) viewModel.selectDeformer(segId)
				val focusDef = chain.deformers.firstOrNull { it.id.raw == segId } ?: chain.tail
				onOpenOverlay(ActiveTreeOverlay.DeformerContextMenu(row.row, focusDef, pos))
				event.changes.forEach { it.consume() }
			}
			is HierarchyDisplayRow.DrawableItem -> {
				val d = row.row.drawable
				val isCopy = d.id.raw in model.rig.seeThroughCopies
				val ownLayerId = model.rig.ownLayerIdByDrawableId[d.id.raw]
				val layerId = if (isCopy) null else ownLayerId
				val ref = layerId?.takeIf { it in state.layout.referenceLayerIds }?.let { referenceLayerRow(state, it, d.name) }
				val isModMesh = modifierOwnership.isModifierGeneratedMesh(d.id.raw)
				if (ref != null || layerId != null || isModMesh) {
					val isSel = layerId != null && (layerId == state.selectedLayerId || layerId in state.selectedLayerIds)
					if (layerId != null && !isSel) viewModel.selectLayer(layerId)
					val selCount = if (layerId != null && layerId in state.selectedLayerIds) state.selectedLayerIds.size else 1
					val parentDef = effectiveParent(d.id.raw, d.parentDeformerId?.raw, state.hierarchyParentOverrides)
					onOpenOverlay(ActiveTreeOverlay.DrawableContextMenu(d, layerId, parentDef, ref, selCount, pos))
					event.changes.forEach { it.consume() }
				}
			}
			else -> Unit
		}
		return
	}

	if (event.button != PointerButton.Primary) return
	if (hit != null) {
		if (hit.chevronLeft >= 0f && pos.x in hit.chevronLeft..hit.chevronRight) {
			treeDragState.clear()
			when (row) {
				is HierarchyDisplayRow.DeformerItem -> {
					val nextExp = !row.row.isExpanded
					row.row.chain.deformers.forEach { expandedMap[it.id.raw] = nextExp }
				}
				is HierarchyDisplayRow.BoneItem -> expandedMap[row.row.bone.id.raw] = !row.row.isExpanded
				else -> Unit
			}
			event.changes.forEach { it.consume() }
			return
		}
		if (hit.eyeLeft >= 0f && pos.x in hit.eyeLeft..hit.eyeRight) {
			treeDragState.clear()
			val curVis = currentHierarchyRowVisibility(row, model, state)
			if (curVis != null) {
				val nextVis = !curVis
				eyeScrub.begin(row.key, idx, nextVis)
				applyHierarchyRowsVisibilityBatch(listOf(row), nextVis, model, state, viewModel)
			}
			event.changes.forEach { it.consume() }
			return
		}
		if (hit.drawOrderLeft >= 0f && pos.x in hit.drawOrderLeft..hit.drawOrderRight &&
			row is HierarchyDisplayRow.DrawableItem && editable &&
			!modifierOwnership.isModifierGeneratedMesh(row.row.drawable.id.raw)
		) {
			treeDragState.clear()
			val d = row.row.drawable
			val isCopy = d.id.raw in model.rig.seeThroughCopies
			val ownLayerId = model.rig.ownLayerIdByDrawableId[d.id.raw]
			val targetId = (if (isCopy) null else ownLayerId) ?: d.id.raw
			val rowMidY = HierarchyFixedRowMath.rowMidY(idx, pressTopPad, rowHeightPx, scrollOffsetPx)
			onOpenOverlay(ActiveTreeOverlay.DrawOrderOverlay(d, targetId, Offset(hit.drawOrderRight, rowMidY)))
			event.changes.forEach { it.consume() }
			return
		}
		if (hit.skeletonOwnerId != null && pos.x in hit.skeletonLeft..hit.skeletonRight) {
			treeDragState.clear()
			skeletonEditor.selectSkeleton(hit.skeletonOwnerId!!)
			event.changes.forEach { it.consume() }
			return
		}
	}

	when (row) {
		is HierarchyDisplayRow.ReferenceItem -> {
			when (val t = row.reference.target) {
				is ReferenceTarget.Image -> viewModel.selectReference(t.id)
				is ReferenceTarget.Layer -> viewModel.selectLayer(t.layerId)
			}
			event.changes.forEach { it.consume() }
		}
		is HierarchyDisplayRow.BoneItem -> {
			treeDragState.clear()
			viewModel.selectDeformer(resolveBoneToggleSelection(state.selectedDeformerId, row.row.bone.id.raw))
			event.changes.forEach { it.consume() }
		}
		is HierarchyDisplayRow.SurfaceSliceItem -> {
			viewModel.selectLayer(row.hostLayerId)
			event.changes.forEach { it.consume() }
		}
		else -> {
			if (canInitiateHierarchyDrag(row)) {
				hierarchyItemLayoutForRow(rows, idx, pos.x, pressTopPad, rowHeightPx, scrollOffsetPx, model, state, painter)?.let { info ->
					treeDragState.onPress(info, pos)
				}
			}
		}
	}
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun handleHierarchyPointerRelease(
	event: PointerEvent,
	treeDragState: TreeDragState,
	eyeScrub: HierarchyEyeScrubState,
	flatHierarchy: HierarchyFlatData,
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	relations: HierarchyRelationIndex,
	drawableById: Map<String, Drawable>,
	selectedDrawableIds: Set<String>,
	onPendingClipDrop: (PendingClipDrop) -> Unit,
	requestViewportRedraw: () -> Unit,
) {
	if (event.button == PointerButton.Primary && eyeScrub.active) {
		eyeScrub.end()
		event.changes.forEach { it.consume() }
		return
	}
	if (event.button != PointerButton.Primary || !treeDragState.isPressed) return
	val additive = event.keyboardModifiers.isShiftPressed
	val subtractive = event.keyboardModifiers.isAltPressed
	val toggle = event.keyboardModifiers.isPrimaryPressed
	val orderedLayers = flatHierarchy.orderedMeshSelectIds
	treeDragState.onRelease(
		viewModel = viewModel,
		onClipDrop = { dragged, maskDrawableId, invert, dropPos ->
			val batchTargets = if (dragged.selectId in state.selectedLayerIds && state.selectedLayerIds.size > 1) {
				selectedDrawableIds.filter { it != maskDrawableId && drawableById[it]?.mesh != null }
			} else {
				listOf(dragged.objectId)
			}
			if (batchTargets.isNotEmpty()) {
				val hasExistingMask = batchTargets.any { id -> relations.maskBindingOf(id)?.maskIds?.isNotEmpty() == true }
				if (hasExistingMask) {
					val targetLabel = if (batchTargets.size > 1) {
						tr("canvas.hierarchy.maskDropBatchTarget", batchTargets.size)
					} else {
						relations.nameOf(batchTargets.first())
					}
					onPendingClipDrop(
						PendingClipDrop(
							targetDrawableIds = batchTargets,
							targetDisplayName = targetLabel,
							maskDrawableId = maskDrawableId,
							maskDisplayName = relations.nameOf(maskDrawableId),
							dropOffset = dropPos,
						),
					)
				} else {
					viewModel.applyClipMask(batchTargets, maskDrawableId, replace = false, invert = invert)
				}
			}
		},
		onInsertSibling = { dragged, targetDrawableId, targetParentId, above ->
			if (dragged.currentParentId != targetParentId) {
				viewModel.reparentItem(dragged.objectId, targetParentId)
			} else if (!dragged.isDeformer && dragged.objectId != targetDrawableId) {
				val targetDrawable = drawableById[targetDrawableId]
				val draggedDrawable = drawableById[dragged.objectId]
				val isCopy = dragged.objectId in model.rig.seeThroughCopies
				if (targetDrawable != null && draggedDrawable != null && !isCopy) {
					fun effectiveOrder(d: Drawable): Float {
						val own = model.rig.ownLayerIdByDrawableId[d.id.raw] ?: d.id.raw
						return state.getEffectiveDrawOrder(d.id.raw, own, d.drawOrder)
					}
					val meshIds = flatHierarchy.flatMeshObjectIds
					val targetIdx = meshIds.indexOf(targetDrawableId)
					val neighborId = when {
						targetIdx < 0 -> null
						above -> meshIds.getOrNull(targetIdx - 1)
						else -> meshIds.getOrNull(targetIdx + 1)
					}?.takeIf { it != dragged.objectId }
					val targetOrder = effectiveOrder(targetDrawable)
					val neighborOrder = neighborId?.let { drawableById[it] }?.let(::effectiveOrder)
					val sortNow = HierarchySort.decode(AppSettings.hierarchySort)
					val higherOnTop = !(sortNow.mode == HierarchySortMode.DRAW_ORDER && sortNow.reversed)
					val wantHigher = if (above) higherOnTop else !higherOnTop
					val nextOrder = when {
						neighborOrder != null && ((wantHigher && neighborOrder > targetOrder) || (!wantHigher && neighborOrder < targetOrder)) -> {
							val mid = ((targetOrder + neighborOrder) * 0.5f).roundToInt().toFloat()
							if (mid != targetOrder && mid != neighborOrder) mid
							else (targetOrder + if (wantHigher) 1f else -1f)
						}
						else -> targetOrder + if (wantHigher) 1f else -1f
					}.coerceIn(0f, 1000f)
					val orderKey = model.rig.ownLayerIdByDrawableId[dragged.objectId] ?: dragged.objectId
					viewModel.setLayerDrawOrder(orderKey, nextOrder)
				}
			}
		},
		onSelectItem = { clickedItem ->
			selectHierarchyItem(viewModel, state, clickedItem, orderedLayers, additive, subtractive, toggle)
		},
	)
	requestViewportRedraw()
}
