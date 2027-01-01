/**
 * Floating canvas hierarchy breadcrumb overlay showing the root-to-selected deformer or
 * layer chain with ancestor selection, collapsing, and child drill-down menus.
 */
package io.github.psd2live.ui.views

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.components.ArtMeshIcon
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconWarpDeformer
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.BarTooltip
import io.github.psd2live.ui.views.texture.FloatingBar
import io.github.psd2live.ui.views.texture.FloatingMenu
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.texture.hairlineDp

internal enum class BreadcrumbNodeKind { WARP, ROTATION, MESH }

internal data class BreadcrumbNode(
	val id: String,
	val selectionId: String,
	val label: String,
	val kind: BreadcrumbNodeKind,
	val isDeformer: Boolean,
	val childCount: Int,
)

internal data class BreadcrumbChildItem(
	val id: String,
	val selectionId: String,
	val label: String,
	val kind: BreadcrumbNodeKind,
	val isDeformer: Boolean,
	val isCurrentPath: Boolean,
)

internal data class BreadcrumbChain(
	val nodes: List<BreadcrumbNode>,
	val extraSelectionCount: Int = 0,
)

internal data class CollapsedBreadcrumb(
	val leading: List<BreadcrumbNode>,
	val collapsed: List<BreadcrumbNode>,
	val trailing: List<BreadcrumbNode>,
)

private fun breadcrumbEffectiveParent(id: String, defaultParent: String?, overrides: Map<String, String?>): String? =
	if (overrides.containsKey(id)) overrides[id] else defaultParent

/**
 * Resolves the root-to-selected ancestor chain for the active layer or deformer on the canvas.
 * Returns null when nothing is selected or the selected target is not part of [puppet].
 */
internal fun resolveBreadcrumbChain(
	puppet: PuppetModel,
	ownLayerIdByDrawableId: Map<String, String>,
	layerIdByDrawableId: Map<String, String>,
	hierarchyParentOverrides: Map<String, String?>,
	selectedLayerId: String?,
	selectedLayerIds: Set<String>,
	selectedDeformerId: String?,
): BreadcrumbChain? {
	val deformerById = puppet.deformers.associateBy { it.id.raw }
	val childCounts = HashMap<String, Int>()
	for (d in puppet.deformers) {
		val parent = breadcrumbEffectiveParent(d.id.raw, d.parent?.raw, hierarchyParentOverrides)
		if (parent != null) childCounts[parent] = (childCounts[parent] ?: 0) + 1
	}
	for (drawable in puppet.drawables) {
		val parent = breadcrumbEffectiveParent(drawable.id.raw, drawable.parentDeformerId?.raw, hierarchyParentOverrides)
		if (parent != null) childCounts[parent] = (childCounts[parent] ?: 0) + 1
	}

	fun deformerNode(d: Deformer): BreadcrumbNode = BreadcrumbNode(
		id = d.id.raw,
		selectionId = d.id.raw,
		label = d.name,
		kind = if (d is Deformer.Warp) BreadcrumbNodeKind.WARP else BreadcrumbNodeKind.ROTATION,
		isDeformer = true,
		childCount = childCounts[d.id.raw] ?: 0,
	)

	fun collectAncestors(startParentId: String?): List<BreadcrumbNode> {
		val ancestors = ArrayList<BreadcrumbNode>()
		val visited = HashSet<String>()
		var currentId = startParentId
		while (currentId != null && visited.add(currentId)) {
			val deformer = deformerById[currentId] ?: break
			ancestors += deformerNode(deformer)
			currentId = breadcrumbEffectiveParent(deformer.id.raw, deformer.parent?.raw, hierarchyParentOverrides)
		}
		ancestors.reverse()
		return ancestors
	}

	if (selectedDeformerId != null) {
		val deformer = deformerById[selectedDeformerId] ?: return null
		val parentId = breadcrumbEffectiveParent(deformer.id.raw, deformer.parent?.raw, hierarchyParentOverrides)
		val nodes = collectAncestors(parentId) + deformerNode(deformer)
		return BreadcrumbChain(nodes = nodes)
	}

	if (selectedLayerId != null) {
		val drawableId = ownLayerIdByDrawableId.entries.firstOrNull { it.value == selectedLayerId }?.key
			?: layerIdByDrawableId.entries.firstOrNull { it.value == selectedLayerId }?.key
			?: return null
		val drawable = puppet.drawables.firstOrNull { it.id.raw == drawableId } ?: return null
		val parentId = breadcrumbEffectiveParent(drawable.id.raw, drawable.parentDeformerId?.raw, hierarchyParentOverrides)
		val leaf = BreadcrumbNode(
			id = drawable.id.raw,
			selectionId = selectedLayerId,
			label = drawable.name,
			kind = BreadcrumbNodeKind.MESH,
			isDeformer = false,
			childCount = 0,
		)
		val extraCount = (selectedLayerIds.size - 1).coerceAtLeast(0)
		return BreadcrumbChain(
			nodes = collectAncestors(parentId) + leaf,
			extraSelectionCount = extraCount,
		)
	}

	return null
}

/**
 * Lists the direct child deformers and ArtMeshes of [parentDeformerId] for the breadcrumb drill-down menu.
 * Deformers appear first, then ArtMeshes, matching the Hierarchy panel ordering.
 */
internal fun resolveBreadcrumbChildren(
	parentDeformerId: String,
	puppet: PuppetModel,
	ownLayerIdByDrawableId: Map<String, String>,
	layerIdByDrawableId: Map<String, String>,
	hierarchyParentOverrides: Map<String, String?>,
	activeChainIds: Set<String>,
): List<BreadcrumbChildItem> {
	val children = ArrayList<BreadcrumbChildItem>()
	for (d in puppet.deformers) {
		if (breadcrumbEffectiveParent(d.id.raw, d.parent?.raw, hierarchyParentOverrides) == parentDeformerId) {
			children += BreadcrumbChildItem(
				id = d.id.raw,
				selectionId = d.id.raw,
				label = d.name,
				kind = if (d is Deformer.Warp) BreadcrumbNodeKind.WARP else BreadcrumbNodeKind.ROTATION,
				isDeformer = true,
				isCurrentPath = d.id.raw in activeChainIds,
			)
		}
	}
	for (drawable in puppet.drawables) {
		if (breadcrumbEffectiveParent(drawable.id.raw, drawable.parentDeformerId?.raw, hierarchyParentOverrides) == parentDeformerId) {
			val layerId = ownLayerIdByDrawableId[drawable.id.raw] ?: layerIdByDrawableId[drawable.id.raw] ?: continue
			children += BreadcrumbChildItem(
				id = drawable.id.raw,
				selectionId = layerId,
				label = drawable.name,
				kind = BreadcrumbNodeKind.MESH,
				isDeformer = false,
				isCurrentPath = drawable.id.raw in activeChainIds,
			)
		}
	}
	return children
}

/**
 * Collapses long chains (> [maxVisible] items) into `[root] > [...] > [parent] > [selected]`.
 */
internal fun collapseBreadcrumbChain(nodes: List<BreadcrumbNode>, maxVisible: Int = 4): CollapsedBreadcrumb {
	if (nodes.size <= maxVisible || maxVisible < 4) {
		return CollapsedBreadcrumb(leading = nodes, collapsed = emptyList(), trailing = emptyList())
	}
	return CollapsedBreadcrumb(
		leading = listOf(nodes.first()),
		collapsed = nodes.subList(1, nodes.size - 2),
		trailing = nodes.takeLast(2),
	)
}

/** Whether a top-center edit session bar is currently occupying the space reserved for the breadcrumb. */
private fun topSessionBarActive(editor: CanvasEditor): Boolean {
	val paint = editor.paintSession
	if (editor.hierarchyMode == EditHierarchyMode.PAINT && paint != null && (paint.isDirty || (paint.currentStrokeIndex < paint.strokeRecords.size - 1 && paint.canRedo()))) {
		return true
	}
	val split = editor.splitSession
	if (editor.hierarchyMode == EditHierarchyMode.EDIT && editor.tool == io.github.psd2live.ui.CanvasTool.ARTMESH_SPLIT &&
		split != null && (split.isDirty || split.canRedo)
	) {
		return true
	}
	return false
}

/** Whether the floating canvas hierarchy breadcrumb will render for the current selection. */
internal fun hasCanvasBreadcrumb(
	editor: CanvasEditor,
	selectedLayerId: String?,
	selectedDeformerId: String?,
	showBreadcrumb: Boolean = false,
): Boolean {
	if (!showBreadcrumb) return false
	if (topSessionBarActive(editor)) return false
	if (editor.hierarchyMode == EditHierarchyMode.SKELETON && editor.skeletonSelected) return false
	if (selectedLayerId == null && selectedDeformerId == null) return false
	val rig = editor.state.previewModel?.rig ?: return false
	return resolveBreadcrumbChain(
		puppet = rig.puppet,
		ownLayerIdByDrawableId = rig.ownLayerIdByDrawableId,
		layerIdByDrawableId = rig.layerIdByDrawableId,
		hierarchyParentOverrides = editor.state.hierarchyParentOverrides,
		selectedLayerId = selectedLayerId,
		selectedLayerIds = emptySet(),
		selectedDeformerId = selectedDeformerId,
	) != null
}

/**
 * Selects a deformer or layer from the breadcrumb while preserving the user's current mode and tool
 * whenever the new target supports them.
 */
private fun selectBreadcrumbTarget(editor: CanvasEditor, isDeformer: Boolean, kind: BreadcrumbNodeKind, selectionId: String) {
	if (editor.busy) return
	editor.endTemporaryWarp()
	if (isDeformer) {
		editor.viewModel.selectDeformer(selectionId)
		// Keep current mode/tool when compatible (Rig/Deform/Select, or Edit on a Warp);
		// otherwise switch cleanly to Rig (Deform) so the clicked deformer is immediately editable.
		val modeIncompatible = when (editor.hierarchyMode) {
			EditHierarchyMode.PAINT, EditHierarchyMode.SIMULATE, EditHierarchyMode.SKELETON -> true
			EditHierarchyMode.EDIT -> kind != BreadcrumbNodeKind.WARP
			EditHierarchyMode.DEFORM, EditHierarchyMode.SELECT -> false
		}
		if (modeIncompatible) {
			editor.setHierarchyMode(EditHierarchyMode.DEFORM)
		}
	} else {
		editor.viewModel.selectLayer(selectionId)
		if (editor.hierarchyMode == EditHierarchyMode.SKELETON) {
			editor.setHierarchyMode(EditHierarchyMode.DEFORM)
		}
	}
}

/**
 * Floating canvas hierarchy breadcrumb mounted at top-center of the edit canvas.
 * Shows the root-to-selected deformer/layer path without overlapping the mode menu or session bars.
 */
@Composable
internal fun BoxScope.CanvasBreadcrumbBarOverlay(
	editor: CanvasEditor,
	selectedLayerId: String?,
	selectedLayerIds: Set<String>,
	selectedDeformerId: String?,
	modeBarWidth: Int,
	endBarWidth: Int,
	focus: () -> Unit,
	top: Dp = 8.dp,
	showBreadcrumb: Boolean = false,
) {
	val state = editor.state
	val rig = state.previewModel?.rig
	val sessionActive = topSessionBarActive(editor)
	val hiddenBySkeleton = editor.hierarchyMode == EditHierarchyMode.SKELETON && editor.skeletonSelected
	val chain = remember(
		showBreadcrumb,
		rig,
		state.hierarchyParentOverrides,
		selectedLayerId,
		selectedLayerIds,
		selectedDeformerId,
		sessionActive,
		hiddenBySkeleton,
	) {
		if (!showBreadcrumb || rig == null || sessionActive || hiddenBySkeleton) null
		else resolveBreadcrumbChain(
			puppet = rig.puppet,
			ownLayerIdByDrawableId = rig.ownLayerIdByDrawableId,
			layerIdByDrawableId = rig.layerIdByDrawableId,
			hierarchyParentOverrides = state.hierarchyParentOverrides,
			selectedLayerId = selectedLayerId,
			selectedLayerIds = selectedLayerIds,
			selectedDeformerId = selectedDeformerId,
		)
	}

	val visible = showBreadcrumb && chain != null
	val lastChain = remember { arrayOfNulls<BreadcrumbChain>(1) }
	if (!showBreadcrumb) {
		lastChain[0] = null
	} else if (chain != null) {
		lastChain[0] = chain
	}
	val shownChain = if (showBreadcrumb) (chain ?: lastChain[0]) else null

	val density = LocalDensity.current
	val startInset = with(density) { (modeBarWidth + 8.dp.roundToPx()).toDp() }
	val endInset = with(density) { if (endBarWidth > 0) (endBarWidth + 8.dp.roundToPx()).toDp() else 0.dp }

	AnimatedVisibility(
		visible = visible && shownChain != null,
		modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
		enter = slideInVertically(tween(Motion.Expand, easing = FastOutSlowInEasing)) { -it } + fadeIn(tween(Motion.Fold)),
		exit = slideOutVertically(tween(Motion.Instant, easing = FastOutLinearInEasing)) { -it } + fadeOut(tween(Motion.Instant)),
	) {
		val activeModel = state.previewModel ?: return@AnimatedVisibility
		val activeRig = activeModel.rig
		val activeChain = shownChain ?: return@AnimatedVisibility
		SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
			val loose = Constraints(maxHeight = constraints.maxHeight)
			val margin = 8.dp.roundToPx()
			val start = startInset.roundToPx() + margin
			val room = constraints.maxWidth - start - endInset.roundToPx() - margin

			val full = subcompose(false) {
				BreadcrumbBarContent(
					model = activeModel,
					editor = editor,
					chain = activeChain,
					puppet = activeRig.puppet,
					ownLayerIdByDrawableId = activeRig.ownLayerIdByDrawableId,
					layerIdByDrawableId = activeRig.layerIdByDrawableId,
					hierarchyParentOverrides = state.hierarchyParentOverrides,
					compact = false,
					focus = focus,
				)
			}.map { it.measure(loose) }

			val chosen = if (full.maxOf { it.width } <= room) full else {
				subcompose(true) {
					BreadcrumbBarContent(
						model = activeModel,
						editor = editor,
						chain = activeChain,
						puppet = activeRig.puppet,
						ownLayerIdByDrawableId = activeRig.ownLayerIdByDrawableId,
						layerIdByDrawableId = activeRig.layerIdByDrawableId,
						hierarchyParentOverrides = state.hierarchyParentOverrides,
						compact = true,
						focus = focus,
					)
				}.map { it.measure(loose) }
			}

			val width = chosen.maxOf { it.width }
			val height = chosen.maxOf { it.height }
			val fits = width <= room
			val x = if (fits) start + (room - width) / 2 else ((constraints.maxWidth - width) / 2).coerceAtLeast(margin)
			val y = top.roundToPx() + if (fits) 0 else height + Spacing.Margin.roundToPx()
			layout(constraints.maxWidth, y + height) {
				chosen.forEach { it.place(x, y) }
			}
		}
	}
}

@Composable
private fun BreadcrumbBarContent(
	model: RigPreviewModel,
	editor: CanvasEditor,
	chain: BreadcrumbChain,
	puppet: PuppetModel,
	ownLayerIdByDrawableId: Map<String, String>,
	layerIdByDrawableId: Map<String, String>,
	hierarchyParentOverrides: Map<String, String?>,
	compact: Boolean,
	focus: () -> Unit,
) {
	val collapsed = remember(chain.nodes) { collapseBreadcrumbChain(chain.nodes) }
	val activeIds = remember(chain.nodes) { chain.nodes.mapTo(HashSet()) { it.id } }
	val leafId = chain.nodes.lastOrNull()?.id
	val maxLabelWidth = if (compact) 72.dp else 112.dp

	FloatingBar(
		modifier = Modifier.semantics { contentDescription = tr("editor.breadcrumb.bar") },
	) {
		collapsed.leading.forEachIndexed { index, node ->
			if (index > 0) BreadcrumbSeparator()
			val isLeaf = node.id == leafId
			BreadcrumbNodeChip(
				model = model,
				node = node,
				isLeaf = isLeaf,
				extraCount = if (isLeaf) chain.extraSelectionCount else 0,
				maxLabelWidth = maxLabelWidth,
				enabled = !editor.busy,
				onSelect = {
					if (!isLeaf) {
						selectBreadcrumbTarget(editor, node.isDeformer, node.kind, node.selectionId)
					}
					focus()
				},
				childrenProvider = if (node.isDeformer && node.childCount > 0) {
					{
						resolveBreadcrumbChildren(
							parentDeformerId = node.id,
							puppet = puppet,
							ownLayerIdByDrawableId = ownLayerIdByDrawableId,
							layerIdByDrawableId = layerIdByDrawableId,
							hierarchyParentOverrides = hierarchyParentOverrides,
							activeChainIds = activeIds,
						)
					}
				} else null,
				onSelectChild = { child ->
					selectBreadcrumbTarget(editor, child.isDeformer, child.kind, child.selectionId)
					focus()
				},
				onMenuClosed = focus,
			)
		}

		if (collapsed.collapsed.isNotEmpty()) {
			BreadcrumbSeparator()
			BreadcrumbOverflowChip(
				model = model,
				nodes = collapsed.collapsed,
				enabled = !editor.busy,
				onSelect = { node ->
					selectBreadcrumbTarget(editor, node.isDeformer, node.kind, node.selectionId)
					focus()
				},
				onMenuClosed = focus,
			)
		}

		collapsed.trailing.forEach { node ->
			BreadcrumbSeparator()
			val isLeaf = node.id == leafId
			BreadcrumbNodeChip(
				model = model,
				node = node,
				isLeaf = isLeaf,
				extraCount = if (isLeaf) chain.extraSelectionCount else 0,
				maxLabelWidth = maxLabelWidth,
				enabled = !editor.busy,
				onSelect = {
					if (!isLeaf) {
						selectBreadcrumbTarget(editor, node.isDeformer, node.kind, node.selectionId)
					}
					focus()
				},
				childrenProvider = if (node.isDeformer && node.childCount > 0) {
					{
						resolveBreadcrumbChildren(
							parentDeformerId = node.id,
							puppet = puppet,
							ownLayerIdByDrawableId = ownLayerIdByDrawableId,
							layerIdByDrawableId = layerIdByDrawableId,
							hierarchyParentOverrides = hierarchyParentOverrides,
							activeChainIds = activeIds,
						)
					}
				} else null,
				onSelectChild = { child ->
					selectBreadcrumbTarget(editor, child.isDeformer, child.kind, child.selectionId)
					focus()
				},
				onMenuClosed = focus,
			)
		}
	}
}

@Composable
private fun BreadcrumbNodeChip(
	model: RigPreviewModel,
	node: BreadcrumbNode,
	isLeaf: Boolean,
	extraCount: Int,
	maxLabelWidth: Dp,
	enabled: Boolean,
	onSelect: () -> Unit,
	childrenProvider: (() -> List<BreadcrumbChildItem>)?,
	onSelectChild: (BreadcrumbChildItem) -> Unit,
	onMenuClosed: () -> Unit = {},
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var menuOpen by remember(node.id) { mutableStateOf(false) }

	val bodyInteraction = remember { MutableInteractionSource() }
	val bodyHovered by bodyInteraction.collectIsHoveredAsState()
	val menuInteraction = remember { MutableInteractionSource() }
	val menuHovered by menuInteraction.collectIsHoveredAsState()

	val background by animateColorAsState(
		targetValue = when {
			isLeaf -> colors.accent.copy(alpha = 0.20f)
			menuOpen || bodyHovered && enabled -> colors.controlHover.copy(alpha = 0.72f)
			else -> Color.Transparent
		},
		animationSpec = tween(Motion.Instant),
	)
	val menuBackground by animateColorAsState(
		targetValue = when {
			menuOpen -> colors.accent.copy(alpha = 0.24f)
			menuHovered && enabled -> colors.controlHover.copy(alpha = 0.78f)
			isLeaf -> colors.accent.copy(alpha = 0.20f)
			else -> Color.Transparent
		},
		animationSpec = tween(Motion.Instant),
	)
	val tint by animateColorAsState(
		targetValue = when {
			!enabled -> colors.textDisabled
			isLeaf -> colors.accent
			bodyHovered || menuOpen -> colors.textPrimary
			else -> colors.textMuted
		},
		animationSpec = tween(Motion.Instant),
	)
	val menuTint by animateColorAsState(
		targetValue = when {
			!enabled -> colors.textDisabled
			menuOpen || isLeaf -> colors.accent
			menuHovered -> colors.textPrimary
			else -> colors.textMuted
		},
		animationSpec = tween(Motion.Instant),
	)
	val chevronTurn by animateFloatAsState(
		targetValue = if (menuOpen) 180f else 0f,
		animationSpec = tween(Motion.Quick, easing = FastOutSlowInEasing),
	)

	val shape = RoundedCornerShape(Corners.Control)
	val hairline = hairlineDp()
	val displayText = if (extraCount > 0) "${node.label} (+$extraCount)" else node.label
	val tooltipText = if (isLeaf) {
		node.label
	} else {
		tr("editor.breadcrumb.selectAncestor", node.label)
	}

	Box {
		Row(
			modifier = Modifier
				.height(24.dp)
				.clip(shape)
				.border(hairline, if (isLeaf) colors.accent.copy(alpha = 0.48f) else Color.Transparent, shape),
			verticalAlignment = Alignment.CenterVertically,
		) {
			BarTooltip(tooltipText) {
				Row(
					modifier = Modifier
						.height(24.dp)
						.background(background)
						.hoverable(bodyInteraction)
						.handCursor(enabled && !isLeaf)
						.clickable(interactionSource = bodyInteraction, indication = null, enabled = enabled, onClick = onSelect)
						.semantics { contentDescription = displayText }
						.padding(start = Spacing.Margin, end = if (childrenProvider != null) Spacing.Gap else Spacing.Margin),
					verticalAlignment = Alignment.CenterVertically,
				) {
					BreadcrumbKindIcon(
						kind = node.kind,
						tint = tint,
						model = model,
						drawableId = if (node.kind == BreadcrumbNodeKind.MESH) node.id else null,
						selected = isLeaf,
					)
					Spacer(Modifier.width(Spacing.Gap))
					Text(
						text = displayText,
						style = typography.caption.copy(fontWeight = if (isLeaf) FontWeight.SemiBold else FontWeight.Medium),
						color = tint,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
						modifier = Modifier.widthIn(max = maxLabelWidth),
					)
				}
			}

			if (childrenProvider != null) {
				BarTooltip(tr("editor.breadcrumb.childrenTooltip", node.label)) {
					Box(
						modifier = Modifier
							.height(24.dp)
							.defaultMinSize(minWidth = 18.dp)
							.background(menuBackground)
							.hoverable(menuInteraction)
							.handCursor(enabled)
							.clickable(interactionSource = menuInteraction, indication = null, enabled = enabled) {
								menuOpen = !menuOpen
							}
							.semantics { contentDescription = tr("editor.breadcrumb.childrenTooltip", node.label) }
							.padding(horizontal = Spacing.Gap),
						contentAlignment = Alignment.Center,
					) {
						GridIcon(Modifier.size(9.dp).rotate(chevronTurn), menuTint) {
							outline(path { m(3.6f, 6.8f); l(9f, 11.8f); l(14.4f, 6.8f) }, 1.7f)
						}
					}
				}
			}
		}

		if (childrenProvider != null) {
			FloatingMenu(
				expanded = menuOpen,
				onDismiss = {
					menuOpen = false
					onMenuClosed()
				},
				alignment = Alignment.TopStart,
			) {
				val children = remember(menuOpen, node.id) { if (menuOpen) childrenProvider() else emptyList() }
				FloatingMenuSection(tr("editor.breadcrumb.childrenHeader", node.label))
				if (children.isEmpty()) {
					Text(
						text = tr("editor.breadcrumb.noChildren"),
						style = typography.captionSmall,
						color = colors.textMuted,
						modifier = Modifier.padding(horizontal = 8.dp, vertical = Spacing.Gap),
					)
				} else {
					children.forEach { child ->
						FloatingMenuRow(
							label = child.label,
							onClick = {
								menuOpen = false
								onSelectChild(child)
							},
							selected = child.isCurrentPath,
							bar = false,
							icon = { iconTint ->
								BreadcrumbKindIcon(
									kind = child.kind,
									tint = if (child.isCurrentPath) colors.accent else iconTint,
									model = model,
									drawableId = if (child.kind == BreadcrumbNodeKind.MESH) child.id else null,
									selected = child.isCurrentPath,
								)
							},
						)
					}
				}
			}
		}
	}
}

@Composable
private fun BreadcrumbOverflowChip(
	model: RigPreviewModel,
	nodes: List<BreadcrumbNode>,
	enabled: Boolean,
	onSelect: (BreadcrumbNode) -> Unit,
	onMenuClosed: () -> Unit = {},
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var open by remember { mutableStateOf(false) }
	val interactionSource = remember { MutableInteractionSource() }
	val hovered by interactionSource.collectIsHoveredAsState()
	val background by animateColorAsState(
		targetValue = when {
			open -> colors.accent.copy(alpha = 0.22f)
			hovered && enabled -> colors.controlHover.copy(alpha = 0.72f)
			else -> Color.Transparent
		},
		animationSpec = tween(Motion.Instant),
	)
	val tint by animateColorAsState(
		targetValue = when {
			!enabled -> colors.textDisabled
			open -> colors.accent
			hovered -> colors.textPrimary
			else -> colors.textMuted
		},
		animationSpec = tween(Motion.Instant),
	)

	Box {
		BarTooltip(tr("editor.breadcrumb.moreAncestors", nodes.size)) {
			Box(
				modifier = Modifier
					.height(24.dp)
					.defaultMinSize(minWidth = 24.dp)
					.clip(RoundedCornerShape(Corners.Control))
					.background(background)
					.hoverable(interactionSource)
					.handCursor(enabled)
					.clickable(interactionSource = interactionSource, indication = null, enabled = enabled) { open = !open }
					.semantics { contentDescription = tr("editor.breadcrumb.moreAncestors", nodes.size) }
					.padding(horizontal = Spacing.Margin),
				contentAlignment = Alignment.Center,
			) {
				Text(
					text = "…",
					style = typography.caption.copy(fontWeight = FontWeight.SemiBold),
					color = tint,
					maxLines = 1,
				)
			}
		}

		FloatingMenu(
			expanded = open,
			onDismiss = {
				open = false
				onMenuClosed()
			},
			alignment = Alignment.TopStart,
		) {
			FloatingMenuSection(tr("editor.breadcrumb.ancestorsHeader"))
			nodes.forEach { ancestor ->
				FloatingMenuRow(
					label = ancestor.label,
					onClick = {
						open = false
						onSelect(ancestor)
					},
					bar = false,
					icon = { iconTint ->
						BreadcrumbKindIcon(
							kind = ancestor.kind,
							tint = iconTint,
							model = model,
							drawableId = if (ancestor.kind == BreadcrumbNodeKind.MESH) ancestor.id else null,
						)
					},
				)
			}
		}
	}
}

@Composable
private fun BreadcrumbSeparator() {
	val colors = LocalToolColors.current
	GridIcon(Modifier.size(10.dp), colors.textMuted.copy(alpha = 0.6f)) {
		outline(path { m(6.8f, 3.8f); l(11.8f, 9f); l(6.8f, 14.2f) }, 1.6f)
	}
}

@Composable
private fun BreadcrumbKindIcon(
	kind: BreadcrumbNodeKind,
	tint: Color,
	model: RigPreviewModel? = null,
	drawableId: String? = null,
	selected: Boolean = false,
) {
	when (kind) {
		BreadcrumbNodeKind.WARP -> IconWarpDeformer(tint = tint, modifier = Modifier.size(12.dp))
		BreadcrumbNodeKind.ROTATION -> IconRotationDeformer(modifier = Modifier.size(12.dp), tint = tint)
		BreadcrumbNodeKind.MESH -> ArtMeshIcon(
			model = model,
			drawableId = drawableId,
			size = 14.dp,
			selected = selected,
			fallbackTint = tint,
		)
	}
}
