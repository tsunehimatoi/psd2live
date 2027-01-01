/** Hierarchy drag-and-drop state machine, type icon helper, and floating drag preview popup. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.ui.components.ArtMeshIcon
import io.github.psd2live.ui.components.IconBone
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconWarpDeformer
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlin.math.roundToInt

@Composable
internal fun HierarchyTypeIcon(
	kind: HierarchyIconKind,
	tint: Color,
	modifier: Modifier = Modifier.size(TREE_ICON_SIZE_DP.dp),
) {
	when (kind) {
		HierarchyIconKind.WARP -> IconWarpDeformer(tint = tint, modifier = modifier)
		HierarchyIconKind.ROTATION -> IconRotationDeformer(modifier = modifier, tint = tint)
		HierarchyIconKind.BONE -> IconBone(tint = tint, modifier = modifier)
		HierarchyIconKind.SURFACE_SLICE -> IconDepthSplit(tint = tint, modifier = modifier)
	}
}

internal enum class TreeDropKind { REPARENT, CLIP_MASK, INSERT_ABOVE, INSERT_BELOW }

internal class TreeDragState {
	var draggedItem by mutableStateOf<ItemLayoutInfo?>(null)
	var hoverTargetId by mutableStateOf<String?>(null)
	var hoverDropKind by mutableStateOf(TreeDropKind.REPARENT)
	var hoverInvertMask by mutableStateOf(false)
	var hoverBlockedReason by mutableStateOf<String?>(null)
	var hoverBlockedTargetId by mutableStateOf<String?>(null)
	var hoverInsertLineY by mutableStateOf<Float?>(null)
	var hoverInsertDepth by mutableStateOf(0)
	var hoverSiblingParentId by mutableStateOf<String?>(null)
	var isDragging by mutableStateOf(false)
	var isPressed by mutableStateOf(false)
	var pressPos by mutableStateOf(Offset.Zero)
	var currentMousePos by mutableStateOf(Offset.Zero)

	val draggedId: String? get() = draggedItem?.id

	fun onPress(item: ItemLayoutInfo, pos: Offset) {
		this.draggedItem = item
		this.pressPos = pos
		this.currentMousePos = pos
		this.hoverTargetId = null
		this.hoverDropKind = TreeDropKind.REPARENT
		this.hoverInvertMask = false
		this.hoverBlockedReason = null
		this.hoverBlockedTargetId = null
		this.hoverInsertLineY = null
		this.hoverInsertDepth = 0
		this.hoverSiblingParentId = null
		this.isDragging = false
		this.isPressed = true
	}

	fun onMove(
		pos: Offset,
		itemBounds: Collection<ItemLayoutInfo>,
		deformers: List<Deformer>,
		parentOverrides: Map<String, String?>,
		relations: HierarchyRelationIndex = HierarchyRelationIndex.Empty,
		altPressed: Boolean = false,
		canClipTarget: (String) -> Boolean = { true },
		modifierOwnership: HierarchyModifierOwnership = HierarchyModifierOwnership.Empty,
		rowDepthByObjectId: Map<String, Int> = emptyMap(),
	) {
		if (!isPressed) return
		this.currentMousePos = pos
		if (!isDragging && (pos - pressPos).getDistance() > 4f) {
			isDragging = true
		}
		if (isDragging && draggedItem != null) {
			val dItem = draggedItem!!
			// Hit-test against all visible rows
			val hit = itemBounds.hierarchyRowAt(pos.y, includeRoot = true)
			hoverBlockedReason = null
			hoverBlockedTargetId = null
			hoverInsertLineY = null
			hoverInsertDepth = 0
			hoverSiblingParentId = null

			// If the dragged item itself is synthesized by an active modifier, block immediately with a clear reason.
			val draggedOwner = if (dItem.isDeformer) {
				modifierOwnership.ownerOfDeformer(dItem.id) ?: modifierOwnership.ownerOfDeformer(dItem.targetId)
			} else {
				modifierOwnership.ownerOfMesh(dItem.objectId)
			}
			if (draggedOwner != null) {
				hoverTargetId = null
				hoverDropKind = TreeDropKind.REPARENT
				hoverInvertMask = false
				hoverBlockedReason = tr("canvas.hierarchy.dropBlockedModifier", draggedOwner.displayName)
				return
			}

			if (hit != null) {
				if (hit.id == "ROOT") {
					if (dItem.currentParentId == null) {
						hoverTargetId = null
						hoverDropKind = TreeDropKind.REPARENT
						hoverBlockedReason = tr("canvas.hierarchy.dropAlreadyHere", tr("canvas.hierarchy.root"))
					} else {
						hoverTargetId = "ROOT"
						hoverDropKind = TreeDropKind.REPARENT
					}
					hoverInvertMask = false
				} else if (hit.isDeformer) {
					val targetOwner = modifierOwnership.ownerOfDeformer(hit.targetId)
					if (targetOwner != null) {
						hoverTargetId = null
						hoverBlockedTargetId = hit.targetId
						hoverBlockedReason = tr("canvas.hierarchy.dropBlockedModifier", targetOwner.displayName)
					} else if (dItem.isDeformer && (hit.targetId == dItem.id || isDescendantOf(hit.targetId, dItem.id, deformers, parentOverrides))) {
						hoverTargetId = null
						hoverBlockedTargetId = hit.targetId
						hoverBlockedReason = tr("canvas.hierarchy.dropBlockedCycle")
					} else if (dItem.currentParentId == hit.targetId) {
						hoverTargetId = null
						hoverBlockedReason = tr("canvas.hierarchy.dropAlreadyHere", hit.name)
					} else {
						hoverTargetId = hit.targetId
					}
					hoverDropKind = TreeDropKind.REPARENT
					hoverInvertMask = false
				} else {
					val targetMeshOwner = modifierOwnership.ownerOfMesh(hit.objectId)
					if (targetMeshOwner != null) {
						hoverTargetId = null
						hoverBlockedTargetId = hit.objectId
						hoverBlockedReason = tr("canvas.hierarchy.dropBlockedModifier", targetMeshOwner.displayName)
						hoverDropKind = TreeDropKind.REPARENT
						hoverInvertMask = false
						return
					}
					val rowH = (hit.bottom - hit.top).coerceAtLeast(1f)
					val frac = ((pos.y - hit.top) / rowH).coerceIn(0f, 1f)
					val targetParent = hit.currentParentId
					val targetParentOwner = targetParent?.let { modifierOwnership.ownerOfDeformer(it) }
					val depth = rowDepthByObjectId[hit.objectId] ?: 0
					if (dItem.isDeformer) {
						// Dropping a deformer between two meshes reparents it into that mesh's parent deformer
						if (targetParentOwner != null) {
							hoverTargetId = null
							hoverBlockedTargetId = hit.objectId
							hoverBlockedReason = tr("canvas.hierarchy.dropBlockedModifier", targetParentOwner.displayName)
							hoverDropKind = TreeDropKind.REPARENT
						} else if (targetParent != null && (targetParent == dItem.id || isDescendantOf(targetParent, dItem.id, deformers, parentOverrides))) {
							hoverTargetId = null
							hoverBlockedTargetId = hit.objectId
							hoverBlockedReason = tr("canvas.hierarchy.dropBlockedCycle")
							hoverDropKind = TreeDropKind.REPARENT
						} else if (dItem.currentParentId == targetParent) {
							hoverTargetId = null
							val pName = targetParent?.let { id -> deformers.firstOrNull { it.id.raw == id }?.name ?: id } ?: tr("canvas.hierarchy.root")
							hoverBlockedReason = tr("canvas.hierarchy.dropAlreadyHere", pName)
							hoverDropKind = TreeDropKind.REPARENT
						} else {
							val above = frac < 0.5f
							hoverTargetId = hit.objectId
							hoverDropKind = if (above) TreeDropKind.INSERT_ABOVE else TreeDropKind.INSERT_BELOW
							hoverInsertLineY = if (above) hit.top else hit.bottom
							hoverInsertDepth = depth
							hoverSiblingParentId = targetParent
						}
						hoverInvertMask = false
					} else if (frac < 0.30f || frac > 0.70f) {
						// Top / bottom 30% of a mesh row: insert between meshes as sibling / reorder draw order
						if (hit.objectId == dItem.objectId) {
							hoverTargetId = null
							hoverDropKind = TreeDropKind.REPARENT
							hoverInvertMask = false
						} else if (dItem.currentParentId != targetParent && targetParentOwner != null) {
							hoverTargetId = null
							hoverBlockedTargetId = hit.objectId
							hoverBlockedReason = tr("canvas.hierarchy.dropBlockedModifier", targetParentOwner.displayName)
							hoverDropKind = TreeDropKind.REPARENT
							hoverInvertMask = false
						} else {
							val above = frac < 0.5f
							hoverTargetId = hit.objectId
							hoverDropKind = if (above) TreeDropKind.INSERT_ABOVE else TreeDropKind.INSERT_BELOW
							hoverInsertLineY = if (above) hit.top else hit.bottom
							hoverInsertDepth = depth
							hoverSiblingParentId = targetParent
							hoverInvertMask = false
						}
					} else if (hit.objectId != dItem.objectId && canClipTarget(hit.objectId)) {
						// Middle 40% of a mesh row: clip / invert-mask onto this mesh
						if (relations.wouldCreateMaskCycle(dItem.objectId, hit.objectId)) {
							hoverTargetId = null
							hoverBlockedTargetId = hit.objectId
							hoverDropKind = TreeDropKind.CLIP_MASK
							hoverBlockedReason = tr("canvas.hierarchy.maskDropCycle")
						} else {
							hoverTargetId = hit.objectId
							hoverDropKind = TreeDropKind.CLIP_MASK
							hoverInvertMask = altPressed
						}
					} else {
						hoverTargetId = null
						hoverDropKind = TreeDropKind.REPARENT
						hoverInvertMask = false
					}
				}
			} else {
				// If not over any item: check if below all items
				val maxBottom = itemBounds.filter { it.isAttached() }.maxOfOrNull { it.bottom } ?: 0f
				if (pos.y > maxBottom || pos.y < 35f) {
					if (dItem.currentParentId == null) {
						hoverTargetId = null
						hoverBlockedReason = tr("canvas.hierarchy.dropAlreadyHere", tr("canvas.hierarchy.root"))
					} else {
						hoverTargetId = "ROOT"
					}
					hoverDropKind = TreeDropKind.REPARENT
					hoverInvertMask = false
				} else {
					hoverTargetId = null
					hoverDropKind = TreeDropKind.REPARENT
					hoverInvertMask = false
				}
			}
		}
	}

	fun onRelease(
		viewModel: PSD2LiveViewModel,
		onClipDrop: (dragged: ItemLayoutInfo, maskDrawableId: String, invert: Boolean, dropPos: Offset) -> Unit = { _, _, _, _ -> },
		onInsertSibling: (dragged: ItemLayoutInfo, targetDrawableId: String, targetParentId: String?, above: Boolean) -> Unit = { _, _, _, _ -> },
		onSelectItem: (ItemLayoutInfo) -> Unit,
	) {
		val item = draggedItem
		val target = hoverTargetId
		val kind = hoverDropKind
		val invert = hoverInvertMask
		val siblingParent = hoverSiblingParentId
		val dropPos = currentMousePos
		val wasDragging = isDragging

		if (wasDragging && item != null && target != null) {
			when (kind) {
				TreeDropKind.CLIP_MASK -> onClipDrop(item, target, invert, dropPos)
				TreeDropKind.INSERT_ABOVE -> onInsertSibling(item, target, siblingParent, true)
				TreeDropKind.INSERT_BELOW -> onInsertSibling(item, target, siblingParent, false)
				TreeDropKind.REPARENT -> {
					val newParent = if (target == "ROOT") null else target
					if (newParent != item.currentParentId) {
						viewModel.reparentItem(item.objectId, newParent)
					}
				}
			}
		} else if (!wasDragging && item != null) {
			onSelectItem(item)
		}
		clear()
	}

	fun clear() {
		draggedItem = null
		hoverTargetId = null
		hoverDropKind = TreeDropKind.REPARENT
		hoverInvertMask = false
		hoverBlockedReason = null
		hoverBlockedTargetId = null
		hoverInsertLineY = null
		hoverInsertDepth = 0
		hoverSiblingParentId = null
		isDragging = false
		isPressed = false
		pressPos = Offset.Zero
		currentMousePos = Offset.Zero
	}
}

/** Floating drag preview avatar in a non-focusable popup so it is never clipped by the panel edge. */
@Composable
internal fun HierarchyDragPreviewPopup(
	treeDragState: TreeDragState,
	model: RigPreviewModel,
	deformers: List<Deformer>,
	deformerNameById: Map<String, String>,
	relations: HierarchyRelationIndex,
) {
	val dragItem = treeDragState.draggedItem ?: return
	if (!treeDragState.isDragging) return
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current

	val hoverTarget = treeDragState.hoverTargetId
	val isClipDrop = treeDragState.hoverDropKind == TreeDropKind.CLIP_MASK
	val isInsertDrop = treeDragState.hoverDropKind == TreeDropKind.INSERT_ABOVE ||
		treeDragState.hoverDropKind == TreeDropKind.INSERT_BELOW
	val hoverLabel = when {
		treeDragState.hoverBlockedReason != null -> "⊘ ${treeDragState.hoverBlockedReason}"
		hoverTarget == null -> "⊘"
		hoverTarget == "ROOT" -> tr("canvas.hierarchy.dropMoveInto", tr("canvas.hierarchy.root"))
		isClipDrop -> {
			val targetName = relations.nameOf(hoverTarget)
			if (treeDragState.hoverInvertMask) tr("canvas.hierarchy.maskDropPreviewInvert", targetName)
			else tr("canvas.hierarchy.maskDropPreviewClip", targetName)
		}
		isInsertDrop -> {
			val siblingParent = treeDragState.hoverSiblingParentId
			if (dragItem.currentParentId != siblingParent) {
				val parentName = siblingParent?.let { deformerNameById[it] ?: it } ?: tr("canvas.hierarchy.root")
				tr("canvas.hierarchy.dropInsertSibling", parentName)
			} else {
				val targetName = relations.nameOf(hoverTarget)
				if (treeDragState.hoverDropKind == TreeDropKind.INSERT_ABOVE) {
					tr("canvas.hierarchy.dropReorderAbove", targetName)
				} else {
					tr("canvas.hierarchy.dropReorderBelow", targetName)
				}
			}
		}
		else -> {
			val targetName = deformers.find { it.id.raw == hoverTarget }?.name ?: hoverTarget
			tr("canvas.hierarchy.dropMoveInto", targetName)
		}
	}
	val isValid = hoverTarget != null
	val previewTint = when {
		!isValid -> colors.error
		isClipDrop && treeDragState.hoverInvertMask -> colors.warning
		else -> colors.accent
	}
	val mousePos = treeDragState.currentMousePos
	val dragPopupProvider = remember(mousePos, density) {
		object : PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: IntRect,
				windowSize: IntSize,
				layoutDirection: LayoutDirection,
				popupContentSize: IntSize,
			): IntOffset {
				val margin = with(density) { 8.dp.roundToPx() }
				val offsetPx = with(density) { 14.dp.roundToPx() }
				val rawX = anchorBounds.left + mousePos.x.roundToInt() + offsetPx
				val rawY = anchorBounds.top + mousePos.y.roundToInt() + offsetPx
				val maxX = (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin)
				val maxY = (windowSize.height - popupContentSize.height - margin).coerceAtLeast(margin)
				val x = if (rawX <= maxX) rawX.coerceAtLeast(margin)
				else (anchorBounds.left + mousePos.x.roundToInt() - popupContentSize.width - offsetPx).coerceIn(margin, maxX)
				val y = rawY.coerceIn(margin, maxY)
				return IntOffset(x, y)
			}
		}
	}

	Popup(
		popupPositionProvider = dragPopupProvider,
		properties = PopupProperties(focusable = false),
	) {
		Box(
			modifier = Modifier
				.background(colors.panelElevated, RoundedCornerShape(4.dp))
				.border(
					BorderStroke(1.dp, if (isValid) previewTint else colors.error.copy(alpha = 0.85f)),
					RoundedCornerShape(4.dp),
				)
				.padding(horizontal = 8.dp, vertical = 4.dp),
		) {
			Row(
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				if (isClipDrop && isValid) {
					if (treeDragState.hoverInvertMask) IconInvertMask(Modifier.size(11.dp), colors.warning)
					else IconClipMask(Modifier.size(11.dp), colors.accent)
				} else if (dragItem.isDeformer) {
					val def = deformers.find { it.id.raw == dragItem.targetId }
						?: deformers.find { it.id.raw == dragItem.id }
					val dragKind = def?.let { deformerIconKind(it) } ?: HierarchyIconKind.WARP
					HierarchyTypeIcon(
						kind = dragKind,
						tint = if (isValid) colors.accent else colors.error,
						modifier = Modifier.size(11.dp),
					)
				} else {
					ArtMeshIcon(
						model = model,
						drawableId = dragItem.objectId,
						size = 14.dp,
						fallbackTint = colors.textPrimary,
					)
				}
				Text(
					text = dragItem.name,
					style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
					color = colors.textPrimary,
					maxLines = 1,
				)
				Text(
					text = hoverLabel,
					style = typography.caption.copy(
						fontSize = 10.sp,
						fontWeight = FontWeight.Bold,
					),
					color = previewTint,
					maxLines = 1,
				)
			}
		}
	}
}
