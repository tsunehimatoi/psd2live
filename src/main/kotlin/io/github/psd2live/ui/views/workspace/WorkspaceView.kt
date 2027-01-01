/** Dockable hierarchy tree view, search/filtering, drag-and-drop reparenting, and draw-order ruler. */
package io.github.psd2live.ui.views

import io.github.psd2live.ui.components.CompactButton

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlin.math.roundToInt
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.ui.state.FileDropIntent
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.ReferenceTarget
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.TreeDropMark
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import io.github.psd2live.render.FrameInputBatcher
import androidx.compose.ui.input.pointer.pointerHoverIcon
import java.awt.Cursor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.components.IconBone
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconWarpDeformer
import io.github.psd2live.ui.components.DrawOrderRuler
import io.github.psd2live.ui.components.PanelHoverCallout
import io.github.psd2live.ui.components.ArtMeshIcon
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.rig.model.Deformer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput

@Composable
internal fun DockHierarchyView(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	canvasMode: CanvasMode,
	onRequestOpenDeformPaths: ((String) -> Unit)? = null,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	val model = state.previewModel

	val hierarchyHoverPreview = remember(model) { mutableStateOf<HierarchyHoverPreview?>(null) }
	var rowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	var splitterCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

	Box(modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().onGloballyPositioned { rowCoords = it }) {
					if (model == null) {
						Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
							Text(
								text = tr("canvas.hierarchy.empty"),
								style = typography.caption.copy(fontSize = 11.sp),
								color = colors.textMuted,
								modifier = Modifier.padding(12.dp),
							)
						}
					} else {
						CompositionLocalProvider(LocalHierarchyHoverPreview provides hierarchyHoverPreview) {
						HierarchyTreeList(
							model = model,
							state = state,
							viewModel = viewModel,
							onRequestOpenDeformPaths = onRequestOpenDeformPaths,
							onRequestCreate = onRequestCreate,
						)
						}
					}
        }

		// Unified outside callout with directional arrow for both ArtMesh rows and relation traces
		if (model != null) {
			hierarchyHoverPreview.value?.let { hover ->
				val panel = rowCoords?.takeIf { it.isAttached }
				if (panel != null) {
					val anchorY = hover.centerYInRoot - panel.positionInRoot().y
					PanelHoverCallout(anchorYInAnchor = anchorY) {
						when (hover) {
							is HierarchyHoverPreview.Mesh -> HierarchyMeshPreviewContent(model, hover.drawableId)
							is HierarchyHoverPreview.Relation -> HierarchyRelationHoverPreview(model, hover.hover, hover.relations)
						}
					}
				}
			}
		}

	}
}

internal const val TREE_ROW_HEIGHT_DP = 20
internal const val TREE_INDENT_STEP_DP = 14
internal const val TREE_BASE_PADDING_DP = 4
/** Horizontal center of the type icon: 1.dp leading spacer + half of [TREE_ICON_SIZE_DP]. */
internal const val TREE_DOT_OFFSET_DP = 7
internal const val TREE_ICON_SIZE_DP = 12
internal const val TREE_CHEVRON_WIDTH_DP = 10

internal enum class HierarchyIconKind { WARP, ROTATION, BONE, SURFACE_SLICE }

@Composable
private fun HierarchyTypeIcon(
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

internal fun deformerIconKind(deformer: Deformer): HierarchyIconKind =
	if (deformer is Deformer.Warp) HierarchyIconKind.WARP else HierarchyIconKind.ROTATION

internal data class CompactedDeformerChain(
	val deformers: List<Deformer>,
) {
	val head: Deformer get() = deformers.first()
	val tail: Deformer get() = deformers.last()
	val displayName: String get() = deformers.joinToString("\\") { it.name }
}

/** Effective parent after applying workspace reparent overrides (`null` = root). */
internal fun effectiveParent(id: String, defaultParent: String?, overrides: Map<String, String?>): String? =
	if (overrides.containsKey(id)) overrides[id] else defaultParent

/**
 * Precomputed hierarchy search filter.
 * - [query]: trimmed search text used for substring highlighting
 * - [matchedIds]: name matches
 * - [visibleIds]: matches + ancestors (path) + descendants of matches (context under a hit)
 * - [expandIds]: nodes that must be expanded so matches remain reachable
 */
internal data class HierarchySearchFilter(
	val active: Boolean,
	val query: String,
	val matchedIds: Set<String>,
	val visibleIds: Set<String>,
	val expandIds: Set<String>,
) {
	fun isVisible(id: String): Boolean = !active || id in visibleIds
	fun isMatch(id: String): Boolean = active && id in matchedIds
	fun isChainVisible(chain: CompactedDeformerChain): Boolean =
		!active || chain.deformers.any { it.id.raw in visibleIds }

	companion object {
		val Inactive = HierarchySearchFilter(
			active = false,
			query = "",
			matchedIds = emptySet(),
			visibleIds = emptySet(),
			expandIds = emptySet(),
		)
	}
}

private fun buildHierarchyChildrenMaps(
	deformers: List<Deformer>,
	drawables: List<io.github.psd2live.rig.model.Drawable>,
	overrides: Map<String, String?>,
): Pair<Map<String?, List<Deformer>>, Map<String?, List<io.github.psd2live.rig.model.Drawable>>> {
	val deformerChildren = deformers.groupBy { d ->
		effectiveParent(d.id.raw, d.parent?.raw, overrides)
	}
	val drawableChildren = drawables.groupBy { d ->
		effectiveParent(d.id.raw, d.parentDeformerId?.raw, overrides)
	}
	return deformerChildren to drawableChildren
}

private fun buildHierarchySearchFilter(
	queryRaw: String,
	deformers: List<Deformer>,
	drawables: List<io.github.psd2live.rig.model.Drawable>,
	deformerChildren: Map<String?, List<Deformer>>,
	drawableChildren: Map<String?, List<io.github.psd2live.rig.model.Drawable>>,
	overrides: Map<String, String?>,
	bones: List<io.github.psd2live.rig.model.Bone> = emptyList(),
	boneChildren: Map<String?, List<io.github.psd2live.rig.model.Bone>> = emptyMap(),
): HierarchySearchFilter {
	val query = queryRaw.trim()
	if (query.isEmpty()) return HierarchySearchFilter.Inactive

	val deformerById = deformers.associateBy { it.id.raw }
	val drawableById = drawables.associateBy { it.id.raw }
	val boneById = bones.associateBy { it.id.raw }

	val matched = linkedSetOf<String>()
	for (d in deformers) {
		if (d.name.contains(query, ignoreCase = true)) matched += d.id.raw
	}
	for (b in bones) {
		if (b.name.contains(query, ignoreCase = true)) matched += b.id.raw
	}
	for (d in drawables) {
		if (d.name.contains(query, ignoreCase = true)) matched += d.id.raw
	}
	if (matched.isEmpty()) {
		return HierarchySearchFilter(
			active = true,
			query = query,
			matchedIds = emptySet(),
			visibleIds = emptySet(),
			expandIds = emptySet(),
		)
	}

	fun parentOf(id: String): String? {
		deformerById[id]?.let { return effectiveParent(id, it.parent?.raw, overrides) }
		boneById[id]?.let { return it.parent }
		drawableById[id]?.let { return effectiveParent(id, it.parentDeformerId?.raw, overrides) }
		return null
	}

	val visible = matched.toMutableSet()
	val expand = linkedSetOf<String>()

	for (id in matched) {
		var parent = parentOf(id)
		val seen = mutableSetOf<String>()
		while (parent != null && seen.add(parent)) {
			visible += parent
			expand += parent
			parent = parentOf(parent)
		}
	}

	fun addDescendants(id: String) {
		for (child in deformerChildren[id].orEmpty()) {
			val childId = child.id.raw
			if (visible.add(childId)) addDescendants(childId)
		}
		for (child in boneChildren[id].orEmpty()) {
			val childId = child.id.raw
			if (visible.add(childId)) addDescendants(childId)
		}
		for (child in drawableChildren[id].orEmpty()) {
			visible += child.id.raw
		}
	}

	for (id in matched) {
		if (id in deformerById || id in boneById) {
			val hasKids = deformerChildren[id].orEmpty().isNotEmpty() ||
				boneChildren[id].orEmpty().isNotEmpty() ||
				drawableChildren[id].orEmpty().isNotEmpty()
			if (hasKids) expand += id
			addDescendants(id)
		}
	}

	return HierarchySearchFilter(
		active = true,
		query = query,
		matchedIds = matched,
		visibleIds = visible,
		expandIds = expand,
	)
}

internal fun resolveCompactedChain(
	start: Deformer,
	deformerChildrenMap: Map<String?, List<Deformer>>,
	drawableChildrenMap: Map<String?, List<io.github.psd2live.rig.model.Drawable>>,
	boneChildrenMap: Map<String?, List<io.github.psd2live.rig.model.Bone>> = emptyMap(),
	compact: Boolean = true,
): CompactedDeformerChain {
	if (!compact) return CompactedDeformerChain(listOf(start))
	val list = mutableListOf(start)
	var current = start
	while (true) {
		val cDefs = deformerChildrenMap[current.id.raw].orEmpty()
		val cDraws = drawableChildrenMap[current.id.raw].orEmpty()
		val cBones = boneChildrenMap[current.id.raw].orEmpty()
		if (cDefs.size == 1 && cDraws.isEmpty() && cBones.isEmpty()) {
			val next = cDefs.first()
			list.add(next)
			current = next
		} else {
			break
		}
	}
	return CompactedDeformerChain(list)
}

/** Computes inverted mesh-layer selection within [orderedLayerIds]. */
internal fun invertHierarchyLayerSelection(
	orderedLayerIds: List<String>,
	currentSelectedIds: Set<String>,
): List<String> = orderedLayerIds.filter { it !in currentSelectedIds }

/** Steps to the previous (-1) or next (+1) item in [orderedIds] relative to [currentId]. */
internal fun stepHierarchyOrderedId(
	orderedIds: List<String>,
	currentId: String?,
	delta: Int,
): String? {
	if (orderedIds.isEmpty() || delta == 0) return null
	val idx = if (currentId == null) -1 else orderedIds.indexOf(currentId)
	val targetIdx = when {
		idx < 0 -> if (delta > 0) 0 else orderedIds.lastIndex
		else -> (idx + delta).coerceIn(0, orderedIds.lastIndex)
	}
	return orderedIds[targetIdx]
}

private fun isDescendantOf(deformerId: String, potentialAncestorId: String, deformers: List<Deformer>, parentOverrides: Map<String, String?>): Boolean {
	var current: String? = deformerId
	val deformerById = deformers.associateBy { it.id.raw }
	val visited = mutableSetOf<String>()
	while (current != null) {
		if (current == potentialAncestorId) return true
		if (!visited.add(current)) break
		current = parentOverrides[current] ?: deformerById[current]?.parent?.raw
	}
	return false
}

internal data class ItemLayoutInfo(
	val id: String,
	val targetId: String,
	/** Specific item to select on click (compact-chain segment or layer). */
	val selectId: String,
	val name: String,
	val isDeformer: Boolean,
	val currentParentId: String?,
	val top: Float,
	val bottom: Float,
	/** The rig object a drag reparents: a mesh row's drawable, whose ID can differ from its layer's. */
	val objectId: String = id,
	val isAttached: () -> Boolean = { true },
)

internal fun Collection<ItemLayoutInfo>.hierarchyRowAt(y: Float, includeRoot: Boolean = false): ItemLayoutInfo? =
	firstOrNull { (includeRoot || it.id != "ROOT") && y >= it.top && y < it.bottom && it.isAttached() }

internal fun selectHierarchyItem(viewModel: PSD2LiveViewModel, state: PSD2LiveState, item: ItemLayoutInfo,
                                 orderedLayers: List<String>, additive: Boolean, subtractive: Boolean, toggle: Boolean) {
    if (item.isDeformer) {
        if (additive || subtractive || toggle) return
        viewModel.selectDeformer(item.selectId.takeUnless { state.selectedDeformerId == it })
    } else when {
        subtractive -> viewModel.selectLayer(item.selectId, subtractive = true)
        additive -> viewModel.selectLayerRange(orderedLayers, item.selectId)
        toggle -> viewModel.toggleLayerSelection(item.selectId)
        state.selectedLayerId == item.selectId && state.selectedLayerIds.size <= 1 -> viewModel.selectLayer(null)
        else -> viewModel.selectLayer(item.selectId)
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

internal sealed class HierarchyFlatRow {
	abstract val rowKey: String

	data class DeformerRow(
		override val rowKey: String,
		val chain: CompactedDeformerChain,
		val depth: Int,
		val isLastChild: Boolean,
		val ancestorHasNextSibling: List<Boolean>,
		val ancestorPathActive: List<Boolean>,
		val hasSelectedSiblingBelow: Boolean,
		val isExpanded: Boolean,
		val hasChildren: Boolean,
	) : HierarchyFlatRow()

	data class BoneRow(
		override val rowKey: String,
		val bone: io.github.psd2live.rig.model.Bone,
		val depth: Int,
		val isExpanded: Boolean,
		val hasChildren: Boolean,
	) : HierarchyFlatRow()

	data class DrawableRow(
		override val rowKey: String,
		val drawable: io.github.psd2live.rig.model.Drawable,
		val depth: Int,
		val isLastChild: Boolean,
		val ancestorHasNextSibling: List<Boolean>,
		val ancestorPathActive: List<Boolean>,
		val hasSelectedSiblingBelow: Boolean,
	) : HierarchyFlatRow()
}

internal data class HierarchyBoneRowSummary(
	val boneId: String,
	val depth: Int,
	val hasChildren: Boolean,
)

internal fun indexBoneChildrenByParent(
	bones: List<io.github.psd2live.rig.model.Bone>,
	knownDeformerIds: Set<String>,
): Map<String?, List<io.github.psd2live.rig.model.Bone>> {
	if (bones.isEmpty()) return emptyMap()
	val knownBoneIds = bones.mapTo(HashSet()) { it.id.raw }
	val map = LinkedHashMap<String?, MutableList<io.github.psd2live.rig.model.Bone>>()
	for (bone in bones) {
		val parentKey = bone.parent?.takeIf { it != bone.id.raw && (it in knownDeformerIds || it in knownBoneIds) }
		map.getOrPut(parentKey) { ArrayList() }.add(bone)
	}
	return map
}

internal fun flattenBoneSubtree(
	roots: List<io.github.psd2live.rig.model.Bone>,
	boneChildrenMap: Map<String?, List<io.github.psd2live.rig.model.Bone>>,
	expandedMap: Map<String, Boolean>,
	baseDepth: Int,
	isVisible: (String) -> Boolean = { true },
	visitedBones: MutableSet<String> = HashSet(),
): List<HierarchyBoneRowSummary> {
	val out = ArrayList<HierarchyBoneRowSummary>()
	fun visit(bone: io.github.psd2live.rig.model.Bone, depth: Int) {
		val bId = bone.id.raw
		if (!isVisible(bId) || !visitedBones.add(bId)) return
		val children = boneChildrenMap[bId].orEmpty()
		val visibleChildren = children.filter { isVisible(it.id.raw) }
		val hasChildren = children.isNotEmpty()
		val isExpanded = expandedMap[bId] != false
		out.add(HierarchyBoneRowSummary(boneId = bId, depth = depth, hasChildren = hasChildren))
		if (isExpanded && visibleChildren.isNotEmpty()) {
			for (child in visibleChildren) visit(child, depth + 1)
		}
	}
	for (root in roots) visit(root, baseDepth)
	return out
}

internal class HierarchyFlatData(
	val rows: List<HierarchyFlatRow>,
	val orderedMeshSelectIds: List<String>,
	val flatMeshObjectIds: List<String>,
	val drawableFlatIndexById: Map<String, Int>,
	val layoutStamp: Int,
)

private fun buildHierarchyFlatData(
	rootChains: List<CompactedDeformerChain>,
	rootBones: List<io.github.psd2live.rig.model.Bone>,
	rootDrawables: List<io.github.psd2live.rig.model.Drawable>,
	childChainsByTailId: Map<String, List<CompactedDeformerChain>>,
	boneChildrenMap: Map<String?, List<io.github.psd2live.rig.model.Bone>>,
	drawableChildrenMap: Map<String?, List<io.github.psd2live.rig.model.Drawable>>,
	expandedMap: Map<String, Boolean>,
	managedBoneDeformers: Set<Any>,
	searchFilter: HierarchySearchFilter,
	selectedDeformerId: String?,
	selectedAncestorDeformerIds: Set<String>,
	selectedDrawableIds: Set<String>,
	model: RigPreviewModel,
): HierarchyFlatData {
	val rows = ArrayList<HierarchyFlatRow>(rootChains.size + rootBones.size + rootDrawables.size + 32)
	val orderedMeshSelectIds = ArrayList<String>()
	val seenSelectIds = HashSet<String>()
	val flatMeshObjectIds = ArrayList<String>()
	val drawableFlatIndexById = HashMap<String, Int>()
	val usedRowKeys = HashSet<String>()
	val visitedTails = HashSet<String>()
	val visitedBones = HashSet<String>()
	var stamp = 17

	fun uniqueKey(base: String): String {
		if (usedRowKeys.add(base)) return base
		var suffix = 2
		while (!usedRowKeys.add("$base#$suffix")) suffix++
		return "$base#$suffix"
	}

	lateinit var appendChainRef: (
		CompactedDeformerChain, Int, Boolean, List<Boolean>, List<Boolean>, Boolean,
	) -> Unit
	lateinit var appendDrawableRef: (
		io.github.psd2live.rig.model.Drawable, Int, Boolean, List<Boolean>, List<Boolean>, Boolean,
	) -> Unit

	fun appendBone(bone: io.github.psd2live.rig.model.Bone, depth: Int) {
		val bId = bone.id.raw
		if (searchFilter.active && !searchFilter.isVisible(bId)) return
		if (!visitedBones.add(bId)) return
		val childChains = childChainsByTailId[bId].orEmpty()
		val childBones = boneChildrenMap[bId].orEmpty()
		val childDrawables = drawableChildrenMap[bId].orEmpty()
		val hasChildren = childChains.isNotEmpty() || childBones.isNotEmpty() || childDrawables.isNotEmpty()
		val isExpanded = expandedMap[bId] ?: true
		val key = uniqueKey("bone:$bId")
		rows.add(
			HierarchyFlatRow.BoneRow(
				rowKey = key,
				bone = bone,
				depth = depth,
				isExpanded = isExpanded,
				hasChildren = hasChildren,
			),
		)
		stamp = stamp * 31 + key.hashCode() * 3 + (if (isExpanded) 1 else 0)
		if (isExpanded && hasChildren) {
			val visibleChildChains = if (searchFilter.active) childChains.filter { searchFilter.isChainVisible(it) } else childChains
			val visibleChildBones = if (searchFilter.active) childBones.filter { searchFilter.isVisible(it.id.raw) } else childBones
			val visibleChildDrawables = if (searchFilter.active) childDrawables.filter { searchFilter.isVisible(it.id.raw) } else childDrawables
			for ((cIndex, childChain) in visibleChildChains.withIndex()) {
				val isLast = cIndex == visibleChildChains.lastIndex && visibleChildBones.isEmpty() && visibleChildDrawables.isEmpty()
				appendChainRef(childChain, depth + 1, isLast, emptyList(), emptyList(), false)
			}
			for (child in visibleChildBones) appendBone(child, depth + 1)
			for ((dIndex, childDrawable) in visibleChildDrawables.withIndex()) {
				val isLast = dIndex == visibleChildDrawables.lastIndex
				appendDrawableRef(childDrawable, depth + 1, isLast, emptyList(), emptyList(), false)
			}
		}
	}

	fun appendDrawable(
		drawable: io.github.psd2live.rig.model.Drawable,
		depth: Int,
		isLastChild: Boolean,
		ancestorHasNextSibling: List<Boolean>,
		ancestorPathActive: List<Boolean>,
		hasSelectedSiblingBelow: Boolean,
	) {
		val dId = drawable.id.raw
		if (searchFilter.active && !searchFilter.isVisible(dId)) return
		val idx = rows.size
		val key = uniqueKey("draw:$dId")
		rows.add(
			HierarchyFlatRow.DrawableRow(
				rowKey = key,
				drawable = drawable,
				depth = depth,
				isLastChild = isLastChild,
				ancestorHasNextSibling = ancestorHasNextSibling,
				ancestorPathActive = ancestorPathActive,
				hasSelectedSiblingBelow = hasSelectedSiblingBelow,
			),
		)
		drawableFlatIndexById.putIfAbsent(dId, idx)
		flatMeshObjectIds.add(dId)
		val isCopy = dId in model.rig.seeThroughCopies
		val ownLayerId = model.rig.ownLayerIdByDrawableId[dId]
		val selectId = (if (isCopy) null else ownLayerId) ?: dId
		if (seenSelectIds.add(selectId)) orderedMeshSelectIds.add(selectId)
		stamp = stamp * 31 + key.hashCode()
	}

	fun appendChain(
		chain: CompactedDeformerChain,
		depth: Int,
		isLastChild: Boolean,
		ancestorHasNextSibling: List<Boolean>,
		ancestorPathActive: List<Boolean>,
		hasSelectedSiblingBelow: Boolean,
	) {
		if (!searchFilter.isChainVisible(chain)) return
		val headId = chain.head.id.raw
		val tailId = chain.tail.id.raw
		if (!visitedTails.add(tailId)) return
		val managed = managedBoneDeformers.isNotEmpty() && chain.deformers.any { (it.id as Any) in managedBoneDeformers }
		val isExpanded = expandedMap[headId] ?: (!managed || searchFilter.active)
		val childChains = childChainsByTailId[tailId].orEmpty()
		val childBones = chain.deformers.flatMap { boneChildrenMap[it.id.raw].orEmpty() }
		val childDrawables = drawableChildrenMap[tailId].orEmpty()
		val hasChildren = childChains.isNotEmpty() || childBones.isNotEmpty() || childDrawables.isNotEmpty()
		val key = uniqueKey("def:$headId:$tailId")
		rows.add(
			HierarchyFlatRow.DeformerRow(
				rowKey = key,
				chain = chain,
				depth = depth,
				isLastChild = isLastChild,
				ancestorHasNextSibling = ancestorHasNextSibling,
				ancestorPathActive = ancestorPathActive,
				hasSelectedSiblingBelow = hasSelectedSiblingBelow,
				isExpanded = isExpanded,
				hasChildren = hasChildren,
			),
		)
		stamp = stamp * 31 + key.hashCode() * 3 + (if (isExpanded) 1 else 0)

		if (isExpanded && hasChildren) {
			val visibleChildChains = if (searchFilter.active) {
				childChains.filter { searchFilter.isChainVisible(it) }
			} else {
				childChains
			}
			val visibleChildBones = if (searchFilter.active) {
				childBones.filter { searchFilter.isVisible(it.id.raw) }
			} else {
				childBones
			}
			val visibleChildDrawables = if (searchFilter.active) {
				childDrawables.filter { searchFilter.isVisible(it.id.raw) }
			} else {
				childDrawables
			}
			val chainOnPath = BooleanArray(visibleChildChains.size) { idx ->
				visibleChildChains[idx].deformers.any {
					it.id.raw == selectedDeformerId || it.id.raw in selectedAncestorDeformerIds
				}
			}
			val drawableOnPath = BooleanArray(visibleChildDrawables.size) { idx ->
				visibleChildDrawables[idx].id.raw in selectedDrawableIds
			}
			val anyDrawableOnPath = drawableOnPath.any { it }

			for ((cIndex, childChain) in visibleChildChains.withIndex()) {
				val isLast = (cIndex == visibleChildChains.lastIndex && visibleChildBones.isEmpty() && visibleChildDrawables.isEmpty())
				var laterSelected = anyDrawableOnPath
				if (!laterSelected) {
					for (k in (cIndex + 1) until chainOnPath.size) {
						if (chainOnPath[k]) {
							laterSelected = true
							break
						}
					}
				}
				val nextAncestors = ancestorHasNextSibling + (!isLast)
				val nextActivePath = ancestorPathActive + laterSelected
				appendChain(
					chain = childChain,
					depth = depth + 1,
					isLastChild = isLast,
					ancestorHasNextSibling = nextAncestors,
					ancestorPathActive = nextActivePath,
					hasSelectedSiblingBelow = laterSelected,
				)
			}
			for (childBone in visibleChildBones) {
				appendBone(childBone, depth + 1)
			}
			for ((dIndex, childDrawable) in visibleChildDrawables.withIndex()) {
				val isLast = (dIndex == visibleChildDrawables.lastIndex)
				var laterSelected = false
				for (k in (dIndex + 1) until drawableOnPath.size) {
					if (drawableOnPath[k]) {
						laterSelected = true
						break
					}
				}
				val nextAncestors = ancestorHasNextSibling + (!isLast)
				val nextActivePath = ancestorPathActive + laterSelected
				appendDrawable(
					drawable = childDrawable,
					depth = depth + 1,
					isLastChild = isLast,
					ancestorHasNextSibling = nextAncestors,
					ancestorPathActive = nextActivePath,
					hasSelectedSiblingBelow = laterSelected,
				)
			}
		}
	}

	appendChainRef = ::appendChain
	appendDrawableRef = ::appendDrawable

	val visibleRootChains = if (searchFilter.active) rootChains.filter { searchFilter.isChainVisible(it) } else rootChains
	val visibleRootBones = if (searchFilter.active) rootBones.filter { searchFilter.isVisible(it.id.raw) } else rootBones
	val visibleRootDrawables = if (searchFilter.active) rootDrawables.filter { searchFilter.isVisible(it.id.raw) } else rootDrawables
	for ((index, chain) in visibleRootChains.withIndex()) {
		val isLast = index == visibleRootChains.lastIndex && visibleRootBones.isEmpty() && visibleRootDrawables.isEmpty()
		appendChain(
			chain = chain,
			depth = 0,
			isLastChild = isLast,
			ancestorHasNextSibling = emptyList(),
			ancestorPathActive = emptyList(),
			hasSelectedSiblingBelow = false,
		)
	}
	for (bone in visibleRootBones) {
		appendBone(bone, depth = 0)
	}
	for ((index, drawable) in visibleRootDrawables.withIndex()) {
		val isLast = index == visibleRootDrawables.lastIndex
		appendDrawable(
			drawable = drawable,
			depth = 0,
			isLastChild = isLast,
			ancestorHasNextSibling = emptyList(),
			ancestorPathActive = emptyList(),
			hasSelectedSiblingBelow = false,
		)
	}

	return HierarchyFlatData(
		rows = rows,
		orderedMeshSelectIds = orderedMeshSelectIds,
		flatMeshObjectIds = flatMeshObjectIds,
		drawableFlatIndexById = drawableFlatIndexById,
		layoutStamp = stamp,
	)
}

@Composable
internal fun rememberHierarchyScrollController(state: PSD2LiveState): HierarchyScrollController =
	remember(state.projectId, state.projectOpenGeneration) { HierarchyScrollController() }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun HierarchyTreeList(
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	onRequestOpenDeformPaths: ((String) -> Unit)? = null,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	val expandedMap = remember(model) {
		mutableStateMapOf<String, Boolean>().apply {
			model.rig.puppet.deformers.forEach { put(it.id.raw, true) }
		}
	}

	val searchQuery = state.hierarchySearch
	val treeDragState = remember { TreeDragState() }
	val itemBoundsMap = remember { mutableMapOf<Any, ItemLayoutInfo>() }
	var containerCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    viewModel.pendingSkeletonReparent?.let { change ->
        androidx.compose.ui.window.Popup(
            alignment = Alignment.Center,
            onDismissRequest = { viewModel.resolveSkeletonReparent(false) },
            properties = androidx.compose.ui.window.PopupProperties(focusable = true),
        ) {
            io.github.psd2live.ui.components.ModalDialogFrame(
                width = 380.dp,
                title = tr("materials.editor.apply"),
                onDismiss = { viewModel.resolveSkeletonReparent(false) },
                onConfirm = { viewModel.resolveSkeletonReparent(true) },
                footer = {
                    CompactButton(text = tr("action.cancel"), onClick = { viewModel.resolveSkeletonReparent(false) })
                    CompactButton(text = tr("materials.editor.apply"), onClick = { viewModel.resolveSkeletonReparent(true) })
                },
            ) {
                Text(tr("skeleton.reparent", change.child))
            }
        }
    }
	var treeRowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	var rulerSplitterCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	val density = LocalDensity.current

	val deformers = model.rig.puppet.deformers
	val drawables = model.rig.puppet.drawables
	val deformerById = remember(deformers) { deformers.associateBy { it.id.raw } }
	val drawableById = remember(drawables) { drawables.associateBy { it.id.raw } }
	val deformerNameById = remember(deformers) { deformers.associate { it.id.raw to it.name } }
	val parentOverrides = state.hierarchyParentOverrides

	var sort by remember { mutableStateOf(HierarchySort.decode(AppSettings.hierarchySort)) }
	var showDrawOrderNumbers by remember { mutableStateOf(AppSettings.showDrawOrderNumbers) }
	var showRelations by remember { mutableStateOf(AppSettings.showHierarchyRelations) }
	var showDrawOrderRuler by remember { mutableStateOf(AppSettings.showDrawOrderRuler) }
	var compactSingleChildDeformers by remember { mutableStateOf(AppSettings.compactSingleChildDeformers) }
	var pendingClipDrop by remember { mutableStateOf<PendingClipDrop?>(null) }
	var pendingDeformerDeleteId by remember { mutableStateOf<String?>(null) }
	var gutterPopoverTarget by remember { mutableStateOf<Pair<String, Offset>?>(null) }
	var gutterCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	val treeFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
	val treeEditable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
	val hoverPreviewHost = LocalHierarchyHoverPreview.current
	// Plain HashMap rather than SnapshotStateMap: scrolling updates visible mesh row midpoints per frame and must
	// never fire SnapshotState invalidations on every row.
	val rowMidYByDrawableId = remember(model) { HashMap<String, Float>() }
	val gutterRowMidYByDrawableId = remember(model) { HashMap<String, Float>() }

	val relations = remember(model) { HierarchyRelationIndex.build(model) }
	val modifierOwnership = remember(model) { HierarchyModifierOwnership.build(model) }
	val deformerParentById = remember(deformers, parentOverrides) {
		deformers.associate { it.id.raw to effectiveParent(it.id.raw, it.parent?.raw, parentOverrides) }
	}

	// Where each mesh lies at rest, read only while an order needs it.
	val meshBounds = remember(model.rig.puppet, sort.mode.needsBounds) {
		if (!sort.mode.needsBounds) emptyMap()
		else runCatching { RigCanvasSupport.evaluate(model).worldPositions }.getOrDefault(emptyMap())
			.entries.mapNotNull { (id, positions) -> MeshBounds.ofWorld(positions)?.let { id.raw to it } }.toMap()
	}
	val sortDrawOrders = if (sort.mode == HierarchySortMode.DRAW_ORDER) state.drawOrderOverrides else null

	val (deformerChildrenMap, drawableChildrenMap) = remember(deformers, drawables, parentOverrides, sort, meshBounds, sortDrawOrders, relations) {
		val (deformerChildren, drawableChildren) = buildHierarchyChildrenMaps(deformers, drawables, parentOverrides)
		sortHierarchyChildren(deformerChildren, drawableChildren, sort, meshBounds, relations = relations) { drawable ->
			val layerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: drawable.id.raw
			state.getEffectiveDrawOrder(drawable.id.raw, layerId, drawable.drawOrder)
		}
	}

	val drawableIdsByLayer = remember(model) {
		buildMap<String, List<String>> {
			for ((drawableId, layerId) in model.rig.ownLayerIdByDrawableId) {
				if (drawableId in model.rig.seeThroughCopies) continue
				this[layerId] = (this[layerId].orEmpty() + drawableId).distinct()
			}
		}
	}
	val selectedDrawableIds = remember(state.selectedLayerId, state.selectedLayerIds, drawableIdsByLayer, drawableById) {
		val layers = state.selectedLayerIds + listOfNotNull(state.selectedLayerId)
		layers.flatMapTo(LinkedHashSet()) { layer ->
			drawableIdsByLayer[layer].orEmpty().ifEmpty { listOfNotNull(layer.takeIf { it in drawableById }) }
		}
	}
	val hoveredDrawableIds = remember(state.hoveredLayerId, drawableIdsByLayer, drawableById) {
		val layer = state.hoveredLayerId ?: return@remember emptySet<String>()
		drawableIdsByLayer[layer].orEmpty().ifEmpty { listOfNotNull(layer.takeIf { it in drawableById }) }.toSet()
	}
	val focalDrawableIds = remember(selectedDrawableIds, hoveredDrawableIds) {
		if (hoveredDrawableIds.isNotEmpty()) selectedDrawableIds + hoveredDrawableIds else selectedDrawableIds
	}
	val relationHighlight = remember(relations, focalDrawableIds) {
		relations.highlightsFor(focalDrawableIds)
	}
	val bones = model.rig.puppet.bones
	val boneById = remember(bones) { bones.associateBy { it.id.raw } }
	val boneChildrenMap = remember(bones, deformerById) {
		indexBoneChildrenByParent(bones, deformerById.keys)
	}
	val revealDrawable: (String) -> Unit = { targetDrawableId ->
		val target = drawableById[targetDrawableId]
		var parent = target?.let { effectiveParent(it.id.raw, it.parentDeformerId?.raw, parentOverrides) }
		val seen = HashSet<String>()
		while (parent != null && seen.add(parent)) {
			expandedMap[parent] = true
			parent = boneById[parent]?.parent
				?: effectiveParent(parent, deformerById[parent]?.parent?.raw, parentOverrides)
		}
		viewModel.selectDrawables(listOf(targetDrawableId))
	}
	val relationUi = HierarchyRelationUiContext(
		showRelations = showRelations,
		relations = relations,
		highlight = relationHighlight,
		selectedDrawableIds = selectedDrawableIds,
		focalDrawableIds = focalDrawableIds,
		rowMidYByDrawableId = rowMidYByDrawableId,
		allDrawables = drawables,
		drawableById = drawableById,
		deformerNameById = deformerNameById,
		onRevealDrawable = revealDrawable,
	)

	val rootDeformers = deformerChildrenMap[null].orEmpty()
	val rootBones = boneChildrenMap[null].orEmpty()
	val rootDrawables = drawableChildrenMap[null].orEmpty()

	// Resolve compacted chains for root deformers
	val rootChains = remember(rootDeformers, deformerChildrenMap, drawableChildrenMap, boneChildrenMap, compactSingleChildDeformers) {
		rootDeformers.map {
			resolveCompactedChain(it, deformerChildrenMap, drawableChildrenMap, boneChildrenMap, compact = compactSingleChildDeformers)
		}
	}

	val searchFilter = remember(searchQuery, deformers, drawables, bones, deformerChildrenMap, drawableChildrenMap, boneChildrenMap, parentOverrides) {
		buildHierarchySearchFilter(
			queryRaw = searchQuery,
			deformers = deformers,
			drawables = drawables,
			deformerChildren = deformerChildrenMap,
			drawableChildren = drawableChildrenMap,
			overrides = parentOverrides,
			bones = bones,
			boneChildren = boneChildrenMap,
		)
	}

	// Expand ancestors/matches outside composition so search can reveal nested hits.
	LaunchedEffect(searchFilter.expandIds, searchFilter.active) {
		if (!searchFilter.active) return@LaunchedEffect
		for (id in searchFilter.expandIds) {
			expandedMap[id] = true
		}
	}

	val scrollController = rememberHierarchyScrollController(state)
	val rowHeightPxForReveal = with(density) { TREE_ROW_HEIGHT_DP.dp.toPx() }
	val topPadPxForReveal = with(density) { 2.dp.toPx() }

	val managedBoneDeformers = remember(model.rig.skeletonBinding) {
		model.rig.skeletonBinding?.bones.orEmpty().mapTo(HashSet<Any>()) { it.deformer as Any }
	}
	val childChainsByTailId = remember(deformerChildrenMap, drawableChildrenMap, boneChildrenMap, compactSingleChildDeformers) {
		buildMap<String, List<CompactedDeformerChain>> {
			for ((parentId, children) in deformerChildrenMap) {
				if (parentId != null && children.isNotEmpty()) {
					put(
						parentId,
						children.map {
							resolveCompactedChain(it, deformerChildrenMap, drawableChildrenMap, boneChildrenMap, compact = compactSingleChildDeformers)
						},
					)
				}
			}
		}
	}
	val selectedAncestorDeformerIds = remember(deformerById, boneById, drawableById, selectedDrawableIds, state.selectedDeformerId, parentOverrides) {
		val ancestors = HashSet<String>()
		fun collectAncestors(startParent: String?) {
			var parent = startParent
			val seen = HashSet<String>()
			while (parent != null && seen.add(parent)) {
				ancestors.add(parent)
				val next = boneById[parent]?.parent
					?: effectiveParent(parent, deformerById[parent]?.parent?.raw, parentOverrides)
				parent = next
			}
		}
		for (drawableId in selectedDrawableIds) {
			val drawable = drawableById[drawableId]
			collectAncestors(drawable?.let { effectiveParent(it.id.raw, it.parentDeformerId?.raw, parentOverrides) })
		}
		state.selectedDeformerId?.let { deformerId ->
			val bone = boneById[deformerId]
			if (bone != null) {
				collectAncestors(bone.parent)
			} else {
				val deformer = deformerById[deformerId]
				collectAncestors(effectiveParent(deformerId, deformer?.parent?.raw, parentOverrides))
			}
		}
		ancestors
	}
	val selectedDescendantLabelByAncestor = remember(
		model, deformerById, boneById, drawableById, state.selectedLayerId, state.selectedDeformerId, selectedAncestorDeformerIds,
	) {
		if (selectedAncestorDeformerIds.isEmpty()) emptyMap()
		else {
			val label = when {
				state.selectedLayerId != null -> {
					val drawableId = model.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == state.selectedLayerId }?.key
					drawableId?.let { drawableById[it]?.name } ?: state.selectedLayerId
				}
				state.selectedDeformerId != null -> boneById[state.selectedDeformerId]?.name
					?: deformerById[state.selectedDeformerId]?.name
					?: state.selectedDeformerId
				else -> null
			}
			if (label == null) emptyMap() else selectedAncestorDeformerIds.associateWith { label }
		}
	}
	val flatHierarchy by remember(
		rootChains,
		rootBones,
		rootDrawables,
		childChainsByTailId,
		boneChildrenMap,
		drawableChildrenMap,
		managedBoneDeformers,
		searchFilter,
		state.selectedDeformerId,
		selectedAncestorDeformerIds,
		selectedDrawableIds,
		model,
	) {
		derivedStateOf {
			buildHierarchyFlatData(
				rootChains = rootChains,
				rootBones = rootBones,
				rootDrawables = rootDrawables,
				childChainsByTailId = childChainsByTailId,
				boneChildrenMap = boneChildrenMap,
				drawableChildrenMap = drawableChildrenMap,
				expandedMap = expandedMap,
				managedBoneDeformers = managedBoneDeformers,
				searchFilter = searchFilter,
				selectedDeformerId = state.selectedDeformerId,
				selectedAncestorDeformerIds = selectedAncestorDeformerIds,
				selectedDrawableIds = selectedDrawableIds,
				model = model,
			)
		}
	}
	val overReferenceRows = if (!searchFilter.active) referenceRows(state, under = false) else emptyList()
	val underReferenceRows = if (!searchFilter.active) referenceRows(state, under = true) else emptyList()
	val displayModel = remember(overReferenceRows, flatHierarchy, underReferenceRows, relations, model) {
		buildHierarchyDisplayModel(overReferenceRows, flatHierarchy.rows, underReferenceRows, relations, model)
	}
	LaunchedEffect(state.selectedLayerId) {
		val selLayer = state.selectedLayerId ?: return@LaunchedEffect
		val dId = drawableIdsByLayer[selLayer]?.firstOrNull() ?: selLayer
		displayModel.drawableIndexById[dId]?.let { idx ->
			scrollController.ensureRowVisible(idx, topPadPxForReveal, rowHeightPxForReveal)
		}
	}

	// Images and materials dropped from the system or library go where the pointer marks: into a deformer row,
	// just in front of or behind a mesh row (its upper or lower half), or at the root below the rows.
	val treeDropZone = Modifier.fileDropZone(viewModel.fileDrops, "hierarchy") { carried, local, _ ->
		val draggedMaterial = carried.material
		val draggedFolder = draggedMaterial != null && state.assets.folder(draggedMaterial.id) != null
		if (!carried.unknown && carried.rasters.isEmpty() && draggedMaterial == null) return@fileDropZone null
		val root = tr("canvas.hierarchy.root")
		val idx = HierarchyFixedRowMath.rowIndexAt(
			localY = local.y,
			rowCount = displayModel.rows.size,
			topPadPx = topPadPxForReveal,
			rowHeightPx = rowHeightPxForReveal,
			scrollOffsetPx = scrollController.offsetPx.toFloat(),
		)
		val hitRow = displayModel.rows.getOrNull(idx)
		val hitTop = if (idx >= 0) HierarchyFixedRowMath.rowTopY(idx, topPadPxForReveal, rowHeightPxForReveal, scrollController.offsetPx.toFloat()) else 0f
		val hitBottom = hitTop + rowHeightPxForReveal
		if (draggedFolder && hitRow != null) return@fileDropZone null
		when (hitRow) {
			null, is HierarchyDisplayRow.ReferenceItem, is HierarchyDisplayRow.SurfaceSliceItem ->
				FileDropIntent.InsertLayers(ImageLayerInsertion(), tr("drop.intent.insertInto", root), TreeDropMark.ROOT)
			is HierarchyDisplayRow.DeformerItem -> {
				val safeParent = modifierOwnership.nearestEditableParent(hitRow.row.chain.tail.id.raw, deformerParentById)
				val targetName = safeParent?.let { deformerNameById[it] ?: it } ?: root
				FileDropIntent.InsertLayers(
					ImageLayerInsertion(safeParent),
					tr("drop.intent.insertInto", targetName),
					TreeDropMark.INTO,
					hitTop,
					hitBottom,
				)
			}
			is HierarchyDisplayRow.BoneItem ->
				FileDropIntent.InsertLayers(
					ImageLayerInsertion(hitRow.row.bone.id.raw),
					tr("drop.intent.insertInto", hitRow.row.bone.name),
					TreeDropMark.INTO,
					hitTop,
					hitBottom,
				)
			is HierarchyDisplayRow.DrawableItem -> {
				val d = hitRow.row.drawable
				val rawParentDef = effectiveParent(d.id.raw, d.parentDeformerId?.raw, state.hierarchyParentOverrides)
				val parentDef = modifierOwnership.nearestEditableParent(rawParentDef, deformerParentById)
				val layerId = model.rig.ownLayerIdByDrawableId[d.id.raw] ?: d.id.raw
				val inFront = local.y < (hitTop + hitBottom) * 0.5f
				FileDropIntent.InsertLayers(
					ImageLayerInsertion(parentDef, layerId, inFront),
					tr(if (inFront) "drop.intent.insertFront" else "drop.intent.insertBehind", d.name),
					if (inFront) TreeDropMark.ABOVE else TreeDropMark.BELOW,
					hitTop,
					hitBottom,
				)
			}
		}
	}
	val fileDrag by viewModel.fileDrops.drag.collectAsState()
	val treeDrop = fileDrag?.takeIf { it.zone == "hierarchy" }?.intent as? FileDropIntent.InsertLayers

	Column(modifier = Modifier.fillMaxSize()) {
		// Search, the canvas the tree belongs to, expand and collapse.
		PanelToolbar(
			modifier = Modifier.tutorialTarget(TutorialTargetId.HIERARCHY_TOOLBAR),
			search = PanelSearch(searchQuery, viewModel::setHierarchySearch, tr("canvas.hierarchy.search")),
		) {
			Spacer(Modifier.weight(1f))
			if (state.activeWorkspace.canvases.size > 1) {
				PanelToolbarText(viewModel.canvasTitle(state.activeCanvas), modifier = Modifier.widthIn(max = 108.dp))
			}
			// A reference joins the hierarchy as one of its members, in front of the model at first.
			io.github.psd2live.ui.components.CompactIconButton(onClick = { viewModel.addReferenceImage() },
				enabled = state.analysis != null, tooltip = tr("references.add"), size = 22.dp) { IconReferenceImage(tint = colors.textMuted, size = 13.dp) }
			HierarchyDisplayMenu(
				showDrawOrderNumbers = showDrawOrderNumbers,
				showRelations = showRelations,
				showDrawOrderRuler = showDrawOrderRuler,
				compactSingleChildDeformers = compactSingleChildDeformers,
				onToggleDrawOrderNumbers = { next ->
					showDrawOrderNumbers = next
					AppSettings.showDrawOrderNumbers = next
				},
				onToggleRelations = { next ->
					showRelations = next
					AppSettings.showHierarchyRelations = next
				},
				onToggleDrawOrderRuler = { next ->
					showDrawOrderRuler = next
					AppSettings.showDrawOrderRuler = next
				},
				onToggleCompactDeformers = { next ->
					compactSingleChildDeformers = next
					AppSettings.compactSingleChildDeformers = next
				},
				onShowAll = {
					viewModel.setAllLayersVisibility(true)
					val hiddenDeformers = deformers.filter { !state.isDeformerVisible(it.id.raw) }
					if (hiddenDeformers.isNotEmpty()) {
						viewModel.setDeformersVisibility(hiddenDeformers.associate { it.id.raw to true })
					}
					for (ref in overReferenceRows + underReferenceRows) {
						if (!ref.visible) viewModel.setReferenceVisible(ref.target, true)
					}
				},
				onHideAll = {
					viewModel.setAllLayersVisibility(false)
					for (ref in overReferenceRows + underReferenceRows) {
						if (ref.visible) viewModel.setReferenceVisible(ref.target, false)
					}
				},
			)
			HierarchySortMenu(sort) { next ->
				sort = next
				AppSettings.hierarchySort = next.takeUnless { it.isDefault }?.encode()
			}
			PanelExpandCollapseButtons(
				onExpandAll = {
					deformers.forEach { expandedMap[it.id.raw] = true }
					bones.forEach { expandedMap[it.id.raw] = true }
				},
				onCollapseAll = {
					deformers.forEach { expandedMap[it.id.raw] = false }
					bones.forEach { expandedMap[it.id.raw] = false }
				},
			)
		}

		// Tree Body with Container Hit-Testing & Overlay and Draw Order Ruler
		Row(
			modifier = Modifier
				.weight(1f)
				.fillMaxWidth()
				.tutorialTarget(TutorialTargetId.HIERARCHY_TREE)
				.focusRequester(treeFocusRequester)
				.focusable()
				.onPreviewKeyEvent { event ->
					if (event.type != KeyEventType.KeyDown || state.keyCapture != null) return@onPreviewKeyEvent false
					val action = state.keymap.match(event, ShortcutScope.CANVAS) ?: state.keymap.match(event, ShortcutScope.APP)
					when (action) {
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
							viewModel.selectReference(null)
							viewModel.selectDeformer(null)
							viewModel.selectLayer(null)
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
								val defId = state.selectedDeformerId
								val def = defId?.let(deformerById::get)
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
							if (!treeEditable) return@onPreviewKeyEvent true
							val defId = state.selectedDeformerId
							if (defId != null) {
								val defOwner = modifierOwnership.ownerOfDeformer(defId)
								if (defOwner != null) {
									viewModel.setErrorMessage(tr("canvas.hierarchy.modifierEditBlocked", defOwner.displayName))
								} else if (viewModel.deformerHasChildren(defId)) {
									pendingDeformerDeleteId = defId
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
								viewModel.selectReference(null)
								viewModel.selectDeformer(null)
								viewModel.selectLayer(null)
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
										displayModel.drawableIndexById[dId]?.let { idx ->
											scrollController.ensureRowVisible(idx, topPadPxForReveal, rowHeightPxForReveal)
										}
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
									if (selectableRows.isEmpty()) return@onPreviewKeyEvent true
									val curPos = selectableRows.indexOfFirst { (_, disp) ->
										when (disp) {
											is HierarchyDisplayRow.ReferenceItem -> when (val t = disp.reference.target) {
												is ReferenceTarget.Image -> state.selectedReferenceId == t.id
												is ReferenceTarget.Layer -> state.selectedLayerId == t.layerId
											}
											is HierarchyDisplayRow.DeformerItem -> disp.row.chain.deformers.any { it.id.raw == state.selectedDeformerId }
											is HierarchyDisplayRow.BoneItem -> state.selectedDeformerId == disp.row.bone.id.raw
											is HierarchyDisplayRow.DrawableItem -> {
												val d = disp.row.drawable
												val isCopy = d.id.raw in model.rig.seeThroughCopies
												val id = (if (isCopy) null else model.rig.ownLayerIdByDrawableId[d.id.raw]) ?: d.id.raw
												state.selectedLayerId == id
											}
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
										is HierarchyDisplayRow.DrawableItem -> {
											val d = target.row.drawable
											val isCopy = d.id.raw in model.rig.seeThroughCopies
											val id = (if (isCopy) null else model.rig.ownLayerIdByDrawableId[d.id.raw]) ?: d.id.raw
											viewModel.selectLayer(id)
										}
										is HierarchyDisplayRow.SurfaceSliceItem -> Unit
									}
									scrollController.ensureRowVisible(rowIndex, topPadPxForReveal, rowHeightPxForReveal)
									true
								}
							}
							Key.DirectionRight, Key.DirectionLeft -> {
								val expand = event.key == Key.DirectionRight
								val defId = state.selectedDeformerId ?: return@onPreviewKeyEvent false
								val row = displayModel.rows.firstOrNull {
									(it is HierarchyDisplayRow.DeformerItem && it.row.chain.deformers.any { d -> d.id.raw == defId }) ||
										(it is HierarchyDisplayRow.BoneItem && it.row.bone.id.raw == defId)
								} ?: return@onPreviewKeyEvent false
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
				.onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
					runBestEffort("WorkspaceView.requestTreeFocus") { treeFocusRequester.requestFocus() }
				}
				.onGloballyPositioned { treeRowCoords = it },
		) {
			Column(
				modifier = Modifier
					.weight(1f)
					.fillMaxHeight()
					.graphicsLayer(),
			) {
				Row(
					modifier = Modifier
						.weight(1f)
						.fillMaxWidth(),
				) {
					Box(
						modifier = Modifier
							.weight(1f)
							.fillMaxHeight()
							.onGloballyPositioned { containerCoordinates = it },
					) {
						HierarchyTreeSkiaViewport(
							displayModel = displayModel,
							flatHierarchy = flatHierarchy,
							model = model,
							state = state,
							viewModel = viewModel,
							expandedMap = expandedMap,
							deformerChildrenMap = deformerChildrenMap,
							deformerById = deformerById,
							drawableById = drawableById,
							deformerNameById = deformerNameById,
							treeDragState = treeDragState,
							relations = relations,
							relationUi = relationUi,
							searchFilter = searchFilter,
							selectedDrawableIds = selectedDrawableIds,
							selectedAncestorDeformerIds = selectedAncestorDeformerIds,
							selectedDescendantLabelByAncestor = selectedDescendantLabelByAncestor,
							scrollController = scrollController,
							treeDrop = treeDrop,
							treeDropZone = treeDropZone,
							showDrawOrderNumbers = showDrawOrderNumbers,
							modifierOwnership = modifierOwnership,
							onRequestOpenDeformPaths = onRequestOpenDeformPaths,
							onRequestCreate = onRequestCreate,
							onPendingClipDrop = { pendingClipDrop = it },
						)

			// Prompt menu when dropping a drawable that already has masks onto another drawable
			pendingDeformerDeleteId?.let { defId ->
		val defName = deformerNameById[defId] ?: defId
		HierarchyDeleteModeDialog(
			targetName = defName,
			isPart = false,
			onDismiss = { pendingDeformerDeleteId = null },
			onDeleteShellOnly = {
				pendingDeformerDeleteId = null
				viewModel.deleteDeformers(listOf(defId), deleteSubtree = false)
			},
			onDeleteSubtree = {
				pendingDeformerDeleteId = null
				viewModel.deleteDeformers(listOf(defId), deleteSubtree = true)
			},
		)
	}
	pendingClipDrop?.let { drop ->
				ClipDropChoiceMenu(
					pending = drop,
					onApply = { replace, invert ->
						pendingClipDrop = null
						viewModel.applyClipMask(drop.targetDrawableIds, drop.maskDrawableId, replace = replace, invert = invert)
					},
					onDismiss = { pendingClipDrop = null },
				)
			}

			// Floating drag preview avatar rendered in a non-focusable Popup so it is NEVER clipped by the hierarchy panel edge.
			if (treeDragState.isDragging && treeDragState.draggedItem != null) {
				val dragItem = treeDragState.draggedItem!!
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
					object : androidx.compose.ui.window.PopupPositionProvider {
						override fun calculatePosition(
							anchorBounds: androidx.compose.ui.unit.IntRect,
							windowSize: androidx.compose.ui.unit.IntSize,
							layoutDirection: androidx.compose.ui.unit.LayoutDirection,
							popupContentSize: androidx.compose.ui.unit.IntSize,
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
				}

				// Right-side clickable relation traces gutter (toggled by toolbar button)
				if (showRelations && relations.hasAnyRelations) {
					val rowHeightPx = with(density) { TREE_ROW_HEIGHT_DP.dp.toPx() }
					val topPadPx = with(density) { 2.dp.toPx() }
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
								val editableNow = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
								if (altPressed && editableNow) {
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
								val editableNow = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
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
										editable = editableNow,
										onApplyMask = { maskId, replace, inv -> viewModel.applyClipMask(listOf(targetId), maskId, replace, inv) },
										onRemoveMask = { maskId -> viewModel.removeClipMask(targetId, maskId) },
										onSetInvert = { inv -> viewModel.setInvertMask(listOf(targetId), inv) },
										onClearMasks = { viewModel.clearClipMasks(listOf(targetId)) },
										onPickFromCanvas = { viewModel.beginClipMaskPick(targetId) },
										onRevealDrawable = revealDrawable,
										onDismiss = { gutterPopoverTarget = null },
									)
								}
							}
						}
					}
				}
			}

			// Collapsible bottom drawer for standalone Glues & Depth Splits
			if (showRelations) {
				HierarchyExternalRelationsDrawer(
					relations = relations,
					selectedDrawableIds = selectedDrawableIds,
					onSelectDrawables = { viewModel.selectDrawables(it) },
				)
			}
			}

			if (showDrawOrderRuler) {
				val rulerBatchKey = remember { Any() }
				DisposableEffect(rulerBatchKey) {
					onDispose { FrameInputBatcher.cancelKey(rulerBatchKey) }
				}
				// Resizable Splitter Handle between Tree List and Draw Order Ruler
				Box(
					modifier = Modifier
						.width(3.dp)
						.fillMaxHeight()
						.background(colors.divider)
						.onGloballyPositioned { rulerSplitterCoords = it }
						.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)))
						.pointerInput(density) {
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
												viewModel.setDrawOrderRulerWidth(widthVal)
											}
										}
									}
								} finally {
									FrameInputBatcher.flushKey(rulerBatchKey)
								}
							}
						},
				)

				// Draw Order Ruler
				DrawOrderRuler(
					model = model,
					state = state,
					viewModel = viewModel,
					width = state.drawOrderRulerWidth.dp,
				)
			}
		}
	}
}

