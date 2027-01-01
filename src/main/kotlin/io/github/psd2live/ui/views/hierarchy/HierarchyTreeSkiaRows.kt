/** Per-row Skia painting and deterministic hit-metric population for hierarchy tree row strips. */
package io.github.psd2live.ui.views

import androidx.compose.ui.graphics.Color
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.ComponentPalette
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.ReferenceTarget
import io.github.psd2live.ui.theme.ToolColors
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Whether [item] is currently selected in [state]. */
internal fun isHierarchyRowSelected(item: HierarchyDisplayRow, model: RigPreviewModel, state: PSD2LiveState): Boolean = when (item) {
	is HierarchyDisplayRow.ReferenceItem -> when (val t = item.reference.target) {
		is ReferenceTarget.Image -> state.selectedReferenceId == t.id
		is ReferenceTarget.Layer -> state.selectedLayerId == t.layerId || t.layerId in state.selectedLayerIds
	}
	is HierarchyDisplayRow.DeformerItem -> item.row.chain.deformers.any { it.id.raw == state.selectedDeformerId }
	is HierarchyDisplayRow.BoneItem -> state.selectedDeformerId == item.row.bone.id.raw
	is HierarchyDisplayRow.DrawableItem -> {
		val d = item.row.drawable
		val isCopy = d.id.raw in model.rig.seeThroughCopies
		val layerId = if (isCopy) null else model.rig.ownLayerIdByDrawableId[d.id.raw]
		val itemId = layerId ?: d.id.raw
		itemId == state.selectedLayerId || itemId in state.selectedLayerIds
	}
	is HierarchyDisplayRow.SurfaceSliceItem -> false
}

/**
 * Deterministically populates [metrics] for [item] without drawing pixels, so hover and click
 * hit-testing stay intact immediately after remount when a cached atlas strip is reused.
 */
internal fun populateHierarchyHitMetrics(
	metrics: HierarchyRowHitMetrics,
	primitives: HierarchySkiaPrimitives,
	item: HierarchyDisplayRow,
	width: Float,
	density: Float,
	fontScale: Float,
	model: RigPreviewModel,
	state: PSD2LiveState,
	searchFilter: HierarchySearchFilter,
	selectedAncestorDeformerIds: Set<String>,
	selectedDescendantLabelByAncestor: Map<String, String>,
	skeletonOwnerByDrawableId: Map<String, Pair<String, String>>,
	showDrawOrderNumbers: Boolean,
) {
	metrics.reset()
	when (item) {
		is HierarchyDisplayRow.ReferenceItem -> {
			val rightCursor = width - 6f * density
			val eyeSize = 16f * density
			metrics.eyeLeft = rightCursor - eyeSize
			metrics.eyeRight = rightCursor
		}
		is HierarchyDisplayRow.DeformerItem -> {
			val row = item.row
			val chain = row.chain
			val tailDeformer = chain.tail
			val selectedInChain = chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }
			val isAncestorOfSelected = selectedInChain == null && chain.deformers.any { it.id.raw in selectedAncestorDeformerIds }
			var rightCursor = width - 6f * density
			val eyeSize = 16f * density
			metrics.eyeLeft = rightCursor - eyeSize
			metrics.eyeRight = rightCursor
			rightCursor = metrics.eyeLeft - 4f * density

			if (tailDeformer !is Deformer.Warp) {
				rightCursor -= primitives.measureTextWidth("[Rotation]", fontSizePx = 9f * density * fontScale, maxWidth = max(1f, width * 0.35f)) + 4f * density
			}
			val collapsedSelectedLabel = if (!row.isExpanded && isAncestorOfSelected) {
				chain.deformers.asReversed().firstNotNullOfOrNull { selectedDescendantLabelByAncestor[it.id.raw] }
			} else null
			if (collapsedSelectedLabel != null) {
				val maxW = min(88f * density, max(1f, rightCursor * 0.4f))
				rightCursor -= min(maxW, primitives.measureTextWidth(collapsedSelectedLabel, fontSizePx = 10f * density * fontScale, bold = true, maxWidth = maxW)) + 3f * density
			}

			var x = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP + 1f + TREE_ICON_SIZE_DP + 2f) * density
			val chevW = TREE_CHEVRON_WIDTH_DP * density
			if (row.hasChildren) {
				metrics.chevronLeft = x
				metrics.chevronRight = x + chevW
			}
			x += chevW + 2f * density

			val selectedSegmentId = selectedInChain?.id?.raw
			val segCount = chain.deformers.size
			val segIds = Array(segCount) { chain.deformers[it].id.raw }
			val segLefts = FloatArray(segCount)
			val segRights = FloatArray(segCount)
			val textSizePx = 11f * density * fontScale
			for (idx in 0 until segCount) {
				if (x >= rightCursor - 2f) {
					segLefts[idx] = x
					segRights[idx] = x
					continue
				}
				val def = chain.deformers[idx]
				val segId = segIds[idx]
				if (idx > 0) {
					x += primitives.measureTextWidth(" \\ ", fontSizePx = textSizePx, maxWidth = max(1f, rightCursor - x))
				}
				val segStartX = x
				if (idx > 0 && x + 12f * density < rightCursor) x += 12f * density
				val avail = max(1f, rightCursor - x)
				val query = if (searchFilter.isMatch(segId)) searchFilter.query else ""
				x += min(avail, primitives.measureTextWidth(def.name, query = query, fontSizePx = textSizePx, bold = segId == selectedSegmentId, maxWidth = avail))
				segLefts[idx] = segStartX
				segRights[idx] = x
			}
			metrics.segmentIds = segIds
			metrics.segmentLefts = segLefts
			metrics.segmentRights = segRights
		}
		is HierarchyDisplayRow.BoneItem -> {
			val row = item.row
			val x = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP + TREE_ICON_SIZE_DP + 4f) * density
			val chevW = TREE_CHEVRON_WIDTH_DP * density
			if (row.hasChildren) {
				metrics.chevronLeft = x
				metrics.chevronRight = x + chevW
			}
		}
		is HierarchyDisplayRow.DrawableItem -> {
			val drawable = item.row.drawable
			val isCopy = drawable.id.raw in model.rig.seeThroughCopies
			val ownLayerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw]
			val layerId = if (isCopy) null else ownLayerId
			val isRef = layerId != null && layerId in state.layout.referenceLayerIds
			val isPinned = isRef && layerId in state.layout.referencePins
			var rightCursor = width - 6f * density
			val eyeSize = 16f * density
			if (layerId != null) {
				metrics.eyeLeft = rightCursor - eyeSize
				metrics.eyeRight = rightCursor
				rightCursor = metrics.eyeLeft - 4f * density
			} else if (showDrawOrderNumbers && !isRef) {
				rightCursor -= eyeSize + 4f * density
			}
			if (showDrawOrderNumbers && !isRef) {
				val orderText = drawableOrderText(drawable, ownLayerId, state)
				val ow = primitives.measureTextWidth(orderText, fontSizePx = 9.5f * density * fontScale, maxWidth = max(1f, width * 0.25f))
				metrics.drawOrderLeft = rightCursor - ow
				metrics.drawOrderRight = rightCursor
				rightCursor = metrics.drawOrderLeft - 4f * density
			}
			if (isPinned) rightCursor -= 15f * density
			val owner = skeletonOwnerByDrawableId[drawable.id.raw]
			if (owner != null) {
				val maxW = min(80f * density, max(1f, rightCursor * 0.35f))
				val ow = min(maxW, primitives.measureTextWidth(owner.second, fontSizePx = 10f * density * fontScale, maxWidth = maxW)) + 6f * density
				metrics.skeletonLeft = rightCursor - ow
				metrics.skeletonRight = rightCursor
				metrics.skeletonOwnerId = owner.first
			}
		}
		is HierarchyDisplayRow.SurfaceSliceItem -> Unit
	}
}

internal fun paintHierarchyReferenceRow(
	canvas: SkiaCanvas,
	primitives: HierarchySkiaPrimitives,
	width: Float,
	height: Float,
	density: Float,
	fontScale: Float,
	colors: ToolColors,
	item: HierarchyDisplayRow.ReferenceItem,
	model: RigPreviewModel,
	state: PSD2LiveState,
	metrics: HierarchyRowHitMetrics,
) {
	val ref = item.reference
	val selected = isHierarchyRowSelected(item, model, state)
	if (selected) {
		primitives.fillPaint.color = colors.selection.toSkiaArgb()
		canvas.drawRect(SkiaRect.makeWH(width, height), primitives.fillPaint)
	}
	val midY = height * 0.5f
	var rightCursor = width - 6f * density
	val eyeSize = 16f * density
	val eyeLeft = rightCursor - eyeSize
	metrics.eyeLeft = eyeLeft
	metrics.eyeRight = rightCursor
	val eyeTint = if (ref.visible) (if (selected) colors.selectionText else colors.textMuted) else colors.textDisabled.copy(alpha = 0.5f)
	primitives.drawEyeIcon(canvas, eyeLeft + eyeSize * 0.5f, midY, 12f * density, ref.visible, eyeTint.toSkiaArgb(), density)
	rightCursor = eyeLeft - 4f * density

	if (ref.locked) {
		val lockSize = 11f * density
		primitives.drawLockIcon(canvas, rightCursor - lockSize * 0.5f, midY, lockSize, (if (selected) colors.selectionText else colors.textMuted).toSkiaArgb(), density)
		rightCursor -= lockSize + 4f * density
	}
	if (ref.pinned) {
		val pinSize = 11f * density
		primitives.drawPinIcon(canvas, rightCursor - pinSize * 0.5f, midY, pinSize, (if (selected) colors.selectionText else colors.accent).toSkiaArgb(), density)
		rightCursor -= pinSize + 4f * density
	}

	rightCursor -= primitives.paintRightAlignedText(
		canvas, tr(ref.mode.labelKey), rightCursor, midY, 9.5f * density * fontScale,
		(if (selected) colors.selectionText else colors.textMuted).toSkiaArgb(), max(1f, width * 0.35f),
	) + 4f * density

	val xStart = (TREE_BASE_PADDING_DP + 1f) * density
	primitives.drawReferenceIcon(canvas, xStart + 6f * density, midY, 12f * density, (if (selected) colors.selectionText else colors.accent).toSkiaArgb(), density)
	val textX = xStart + 26f * density
	val nameArgb = when {
		!ref.visible -> colors.textDisabled.toSkiaArgb()
		selected -> colors.selectionText.toSkiaArgb()
		else -> colors.textPrimary.toSkiaArgb()
	}
	primitives.paintText(canvas, ref.name, textX, midY, 11f * density * fontScale, nameArgb, max(1f, rightCursor - textX))
}

internal fun paintHierarchyDeformerRow(
	canvas: SkiaCanvas,
	primitives: HierarchySkiaPrimitives,
	width: Float,
	height: Float,
	density: Float,
	fontScale: Float,
	colors: ToolColors,
	row: HierarchyFlatRow.DeformerRow,
	state: PSD2LiveState,
	searchFilter: HierarchySearchFilter,
	selectedAncestorDeformerIds: Set<String>,
	selectedDescendantLabelByAncestor: Map<String, String>,
	treeDragState: TreeDragState,
	metrics: HierarchyRowHitMetrics,
) {
	val fillPaint = primitives.fillPaint
	val strokePaint = primitives.strokePaint
	val chain = row.chain
	val headDeformer = chain.head
	val tailDeformer = chain.tail
	val headId = headDeformer.id.raw
	val tailId = tailDeformer.id.raw
	val selectedInChain = chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }
	val isSelected = selectedInChain != null
	val isAncestorOfSelected = !isSelected && chain.deformers.any { it.id.raw in selectedAncestorDeformerIds }
	val isCurrentDragged = treeDragState.isDragging && treeDragState.draggedId == headId
	val isHoverTarget = treeDragState.isDragging && treeDragState.hoverTargetId == tailId
	val isBlockedTarget = treeDragState.isDragging && treeDragState.hoverBlockedTargetId == tailId

	val bgColor = when {
		isBlockedTarget -> colors.error.copy(alpha = 0.16f)
		isHoverTarget -> colors.accent.copy(alpha = 0.24f)
		isSelected -> colors.selection
		isCurrentDragged -> colors.panelElevated.copy(alpha = 0.45f)
		isAncestorOfSelected -> colors.accent.copy(alpha = 0.06f)
		else -> Color.Transparent
	}
	if (bgColor != Color.Transparent) {
		fillPaint.color = bgColor.toSkiaArgb()
		canvas.drawRect(SkiaRect.makeWH(width, height), fillPaint)
	}
	if (isHoverTarget || isBlockedTarget) {
		strokePaint.color = (if (isBlockedTarget) colors.error else colors.accent).toSkiaArgb()
		strokePaint.strokeWidth = 1.4f * density
		canvas.drawRRect(SkiaRRect.makeXYWH(0.7f * density, 0.7f * density, width - 1.4f * density, height - 1.4f * density, 2.5f * density), strokePaint)
	}

	primitives.paintGuideLines(
		canvas, height, density, row.depth, row.isLastChild,
		row.ancestorHasNextSibling, row.ancestorPathActive, row.hasSelectedSiblingBelow,
		isOnSelectedPath = isSelected || isAncestorOfSelected,
		isSelected = isSelected,
		isExpandedWithChildren = row.isExpanded && row.hasChildren,
		isAncestorOfSelected = isAncestorOfSelected,
		colors = colors,
	)

	val midY = height * 0.5f
	var rightCursor = width - 6f * density
	val isDeformerVis = chain.deformers.all { state.isDeformerVisible(it.id.raw) }
	val eyeSize = 16f * density
	val eyeLeft = rightCursor - eyeSize
	metrics.eyeLeft = eyeLeft
	metrics.eyeRight = rightCursor
	val eyeTint = if (isDeformerVis) (if (isSelected) colors.selectionText else colors.textMuted) else colors.textDisabled.copy(alpha = 0.5f)
	primitives.drawEyeIcon(canvas, eyeLeft + eyeSize * 0.5f, midY, 12f * density, isDeformerVis, eyeTint.toSkiaArgb(), density)
	rightCursor = eyeLeft - 4f * density

	if (tailDeformer !is Deformer.Warp) {
		rightCursor -= primitives.paintRightAlignedText(
			canvas, "[Rotation]", rightCursor, midY, 9f * density * fontScale,
			(if (isSelected) colors.selectionText.copy(alpha = 0.7f) else colors.textMuted).toSkiaArgb(), max(1f, width * 0.35f),
		) + 4f * density
	}

	val collapsedSelectedLabel = if (!row.isExpanded && isAncestorOfSelected) {
		chain.deformers.asReversed().firstNotNullOfOrNull { selectedDescendantLabelByAncestor[it.id.raw] }
	} else null
	if (collapsedSelectedLabel != null) {
		val maxW = min(88f * density, max(1f, rightCursor * 0.4f))
		rightCursor -= primitives.paintRightAlignedText(
			canvas, collapsedSelectedLabel, rightCursor, midY, 10f * density * fontScale,
			colors.accent.toSkiaArgb(), maxW, bold = true, clampToMaxWidth = true,
		) + 3f * density
	}

	var x = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP + 1f) * density
	val headAwt = ComponentPalette.strong(headId)
	primitives.drawTypeIcon(
		canvas, x + (TREE_ICON_SIZE_DP * 0.5f) * density, midY, TREE_ICON_SIZE_DP * density,
		deformerIconKind(headDeformer), Color(headAwt.red, headAwt.green, headAwt.blue).toSkiaArgb(), density,
	)
	x += (TREE_ICON_SIZE_DP + 2f) * density

	val chevW = TREE_CHEVRON_WIDTH_DP * density
	if (row.hasChildren) {
		metrics.chevronLeft = x
		metrics.chevronRight = x + chevW
		primitives.drawChevronIcon(canvas, x + chevW * 0.5f, midY, 7f * density, row.isExpanded, (if (isSelected) colors.selectionText else colors.accent).toSkiaArgb(), density)
	}
	x += chevW + 2f * density

	val selectedSegmentId = selectedInChain?.id?.raw
	val slashArgb = when {
		!isDeformerVis -> colors.textDisabled.toSkiaArgb()
		isSelected -> colors.selectionText.copy(alpha = 0.55f).toSkiaArgb()
		else -> colors.accent.toSkiaArgb()
	}
	val segCount = chain.deformers.size
	val segIds = Array(segCount) { chain.deformers[it].id.raw }
	val segLefts = FloatArray(segCount)
	val segRights = FloatArray(segCount)
	val textSizePx = 11f * density * fontScale

	for (idx in 0 until segCount) {
		if (x >= rightCursor - 2f) {
			segLefts[idx] = x
			segRights[idx] = x
			continue
		}
		val def = chain.deformers[idx]
		val segId = segIds[idx]
		val segSelected = segId == selectedSegmentId
		if (idx > 0) {
			x += primitives.paintText(canvas, " \\ ", x, midY, textSizePx, slashArgb, max(1f, rightCursor - x))
		}
		val segStartX = x
		val textArgb = when {
			!isDeformerVis -> colors.textDisabled.toSkiaArgb()
			segSelected -> colors.selectionText.toSkiaArgb()
			isSelected -> colors.selectionText.copy(alpha = 0.62f).toSkiaArgb()
			else -> colors.textPrimary.toSkiaArgb()
		}
		val iconArgb = when {
			!isDeformerVis -> colors.textDisabled.toSkiaArgb()
			segSelected -> colors.selectionText.toSkiaArgb()
			else -> {
				val awt = ComponentPalette.strong(segId)
				Color(awt.red, awt.green, awt.blue).toSkiaArgb()
			}
		}
		if (idx > 0 && x + 12f * density < rightCursor) {
			primitives.drawTypeIcon(canvas, x + 5f * density, midY, 10f * density, deformerIconKind(def), iconArgb, density)
			x += 12f * density
		}
		val query = if (searchFilter.isMatch(segId)) searchFilter.query else ""
		val hiArgb = (if (segSelected || isSelected) colors.selectionText else colors.accent).toSkiaArgb()
		x += primitives.paintText(canvas, def.name, x, midY, textSizePx, textArgb, max(1f, rightCursor - x), query, hiArgb, segSelected)
		segLefts[idx] = segStartX
		segRights[idx] = x
	}
	metrics.segmentIds = segIds
	metrics.segmentLefts = segLefts
	metrics.segmentRights = segRights
}

internal fun paintHierarchyBoneRow(
	canvas: SkiaCanvas,
	primitives: HierarchySkiaPrimitives,
	width: Float,
	height: Float,
	density: Float,
	fontScale: Float,
	colors: ToolColors,
	row: HierarchyFlatRow.BoneRow,
	state: PSD2LiveState,
	searchFilter: HierarchySearchFilter,
	treeDragState: TreeDragState,
	metrics: HierarchyRowHitMetrics,
) {
	val bone = row.bone
	val boneId = bone.id.raw
	val selected = state.selectedDeformerId == boneId
	val isDrop = treeDragState.isDragging && treeDragState.hoverTargetId == boneId
	val bg = when {
		isDrop -> colors.accent.copy(alpha = 0.28f)
		selected -> colors.accent.copy(alpha = 0.22f)
		else -> Color.Transparent
	}
	if (bg != Color.Transparent) {
		primitives.fillPaint.color = bg.toSkiaArgb()
		canvas.drawRect(SkiaRect.makeWH(width, height), primitives.fillPaint)
	}
	val midY = height * 0.5f
	var rightCursor = width - 6f * density
	rightCursor -= primitives.paintRightAlignedText(
		canvas, tr("canvas.hierarchy.boneBadge"), rightCursor, midY, 9f * density * fontScale,
		colors.textMuted.toSkiaArgb(), max(1f, width * 0.35f),
	) + 4f * density

	var x = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP) * density
	val iconArgb = (if (selected) colors.accent else colors.textPrimary).toSkiaArgb()
	primitives.drawTypeIcon(canvas, x + 6f * density, midY, TREE_ICON_SIZE_DP * density, HierarchyIconKind.BONE, iconArgb, density)
	x += (TREE_ICON_SIZE_DP + 4f) * density

	val chevW = TREE_CHEVRON_WIDTH_DP * density
	if (row.hasChildren) {
		metrics.chevronLeft = x
		metrics.chevronRight = x + chevW
		primitives.drawChevronIcon(canvas, x + chevW * 0.5f, midY, 7f * density, row.isExpanded, (if (selected) colors.accent else colors.textMuted).toSkiaArgb(), density)
	}
	x += chevW + 4f * density
	primitives.paintText(
		canvas, bone.name, x, midY, 11f * density * fontScale, iconArgb, max(1f, rightCursor - x),
		query = if (searchFilter.active) searchFilter.query else "", highlightArgb = colors.accent.toSkiaArgb(),
	)
}

internal fun paintHierarchyDrawableRow(
	canvas: SkiaCanvas,
	primitives: HierarchySkiaPrimitives,
	width: Float,
	height: Float,
	density: Float,
	fontScale: Float,
	colors: ToolColors,
	row: HierarchyFlatRow.DrawableRow,
	model: RigPreviewModel,
	state: PSD2LiveState,
	searchFilter: HierarchySearchFilter,
	skeletonOwnerByDrawableId: Map<String, Pair<String, String>>,
	treeDragState: TreeDragState,
	gpu: WindowGpu?,
	showDrawOrderNumbers: Boolean,
	onThumbBatchReady: () -> Unit,
	metrics: HierarchyRowHitMetrics,
	drawArtMeshIcon: (SkiaCanvas, Float, Float, Float, Float, Boolean, Float, Int, ToolColors, RigPreviewModel, Drawable, WindowGpu?, () -> Unit) -> Unit,
) {
	val fillPaint = primitives.fillPaint
	val strokePaint = primitives.strokePaint
	val drawable = row.drawable
	val isCopy = drawable.id.raw in model.rig.seeThroughCopies
	val ownLayerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw]
	val layerId = if (isCopy) null else ownLayerId
	val itemId = layerId ?: drawable.id.raw
	val isSelected = itemId == state.selectedLayerId || itemId in state.selectedLayerIds
	val visibilityLayerId = ownLayerId ?: model.rig.layerIdByDrawableId[drawable.id.raw]
	val isSelfVisible = visibilityLayerId == null || state.isLayerVisible(visibilityLayerId)
	val isEffectiveVisible = visibilityLayerId == null || visibilityLayerId in state.effectiveVisibleLayerIds
	val isRef = layerId != null && layerId in state.layout.referenceLayerIds
	val isPinned = isRef && layerId in state.layout.referencePins
	val isCurrentDragged = treeDragState.isDragging && treeDragState.draggedId == itemId
	val isClipDropTarget = treeDragState.isDragging &&
		treeDragState.hoverDropKind == TreeDropKind.CLIP_MASK &&
		treeDragState.hoverTargetId == drawable.id.raw
	val isBlockedTarget = treeDragState.isDragging && treeDragState.hoverBlockedTargetId == drawable.id.raw

	val bgColor = when {
		isBlockedTarget -> colors.error.copy(alpha = 0.16f)
		isClipDropTarget -> (if (treeDragState.hoverInvertMask) colors.warning else colors.accent).copy(alpha = 0.26f)
		isSelected -> colors.selection
		isCurrentDragged -> colors.panelElevated.copy(alpha = 0.45f)
		else -> Color.Transparent
	}
	if (bgColor != Color.Transparent) {
		fillPaint.color = bgColor.toSkiaArgb()
		canvas.drawRect(SkiaRect.makeWH(width, height), fillPaint)
	}
	if (isClipDropTarget || isBlockedTarget) {
		strokePaint.color = (if (isBlockedTarget) colors.error else if (treeDragState.hoverInvertMask) colors.warning else colors.accent).toSkiaArgb()
		strokePaint.strokeWidth = 1.2f * density
		canvas.drawRect(SkiaRect.makeXYWH(0.6f * density, 0.6f * density, width - 1.2f * density, height - 1.2f * density), strokePaint)
	}

	primitives.paintGuideLines(
		canvas, height, density, row.depth, row.isLastChild,
		row.ancestorHasNextSibling, row.ancestorPathActive, row.hasSelectedSiblingBelow,
		isOnSelectedPath = isSelected, isSelected = isSelected,
		isExpandedWithChildren = false, isAncestorOfSelected = false, colors = colors,
	)

	val midY = height * 0.5f
	var rightCursor = width - 6f * density
	val eyeSize = 16f * density
	if (layerId != null) {
		val eyeLeft = rightCursor - eyeSize
		metrics.eyeLeft = eyeLeft
		metrics.eyeRight = rightCursor
		val eyeTint = if (isSelfVisible) {
			if (!isEffectiveVisible) colors.textDisabled else if (isSelected) colors.selectionText else colors.textMuted
		} else colors.textDisabled.copy(alpha = 0.5f)
		primitives.drawEyeIcon(canvas, eyeLeft + eyeSize * 0.5f, midY, 12f * density, isSelfVisible, eyeTint.toSkiaArgb(), density)
		rightCursor = eyeLeft - 4f * density
	} else if (showDrawOrderNumbers && !isRef) {
		rightCursor -= eyeSize + 4f * density
	}

	if (showDrawOrderNumbers && !isRef) {
		val orderText = drawableOrderText(drawable, ownLayerId, state)
		val isOrderOverridden = (layerId != null && layerId in state.drawOrderOverrides) || drawable.id.raw in state.drawOrderOverrides
		val orderArgb = when {
			!isEffectiveVisible -> colors.textDisabled.toSkiaArgb()
			isSelected -> colors.selectionText.copy(alpha = if (isOrderOverridden) 1f else 0.78f).toSkiaArgb()
			isOrderOverridden -> colors.accent.toSkiaArgb()
			else -> colors.textMuted.toSkiaArgb()
		}
		val ow = primitives.paintRightAlignedText(canvas, orderText, rightCursor, midY, 9.5f * density * fontScale, orderArgb, max(1f, width * 0.25f))
		metrics.drawOrderLeft = rightCursor - ow
		metrics.drawOrderRight = rightCursor
		rightCursor = metrics.drawOrderLeft - 4f * density
	}

	if (isPinned) {
		val pinSize = 11f * density
		primitives.drawPinIcon(canvas, rightCursor - pinSize * 0.5f, midY, pinSize, (if (isSelected) colors.selectionText else colors.accent).toSkiaArgb(), density)
		rightCursor -= pinSize + 4f * density
	}

	val owner = skeletonOwnerByDrawableId[drawable.id.raw]
	if (owner != null) {
		val maxW = min(80f * density, max(1f, rightCursor * 0.35f))
		val drawnW = primitives.paintRightAlignedText(
			canvas, owner.second, rightCursor - 3f * density, midY, 10f * density * fontScale,
			colors.accent.toSkiaArgb(), maxW, clampToMaxWidth = true,
		)
		val left = rightCursor - (drawnW + 6f * density)
		metrics.skeletonLeft = left
		metrics.skeletonRight = rightCursor
		metrics.skeletonOwnerId = owner.first
		rightCursor = left - 2f * density
	}

	val startX = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP) * density
	val layerDotAwt = if (layerId != null) ComponentPalette.strong(layerId) else java.awt.Color.GRAY
	val fallbackArgb = Color(layerDotAwt.red, layerDotAwt.green, layerDotAwt.blue).toSkiaArgb()
	if (isRef) {
		primitives.drawReferenceIcon(canvas, startX + 7f * density, midY, 12f * density, (if (isSelected) colors.selectionText else colors.accent).toSkiaArgb(), density)
	} else {
		drawArtMeshIcon(
			canvas, startX, midY - 7f * density, 14f * density, density, isSelected,
			if (isEffectiveVisible) 1f else 0.45f, fallbackArgb, colors, model, drawable, gpu, onThumbBatchReady,
		)
	}
	val textX = startX + 27f * density
	val nameArgb = when {
		!isEffectiveVisible -> colors.textDisabled.toSkiaArgb()
		isSelected -> colors.selectionText.toSkiaArgb()
		else -> colors.textPrimary.toSkiaArgb()
	}
	val query = if (searchFilter.isMatch(drawable.id.raw)) searchFilter.query else ""
	primitives.paintText(canvas, drawable.name, textX, midY, 11f * density * fontScale, nameArgb, max(1f, rightCursor - textX), query, (if (isSelected) colors.selectionText else colors.accent).toSkiaArgb())
}

internal fun paintHierarchySurfaceSliceRow(
	canvas: SkiaCanvas,
	primitives: HierarchySkiaPrimitives,
	width: Float,
	height: Float,
	density: Float,
	fontScale: Float,
	colors: ToolColors,
	item: HierarchyDisplayRow.SurfaceSliceItem,
) {
	val midY = height * 0.5f
	var rightCursor = width - 6f * density
	rightCursor -= primitives.paintRightAlignedText(
		canvas, "${tr("canvas.hierarchy.sliceBadge")} #${item.drawOrder.roundToInt()}",
		rightCursor, midY, 9f * density * fontScale, colors.textMuted.toSkiaArgb(), max(1f, width * 0.4f),
	) + 5f * density
	val x = (TREE_BASE_PADDING_DP + item.depth * TREE_INDENT_STEP_DP) * density
	primitives.drawTypeIcon(canvas, x + 6f * density, midY, TREE_ICON_SIZE_DP * density, HierarchyIconKind.SURFACE_SLICE, colors.textMuted.toSkiaArgb(), density)
	val textX = x + (TREE_ICON_SIZE_DP + 5f) * density
	primitives.paintText(canvas, item.name, textX, midY, 10.5f * density * fontScale, colors.textMuted.toSkiaArgb(), max(1f, rightCursor - textX))
}
