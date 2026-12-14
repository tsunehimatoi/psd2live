package io.github.psd2live.ui.views

import io.github.psd2live.ui.components.CompactButton

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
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
import io.github.psd2live.ui.components.IconContextualWarp
import io.github.psd2live.ui.components.IconPin
import io.github.psd2live.ui.components.IconMeshWireframe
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

	val meshPreviewHover = remember(model) { mutableStateOf<MeshPreviewHover?>(null) }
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
						CompositionLocalProvider(LocalMeshPreviewHover provides meshPreviewHover) {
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

		// Dock panels clip to their rounded chrome; float the mesh card past the right edge
		// onto the canvas, matching HierarchyView's overlay without being cropped.
		if (model != null) {
			meshPreviewHover.value?.let { hover ->
				val panel = rowCoords?.takeIf { it.isAttached }
				if (panel != null) {
					val originY = panel.positionInRoot().y
					val anchorY = hover.centerYInRoot - originY
					val sidePx = with(density) { 180.dp.toPx() }
					val top = (anchorY - sidePx / 2).coerceIn(0f, (panel.size.height - sidePx).coerceAtLeast(0f))
					Popup(
						alignment = Alignment.TopStart,
						offset = IntOffset(panel.size.width, top.roundToInt()),
						properties = PopupProperties(focusable = false, clippingEnabled = false),
					) {
						Box(Modifier.size(188.dp, 180.dp)) {
							HierarchyMeshPreview(model, hover.drawableId, 0.dp, sidePx / 2)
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

private enum class HierarchyIconKind { WARP, ROTATION, MESH }

@Composable
private fun HierarchyTypeIcon(
	kind: HierarchyIconKind,
	tint: Color,
	modifier: Modifier = Modifier.size(TREE_ICON_SIZE_DP.dp),
) {
	when (kind) {
		HierarchyIconKind.WARP -> IconWarpDeformer(tint = tint, modifier = modifier)
		HierarchyIconKind.ROTATION -> IconRotationDeformer(modifier = modifier, tint = tint)
		HierarchyIconKind.MESH -> IconMeshWireframe(tint = tint, modifier = modifier)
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
): HierarchySearchFilter {
	val query = queryRaw.trim()
	if (query.isEmpty()) return HierarchySearchFilter.Inactive

	val deformerById = deformers.associateBy { it.id.raw }
	val drawableById = drawables.associateBy { it.id.raw }

	val matched = linkedSetOf<String>()
	for (d in deformers) {
		if (d.name.contains(query, ignoreCase = true)) matched += d.id.raw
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
		for (child in drawableChildren[id].orEmpty()) {
			visible += child.id.raw
		}
	}

	for (id in matched) {
		if (id in deformerById) {
			val hasKids = deformerChildren[id].orEmpty().isNotEmpty() || drawableChildren[id].orEmpty().isNotEmpty()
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
): CompactedDeformerChain {
	val list = mutableListOf(start)
	var current = start
	while (true) {
		val cDefs = deformerChildrenMap[current.id.raw].orEmpty()
		val cDraws = drawableChildrenMap[current.id.raw].orEmpty()
		if (cDefs.size == 1 && cDraws.isEmpty()) {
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

internal enum class TreeDropKind { REPARENT, CLIP_MASK }

internal class TreeDragState {
	var draggedItem by mutableStateOf<ItemLayoutInfo?>(null)
	var hoverTargetId by mutableStateOf<String?>(null)
	var hoverDropKind by mutableStateOf(TreeDropKind.REPARENT)
	var hoverInvertMask by mutableStateOf(false)
	var hoverBlockedReason by mutableStateOf<String?>(null)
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
				} else if (!dItem.isDeformer && hit.objectId != dItem.objectId && canClipTarget(hit.objectId)) {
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
		onSelectItem: (ItemLayoutInfo) -> Unit,
	) {
		val item = draggedItem
		val target = hoverTargetId
		val kind = hoverDropKind
		val invert = hoverInvertMask
		val dropPos = currentMousePos
		val wasDragging = isDragging

		if (wasDragging && item != null && target != null) {
			if (kind == TreeDropKind.CLIP_MASK) {
				onClipDrop(item, target, invert, dropPos)
			} else {
				val newParent = if (target == "ROOT") null else target
				if (newParent != item.currentParentId) {
					viewModel.reparentItem(item.objectId, newParent)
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
		isDragging = false
		isPressed = false
		pressPos = Offset.Zero
		currentMousePos = Offset.Zero
	}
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
	val drawableById = remember(drawables) { drawables.associateBy { it.id.raw } }
	val deformerNameById = remember(deformers) { deformers.associate { it.id.raw to it.name } }
	val parentOverrides = state.hierarchyParentOverrides

	var sort by remember { mutableStateOf(HierarchySort.decode(AppSettings.hierarchySort)) }
	var viewMode by remember { mutableStateOf(HierarchyViewMode.decode(AppSettings.hierarchyViewMode)) }
	var pendingClipDrop by remember { mutableStateOf<PendingClipDrop?>(null) }
	val compactExpandedMap = remember(model) { mutableStateMapOf<String, Boolean>() }
	val rowMidYByDrawableId = remember(model) { mutableStateMapOf<String, Float>() }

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
			for ((drawableId, layerId) in model.rig.layerIdByDrawableId) {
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
	val revealDrawable: (String) -> Unit = { targetDrawableId ->
		val deformerById = deformers.associateBy { it.id.raw }
		val target = drawableById[targetDrawableId]
		var parent = target?.let { effectiveParent(it.id.raw, it.parentDeformerId?.raw, parentOverrides) }
		val seen = HashSet<String>()
		while (parent != null && seen.add(parent)) {
			expandedMap[parent] = true
			parent = effectiveParent(parent, deformerById[parent]?.parent?.raw, parentOverrides)
		}
		relations.compactMaskHostOf(targetDrawableId)?.let { compactExpandedMap[it] = true }
		relations.depthSplitOf(targetDrawableId)?.let { compactExpandedMap[it.backDrawableId] = true }
		viewModel.selectDrawables(listOf(targetDrawableId))
	}
	val relationUi = HierarchyRelationUiContext(
		viewMode = viewMode,
		relations = relations,
		highlight = relationHighlight,
		compactExpandedMap = compactExpandedMap,
		rowMidYByDrawableId = rowMidYByDrawableId,
		allDrawables = drawables,
		drawableById = drawableById,
		deformerNameById = deformerNameById,
		onRevealDrawable = revealDrawable,
	)

	val rootDeformers = deformerChildrenMap[null].orEmpty()
	val rootDrawables = drawableChildrenMap[null].orEmpty()

	// Resolve compacted chains for root deformers
	val rootChains = remember(rootDeformers, deformerChildrenMap, drawableChildrenMap) {
		rootDeformers.map { resolveCompactedChain(it, deformerChildrenMap, drawableChildrenMap) }
	}

	val searchFilter = remember(searchQuery, deformers, drawables, deformerChildrenMap, drawableChildrenMap, parentOverrides) {
		buildHierarchySearchFilter(
			queryRaw = searchQuery,
			deformers = deformers,
			drawables = drawables,
			deformerChildren = deformerChildrenMap,
			drawableChildren = drawableChildrenMap,
			overrides = parentOverrides,
		)
	}

	// Expand ancestors/matches outside composition so search can reveal nested hits.
	LaunchedEffect(searchFilter.expandIds, searchFilter.active) {
		if (!searchFilter.active) return@LaunchedEffect
		for (id in searchFilter.expandIds) {
			expandedMap[id] = true
		}
	}

	val scrollState = rememberScrollState()

	// Images and materials dropped from the system or library go where the pointer marks: into a deformer row,
	// just in front of or behind a mesh row (its upper or lower half), or at the root below the rows.
	val treeDropZone = Modifier.fileDropZone(viewModel.fileDrops, "hierarchy") { carried, local, _ ->
		val draggedMaterial = carried.material
		val draggedFolder = draggedMaterial != null && state.layout.materials.folder(draggedMaterial.id) != null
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
			HierarchyViewModeButton(viewMode) { next ->
				viewMode = next
				AppSettings.hierarchyViewMode = next.encode()
			}
			HierarchySortMenu(sort) { next ->
				sort = next
				AppSettings.hierarchySort = next.takeUnless { it.isDefault }?.encode()
			}
			PanelExpandCollapseButtons(
				onExpandAll = {
					deformers.forEach { expandedMap[it.id.raw] = true }
					compactExpandedMap.keys.forEach { compactExpandedMap[it] = true }
				},
				onCollapseAll = {
					deformers.forEach { expandedMap[it.id.raw] = false }
					drawables.forEach { compactExpandedMap[it.id.raw] = false }
				},
			)
		}

		// Tree Body with Container Hit-Testing & Overlay and Draw Order Ruler
		Row(
			modifier = Modifier
				.weight(1f)
				.fillMaxWidth()
				.tutorialTarget(TutorialTargetId.HIERARCHY_TREE)
				.onGloballyPositioned { treeRowCoords = it },
		) {
			Column(
				modifier = Modifier
					.weight(1f)
					.fillMaxHeight(),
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
							val drop = treeDrop ?: return@drawWithContent
							val line = 2.dp.toPx()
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
								val orderedLayers = itemBoundsMap.values
									.filter { !it.isDeformer && it.isAttached() }
									.sortedBy { it.top }
									.map { it.selectId }
									.distinct()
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
			Column(
				modifier = Modifier
					.fillMaxSize()
					.verticalScroll(scrollState)
					.padding(vertical = 2.dp),
			) {
				// Root drop zone banner (visible while dragging)
				val isRootTarget = treeDragState.isDragging && treeDragState.hoverTargetId == "ROOT"
				if (treeDragState.isDragging) {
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

				val selectedAncestorDeformerIds = remember(model, state.selectedLayerId, state.selectedDeformerId, state.hierarchyParentOverrides) {
					val ancestors = mutableSetOf<String>()
					val deformerById = model.rig.puppet.deformers.associateBy { it.id.raw }
					fun collectAncestors(startParent: String?) {
						var parent = startParent
						val seen = mutableSetOf<String>()
						while (parent != null && seen.add(parent)) {
							ancestors.add(parent)
							parent = state.hierarchyParentOverrides[parent] ?: deformerById[parent]?.parent?.raw
						}
					}
					state.selectedLayerId?.let { layerId ->
						val drawableId = model.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == layerId }?.key
						val drawable = drawableId?.let { id -> model.rig.puppet.drawables.firstOrNull { it.id.raw == id } }
						collectAncestors(drawable?.let { state.hierarchyParentOverrides[it.id.raw] ?: it.parentDeformerId?.raw })
					}
					state.selectedDeformerId?.let { deformerId ->
						val deformer = deformerById[deformerId]
						collectAncestors(state.hierarchyParentOverrides[deformerId] ?: deformer?.parent?.raw)
					}
					ancestors
				}

				val selectedDescendantLabelByAncestor = remember(
					model, state.selectedLayerId, state.selectedDeformerId, state.hierarchyParentOverrides, selectedAncestorDeformerIds,
				) {
					if (selectedAncestorDeformerIds.isEmpty()) emptyMap()
					else {
						val label = when {
							state.selectedLayerId != null -> {
								val drawableId = model.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == state.selectedLayerId }?.key
								model.rig.puppet.drawables.firstOrNull { it.id.raw == drawableId }?.name
									?: state.selectedLayerId
							}
							state.selectedDeformerId != null ->
								model.rig.puppet.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }?.name
									?: state.selectedDeformerId
							else -> null
						}
						if (label == null) emptyMap()
						else selectedAncestorDeformerIds.associateWith { label }
					}
				}

				// References are members of the hierarchy: images in front of the model above it, those behind below it,
				// and reference layers where they sit in the stack.
				if (!searchFilter.active) for (row in referenceRows(state, under = false)) ReferenceTreeRow(row, TREE_BASE_PADDING_DP.dp, state, viewModel)
				val visibleRootDrawables = if (!searchFilter.active && viewMode == HierarchyViewMode.COMPACT) {
					rootDrawables.filterNot { relationUi.isHoistedInCompact(it.id.raw) }
				} else {
					rootDrawables
				}
				for ((index, chain) in rootChains.withIndex()) {
					val isLast = index == rootChains.lastIndex && visibleRootDrawables.isEmpty()
					DeformerTreeItem(
						chain = chain,
						depth = 0,
						isLastChild = isLast,
						ancestorHasNextSibling = emptyList(),
						model = model,
						state = state,
						viewModel = viewModel,
						expandedMap = expandedMap,
						deformerChildrenMap = deformerChildrenMap,
						drawableChildrenMap = drawableChildrenMap,
						treeDragState = treeDragState,
						containerCoordinates = containerCoordinates,
						itemBoundsMap = itemBoundsMap,
						relationUi = relationUi,
						searchFilter = searchFilter,
						selectedAncestorDeformerIds = selectedAncestorDeformerIds,
						selectedDescendantLabelByAncestor = selectedDescendantLabelByAncestor,
						onRequestSetOrder = onRequestSetOrder,
						onRequestOpenDeformPaths = onRequestOpenDeformPaths,
						onRequestCreate = onRequestCreate,
					)
				}
				for ((index, drawable) in visibleRootDrawables.withIndex()) {
					val isLast = index == visibleRootDrawables.lastIndex
					DrawableTreeItem(
						drawable = drawable,
						depth = 0,
						isLastChild = isLast,
						ancestorHasNextSibling = emptyList(),
						model = model,
						state = state,
						viewModel = viewModel,
						treeDragState = treeDragState,
						containerCoordinates = containerCoordinates,
						itemBoundsMap = itemBoundsMap,
						relationUi = relationUi,
						searchFilter = searchFilter,
						onRequestSetOrder = onRequestSetOrder,
						onRequestOpenDeformPaths = onRequestOpenDeformPaths,
						onRequestCreate = onRequestCreate,
					)
				}

				if (!searchFilter.active) for (row in referenceRows(state, under = true)) ReferenceTreeRow(row, TREE_BASE_PADDING_DP.dp, state, viewModel)

				// Empty area at the bottom also accepts dropping onto ROOT
				Spacer(
					modifier = Modifier
						.fillMaxWidth()
						.height(60.dp),
				)
			}

			// Prompt menu when dropping a drawable that already has masks onto another drawable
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
				val hoverLabel = when {
					treeDragState.hoverBlockedReason != null -> "⊘ ${treeDragState.hoverBlockedReason}"
					hoverTarget == null -> "⊘"
					hoverTarget == "ROOT" -> "→ ${tr("canvas.hierarchy.root")}"
					isClipDrop -> {
						val targetName = relations.nameOf(hoverTarget)
						if (treeDragState.hoverInvertMask) tr("canvas.hierarchy.maskDropPreviewInvert", targetName)
						else tr("canvas.hierarchy.maskDropPreviewClip", targetName)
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
						val dragKind = if (dragItem.isDeformer) {
							val def = deformers.find { it.id.raw == dragItem.targetId }
								?: deformers.find { it.id.raw == dragItem.id }
							def?.let { deformerIconKind(it) } ?: HierarchyIconKind.WARP
						} else {
							HierarchyIconKind.MESH
						}
						if (isClipDrop && isValid) {
							if (treeDragState.hoverInvertMask) IconInvertMask(Modifier.size(11.dp), colors.warning)
							else IconClipMask(Modifier.size(11.dp), colors.accent)
						} else {
							HierarchyTypeIcon(
								kind = dragKind,
								tint = if (dragItem.isDeformer) colors.accent else colors.textPrimary,
								modifier = Modifier.size(11.dp),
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

				// Hybrid mode: right-side relation curves gutter
				if (viewMode == HierarchyViewMode.HYBRID && relations.hasAnyRelations) {
					HierarchyRelationGutter(
						relations = relations,
						rowMidYByDrawableId = rowMidYByDrawableId,
						focalDrawableIds = focalDrawableIds,
					)
				}
			}

			// Native mode: standalone collapsible drawer below the tree for Glues & Depth Splits
			if (viewMode == HierarchyViewMode.NATIVE) {
				HierarchyExternalRelationsDrawer(
					relations = relations,
					selectedDrawableIds = selectedDrawableIds,
					onSelectDrawables = { viewModel.selectDrawables(it) },
				)
			}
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
									val widthDp = with(density) { rulerWidthPx.toDp() }
									viewModel.setDrawOrderRulerWidth(widthDp.value)
								}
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

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DeformerTreeItem(
	chain: CompactedDeformerChain,
	depth: Int,
	isLastChild: Boolean,
	ancestorHasNextSibling: List<Boolean>,
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	expandedMap: MutableMap<String, Boolean>,
	deformerChildrenMap: Map<String?, List<Deformer>>,
	drawableChildrenMap: Map<String?, List<io.github.psd2live.rig.model.Drawable>>,
	treeDragState: TreeDragState,
	containerCoordinates: LayoutCoordinates?,
	itemBoundsMap: MutableMap<Any, ItemLayoutInfo>,
	relationUi: HierarchyRelationUiContext,
	searchFilter: HierarchySearchFilter = HierarchySearchFilter.Inactive,
	selectedAncestorDeformerIds: Set<String> = emptySet(),
	selectedDescendantLabelByAncestor: Map<String, String> = emptyMap(),
	onRequestSetOrder: ((targetId: String, name: String, currentOrder: Float, defaultOrder: Float, isOverridden: Boolean) -> Unit)? = null,
	onRequestOpenDeformPaths: ((String) -> Unit)? = null,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	val headDeformer = chain.head
	val tailDeformer = chain.tail
	val headId = headDeformer.id.raw
	val tailId = tailDeformer.id.raw

	if (!searchFilter.isChainVisible(chain)) {
		return
	}
	val rowKey = rememberHierarchyRowKey(tailId, itemBoundsMap)

	val managed = model.rig.skeletonBinding?.bones.orEmpty().any { bone ->
        chain.deformers.any { it.id == bone.deformer }
    }
	val isExpanded = expandedMap[headId] ?: (!managed || searchFilter.active)
	val selectedInChain = chain.deformers.firstOrNull { it.id.raw == state.selectedDeformerId }
	val isSelected = selectedInChain != null
	val isAncestorOfSelected = !isSelected && chain.deformers.any { it.id.raw in selectedAncestorDeformerIds }
	val collapsedSelectedLabel = if (!isExpanded && isAncestorOfSelected) {
		chain.deformers.asReversed().firstNotNullOfOrNull { selectedDescendantLabelByAncestor[it.id.raw] }
	} else null
	val type = if (tailDeformer is Deformer.Warp) "Warp" else "Rotation"

	val childDeformers = deformerChildrenMap[tailId].orEmpty()
	val childDrawables = drawableChildrenMap[tailId].orEmpty()
	val hasChildren = childDeformers.isNotEmpty() || childDrawables.isNotEmpty()

	// Compacted child chains
	val childChains = remember(childDeformers, deformerChildrenMap, drawableChildrenMap) {
		childDeformers.map { resolveCompactedChain(it, deformerChildrenMap, drawableChildrenMap) }
	}

	val visibleChildChains = if (searchFilter.active) {
		childChains.filter { searchFilter.isChainVisible(it) }
	} else {
		childChains
	}
	val visibleChildDrawables = if (searchFilter.active) {
		childDrawables.filter { searchFilter.isVisible(it.id.raw) }
	} else if (relationUi.viewMode == HierarchyViewMode.COMPACT) {
		childDrawables.filterNot { relationUi.isHoistedInCompact(it.id.raw) }
	} else {
		childDrawables
	}

	val guideColor = colors.textPrimary.copy(alpha = 0.42f)
	val activeGuideColor = if (isSelected) colors.selectionText.copy(alpha = 0.9f) else guideColor

	val isCurrentDragged = treeDragState.isDragging && treeDragState.draggedId == headId
	val isHoverTarget = treeDragState.isDragging && treeDragState.hoverTargetId == tailId

	var isHovered by remember { mutableStateOf(false) }
	var hoveredSegmentId by remember { mutableStateOf<String?>(null) }
	var showMenu by remember { mutableStateOf(false) }
	var menuClickOffset by remember { mutableStateOf(Offset.Zero) }
	var rowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	val segmentBoundsInRow = remember { mutableStateMapOf<String, Rect>() }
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
						isAncestorOfSelected -> colors.accent.copy(alpha = 0.14f)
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

					// Ancestor guidelines
					for (a in 0 until depth - 1) {
						if (a < ancestorHasNextSibling.size && ancestorHasNextSibling[a]) {
							val ancDotX = (TREE_BASE_PADDING_DP + a * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
							drawLine(
								color = guideColor,
								start = Offset(ancDotX, 0f),
								end = Offset(ancDotX, size.height),
								strokeWidth = 1.2f,
							)
						}
					}

					// Immediate parent connection
					if (depth > 0) {
						val parentDotX = (TREE_BASE_PADDING_DP + (depth - 1) * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
						val verticalEndY = if (isLastChild) midY else size.height

						// Vertical trunk (terminates at midY for last child forming 'L')
						drawLine(
							color = guideColor,
							start = Offset(parentDotX, 0f),
							end = Offset(parentDotX, verticalEndY),
							strokeWidth = 1.2f,
						)

						// Horizontal branch into type icon
						val branchEndX = (startX + 1.dp).toPx()
						drawLine(
							color = activeGuideColor,
							start = Offset(parentDotX, midY),
							end = Offset(branchEndX, midY),
							strokeWidth = 1.2f,
						)
					}

					// When expanded with children, draw line from bottom of icon down to row bottom
					if (isExpanded && hasChildren) {
						val myDotX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
						drawLine(
							color = guideColor,
							start = Offset(myDotX, midY + (TREE_ICON_SIZE_DP / 2f).dp.toPx()),
							end = Offset(myDotX, size.height),
							strokeWidth = 1.2f,
						)
					}
				}
				.onPointerEvent(PointerEventType.Enter) {
					if (treeDragState.isPressed) return@onPointerEvent
					isHovered = true
					val pos = it.changes.firstOrNull()?.position
					val segmentId = if (pos != null) resolveSegmentId(pos) else fallbackSelectId
					hoveredSegmentId = segmentId
					viewModel.setHoveredItem(layerId = null, deformerId = segmentId)
				}
				.onPointerEvent(PointerEventType.Move) {
					if (!isHovered || treeDragState.isPressed) return@onPointerEvent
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
								if (treeDragState.isPressed) return@onPointerEvent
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
			} else if (isAncestorOfSelected) {
				Text(
					text = "[${tr("canvas.hierarchy.ancestorBadge")}]",
					style = typography.monoSmall.copy(fontSize = 9.sp, fontWeight = FontWeight.SemiBold),
					color = colors.accent,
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

	// Render children recursively
	if (isExpanded) {
		for ((cIndex, childChain) in visibleChildChains.withIndex()) {
			val isLast = (cIndex == visibleChildChains.lastIndex && visibleChildDrawables.isEmpty())
			val nextAncestors = ancestorHasNextSibling + (!isLast)
			DeformerTreeItem(
				chain = childChain,
				depth = depth + 1,
				isLastChild = isLast,
				ancestorHasNextSibling = nextAncestors,
				model = model,
				state = state,
				viewModel = viewModel,
				expandedMap = expandedMap,
				deformerChildrenMap = deformerChildrenMap,
				drawableChildrenMap = drawableChildrenMap,
				treeDragState = treeDragState,
				containerCoordinates = containerCoordinates,
				itemBoundsMap = itemBoundsMap,
				relationUi = relationUi,
				searchFilter = searchFilter,
				selectedAncestorDeformerIds = selectedAncestorDeformerIds,
				selectedDescendantLabelByAncestor = selectedDescendantLabelByAncestor,
				onRequestSetOrder = onRequestSetOrder,
				onRequestOpenDeformPaths = onRequestOpenDeformPaths,
				onRequestCreate = onRequestCreate,
			)
		}
		for ((dIndex, childDrawable) in visibleChildDrawables.withIndex()) {
			val isLast = (dIndex == visibleChildDrawables.lastIndex)
			val nextAncestors = ancestorHasNextSibling + (!isLast)
			DrawableTreeItem(
				drawable = childDrawable,
				depth = depth + 1,
				isLastChild = isLast,
				ancestorHasNextSibling = nextAncestors,
				model = model,
				state = state,
				viewModel = viewModel,
				treeDragState = treeDragState,
				containerCoordinates = containerCoordinates,
				itemBoundsMap = itemBoundsMap,
				relationUi = relationUi,
				searchFilter = searchFilter,
				onRequestSetOrder = onRequestSetOrder,
				onRequestOpenDeformPaths = onRequestOpenDeformPaths,
				onRequestCreate = onRequestCreate,
			)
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
	onRequestSetOrder: ((targetId: String, name: String, currentOrder: Float, defaultOrder: Float, isOverridden: Boolean) -> Unit)? = null,
	onRequestOpenDeformPaths: ((String) -> Unit)? = null,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
	compactNestedUnderParentDeformer: String? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val relations = relationUi.relations
	val viewMode = relationUi.viewMode
	val highlight = relationUi.highlight
	val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy

	val meshPreviewHover = LocalMeshPreviewHover.current
	DisposableEffect(drawable.id, meshPreviewHover, relationUi.rowMidYByDrawableId) {
		onDispose {
			if (meshPreviewHover?.value?.drawableId == drawable.id.raw) meshPreviewHover.value = null
			relationUi.rowMidYByDrawableId.remove(drawable.id.raw)
		}
	}
	val layerId = model.rig.layerIdByDrawableId[drawable.id.raw]
	val itemId = layerId ?: drawable.id.raw
	val isLayerSelected = layerId != null && (layerId == state.selectedLayerId || layerId in state.selectedLayerIds)
	val isSelfVisible = layerId == null || state.isLayerVisible(layerId)
	val isEffectiveVisible = layerId == null || layerId in state.effectiveVisibleLayerIds

	if (!searchFilter.active) {
		// Visible in normal mode
	} else if (!searchFilter.isVisible(drawable.id.raw)) {
		return
	}
	val rowKey = rememberHierarchyRowKey(drawable.id.raw, itemBoundsMap)
	val reference = layerId?.takeIf { it in state.layout.referenceLayerIds }?.let { referenceLayerRow(state, it, drawable.name) }

	val maskBinding = relations.maskBindingOf(drawable.id.raw)
	val maskedMembers = relations.maskedMembersOf(drawable.id.raw)
	val depthSplit = relations.depthSplitOf(drawable.id.raw)
	val glueLinks = relations.gluesOf(drawable.id.raw)

	// Logical children rendered underneath this row in COMPACT view mode
	val compactDepthFront = if (viewMode == HierarchyViewMode.COMPACT && !searchFilter.active &&
		depthSplit != null && depthSplit.backDrawableId == drawable.id.raw
	) relationUi.drawableById[depthSplit.frontDrawableId] else null
	val compactMaskKids = if (viewMode == HierarchyViewMode.COMPACT && !searchFilter.active) {
		relations.compactMaskedChildrenOf(drawable.id.raw).mapNotNull { relationUi.drawableById[it.drawableId] }
	} else emptyList()
	val compactGlueKids = if (viewMode == HierarchyViewMode.COMPACT && !searchFilter.active) {
		glueLinks.filter { it.meshA == drawable.id.raw }
	} else emptyList()
	val hasCompactChildren = compactDepthFront != null || compactMaskKids.isNotEmpty() || compactGlueKids.isNotEmpty()
	val isCompactExpanded = relationUi.compactExpandedMap[drawable.id.raw] ?: true

	val guideColor = colors.textPrimary.copy(alpha = 0.42f)
	val activeGuideColor = if (isLayerSelected) colors.selectionText.copy(alpha = 0.9f) else guideColor

	val isCurrentDragged = treeDragState.isDragging && treeDragState.draggedId == itemId
	val isClipDropTarget = treeDragState.isDragging &&
		treeDragState.hoverDropKind == TreeDropKind.CLIP_MASK &&
		treeDragState.hoverTargetId == drawable.id.raw

	val isHighlightedMaskSource = drawable.id.raw in highlight.maskSources
	val isHighlightedInvertSource = drawable.id.raw in highlight.invertedMaskSources
	val isHighlightedMaskedTarget = drawable.id.raw in highlight.maskedTargets
	val isHighlightedInvertTarget = drawable.id.raw in highlight.invertedMaskedTargets
	val isHighlightedDepthPeer = drawable.id.raw in highlight.depthPeers
	val isHighlightedGluePeer = drawable.id.raw in highlight.gluePeers

	var isHovered by remember { mutableStateOf(false) }
	var showMenu by remember { mutableStateOf(false) }
	var showMaskPopover by remember { mutableStateOf(false) }
	var showMembersPopover by remember { mutableStateOf(false) }
	var menuClickOffset by remember { mutableStateOf(Offset.Zero) }
	var rowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

	val startX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP).dp
	val rowHeight = if (viewMode == HierarchyViewMode.HYBRID) (TREE_ROW_HEIGHT_DP + 2).dp else TREE_ROW_HEIGHT_DP.dp
	val layerDotAwt = if (layerId != null) ComponentPalette.strong(layerId) else java.awt.Color.GRAY

	val relationBg = when {
		isClipDropTarget -> (if (treeDragState.hoverInvertMask) colors.warning else colors.accent).copy(alpha = 0.26f)
		isLayerSelected -> colors.selection
		isCurrentDragged -> colors.panelElevated.copy(alpha = 0.45f)
		isHighlightedInvertSource || isHighlightedInvertTarget -> colors.warning.copy(alpha = 0.14f)
		isHighlightedMaskSource || isHighlightedMaskedTarget -> colors.accent.copy(alpha = 0.14f)
		isHighlightedDepthPeer -> colors.warning.copy(alpha = 0.11f)
		isHighlightedGluePeer -> colors.controlHover.copy(alpha = 0.38f)
		isHovered -> colors.controlHover.copy(alpha = 0.3f)
		else -> Color.Transparent
	}

	val actualParentDeformer = effectiveParent(drawable.id.raw, drawable.parentDeformerId?.raw, state.hierarchyParentOverrides)
	val showCrossDeformerTag = compactNestedUnderParentDeformer != null &&
		actualParentDeformer != compactNestedUnderParentDeformer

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
					if (meshPreviewHover?.value?.drawableId == drawable.id.raw) {
						meshPreviewHover.value = MeshPreviewHover(drawable.id.raw, coords.positionInRoot().y + coords.size.height / 2f)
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

					// Ancestor guidelines
					for (a in 0 until depth - 1) {
						if (a < ancestorHasNextSibling.size && ancestorHasNextSibling[a]) {
							val ancDotX = (TREE_BASE_PADDING_DP + a * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
							drawLine(
								color = guideColor,
								start = Offset(ancDotX, 0f),
								end = Offset(ancDotX, size.height),
								strokeWidth = 1.2f,
							)
						}
					}

					// Immediate parent connection
					if (depth > 0) {
						val parentDotX = (TREE_BASE_PADDING_DP + (depth - 1) * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
						val verticalEndY = if (isLastChild) midY else size.height
						val branchColor = if (compactNestedUnderParentDeformer != null && maskBinding != null) {
							(if (maskBinding.invert) colors.warning else colors.accent).copy(alpha = 0.65f)
						} else activeGuideColor

						// Vertical trunk (stops at midY for last child forming 'L')
						drawLine(
							color = if (compactNestedUnderParentDeformer != null) branchColor.copy(alpha = 0.45f) else guideColor,
							start = Offset(parentDotX, 0f),
							end = Offset(parentDotX, verticalEndY),
							strokeWidth = 1.2f,
						)

						// Horizontal branch into type icon
						val branchEndX = (startX + 1.dp).toPx()
						drawLine(
							color = branchColor,
							start = Offset(parentDotX, midY),
							end = Offset(branchEndX, midY),
							strokeWidth = 1.2f,
						)
					}

					// Stub down into compact logical children when expanded
					if (hasCompactChildren && isCompactExpanded) {
						val selfDotX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
						drawLine(
							color = colors.accent.copy(alpha = 0.45f),
							start = Offset(selfDotX, midY + 5.dp.toPx()),
							end = Offset(selfDotX, size.height),
							strokeWidth = 1.2f,
						)
					}
				}
				.onPointerEvent(PointerEventType.Enter) {
					if (treeDragState.isPressed) return@onPointerEvent
					isHovered = true
					meshPreviewHover?.value = rowCoords?.takeIf { it.isAttached && drawable.mesh != null }?.let {
						MeshPreviewHover(drawable.id.raw, it.positionInRoot().y + it.size.height / 2f)
					}
					viewModel.setHoveredItem(layerId = layerId, deformerId = null)
				}
				.onPointerEvent(PointerEventType.Exit) {
					if (!isHovered) return@onPointerEvent
					isHovered = false
					if (meshPreviewHover?.value?.drawableId == drawable.id.raw) meshPreviewHover.value = null
					viewModel.setHoveredItem(null, null)
				}
				.onPointerEvent(PointerEventType.Press) { event ->
					meshPreviewHover?.value = null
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
			// 1. Drawable / ArtMesh type icon (aligned with deformer icons)
			Spacer(Modifier.width(1.dp))
			if (reference != null) IconReferenceImage(if (isLayerSelected) colors.selectionText else colors.accent, 12.dp)
			else HierarchyTypeIcon(kind = HierarchyIconKind.MESH, tint = Color(layerDotAwt.red, layerDotAwt.green, layerDotAwt.blue))

			// 2. 14dp slot aligned with deformer chevron: compact expand toggle OR PS-style clip/invert icon
			if (hasCompactChildren) {
				Box(
					modifier = Modifier
						.width(14.dp)
						.height(rowHeight)
						.handCursor()
						.clickable {
							treeDragState.clear()
							relationUi.compactExpandedMap[drawable.id.raw] = !isCompactExpanded
						},
					contentAlignment = Alignment.Center,
				) {
					IconChevron(
						expanded = isCompactExpanded,
						modifier = Modifier.size(9.dp),
						tint = if (isLayerSelected) colors.selectionText else colors.textMuted,
					)
				}
			} else if (maskBinding != null) {
				val maskTint = when {
					isLayerSelected -> colors.selectionText
					maskBinding.invert -> colors.warning
					else -> colors.accent
				}
				val tipNames = maskBinding.maskIds.joinToString(", ") { relations.nameOf(it) }
				val tip = if (maskBinding.invert) {
					tr("canvas.hierarchy.maskTooltipInvert", tipNames)
				} else {
					tr("canvas.hierarchy.maskTooltipClip", tipNames)
				}
				HierarchyTooltip(tip) {
					Box(
						modifier = Modifier
							.width(14.dp)
							.height(rowHeight)
							.handCursor()
							.onPointerEvent(PointerEventType.Press) { event ->
								if (event.button == PointerButton.Primary) {
									event.changes.firstOrNull()?.consume()
									treeDragState.clear()
									if (event.keyboardModifiers.isAltPressed && editable) {
										viewModel.setInvertMask(listOf(drawable.id.raw), !maskBinding.invert)
									} else {
										showMaskPopover = true
									}
								}
							},
						contentAlignment = Alignment.Center,
					) {
						if (maskBinding.invert) IconInvertMask(Modifier.size(11.dp), maskTint)
						else IconClipMask(Modifier.size(11.dp), maskTint)
					}
				}
			} else {
				Spacer(Modifier.width(14.dp))
			}

			// When compact mode uses the 14dp slot for chevron AND this drawable is also masked, show a tiny clip icon before name
			if (hasCompactChildren && maskBinding != null) {
				val maskTint = when {
					isLayerSelected -> colors.selectionText
					maskBinding.invert -> colors.warning
					else -> colors.accent
				}
				Box(
					modifier = Modifier
						.padding(end = 3.dp)
						.handCursor()
						.clickable {
							treeDragState.clear()
							showMaskPopover = true
						},
					contentAlignment = Alignment.Center,
				) {
					if (maskBinding.invert) IconInvertMask(Modifier.size(10.dp), maskTint)
					else IconClipMask(Modifier.size(10.dp), maskTint)
				}
			}

			Text(
				text = highlightSearchMatches(
					text = drawable.name,
					query = if (searchFilter.isMatch(drawable.id.raw)) searchFilter.query else "",
					baseColor = when {
						!isEffectiveVisible -> colors.textDisabled
						isLayerSelected -> colors.selectionText
						else -> colors.textPrimary
					},
					highlightColor = if (isLayerSelected) colors.selectionText else colors.accent,
				),
				style = typography.body.copy(fontSize = 11.sp),
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)

			// Relation pills (HYBRID shows full relation pills; COMPACT shows concise cross-deformer / extra-mask / depth / glue cues)
			if (viewMode != HierarchyViewMode.NATIVE) {
				Row(
					horizontalArrangement = Arrangement.spacedBy(3.dp),
					verticalAlignment = Alignment.CenterVertically,
					modifier = Modifier.padding(start = 3.dp),
				) {
					// Cross-deformer origin note when hoisted under a mask in COMPACT mode
					if (showCrossDeformerTag) {
						val defLabel = actualParentDeformer?.let { relationUi.deformerNameById[it] ?: it }
							?: tr("canvas.hierarchy.root")
						HierarchyRelationPill(
							text = defLabel,
							tint = if (isLayerSelected) colors.selectionText.copy(alpha = 0.85f) else colors.textMuted,
							background = if (isLayerSelected) colors.selectionText.copy(alpha = 0.14f) else colors.panelElevated,
							tooltip = tr("canvas.hierarchy.crossDeformerHint", defLabel),
						)
					}

					// Masked-by pill (full in HYBRID; extra-mask count only in COMPACT when already nested under primary mask)
					if (maskBinding != null && (viewMode == HierarchyViewMode.HYBRID || (viewMode == HierarchyViewMode.COMPACT && (compactNestedUnderParentDeformer == null || maskBinding.maskIds.size > 1)))) {
						val firstName = relations.nameOf(maskBinding.maskIds.first())
						val label = when {
							viewMode == HierarchyViewMode.COMPACT && compactNestedUnderParentDeformer != null ->
								"+${maskBinding.maskIds.size - 1}"
							maskBinding.maskIds.size > 1 -> "$firstName +${maskBinding.maskIds.size - 1}"
							else -> firstName
						}
						val pillTint = when {
							isLayerSelected -> colors.selectionText
							maskBinding.invert -> colors.warning
							else -> colors.accent
						}
						val pillBg = when {
							isLayerSelected -> colors.selectionText.copy(alpha = 0.16f)
							maskBinding.invert -> colors.warning.copy(alpha = 0.15f)
							else -> colors.accent.copy(alpha = 0.14f)
						}
						val tipNames = maskBinding.maskIds.joinToString(", ") { relations.nameOf(it) }
						HierarchyRelationPill(
							text = label,
							tint = pillTint,
							background = pillBg,
							tooltip = if (maskBinding.invert) tr("canvas.hierarchy.maskTooltipInvert", tipNames)
							else tr("canvas.hierarchy.maskTooltipClip", tipNames),
							onClick = {
								treeDragState.clear()
								showMaskPopover = true
							},
						)
					}

					// Mask source count pill (shows how many drawables clip to this mesh)
					if (maskedMembers.isNotEmpty() && (viewMode == HierarchyViewMode.HYBRID || !isCompactExpanded)) {
						val pillTint = if (isLayerSelected) colors.selectionText else colors.accent
						val pillBg = if (isLayerSelected) colors.selectionText.copy(alpha = 0.16f) else colors.accent.copy(alpha = 0.12f)
						val memberNames = maskedMembers.joinToString(", ") { relations.nameOf(it.drawableId) }
						HierarchyRelationPill(
							text = maskedMembers.size.toString(),
							tint = pillTint,
							background = pillBg,
							tooltip = tr("canvas.hierarchy.maskSourceTooltip", maskedMembers.size, memberNames),
							onClick = {
								treeDragState.clear()
								showMembersPopover = true
							},
							leadingIcon = { IconMaskSource(Modifier.size(9.dp), it) },
						)
					}

					// Depth-split role pill (front / back)
					if (depthSplit != null) {
						val isFront = depthSplit.isFront(drawable.id.raw)
						val peerId = depthSplit.otherOf(drawable.id.raw)
						val pillTint = if (isLayerSelected) colors.selectionText else colors.warning
						val pillBg = if (isLayerSelected) colors.selectionText.copy(alpha = 0.16f) else colors.warning.copy(alpha = 0.14f)
						HierarchyRelationPill(
							text = tr(if (isFront) "canvas.hierarchy.depthFrontShort" else "canvas.hierarchy.depthBackShort"),
							tint = pillTint,
							background = pillBg,
							tooltip = peerId?.let { tr("canvas.hierarchy.depthPeerTooltip", relations.nameOf(it)) },
							onClick = {
								treeDragState.clear()
								if (peerId != null) relationUi.onRevealDrawable(peerId)
							},
							leadingIcon = { IconDepthSplit(Modifier.size(9.dp), it) },
						)
					}

					// Glue count pill (HYBRID or collapsed COMPACT)
					if (glueLinks.isNotEmpty() && (viewMode == HierarchyViewMode.HYBRID || !isCompactExpanded)) {
						val peers = glueLinks.mapNotNull { it.otherOf(drawable.id.raw) }.distinct()
						val peerNames = peers.joinToString(", ") { relations.nameOf(it) }
						val pillTint = if (isLayerSelected) colors.selectionText else colors.highlight
						val pillBg = if (isLayerSelected) colors.selectionText.copy(alpha = 0.16f) else colors.panelElevated
						HierarchyRelationPill(
							text = glueLinks.size.toString(),
							tint = pillTint,
							background = pillBg,
							tooltip = tr("canvas.hierarchy.glueTooltip", glueLinks.size, peerNames),
							onClick = {
								treeDragState.clear()
								viewModel.selectDrawables(listOf(drawable.id.raw) + peers)
							},
							leadingIcon = { IconGlueLink(Modifier.size(9.dp), it) },
						)
					}
				}
			}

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

	// Render logical children in COMPACT mode (depth-split front slice, masked members, and Glue links)
	if (hasCompactChildren && isCompactExpanded) {
		val totalLogicalKids = (if (compactDepthFront != null) 1 else 0) + compactMaskKids.size + compactGlueKids.size
		var rendered = 0
		if (compactDepthFront != null) {
			rendered++
			val isLast = rendered == totalLogicalKids
			DrawableTreeItem(
				drawable = compactDepthFront,
				depth = depth + 1,
				isLastChild = isLast,
				ancestorHasNextSibling = ancestorHasNextSibling + (!isLastChild),
				model = model,
				state = state,
				viewModel = viewModel,
				treeDragState = treeDragState,
				containerCoordinates = containerCoordinates,
				itemBoundsMap = itemBoundsMap,
				relationUi = relationUi,
				searchFilter = searchFilter,
				onRequestSetOrder = onRequestSetOrder,
				onRequestOpenDeformPaths = onRequestOpenDeformPaths,
				onRequestCreate = onRequestCreate,
				compactNestedUnderParentDeformer = actualParentDeformer,
			)
		}
		for (child in compactMaskKids) {
			rendered++
			val isLast = rendered == totalLogicalKids
			DrawableTreeItem(
				drawable = child,
				depth = depth + 1,
				isLastChild = isLast,
				ancestorHasNextSibling = ancestorHasNextSibling + (!isLastChild),
				model = model,
				state = state,
				viewModel = viewModel,
				treeDragState = treeDragState,
				containerCoordinates = containerCoordinates,
				itemBoundsMap = itemBoundsMap,
				relationUi = relationUi,
				searchFilter = searchFilter,
				onRequestSetOrder = onRequestSetOrder,
				onRequestOpenDeformPaths = onRequestOpenDeformPaths,
				onRequestCreate = onRequestCreate,
				compactNestedUnderParentDeformer = actualParentDeformer,
			)
		}
		for (glue in compactGlueKids) {
			rendered++
			val isLast = rendered == totalLogicalKids
			CompactGlueChildRow(
				glue = glue,
				relations = relations,
				depth = depth + 1,
				isLastChild = isLast,
				ancestorHasNextSibling = ancestorHasNextSibling + (!isLastChild),
				onSelect = { viewModel.selectDrawables(listOf(glue.meshA, glue.meshB)) },
			)
		}
	}
}

@Composable
private fun CompactGlueChildRow(
	glue: GlueLink,
	relations: HierarchyRelationIndex,
	depth: Int,
	isLastChild: Boolean,
	ancestorHasNextSibling: List<Boolean>,
	onSelect: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val startX = (TREE_BASE_PADDING_DP + depth * TREE_INDENT_STEP_DP).dp
	val guideColor = colors.textPrimary.copy(alpha = 0.35f)

	Row(
		modifier = Modifier
			.fillMaxWidth()
			.height((TREE_ROW_HEIGHT_DP - 1).dp)
			.handCursor()
			.clickable(onClick = onSelect)
			.drawBehind {
				val midY = size.height * 0.5f
				for (a in 0 until depth - 1) {
					if (a < ancestorHasNextSibling.size && ancestorHasNextSibling[a]) {
						val ancDotX = (TREE_BASE_PADDING_DP + a * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
						drawLine(guideColor, Offset(ancDotX, 0f), Offset(ancDotX, size.height), 1.2f)
					}
				}
				if (depth > 0) {
					val parentDotX = (TREE_BASE_PADDING_DP + (depth - 1) * TREE_INDENT_STEP_DP + TREE_DOT_OFFSET_DP).dp.toPx()
					val verticalEndY = if (isLastChild) midY else size.height
					drawLine(guideColor, Offset(parentDotX, 0f), Offset(parentDotX, verticalEndY), 1.2f)
					drawLine(guideColor, Offset(parentDotX, midY), Offset((startX + 1.dp).toPx(), midY), 1.2f)
				}
			}
			.padding(start = startX, end = 6.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(5.dp),
	) {
		Spacer(Modifier.width(1.dp))
		IconGlueLink(Modifier.size(11.dp), colors.highlight)
		Text(
			text = "${tr("canvas.hierarchy.gluePrefix")} ↔ ${relations.nameOf(glue.meshB)}",
			style = typography.caption.copy(fontSize = 10.sp),
			color = colors.textMuted,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f),
		)
		Text(
			text = tr("canvas.hierarchy.gluePairsShort", glue.pairCount),
			style = typography.caption.copy(fontSize = 9.5.sp),
			color = colors.textMuted,
			maxLines = 1,
		)
	}
}
