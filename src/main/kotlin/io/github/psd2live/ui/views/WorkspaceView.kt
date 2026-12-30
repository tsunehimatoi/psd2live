package io.github.psd2live.ui.views

import io.github.psd2live.ui.components.CompactButton

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlin.math.roundToInt
import io.github.psd2live.ui.components.Divider
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.ui.state.FileDropIntent
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.TreeDropMark
import io.github.psd2live.ui.utils.NativeFilePicker
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import io.github.psd2live.render.FrameInputBatcher
import androidx.compose.ui.input.pointer.isAltPressed
import io.github.psd2live.ui.state.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import java.awt.Cursor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.document.ComponentPalette
import io.github.psd2live.ui.components.CompactToggleChip
import io.github.psd2live.ui.components.IconBone
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconCollapseBranch
import io.github.psd2live.ui.components.IconDeformPath
import io.github.psd2live.ui.components.IconDrawOrder
import io.github.psd2live.ui.components.IconExpandBranch
import io.github.psd2live.ui.components.IconEye
import io.github.psd2live.ui.components.IconMoveToRoot
import io.github.psd2live.ui.components.IconPause
import io.github.psd2live.ui.components.IconPlay
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconSelectionBounds
import io.github.psd2live.ui.components.IconTrash
import io.github.psd2live.ui.components.IconWarpDeformer
import io.github.psd2live.ui.components.DrawOrderRuler
import io.github.psd2live.ui.components.DrawOrderInputDialog
import io.github.psd2live.ui.components.PanelHoverCallout
import io.github.psd2live.ui.components.ArtMeshIcon
import io.github.psd2live.ui.components.IconContextualWarp
import io.github.psd2live.ui.components.IconPin
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.rig.model.Deformer
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import io.github.psd2live.ui.theme.handCursor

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
	var activeDrawOrderTarget by remember { mutableStateOf<DrawOrderDialogTarget?>(null) }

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
							onRequestSetOrder = { targetId, name, currentOrder, defaultOrder, isOverridden ->
								activeDrawOrderTarget = DrawOrderDialogTarget(targetId, name, currentOrder, defaultOrder, isOverridden)
							},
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

		// Modal Dialog for setting Draw Order
		if (activeDrawOrderTarget != null) {
			val target = activeDrawOrderTarget!!
			DrawOrderInputDialog(
				targetId = target.id,
				targetName = target.name,
				initialOrder = target.currentOrder,
				defaultOrder = target.defaultOrder,
				isOverridden = target.isOverridden,
				onConfirm = { newOrder ->
					viewModel.setLayerDrawOrder(target.id, newOrder)
					activeDrawOrderTarget = null
				},
				onReset = {
					viewModel.resetLayerDrawOrder(target.id)
					activeDrawOrderTarget = null
				},
				onDismiss = {
					activeDrawOrderTarget = null
				},
			)
		}

	}
}

private data class DrawOrderDialogTarget(
	val id: String,
	val name: String,
	val currentOrder: Float,
	val defaultOrder: Float,
	val isOverridden: Boolean,
)

private const val TREE_ROW_HEIGHT_DP = 20
private const val TREE_INDENT_STEP_DP = 14
private const val TREE_BASE_PADDING_DP = 4
/** Horizontal center of the type icon: 1.dp leading spacer + half of [TREE_ICON_SIZE_DP]. */
private const val TREE_DOT_OFFSET_DP = 7
private const val TREE_ICON_SIZE_DP = 12
private const val TREE_CHEVRON_WIDTH_DP = 10

private enum class HierarchyIconKind { WARP, ROTATION, BONE, SURFACE_SLICE }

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

private fun deformerIconKind(deformer: Deformer): HierarchyIconKind =
	if (deformer is Deformer.Warp) HierarchyIconKind.WARP else HierarchyIconKind.ROTATION

internal data class CompactedDeformerChain(
	val deformers: List<Deformer>,
) {
	val head: Deformer get() = deformers.first()
	val tail: Deformer get() = deformers.last()
	val displayName: String get() = deformers.joinToString("\\") { it.name }
}

/** Effective parent after applying workspace reparent overrides (`null` = root). */
private fun effectiveParent(id: String, defaultParent: String?, overrides: Map<String, String?>): String? =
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

/** Build labeled text that accents every case-insensitive occurrence of [query]. */
private fun highlightSearchMatches(
	text: String,
	query: String,
	baseColor: Color,
	highlightColor: Color,
): AnnotatedString {
	if (query.isEmpty()) {
		return AnnotatedString(text, spanStyles = listOf(AnnotatedString.Range(SpanStyle(color = baseColor), 0, text.length)))
	}
	val lowerText = text.lowercase()
	val lowerQuery = query.lowercase()
	return buildAnnotatedString {
		var start = 0
		while (start < text.length) {
			val hit = lowerText.indexOf(lowerQuery, startIndex = start)
			if (hit < 0) {
				withStyle(SpanStyle(color = baseColor)) {
					append(text.substring(start))
				}
				break
			}
			if (hit > start) {
				withStyle(SpanStyle(color = baseColor)) {
					append(text.substring(start, hit))
				}
			}
			withStyle(SpanStyle(color = highlightColor, fontWeight = FontWeight.SemiBold)) {
				append(text.substring(hit, hit + query.length))
			}
			start = hit + query.length
		}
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

private fun resolveCompactedChain(
	start: Deformer,
	deformerChildrenMap: Map<String?, List<Deformer>>,
	drawableChildrenMap: Map<String?, List<io.github.psd2live.rig.model.Drawable>>,
	boneChildrenMap: Map<String?, List<io.github.psd2live.rig.model.Bone>> = emptyMap(),
): CompactedDeformerChain {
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

/** Each composed row owns its entry, including multiple drawables of one source layer. */
@Composable
private fun rememberHierarchyRowKey(id: String, bounds: MutableMap<Any, ItemLayoutInfo>): Any {
	val token = remember(id) { Any() }
	DisposableEffect(bounds, token) { onDispose { bounds.remove(token) } }
	return token
}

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
	var hoverInsertLineY by mutableStateOf<Float?>(null)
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
		this.hoverInsertLineY = null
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
			hoverInsertLineY = null
			hoverSiblingParentId = null
			if (hit != null) {
				if (hit.id == "ROOT") {
					hoverTargetId = "ROOT"
					hoverDropKind = TreeDropKind.REPARENT
					hoverInvertMask = false
				} else if (hit.isDeformer) {
					// Check cycle prevention
					val canDrop = if (dItem.isDeformer) {
						hit.targetId != dItem.id && !isDescendantOf(hit.targetId, dItem.id, deformers, parentOverrides)
					} else {
						true
					}
					hoverTargetId = if (canDrop) hit.targetId else null
					hoverDropKind = TreeDropKind.REPARENT
					hoverInvertMask = false
				} else {
					val rowH = (hit.bottom - hit.top).coerceAtLeast(1f)
					val frac = ((pos.y - hit.top) / rowH).coerceIn(0f, 1f)
					if (dItem.isDeformer) {
						// Dropping a deformer between two meshes reparents it into that mesh's parent deformer
						val targetParent = hit.currentParentId
						val canDrop = targetParent == null ||
							(targetParent != dItem.id && !isDescendantOf(targetParent, dItem.id, deformers, parentOverrides))
						if (canDrop) {
							val above = frac < 0.5f
							hoverTargetId = hit.objectId
							hoverDropKind = if (above) TreeDropKind.INSERT_ABOVE else TreeDropKind.INSERT_BELOW
							hoverInsertLineY = if (above) hit.top else hit.bottom
							hoverSiblingParentId = targetParent
							hoverInvertMask = false
						} else {
							hoverTargetId = null
							hoverDropKind = TreeDropKind.REPARENT
							hoverInvertMask = false
						}
					} else if (frac < 0.28f || frac > 0.72f) {
						// Top / bottom edge of a mesh row: insert between meshes as sibling / reorder draw order
						if (hit.objectId == dItem.objectId) {
							hoverTargetId = null
							hoverDropKind = TreeDropKind.REPARENT
							hoverInvertMask = false
						} else {
							val above = frac < 0.5f
							hoverTargetId = hit.objectId
							hoverDropKind = if (above) TreeDropKind.INSERT_ABOVE else TreeDropKind.INSERT_BELOW
							hoverInsertLineY = if (above) hit.top else hit.bottom
							hoverSiblingParentId = hit.currentParentId
							hoverInvertMask = false
						}
					} else if (hit.objectId != dItem.objectId && canClipTarget(hit.objectId)) {
						// Middle 44% of a mesh row: clip / invert-mask onto this mesh
						if (relations.wouldCreateMaskCycle(dItem.objectId, hit.objectId)) {
							hoverTargetId = null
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
					hoverTargetId = "ROOT"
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
		hoverInsertLineY = null
		hoverSiblingParentId = null
		isDragging = false
		isPressed = false
		pressPos = Offset.Zero
		currentMousePos = Offset.Zero
	}
}

private sealed class HierarchyFlatRow {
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

private class HierarchyFlatData(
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

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun HierarchyTreeList(
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	onRequestSetOrder: ((targetId: String, name: String, currentOrder: Float, defaultOrder: Float, isOverridden: Boolean) -> Unit)? = null,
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
	var showRelations by remember { mutableStateOf(AppSettings.showHierarchyRelations) }
	var showDrawOrderRuler by remember { mutableStateOf(AppSettings.showDrawOrderRuler) }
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
	val rootChains = remember(rootDeformers, deformerChildrenMap, drawableChildrenMap, boneChildrenMap) {
		rootDeformers.map { resolveCompactedChain(it, deformerChildrenMap, drawableChildrenMap, boneChildrenMap) }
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

	val listState = rememberLazyListState()
	// Suppress synthetic PointerEventType.Enter hover popups and CPU subimage crops while rows scroll under the pointer.
	LaunchedEffect(listState.isScrollInProgress) {
		if (listState.isScrollInProgress) {
			if (hoverPreviewHost?.value != null) hoverPreviewHost.value = null
			if (state.hoveredLayerId != null || state.hoveredDeformerId != null) {
				viewModel.setHoveredItem(null, null)
			}
		}
	}

	val managedBoneDeformers = remember(model.rig.skeletonBinding) {
		model.rig.skeletonBinding?.bones.orEmpty().mapTo(HashSet<Any>()) { it.deformer as Any }
	}
	val childChainsByTailId = remember(deformerChildrenMap, drawableChildrenMap, boneChildrenMap) {
		buildMap<String, List<CompactedDeformerChain>> {
			for ((parentId, children) in deformerChildrenMap) {
				if (parentId != null && children.isNotEmpty()) {
					put(parentId, children.map { resolveCompactedChain(it, deformerChildrenMap, drawableChildrenMap, boneChildrenMap) })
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
	val isTreeScrolling: () -> Boolean = remember(listState) { { listState.isScrollInProgress } }

	// Images and materials dropped from the system or library go where the pointer marks: into a deformer row,
	// just in front of or behind a mesh row (its upper or lower half), or at the root below the rows.
	val treeDropZone = Modifier.fileDropZone(viewModel.fileDrops, "hierarchy") { carried, local, _ ->
		val draggedMaterial = carried.material
		val draggedFolder = draggedMaterial != null && state.assets.folder(draggedMaterial.id) != null
		if (!carried.unknown && carried.rasters.isEmpty() && draggedMaterial == null) return@fileDropZone null
		val root = tr("canvas.hierarchy.root")
		val hit = itemBoundsMap.values.hierarchyRowAt(local.y)
		if (draggedFolder && hit != null) return@fileDropZone null
		when {
			hit == null -> FileDropIntent.InsertLayers(ImageLayerInsertion(), tr("drop.intent.insertInto", root), TreeDropMark.ROOT)
			hit.isDeformer -> FileDropIntent.InsertLayers(ImageLayerInsertion(hit.targetId), tr("drop.intent.insertInto", hit.name),
				TreeDropMark.INTO, hit.top, hit.bottom)
			else -> {
				val inFront = local.y < (hit.top + hit.bottom) / 2f
				FileDropIntent.InsertLayers(ImageLayerInsertion(hit.currentParentId, hit.id, inFront),
					tr(if (inFront) "drop.intent.insertFront" else "drop.intent.insertBehind", hit.name),
					if (inFront) TreeDropMark.ABOVE else TreeDropMark.BELOW, hit.top, hit.bottom)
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
			PanelToolButton(
				label = tr("canvas.hierarchy.toggleRelations"),
				showLabel = false,
				onClick = {
					showRelations = !showRelations
					AppSettings.showHierarchyRelations = showRelations
				},
				enabled = true,
				active = showRelations,
				tooltip = tr("canvas.hierarchy.toggleRelations"),
			) {
				IconRelationTraces(tint = if (showRelations) colors.accent else colors.textMuted)
			}
			PanelToolButton(
				label = tr("canvas.hierarchy.toggleDrawOrderRuler"),
				showLabel = false,
				onClick = {
					showDrawOrderRuler = !showDrawOrderRuler
					AppSettings.showDrawOrderRuler = showDrawOrderRuler
				},
				enabled = true,
				active = showDrawOrderRuler,
				tooltip = tr("canvas.hierarchy.toggleDrawOrderRuler"),
			) {
				IconDrawOrder(
					modifier = Modifier.size(13.dp),
					tint = if (showDrawOrderRuler) colors.accent else colors.textMuted,
				)
			}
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
						ShortcutAction.COPY -> viewModel.copyObjects()
						ShortcutAction.CUT -> treeEditable && viewModel.cutObjects()
						ShortcutAction.PASTE -> treeEditable && viewModel.pasteObjects()
						ShortcutAction.DELETE_SELECTION -> {
							if (!treeEditable) return@onPreviewKeyEvent false
							val defId = state.selectedDeformerId
							if (defId != null && viewModel.deformerHasChildren(defId)) {
								pendingDeformerDeleteId = defId
								true
							} else {
								viewModel.deleteSelectedObjects()
							}
						}
						else -> false
					}
				}
				.onPointerEvent(PointerEventType.Press) {
					runCatching { treeFocusRequester.requestFocus() }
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
						.onGloballyPositioned { containerCoordinates = it }
						.then(treeDropZone)
						.drawWithContent {
							drawContent()
							val line = 2.dp.toPx()
							val insertY = treeDragState.hoverInsertLineY
							if (treeDragState.isDragging && insertY != null) {
								drawRect(colors.accent, Offset(0f, insertY - line / 2f), Size(size.width, line))
							}
							val drop = treeDrop ?: return@drawWithContent
							when (drop.mark) {
								TreeDropMark.INTO -> drawRect(colors.accent.copy(alpha = 0.26f), Offset(0f, drop.rowTop), Size(size.width, drop.rowBottom - drop.rowTop))
								TreeDropMark.ABOVE -> drawRect(colors.accent, Offset(0f, drop.rowTop - line / 2f), Size(size.width, line))
								TreeDropMark.BELOW -> drawRect(colors.accent, Offset(0f, drop.rowBottom - line / 2f), Size(size.width, line))
								TreeDropMark.ROOT -> drawRect(colors.accent, style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx()))
							}
						}
						.onPointerEvent(PointerEventType.Move) { event ->
							if (!treeDragState.isPressed) return@onPointerEvent
							val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
							treeDragState.onMove(
								pos = pos,
								itemBounds = itemBoundsMap.values,
								deformers = deformers,
								parentOverrides = state.hierarchyParentOverrides,
								relations = relations,
								altPressed = event.keyboardModifiers.isAltPressed,
								canClipTarget = { id ->
									val d = drawableById[id]
									val lId = model.rig.layerIdByDrawableId[id]
									d != null && d.mesh != null && (lId == null || lId !in state.layout.referenceLayerIds)
								},
							)
						}
						.onPointerEvent(PointerEventType.Release) { event ->
							if (event.button == PointerButton.Primary && treeDragState.isPressed) {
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
											val hasExistingMask = batchTargets.any { id ->
												relations.maskBindingOf(id)?.maskIds?.isNotEmpty() == true
											}
											if (hasExistingMask) {
												val targetLabel = if (batchTargets.size > 1) {
													tr("canvas.hierarchy.maskDropBatchTarget", batchTargets.size)
												} else {
													relations.nameOf(batchTargets.first())
												}
												pendingClipDrop = PendingClipDrop(
													targetDrawableIds = batchTargets,
													targetDisplayName = targetLabel,
													maskDrawableId = maskDrawableId,
													maskDisplayName = relations.nameOf(maskDrawableId),
													dropOffset = dropPos,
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
											// Same parent: reorder draw order relative to the target mesh and its adjacent neighbor
											val targetDrawable = drawableById[targetDrawableId]
											val draggedDrawable = drawableById[dragged.objectId]
											val isCopy = dragged.objectId in model.rig.seeThroughCopies
											if (targetDrawable != null && draggedDrawable != null && !isCopy) {
												fun effectiveOrder(d: io.github.psd2live.rig.model.Drawable): Float {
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
												val higherOnTop = !(sort.mode == HierarchySortMode.DRAW_ORDER && sort.reversed)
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
							}
						}
						.pointerHoverIcon(
							PointerIcon(
								if (treeDragState.isDragging) Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
								else Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
							)
						),
					) {
			val showRootDropBanner = treeDragState.isDragging
			val isRootTarget = showRootDropBanner && treeDragState.hoverTargetId == "ROOT"
			LazyColumn(
				state = listState,
				modifier = Modifier.fillMaxSize(),
				contentPadding = PaddingValues(vertical = 2.dp),
			) {
				if (showRootDropBanner) {
					item(key = "root_drop_banner", contentType = "banner") {
						val rowKey = rememberHierarchyRowKey("ROOT", itemBoundsMap)
						Row(
							modifier = Modifier
								.fillMaxWidth()
								.padding(horizontal = 6.dp, vertical = 2.dp)
								.background(
									if (isRootTarget) colors.accent.copy(alpha = 0.28f) else colors.panelElevated.copy(alpha = 0.5f),
									RoundedCornerShape(3.dp),
								)
								.border(
									BorderStroke(1.2.dp, if (isRootTarget) colors.accent else colors.divider),
									RoundedCornerShape(3.dp),
								)
								.onGloballyPositioned { bannerCoords ->
									val parent = containerCoordinates
									if (parent != null && parent.isAttached && bannerCoords.isAttached) {
										val topLeft = parent.localPositionOf(bannerCoords, Offset.Zero)
										itemBoundsMap[rowKey] = ItemLayoutInfo(
											id = "ROOT",
											targetId = "ROOT",
											selectId = "ROOT",
											name = tr("canvas.hierarchy.root"),
											isDeformer = true,
											currentParentId = null,
											top = topLeft.y,
											bottom = topLeft.y + bannerCoords.size.height,
											isAttached = { bannerCoords.isAttached },
										)
									}
								}
								.padding(horizontal = 8.dp, vertical = 3.dp),
							verticalAlignment = Alignment.CenterVertically,
							horizontalArrangement = Arrangement.SpaceBetween,
						) {
							Row(
								verticalAlignment = Alignment.CenterVertically,
								horizontalArrangement = Arrangement.spacedBy(6.dp),
							) {
								IconMoveToRoot(
									modifier = Modifier.size(11.dp),
									tint = if (isRootTarget) colors.accent else colors.textMuted,
								)
								Text(
									text = if (isRootTarget) tr("canvas.hierarchy.dropToRoot") else tr("canvas.hierarchy.root"),
									style = typography.caption.copy(
										fontSize = 10.5.sp,
										fontWeight = if (isRootTarget) FontWeight.Bold else FontWeight.Medium,
									),
									color = if (isRootTarget) colors.accent else colors.textPrimary,
								)
							}
							if (isRootTarget) {
								Text(
									text = "↳ ${tr("canvas.hierarchy.moveToRoot")}",
									style = typography.caption.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
									color = colors.accent,
								)
							}
						}
					}
				}

				items(
					count = overReferenceRows.size,
					key = { idx -> "ref_over_$idx" },
					contentType = { "reference" },
				) { idx ->
					ReferenceTreeRow(overReferenceRows[idx], TREE_BASE_PADDING_DP.dp, state, viewModel)
				}

				items(
					items = flatHierarchy.rows,
					key = { it.rowKey },
					contentType = {
						when (it) {
							is HierarchyFlatRow.DeformerRow -> "deformer"
							is HierarchyFlatRow.BoneRow -> "bone"
							is HierarchyFlatRow.DrawableRow -> "drawable"
						}
					},
				) { row ->
					when (row) {
						is HierarchyFlatRow.DeformerRow -> {
							DeformerTreeItem(
								row = row,
								state = state,
								viewModel = viewModel,
								expandedMap = expandedMap,
								deformerChildrenMap = deformerChildrenMap,
								treeDragState = treeDragState,
								containerCoordinates = containerCoordinates,
								itemBoundsMap = itemBoundsMap,
								searchFilter = searchFilter,
								selectedAncestorDeformerIds = selectedAncestorDeformerIds,
								selectedDescendantLabelByAncestor = selectedDescendantLabelByAncestor,
								isScrolling = isTreeScrolling,
								onRequestCreate = onRequestCreate,
							)
						}
						is HierarchyFlatRow.BoneRow -> {
							val bone = row.bone
							val boneId = bone.id.raw
							val boneSelected = state.selectedDeformerId == boneId
							val boneRowKey = rememberHierarchyRowKey(boneId, itemBoundsMap)
							val isBoneDropTarget = treeDragState.isDragging && treeDragState.hoverTargetId == boneId
							Row(
								modifier = Modifier
									.fillMaxWidth()
									.height(TREE_ROW_HEIGHT_DP.dp)
									.background(
										when {
											isBoneDropTarget -> colors.accent.copy(alpha = 0.28f)
											boneSelected -> colors.accent.copy(alpha = 0.22f)
											else -> Color.Transparent
										},
									)
									.onGloballyPositioned { coords ->
										val parent = containerCoordinates
										if (parent != null && parent.isAttached && coords.isAttached) {
											val topLeft = parent.localPositionOf(coords, Offset.Zero)
											itemBoundsMap[boneRowKey] = ItemLayoutInfo(
												id = boneId,
												targetId = boneId,
												selectId = boneId,
												name = bone.name,
												isDeformer = true,
												currentParentId = bone.parent,
												top = topLeft.y,
												bottom = topLeft.y + coords.size.height,
												isAttached = { coords.isAttached },
											)
										}
									}
									.handCursor()
									.clickable { viewModel.selectDeformer(if (boneSelected) null else boneId) }
									.padding(start = (TREE_BASE_PADDING_DP + row.depth * TREE_INDENT_STEP_DP).dp, end = 6.dp),
								verticalAlignment = Alignment.CenterVertically,
								horizontalArrangement = Arrangement.spacedBy(4.dp),
							) {
								HierarchyTypeIcon(
									kind = HierarchyIconKind.BONE,
									tint = if (boneSelected) colors.accent else colors.textPrimary,
								)
								Box(
									modifier = Modifier
										.size(TREE_CHEVRON_WIDTH_DP.dp)
										.handCursor()
										.clickable(enabled = row.hasChildren) {
											expandedMap[boneId] = !row.isExpanded
										},
									contentAlignment = Alignment.Center,
								) {
									if (row.hasChildren) {
										IconChevron(
											expanded = row.isExpanded,
											modifier = Modifier.size(7.dp),
											tint = if (boneSelected) colors.accent else colors.textMuted,
										)
									}
								}
								Text(
									text = highlightSearchMatches(
										text = bone.name,
										query = searchFilter.query,
										baseColor = if (boneSelected) colors.accent else colors.textPrimary,
										highlightColor = colors.accent,
									),
									style = typography.caption.copy(fontSize = 11.sp),
									maxLines = 1,
									overflow = TextOverflow.Ellipsis,
									modifier = Modifier.weight(1f),
								)
								Text(
									text = tr("canvas.hierarchy.boneBadge"),
									style = typography.caption.copy(fontSize = 9.sp),
									color = colors.textMuted,
								)
							}
						}
						is HierarchyFlatRow.DrawableRow -> {
							DrawableTreeItem(
								drawable = row.drawable,
								depth = row.depth,
								isLastChild = row.isLastChild,
								ancestorHasNextSibling = row.ancestorHasNextSibling,
								model = model,
								state = state,
								viewModel = viewModel,
								treeDragState = treeDragState,
								containerCoordinates = containerCoordinates,
								itemBoundsMap = itemBoundsMap,
								relationUi = relationUi,
								searchFilter = searchFilter,
								ancestorPathActive = row.ancestorPathActive,
								hasSelectedSiblingBelow = row.hasSelectedSiblingBelow,
								onRequestSetOrder = onRequestSetOrder,
								onRequestOpenDeformPaths = onRequestOpenDeformPaths,
								onRequestCreate = onRequestCreate,
								isScrolling = isTreeScrolling,
							)
							val slices = relations.surfaceSlicesOf(row.drawable.id.raw)
							for (slice in slices) {
								val hostLayerId = model.rig.layerIdByDrawableId[row.drawable.id.raw] ?: row.drawable.id.raw
								Row(
									modifier = Modifier
										.fillMaxWidth()
										.height(TREE_ROW_HEIGHT_DP.dp)
										.handCursor()
										.clickable { viewModel.selectLayer(hostLayerId) }
										.padding(start = (TREE_BASE_PADDING_DP + (row.depth + 1) * TREE_INDENT_STEP_DP).dp, end = 6.dp),
									verticalAlignment = Alignment.CenterVertically,
									horizontalArrangement = Arrangement.spacedBy(5.dp),
								) {
									HierarchyTypeIcon(
										kind = HierarchyIconKind.SURFACE_SLICE,
										tint = colors.textMuted,
									)
									Text(
										text = slice.name,
										style = typography.caption.copy(fontSize = 10.5.sp),
										color = colors.textMuted,
										maxLines = 1,
										overflow = TextOverflow.Ellipsis,
										modifier = Modifier.weight(1f),
									)
									Text(
										text = "${tr("canvas.hierarchy.sliceBadge")} #${slice.drawOrder.roundToInt()}",
										style = typography.caption.copy(fontSize = 9.sp),
										color = colors.textMuted,
									)
								}
							}
						}
					}
				}

				items(
					count = underReferenceRows.size,
					key = { idx -> "ref_under_$idx" },
					contentType = { "reference" },
				) { idx ->
					ReferenceTreeRow(underReferenceRows[idx], TREE_BASE_PADDING_DP.dp, state, viewModel)
				}

				item(key = "bottom_root_spacer", contentType = "spacer") {
					Spacer(
						modifier = Modifier
							.fillMaxWidth()
							.height(60.dp),
					)
				}
			}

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

			// Floating drag preview avatar (follows mouse cursor directly, NO bottom banner jitter)
			if (treeDragState.isDragging && treeDragState.draggedItem != null) {
				val dragItem = treeDragState.draggedItem!!
				val hoverTarget = treeDragState.hoverTargetId
				val isClipDrop = treeDragState.hoverDropKind == TreeDropKind.CLIP_MASK
				val isInsertDrop = treeDragState.hoverDropKind == TreeDropKind.INSERT_ABOVE ||
					treeDragState.hoverDropKind == TreeDropKind.INSERT_BELOW
				val hoverLabel = when {
					treeDragState.hoverBlockedReason != null -> "⊘ ${treeDragState.hoverBlockedReason}"
					hoverTarget == null -> "⊘"
					hoverTarget == "ROOT" -> "→ ${tr("canvas.hierarchy.root")}"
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
					else -> "→ " + (deformers.find { it.id.raw == hoverTarget }?.name ?: hoverTarget)
				}
				val isValid = hoverTarget != null
				val previewTint = when {
					!isValid -> colors.error
					isClipDrop && treeDragState.hoverInvertMask -> colors.warning
					else -> colors.accent
				}

				Box(
					modifier = Modifier
						.offset {
							IntOffset(
								x = (treeDragState.currentMousePos.x + 14).roundToInt(),
								y = (treeDragState.currentMousePos.y + 14).roundToInt(),
							)
						}
						.background(colors.panelElevated, RoundedCornerShape(4.dp))
						.border(
							BorderStroke(1.dp, if (isValid) previewTint else colors.textMuted),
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
								tint = colors.accent,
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

				// Right-side clickable relation traces gutter (toggled by toolbar button)
				if (showRelations && relations.hasAnyRelations) {
					val rowHeightPx = with(density) { TREE_ROW_HEIGHT_DP.dp.toPx() }
					val topPadPx = with(density) { 2.dp.toPx() }
					val flatRowsStartIdx = (if (treeDragState.isDragging) 1 else 0) + overReferenceRows.size
					val flatRowsEndIdx = flatRowsStartIdx + flatHierarchy.rows.size
					Box(Modifier.fillMaxHeight().onGloballyPositioned { gutterCoords = it }) {
						HierarchyRelationGutter(
							relations = relations,
							rowMidYByDrawableId = gutterRowMidYByDrawableId,
							focalDrawableIds = focalDrawableIds,
							scrollOffset = {
								val firstIdx = listState.firstVisibleItemIndex
								val firstOff = listState.firstVisibleItemScrollOffset
								gutterRowMidYByDrawableId.clear()
								val visibleItems = listState.layoutInfo.visibleItemsInfo
								val firstVisible = visibleItems.firstOrNull()?.index ?: Int.MAX_VALUE
								val lastVisible = visibleItems.lastOrNull()?.index ?: Int.MIN_VALUE
								val anchor = visibleItems.firstOrNull {
									it.index >= flatRowsStartIdx && it.index < flatRowsEndIdx
								}
								val anchorCenterY = if (anchor != null) topPadPx + anchor.offset + rowHeightPx * 0.5f else 0f
								for ((drawableId, flatIdx) in flatHierarchy.drawableFlatIndexById) {
									val lazyIdx = flatRowsStartIdx + flatIdx
									val measured = if (lazyIdx in firstVisible..lastVisible) rowMidYByDrawableId[drawableId] else null
									if (measured != null) {
										gutterRowMidYByDrawableId[drawableId] = measured
									} else if (anchor != null) {
										gutterRowMidYByDrawableId[drawableId] = anchorCenterY + (lazyIdx - anchor.index) * rowHeightPx
									}
								}
								(firstIdx * 4099 + firstOff) xor flatHierarchy.layoutStamp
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
					onRequestSetOrder = onRequestSetOrder,
				)
			}
		}
	}
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DeformerTreeItem(
	row: HierarchyFlatRow.DeformerRow,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	expandedMap: MutableMap<String, Boolean>,
	deformerChildrenMap: Map<String?, List<Deformer>>,
	treeDragState: TreeDragState,
	containerCoordinates: LayoutCoordinates?,
	itemBoundsMap: MutableMap<Any, ItemLayoutInfo>,
	searchFilter: HierarchySearchFilter = HierarchySearchFilter.Inactive,
	selectedAncestorDeformerIds: Set<String> = emptySet(),
	selectedDescendantLabelByAncestor: Map<String, String> = emptyMap(),
	isScrolling: () -> Boolean = { false },
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	val chain = row.chain
	val depth = row.depth
	val isLastChild = row.isLastChild
	val ancestorHasNextSibling = row.ancestorHasNextSibling
	val ancestorPathActive = row.ancestorPathActive
	val hasSelectedSiblingBelow = row.hasSelectedSiblingBelow
	val isExpanded = row.isExpanded
	val hasChildren = row.hasChildren

	val headDeformer = chain.head
	val tailDeformer = chain.tail
	val headId = headDeformer.id.raw
	val tailId = tailDeformer.id.raw
	val rowKey = rememberHierarchyRowKey(tailId, itemBoundsMap)

	val selectedInChain = chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }
	val isSelected = selectedInChain != null
	val isAncestorOfSelected = !isSelected && chain.deformers.any { it.id.raw in selectedAncestorDeformerIds }
	val collapsedSelectedLabel = if (!isExpanded && isAncestorOfSelected) {
		chain.deformers.asReversed().firstNotNullOfOrNull { selectedDescendantLabelByAncestor[it.id.raw] }
	} else null
	val type = if (tailDeformer is Deformer.Warp) "Warp" else "Rotation"

	val guideColor = colors.textPrimary.copy(alpha = 0.42f)
	val activeGuideColor = if (isSelected) colors.selectionText.copy(alpha = 0.9f) else guideColor

	val isCurrentDragged = treeDragState.isDragging && treeDragState.draggedId == headId
	val isHoverTarget = treeDragState.isDragging && treeDragState.hoverTargetId == tailId

	var isHovered by remember { mutableStateOf(false) }
	var hoveredSegmentId by remember { mutableStateOf<String?>(null) }
	var showMenu by remember { mutableStateOf(false) }
	var menuClickOffset by remember { mutableStateOf(Offset.Zero) }
	var rowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	// Plain HashMap rather than SnapshotStateMap: only read inside pointer hit-testing, never during composition.
	val segmentBoundsInRow = remember { HashMap<String, Rect>() }
	val fallbackSelectId = selectedInChain?.id?.raw ?: tailId

	fun resolveSegmentId(rowLocalPos: Offset): String {
		segmentBoundsInRow.entries.firstOrNull { (_, rect) ->
			rowLocalPos.x >= rect.left && rowLocalPos.x <= rect.right &&
				rowLocalPos.y >= rect.top && rowLocalPos.y <= rect.bottom
		}?.key?.let { return it }
		return hoveredSegmentId ?: fallbackSelectId
	}

	fun beginSegmentPress(segmentId: String, rowLocalPos: Offset) {
		val parent = containerCoordinates
		val coords = rowCoords
		if (parent == null || coords == null || !parent.isAttached || !coords.isAttached) return
		val containerPos = parent.localPositionOf(coords, rowLocalPos)
		val topLeft = parent.localPositionOf(coords, Offset.Zero)
		treeDragState.onPress(
			ItemLayoutInfo(
				id = headId,
				targetId = tailId,
				selectId = segmentId,
				name = chain.displayName,
				isDeformer = true,
				currentParentId = effectiveParent(headId, headDeformer.parent?.raw, state.hierarchyParentOverrides),
				top = topLeft.y,
				bottom = topLeft.y + coords.size.height,
			),
			containerPos,
		)
	}

	val startX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP).dp
	val isOnSelectedPath = isSelected || isAncestorOfSelected
	val pathLineColor = colors.accent

	Box(modifier = Modifier.fillMaxWidth()) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.height(TREE_ROW_HEIGHT_DP.dp)
				.background(
					when {
						isHoverTarget -> colors.accent.copy(alpha = 0.28f)
						isSelected -> colors.selection
						isCurrentDragged -> colors.panelElevated.copy(alpha = 0.45f)
						isHovered -> colors.controlHover.copy(alpha = 0.3f)
						isAncestorOfSelected -> colors.accent.copy(alpha = 0.06f)
						else -> Color.Transparent
					}
				)
				.then(
					if (isHoverTarget) {
						Modifier.border(BorderStroke(1.2.dp, colors.accent), RoundedCornerShape(2.dp))
					} else Modifier
				)
				.onGloballyPositioned { coords ->
					rowCoords = coords
					val parent = containerCoordinates
					if (parent != null && parent.isAttached && coords.isAttached) {
						val topLeft = parent.localPositionOf(coords, Offset.Zero)
						itemBoundsMap[rowKey] = ItemLayoutInfo(
							id = headId,
							targetId = tailId,
							selectId = fallbackSelectId,
							name = chain.displayName,
							isDeformer = true,
							currentParentId = effectiveParent(headId, headDeformer.parent?.raw, state.hierarchyParentOverrides),
							top = topLeft.y,
							bottom = topLeft.y + coords.size.height,
							isAttached = { coords.isAttached },
						)
					}
				}
				.drawBehind {
					val midY = size.height * 0.5f
					val baseStroke = 1.dp.toPx()
					val activeStroke = 2.dp.toPx()

					// Ancestor guidelines (colored & thickened when carrying the root-to-selection path)
					for (a in 0 until depth - 1) {
						if (a < ancestorHasNextSibling.size && ancestorHasNextSibling[a]) {
							val ancDotX = (TREE_BASE_PADDING_DP + a * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
							val active = ancestorPathActive.getOrElse(a) { false }
							drawLine(
								color = if (active) pathLineColor else guideColor,
								start = Offset(ancDotX, 0f),
								end = Offset(ancDotX, size.height),
								strokeWidth = if (active) activeStroke else baseStroke,
							)
						}
					}

					// Immediate parent connection
					if (depth > 0) {
						val parentDotX = (TREE_BASE_PADDING_DP + (depth - 1) * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
						val upperActive = isOnSelectedPath || hasSelectedSiblingBelow
						val lowerActive = !isLastChild && hasSelectedSiblingBelow

						// Upper vertical trunk (0 -> midY)
						drawLine(
							color = if (upperActive) pathLineColor else guideColor,
							start = Offset(parentDotX, 0f),
							end = Offset(parentDotX, midY),
							strokeWidth = if (upperActive) activeStroke else baseStroke,
						)
						// Lower vertical trunk (midY -> bottom) when more siblings follow
						if (!isLastChild) {
							drawLine(
								color = if (lowerActive) pathLineColor else guideColor,
								start = Offset(parentDotX, midY),
								end = Offset(parentDotX, size.height),
								strokeWidth = if (lowerActive) activeStroke else baseStroke,
							)
						}

						// Horizontal branch into type icon
						val branchEndX = (startX + 1.dp).toPx()
						drawLine(
							color = if (isOnSelectedPath) pathLineColor else activeGuideColor,
							start = Offset(parentDotX, midY),
							end = Offset(branchEndX, midY),
							strokeWidth = if (isOnSelectedPath) activeStroke else baseStroke,
						)
					}

					// When expanded with children, draw line from bottom of icon down to row bottom
					if (isExpanded && hasChildren) {
						val myDotX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
						drawLine(
							color = if (isAncestorOfSelected) pathLineColor else guideColor,
							start = Offset(myDotX, midY + (TREE_ICON_SIZE_DP / 2f).dp.toPx()),
							end = Offset(myDotX, size.height),
							strokeWidth = if (isAncestorOfSelected) activeStroke else baseStroke,
						)
					}
				}
				.onPointerEvent(PointerEventType.Enter) {
					if (treeDragState.isPressed || isScrolling()) return@onPointerEvent
					isHovered = true
					val pos = it.changes.firstOrNull()?.position
					val segmentId = if (pos != null) resolveSegmentId(pos) else fallbackSelectId
					hoveredSegmentId = segmentId
					viewModel.setHoveredItem(layerId = null, deformerId = segmentId)
				}
				.onPointerEvent(PointerEventType.Move) {
					if (!isHovered || treeDragState.isPressed || isScrolling()) return@onPointerEvent
					val pos = it.changes.firstOrNull()?.position ?: return@onPointerEvent
					val segmentId = resolveSegmentId(pos)
					if (hoveredSegmentId != segmentId) {
						hoveredSegmentId = segmentId
						viewModel.setHoveredItem(layerId = null, deformerId = segmentId)
					}
				}
				.onPointerEvent(PointerEventType.Exit) {
					if (!isHovered && hoveredSegmentId == null) return@onPointerEvent
					isHovered = false
					hoveredSegmentId = null
					viewModel.setHoveredItem(null, null)
				}
				.onPointerEvent(PointerEventType.Press) { event ->
					if (event.changes.any { it.isConsumed }) return@onPointerEvent
					if (event.button == PointerButton.Secondary) {
						val clickPos = event.changes.firstOrNull()?.position ?: Offset.Zero
						menuClickOffset = clickPos
						val selectId = resolveSegmentId(clickPos)
						if (state.selectedDeformerId != selectId) {
							viewModel.selectDeformer(selectId)
						}
						treeDragState.clear()
						event.changes.firstOrNull()?.consume()
						showMenu = true
					} else if (event.button == PointerButton.Primary) {
						val parent = containerCoordinates
						val coords = rowCoords
						if (parent != null && coords != null && parent.isAttached && coords.isAttached) {
							val localPos = event.changes.firstOrNull()?.position ?: Offset.Zero
							val containerPos = parent.localPositionOf(coords, localPos)
							val info = ItemLayoutInfo(
								id = headId,
								targetId = tailId,
								selectId = resolveSegmentId(localPos),
								name = chain.displayName,
								isDeformer = true,
								currentParentId = headDeformer.parent?.raw,
								top = containerPos.y - localPos.y,
								bottom = containerPos.y - localPos.y + coords.size.height,
							)
							treeDragState.onPress(info, containerPos)
						}
					}
				}
				.padding(start = startX, end = 6.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			// 1. Leading type icon — first (outer) deformer in the compact chain, aligned with guideline
			Spacer(Modifier.width(1.dp))
			val headAwt = ComponentPalette.strong(headId)
			HierarchyTypeIcon(
				kind = deformerIconKind(headDeformer),
				tint = Color(headAwt.red, headAwt.green, headAwt.blue),
			)

			// 2. Folding symbol
			Spacer(Modifier.width(2.dp))
			Box(
				modifier = Modifier
					.size(TREE_CHEVRON_WIDTH_DP.dp)
					.handCursor()
					.clickable(enabled = hasChildren) {
						treeDragState.clear()
						val nextExpanded = !isExpanded
						chain.deformers.forEach { expandedMap[it.id.raw] = nextExpanded }
					},
				contentAlignment = Alignment.Center,
			) {
				if (hasChildren) {
					val chevronTint = if (isSelected) colors.selectionText else colors.accent
					IconChevron(expanded = isExpanded, modifier = Modifier.size(7.dp), tint = chevronTint)
				}
			}
			Spacer(Modifier.width(2.dp))

			// 3. Compact chain: each compacted segment gets its own type icon (VS Code compact folders)
			val isDeformerVis = chain.deformers.all { state.isDeformerVisible(it.id.raw) }
			val selectedSegmentId = selectedInChain?.id?.raw
			val slashColor = when {
				!isDeformerVis -> colors.textDisabled
				isSelected -> colors.selectionText.copy(alpha = 0.55f)
				else -> colors.accent
			}

			Row(
				modifier = Modifier.weight(1f),
				verticalAlignment = Alignment.CenterVertically,
			) {
				chain.deformers.forEachIndexed { index, def ->
					val segmentId = def.id.raw
					val segmentSelected = segmentId == selectedSegmentId
					val segmentHovered = !segmentSelected && segmentId == hoveredSegmentId
					val textColor = when {
						!isDeformerVis -> colors.textDisabled
						segmentSelected -> colors.selectionText
						segmentHovered && isSelected -> colors.selectionText
						segmentHovered -> colors.accentHover
						isSelected -> colors.selectionText.copy(alpha = 0.62f)
						else -> colors.textPrimary
					}
					val iconTint = when {
						!isDeformerVis -> colors.textDisabled
						segmentSelected -> colors.selectionText
						segmentHovered -> colors.accentHover
						else -> {
							val awt = ComponentPalette.strong(segmentId)
							Color(awt.red, awt.green, awt.blue)
						}
					}

					if (index > 0) {
						Text(
							text = " \\ ",
							style = typography.body.copy(fontSize = 11.sp),
							color = slashColor,
							maxLines = 1,
						)
					}

					Row(
						modifier = Modifier
							.then(if (index == chain.deformers.lastIndex) Modifier.weight(1f, fill = false) else Modifier)
							.handCursor()
							.onGloballyPositioned { coords ->
								val row = rowCoords
								if (row != null && row.isAttached && coords.isAttached) {
									val topLeft = row.localPositionOf(coords, Offset.Zero)
									segmentBoundsInRow[segmentId] = Rect(
										offset = topLeft,
										size = Size(coords.size.width.toFloat(), coords.size.height.toFloat()),
									)
								}
							}
							.onPointerEvent(PointerEventType.Enter) {
								if (treeDragState.isPressed || isScrolling()) return@onPointerEvent
								if (hoveredSegmentId != segmentId) {
									hoveredSegmentId = segmentId
									viewModel.setHoveredItem(layerId = null, deformerId = segmentId)
								}
							}
							.onPointerEvent(PointerEventType.Press) { event ->
								if (event.button == PointerButton.Secondary) {
									// The menu anchors to the chain row, so the segment-local press has to be
									// moved into row coordinates before it can position the popup.
									val localPress = event.changes.firstOrNull()?.position ?: Offset.Zero
									menuClickOffset = (segmentBoundsInRow[segmentId]?.topLeft ?: Offset.Zero) + localPress
									if (state.selectedDeformerId != segmentId) {
										viewModel.selectDeformer(segmentId)
									}
									treeDragState.clear()
									event.changes.firstOrNull()?.consume()
									showMenu = true
								} else if (event.button == PointerButton.Primary) {
									val row = rowCoords
									val localInSegment = event.changes.firstOrNull()?.position ?: Offset.Zero
									val rowLocal = if (row != null && row.isAttached) {
										segmentBoundsInRow[segmentId]?.let { it.topLeft + localInSegment } ?: localInSegment
									} else localInSegment
									beginSegmentPress(segmentId, rowLocal)
									event.changes.firstOrNull()?.consume()
								}
							},
						verticalAlignment = Alignment.CenterVertically,
					) {
						if (index > 0) {
							HierarchyTypeIcon(
								kind = deformerIconKind(def),
								tint = iconTint,
								modifier = Modifier.size(10.dp),
							)
							Spacer(Modifier.width(2.dp))
						}
						Text(
							text = highlightSearchMatches(
								text = def.name,
								query = if (searchFilter.isMatch(segmentId)) searchFilter.query else "",
								baseColor = textColor,
								highlightColor = if (segmentSelected || isSelected) colors.selectionText else colors.accent,
							),
							style = typography.body.copy(
								fontSize = 11.sp,
								fontWeight = if (segmentSelected || segmentHovered) FontWeight.SemiBold else FontWeight.Normal,
								textDecoration = if (segmentHovered) TextDecoration.Underline else TextDecoration.None,
							),
							maxLines = 1,
							overflow = TextOverflow.Ellipsis,
						)
					}
				}
			}

			if (collapsedSelectedLabel != null) {
				Text(
					text = collapsedSelectedLabel,
					style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
					color = colors.accent,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
					modifier = Modifier.widthIn(max = 88.dp),
				)
				Spacer(Modifier.width(3.dp))
			}

			if (tailDeformer !is Deformer.Warp) {
				Text(
					text = "[$type]",
					style = typography.monoSmall.copy(fontSize = 9.sp),
					color = if (isSelected) colors.selectionText.copy(alpha = 0.7f) else colors.textMuted,
				)
			}

			Spacer(Modifier.width(4.dp))
			Box(
				modifier = Modifier
					.size(16.dp)
					.handCursor()
					.clickable {
						treeDragState.clear()
						val nextVis = !isDeformerVis
						chain.deformers.forEach { viewModel.setDeformerVisibility(it.id.raw, nextVis) }
					},
				contentAlignment = Alignment.Center,
			) {
				IconEye(
					visible = isDeformerVis,
					modifier = Modifier.size(12.dp),
					tint = if (isDeformerVis) (if (isSelected) colors.selectionText else colors.textMuted) else colors.textDisabled.copy(alpha = 0.5f),
				)
			}
		}

        val menuFocus = selectedInChain ?: tailDeformer
        PressMenu(expanded = showMenu, onDismissRequest = { showMenu = false }, press = menuClickOffset) {
            DeformerMenu(menuFocus, chain.deformers.map { it.id.raw }, state, viewModel, close = { showMenu = false },
                expandBranch = {
                    chain.deformers.forEach { expandedMap[it.id.raw] = true }
                    fun expandRecursive(id: String) {
                        expandedMap[id] = true
                        deformerChildrenMap[id]?.forEach { expandRecursive(it.id.raw) }
                    }
                    expandRecursive(tailId)
                }, collapseBranch = { chain.deformers.forEach { expandedMap[it.id.raw] = false } }, onRequestCreate = onRequestCreate)
        }
	}
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DrawableTreeItem(
	drawable: io.github.psd2live.rig.model.Drawable,
	depth: Int,
	isLastChild: Boolean,
	ancestorHasNextSibling: List<Boolean>,
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	treeDragState: TreeDragState,
	containerCoordinates: LayoutCoordinates?,
	itemBoundsMap: MutableMap<Any, ItemLayoutInfo>,
	relationUi: HierarchyRelationUiContext,
	searchFilter: HierarchySearchFilter = HierarchySearchFilter.Inactive,
	ancestorPathActive: List<Boolean> = emptyList(),
	hasSelectedSiblingBelow: Boolean = false,
	onRequestSetOrder: ((targetId: String, name: String, currentOrder: Float, defaultOrder: Float, isOverridden: Boolean) -> Unit)? = null,
	onRequestOpenDeformPaths: ((String) -> Unit)? = null,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
	isScrolling: () -> Boolean = { false },
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val relations = relationUi.relations
	val showRelations = relationUi.showRelations
	val highlight = relationUi.highlight
	val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy

	val hoverPreviewHost = LocalHierarchyHoverPreview.current
	DisposableEffect(drawable.id, hoverPreviewHost, relationUi.rowMidYByDrawableId) {
		onDispose {
			if ((hoverPreviewHost?.value as? HierarchyHoverPreview.Mesh)?.drawableId == drawable.id.raw) {
				hoverPreviewHost?.value = null
			}
			relationUi.rowMidYByDrawableId.remove(drawable.id.raw)
		}
	}
	val isCopyDrawable = drawable.id.raw in model.rig.seeThroughCopies
	val ownLayerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw]
	val layerId = if (isCopyDrawable) null else ownLayerId
	val itemId = layerId ?: drawable.id.raw
	val isLayerSelected = itemId == state.selectedLayerId || itemId in state.selectedLayerIds
	val visibilityLayerId = ownLayerId ?: model.rig.layerIdByDrawableId[drawable.id.raw]
	val isSelfVisible = visibilityLayerId == null || state.isLayerVisible(visibilityLayerId)
	val isEffectiveVisible = visibilityLayerId == null || visibilityLayerId in state.effectiveVisibleLayerIds

	if (!searchFilter.active) {
		// Visible in normal mode
	} else if (!searchFilter.isVisible(drawable.id.raw)) {
		return
	}
	val rowKey = rememberHierarchyRowKey(drawable.id.raw, itemBoundsMap)
	val reference = layerId?.takeIf { it in state.layout.referenceLayerIds }?.let { referenceLayerRow(state, it, drawable.name) }

	val maskBinding = relations.maskBindingOf(drawable.id.raw)
	val maskedMembers = relations.maskedMembersOf(drawable.id.raw)

	val guideColor = colors.textPrimary.copy(alpha = 0.42f)
	val activeGuideColor = if (isLayerSelected) colors.selectionText.copy(alpha = 0.9f) else guideColor

	val isCurrentDragged = treeDragState.isDragging && treeDragState.draggedId == itemId
	val isClipDropTarget = treeDragState.isDragging &&
		treeDragState.hoverDropKind == TreeDropKind.CLIP_MASK &&
		treeDragState.hoverTargetId == drawable.id.raw

	var isHovered by remember { mutableStateOf(false) }
	var showMenu by remember { mutableStateOf(false) }
	var showMaskPopover by remember { mutableStateOf(false) }
	var showMembersPopover by remember { mutableStateOf(false) }
	var menuClickOffset by remember { mutableStateOf(Offset.Zero) }
	var rowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

	val startX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP).dp
	val rowHeight = TREE_ROW_HEIGHT_DP.dp
	val layerDotAwt = if (layerId != null) ComponentPalette.strong(layerId) else java.awt.Color.GRAY

	val relationBg = when {
		isClipDropTarget -> (if (treeDragState.hoverInvertMask) colors.warning else colors.accent).copy(alpha = 0.26f)
		isLayerSelected -> colors.selection
		isCurrentDragged -> colors.panelElevated.copy(alpha = 0.45f)
		isHovered -> colors.controlHover.copy(alpha = 0.3f)
		else -> Color.Transparent
	}

	val actualParentDeformer = effectiveParent(drawable.id.raw, drawable.parentDeformerId?.raw, state.hierarchyParentOverrides)

	Box(modifier = Modifier.fillMaxWidth()) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.height(rowHeight)
				.background(relationBg)
				.then(
					if (isClipDropTarget) {
						Modifier.border(BorderStroke(1.dp, if (treeDragState.hoverInvertMask) colors.warning else colors.accent))
					} else Modifier
				)
				.onGloballyPositioned { coords ->
					rowCoords = coords
					if (!isScrolling() && (hoverPreviewHost?.value as? HierarchyHoverPreview.Mesh)?.drawableId == drawable.id.raw) {
						hoverPreviewHost?.value = HierarchyHoverPreview.Mesh(drawable.id.raw, coords.positionInRoot().y + coords.size.height / 2f)
					}
					val parent = containerCoordinates
					if (parent != null && parent.isAttached && coords.isAttached) {
						val topLeft = parent.localPositionOf(coords, Offset.Zero)
						val bottom = topLeft.y + coords.size.height
						relationUi.rowMidYByDrawableId[drawable.id.raw] = (topLeft.y + bottom) * 0.5f
						itemBoundsMap[rowKey] = ItemLayoutInfo(
							id = itemId,
							targetId = itemId,
							selectId = itemId,
							name = drawable.name,
							isDeformer = false,
							currentParentId = actualParentDeformer,
							top = topLeft.y,
							bottom = bottom,
							objectId = drawable.id.raw,
							isAttached = { coords.isAttached },
						)
					}
				}
				.drawBehind {
					val midY = size.height * 0.5f
					val baseStroke = 1.dp.toPx()
					val activeStroke = 2.dp.toPx()
					val pathLineColor = colors.accent

					// Ancestor guidelines (colored & thickened along root-to-selection path)
					for (a in 0 until depth - 1) {
						if (a < ancestorHasNextSibling.size && ancestorHasNextSibling[a]) {
							val ancDotX = (TREE_BASE_PADDING_DP + a * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
							val active = ancestorPathActive.getOrElse(a) { false }
							drawLine(
								color = if (active) pathLineColor else guideColor,
								start = Offset(ancDotX, 0f),
								end = Offset(ancDotX, size.height),
								strokeWidth = if (active) activeStroke else baseStroke,
							)
						}
					}

					// Immediate parent connection
					if (depth > 0) {
						val parentDotX = (TREE_BASE_PADDING_DP + (depth - 1) * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
						val upperActive = isLayerSelected || hasSelectedSiblingBelow
						val lowerActive = !isLastChild && hasSelectedSiblingBelow
						val branchColor = if (isLayerSelected) pathLineColor else activeGuideColor

						// Upper vertical trunk (0 -> midY)
						drawLine(
							color = if (upperActive) pathLineColor else guideColor,
							start = Offset(parentDotX, 0f),
							end = Offset(parentDotX, midY),
							strokeWidth = if (upperActive) activeStroke else baseStroke,
						)
						// Lower vertical trunk (midY -> bottom) when more siblings follow
						if (!isLastChild) {
							drawLine(
								color = if (lowerActive) pathLineColor else guideColor,
								start = Offset(parentDotX, midY),
								end = Offset(parentDotX, size.height),
								strokeWidth = if (lowerActive) activeStroke else baseStroke,
							)
						}

						// Horizontal branch into type icon
						val branchEndX = (startX + 1.dp).toPx()
						drawLine(
							color = branchColor,
							start = Offset(parentDotX, midY),
							end = Offset(branchEndX, midY),
							strokeWidth = if (isLayerSelected) activeStroke else baseStroke,
						)
					}
				}
				.onPointerEvent(PointerEventType.Enter) {
					if (treeDragState.isPressed || isScrolling()) return@onPointerEvent
					isHovered = true
					hoverPreviewHost?.value = rowCoords?.takeIf { it.isAttached && drawable.mesh != null }?.let {
						HierarchyHoverPreview.Mesh(drawable.id.raw, it.positionInRoot().y + it.size.height / 2f)
					}
					viewModel.setHoveredItem(layerId = itemId, deformerId = null)
				}
				.onPointerEvent(PointerEventType.Exit) {
					if (!isHovered) return@onPointerEvent
					isHovered = false
					if ((hoverPreviewHost?.value as? HierarchyHoverPreview.Mesh)?.drawableId == drawable.id.raw) {
						hoverPreviewHost?.value = null
					}
					viewModel.setHoveredItem(null, null)
				}
				.onPointerEvent(PointerEventType.Press) { event ->
					if (hoverPreviewHost?.value is HierarchyHoverPreview.Mesh) hoverPreviewHost.value = null
					if (event.button == PointerButton.Secondary) {
						if (reference != null || layerId != null) {
							val clickPos = event.changes.firstOrNull()?.position ?: Offset.Zero
							menuClickOffset = clickPos
							if (layerId != null && !isLayerSelected) {
								viewModel.selectLayer(layerId)
							}
							treeDragState.clear()
							event.changes.firstOrNull()?.consume()
							showMenu = true
						}
					} else if (event.button == PointerButton.Primary) {
						val parent = containerCoordinates
						val coords = rowCoords
						if (parent != null && coords != null && parent.isAttached && coords.isAttached) {
							val localPos = event.changes.firstOrNull()?.position ?: Offset.Zero
							val containerPos = parent.localPositionOf(coords, localPos)
							val info = ItemLayoutInfo(
								id = itemId,
								targetId = itemId,
								selectId = itemId,
								name = drawable.name,
								isDeformer = false,
								currentParentId = actualParentDeformer,
								top = containerPos.y - localPos.y,
								bottom = containerPos.y - localPos.y + coords.size.height,
								objectId = drawable.id.raw,
							)
							treeDragState.onPress(info, containerPos)
						}
					}
				}
				.padding(start = startX, end = 6.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			// 1. Drawable / ArtMesh preview icon (14dp centered at 7dp, aligned with 12dp deformer icons + 1dp spacer)
			if (reference != null) {
				Spacer(Modifier.width(1.dp))
				IconReferenceImage(if (isLayerSelected) colors.selectionText else colors.accent, 12.dp)
				// 2. 14dp slot aligned with deformer chevron
				Spacer(Modifier.width(14.dp))
			} else {
				ArtMeshIcon(
					model = model,
					drawable = drawable,
					size = 14.dp,
					selected = isLayerSelected,
					alpha = if (isEffectiveVisible) 1f else 0.45f,
					fallbackTint = Color(layerDotAwt.red, layerDotAwt.green, layerDotAwt.blue),
				)
				// 2. 13dp slot keeps text aligned at the exact same 27dp X as deformers & reference rows
				Spacer(Modifier.width(13.dp))
			}

			val nameColor = when {
				!isEffectiveVisible -> colors.textDisabled
				isLayerSelected -> colors.selectionText
				else -> colors.textPrimary
			}
			Text(
				text = highlightSearchMatches(
					text = drawable.name,
					query = if (searchFilter.isMatch(drawable.id.raw)) searchFilter.query else "",
					baseColor = nameColor,
					highlightColor = if (isLayerSelected) colors.selectionText else colors.accent,
				),
				style = typography.body.copy(fontSize = 11.sp),
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)

			// Keep tree rows clean without inline mask/relation tags; relations are shown via the right-side clickable traces (Hybrid) or Topology View.

			val owner = remember(model, drawable.id) {
				model.config.rigEdits.skeleton?.bones?.firstOrNull { drawable.id.raw in it.drawableIds }
			}
			if (owner != null) {
				val editor = skeletonEditor(state, viewModel)
				Text(owner.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
					style = typography.caption, color = colors.accent,
					modifier = Modifier.widthIn(max = 80.dp).clickable { editor.selectSkeleton(owner.id) }.padding(horizontal = 3.dp))
			}
			if (reference?.pinned == true) {
				IconPin(true, Modifier.size(11.dp), if (isLayerSelected) colors.selectionText else colors.accent)
				Spacer(Modifier.width(4.dp))
			}
			// Visibility Eye icon
			if (layerId != null) {
				Spacer(Modifier.width(4.dp))
				Box(
					modifier = Modifier
						.size(16.dp)
						.handCursor()
						.clickable {
							treeDragState.clear()
							viewModel.toggleLayerVisibility(layerId)
						},
					contentAlignment = Alignment.Center,
				) {
					IconEye(
						visible = isSelfVisible,
						modifier = Modifier.size(12.dp),
						tint = if (isSelfVisible) (if (!isEffectiveVisible) colors.textDisabled else if (isLayerSelected) colors.selectionText else colors.textMuted) else colors.textDisabled.copy(alpha = 0.5f),
					)
				}
			}
		}

		// Inline mask quick-edit popover
		if (showMaskPopover) {
			Popup(
				alignment = Alignment.BottomStart,
				offset = IntOffset(startX.value.roundToInt() + 16, 2),
				onDismissRequest = { showMaskPopover = false },
				properties = PopupProperties(focusable = true),
			) {
				DrawableMaskPopover(
					drawable = drawable,
					binding = maskBinding,
					allDrawables = relationUi.allDrawables,
					relations = relations,
					editable = editable,
					onApplyMask = { maskId, replace, invert -> viewModel.applyClipMask(listOf(drawable.id.raw), maskId, replace, invert) },
					onRemoveMask = { maskId -> viewModel.removeClipMask(drawable.id.raw, maskId) },
					onSetInvert = { inv -> viewModel.setInvertMask(listOf(drawable.id.raw), inv) },
					onClearMasks = { viewModel.clearClipMasks(listOf(drawable.id.raw)) },
					onPickFromCanvas = { viewModel.beginClipMaskPick(drawable.id.raw) },
					onRevealDrawable = relationUi.onRevealDrawable,
					onDismiss = { showMaskPopover = false },
				)
			}
		}

		// Inline mask-source members popover
		if (showMembersPopover) {
			Popup(
				alignment = Alignment.BottomEnd,
				offset = IntOffset(-16, 2),
				onDismissRequest = { showMembersPopover = false },
				properties = PopupProperties(focusable = true),
			) {
				MaskSourceMembersPopover(
					maskDrawable = drawable,
					members = maskedMembers,
					allDrawables = relationUi.allDrawables,
					relations = relations,
					editable = editable,
					onAddMember = { targetId -> viewModel.applyClipMask(listOf(targetId), drawable.id.raw, replace = false, invert = null) },
					onRemoveMember = { targetId -> viewModel.removeClipMask(targetId, drawable.id.raw) },
					onRevealDrawable = relationUi.onRevealDrawable,
					onDismiss = { showMembersPopover = false },
				)
			}
		}

		val menuSelectionCount = if (layerId != null && layerId in state.selectedLayerIds)
			state.selectedLayerIds.size else 1
		PressMenu(expanded = showMenu, onDismissRequest = { showMenu = false }, press = menuClickOffset) {
			if (reference != null) ReferenceMenu(reference, state, viewModel, close = { showMenu = false })
			else ArtMeshMenu(drawable, layerId, actualParentDeformer,
				state, viewModel, close = { showMenu = false }, onRequestSetOrder = onRequestSetOrder, onRequestCreate = onRequestCreate,
				selectionCount = menuSelectionCount, onOpenMaskPopover = { showMaskPopover = true })
		}
	}
}
