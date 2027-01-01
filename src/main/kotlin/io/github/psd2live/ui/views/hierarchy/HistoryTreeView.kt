/** Interactive history tree view with zoom/pan navigation, toolbar, and DAG layout calculation. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.HistoryAnnotation
import io.github.psd2live.project.WorkspaceHistoryNodeSnapshot
import io.github.psd2live.ui.components.IconEye
import io.github.psd2live.ui.components.IconRedo
import io.github.psd2live.ui.components.IconUndo
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import java.awt.Cursor
import java.util.ArrayDeque as JavaArrayDeque
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private const val NODE_WIDTH_DP = 184f
private const val NODE_HEIGHT_DP = 46f
private const val HORIZONTAL_GAP_DP = 20f
private const val VERTICAL_GAP_DP = 30f
private const val CANVAS_PADDING_DP = 24f
private const val MIN_SCALE = 0.25f
private const val MAX_SCALE = 2.5f
private const val ZOOM_STEP = 1.15f
private const val VIEW_SAVE_DELAY_MS = 300L

/** The camera, filters and view mode of the history view, as the project opened as [generation] saves them. */
private data class HistoryViewState(
	val scale: Float,
	val pan: Offset,
	val search: String,
	val showHidden: Boolean,
	val compressed: Boolean,
	val generation: Long,
) {
	fun save(viewModel: PSD2LiveViewModel) {
		if (viewModel.state.value.projectOpenGeneration != generation) return
		viewModel.setHistoryView(scale, pan.x, pan.y, search, showHidden)
		viewModel.setHistoryCompressed(compressed)
	}
}

internal class TreeNodeLayout(
	val node: WorkspaceHistoryNodeSnapshot,
	var x: Float = 0f,
	var y: Float = 0f,
	val children: MutableList<TreeNodeLayout> = mutableListOf(),
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun HistoryTreeView(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	val densityFactor = density.density

	var showHidden by remember(state.projectOpenGeneration) { mutableStateOf(state.historyShowHidden) }
	// Compact view merges consecutive linear versions into one card; the full view keeps one card per version.
	var compressed by remember(state.projectOpenGeneration) { mutableStateOf(state.historyCompressed) }
	val fullHistory = state.historySnapshot
	val hiddenIds = remember(fullHistory, state.historyAnnotations, showHidden) {
		val hidden = if (showHidden) mutableSetOf() else state.historyAnnotations.filterValues { it.hidden }.keys.toMutableSet()
		val children = fullHistory?.nodes.orEmpty().groupBy { it.parentId }
		val byId = fullHistory?.nodes.orEmpty().associateBy { it.id }
		val pending = JavaArrayDeque(hidden)
		while (pending.isNotEmpty()) children[pending.removeFirst()].orEmpty().forEach { if (hidden.add(it.id)) pending.add(it.id) }
		var cursor = fullHistory?.headNodeId
		while (cursor != null) { hidden.remove(cursor); cursor = byId[cursor]?.parentId }
		hidden
	}
	// Kept across recompositions: the remembers below key on it, and a new copy would compare every node each time.
	val historySnapshot = remember(fullHistory, hiddenIds) {
		if (hiddenIds.isEmpty()) fullHistory else fullHistory?.copy(nodes = fullHistory.nodes.filterNot { it.id in hiddenIds })
	}
	var searchQuery by remember(state.projectOpenGeneration) { mutableStateOf(state.historySearch) }
	var scale by remember(state.projectOpenGeneration) { mutableStateOf(state.historyZoom.coerceIn(MIN_SCALE, MAX_SCALE)) }
	var panOffset by remember(state.projectOpenGeneration) { mutableStateOf(Offset(state.historyPanX, state.historyPanY)) }
	var isDragging by remember { mutableStateOf(false) }
	var viewportSize by remember { mutableStateOf(IntSize(800, 600)) }
	var isInspectionPanelOpen by remember { mutableStateOf(true) }
	var isOperationListOpen by remember { mutableStateOf(true) }

	// The view is saved once it settles: each step of a pan or zoom would update the whole app state.
	val savedView by rememberUpdatedState(
		HistoryViewState(scale, panOffset, searchQuery, showHidden, compressed, state.projectOpenGeneration)
	)
	LaunchedEffect(scale, panOffset, searchQuery, showHidden, compressed) {
		delay(VIEW_SAVE_DELAY_MS)
		savedView.save(viewModel)
	}
	DisposableEffect(Unit) { onDispose { savedView.save(viewModel) } }

	val selectedNodeId = state.selectedHistoryNodeId ?: historySnapshot?.headNodeId
	val selectedNode = remember(historySnapshot, selectedNodeId) {
		historySnapshot?.nodes?.firstOrNull { it.id == selectedNodeId }
	}

	if (historySnapshot == null || historySnapshot.nodes.isEmpty()) {
		Box(
			modifier = modifier
				.fillMaxSize()
				.background(colors.windowBackground),
			contentAlignment = Alignment.Center,
		) {
			Text(
				text = tr("history.empty"),
				style = typography.caption.copy(fontSize = 11.sp),
				color = colors.textMuted,
			)
		}
		return
	}

	// The chain the current state was built from, oldest first: what the operation list shows and
	// what one undo walks back. Hidden branches never shorten it -- the filter above keeps HEAD's
	// ancestors no matter what the annotations say.
	val operationChain = remember(historySnapshot) {
		val byId = historySnapshot.nodes.associateBy { it.id }
		val chain = ArrayDeque<WorkspaceHistoryNodeSnapshot>()
		var cursor: String? = historySnapshot.headNodeId
		while (cursor != null) {
			val node = byId[cursor] ?: break
			chain.addFirst(node)
			cursor = node.parentId
		}
		chain.toList()
	}
	// Compact view: consecutive linear versions share one card, while forks keep separate cards.
	val grouping = remember(historySnapshot, compressed) { groupHistory(historySnapshot.nodes, compressed) }
	// Cards on the path to HEAD, so the branch line reads as one path like the operation list.
	val headLine = remember(operationChain, grouping) {
		operationChain.mapNotNullTo(HashSet()) { node -> grouping.byNodeId[node.id] }
	}
	val selectedGroupId = remember(grouping, selectedNodeId) { selectedNodeId?.let(grouping.byNodeId::get) }

	// Calculate Tree Layout in world DP units
	val layoutNodes = remember(grouping) { grouping.layoutNodes() }
	val (_, allLayoutNodes, boundsWidth, boundsHeight) = remember(layoutNodes) {
		calculateTreeLayout(layoutNodes)
	}

	fun worldToScreenX(worldXDp: Float): Float {
		return (worldXDp * scale + CANVAS_PADDING_DP * scale) * densityFactor + panOffset.x
	}

	fun worldToScreenY(worldYDp: Float): Float {
		return (worldYDp * scale + CANVAS_PADDING_DP * scale) * densityFactor + panOffset.y
	}

	fun fitToView() {
		val vpW = viewportSize.width.toFloat()
		val vpH = viewportSize.height.toFloat()
		if (boundsWidth <= 0f || boundsHeight <= 0f || vpW <= 0f || vpH <= 0f) return
		val marginPx = 16f * densityFactor
		val availableW = (vpW - marginPx * 2f).coerceAtLeast(100f)
		val availableH = (vpH - marginPx * 2f).coerceAtLeast(100f)
		val totalContentWDp = boundsWidth + CANVAS_PADDING_DP * 2f
		val totalContentHDp = boundsHeight + CANVAS_PADDING_DP * 2f
		val targetScale = minOf(
			availableW / (totalContentWDp * densityFactor),
			availableH / (totalContentHDp * densityFactor),
		).coerceIn(MIN_SCALE, 1.2f)
		scale = targetScale
		val drawnContentWPx = totalContentWDp * targetScale * densityFactor
		val targetPanX = ((vpW - drawnContentWPx) * 0.5f).coerceAtLeast(0f)
		panOffset = Offset(targetPanX, marginPx)
	}

	/** Pans so the card holding node [id] sits in the middle of the viewport, at the current zoom. */
	fun centerOn(id: String) {
		val groupId = grouping.byNodeId[id] ?: id
		val layout = allLayoutNodes.firstOrNull { it.node.id == groupId } ?: return
		val worldX = layout.x + NODE_WIDTH_DP / 2f + CANVAS_PADDING_DP
		val worldY = layout.y + NODE_HEIGHT_DP / 2f + CANVAS_PADDING_DP
		panOffset = Offset(viewportSize.width / 2f - worldX * scale * densityFactor, viewportSize.height / 2f - worldY * scale * densityFactor)
	}

	// The newest version, wherever HEAD has been checked out to: what "back to latest" returns to.
	val newestNode = remember(fullHistory) { fullHistory?.nodes?.maxByOrNull { it.createdAt } }
	// Centred once the checkout lands and the tree is laid out again with it.
	var pendingCenter by remember { mutableStateOf<String?>(null) }
	LaunchedEffect(allLayoutNodes, grouping, pendingCenter) {
		val id = pendingCenter ?: return@LaunchedEffect
		val groupId = grouping.byNodeId[id] ?: id
		if (allLayoutNodes.any { it.node.id == groupId && it.node.isHead }) { centerOn(id); pendingCenter = null }
	}

	/** Zooms by [factor] about [anchor], a point in the viewport that stays put. */
	fun zoomAbout(factor: Float, anchor: Offset = Offset(viewportSize.width / 2f, viewportSize.height / 2f)) {
		val nextScale = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
		if (nextScale == scale) return
		val worldX = (anchor.x - panOffset.x) / (scale * densityFactor) - CANVAS_PADDING_DP
		val worldY = (anchor.y - panOffset.y) / (scale * densityFactor) - CANVAS_PADDING_DP
		scale = nextScale
		panOffset = Offset(
			anchor.x - (worldX + CANVAS_PADDING_DP) * nextScale * densityFactor,
			anchor.y - (worldY + CANVAS_PADDING_DP) * nextScale * densityFactor,
		)
	}

	Column(
		modifier = modifier
			.fillMaxSize()
			.background(colors.windowBackground)
			.clipRectToBounds(),
	) {
		HistoryToolbar(
			operationListOpen = isOperationListOpen,
			onToggleOperationList = { isOperationListOpen = !isOperationListOpen },
			showHidden = showHidden,
			onToggleHidden = { showHidden = !showHidden },
			compressed = compressed,
			onToggleCompressed = { compressed = !compressed },
			searchQuery = searchQuery,
			onSearchChange = { searchQuery = it },
			onUndo = viewModel::undoHistory,
			onRedo = viewModel::redoHistory,
			latestEnabled = newestNode != null && !state.workspaceEditBusy,
			onLatest = {
				val newest = newestNode
				if (newest != null) {
					if (newest.isHead) centerOn(newest.id)
					else { pendingCenter = newest.id; viewModel.checkoutHistoryNode(newest.id) }
				}
			},
		)

		Row(
			modifier = Modifier
				.weight(1f)
				.fillMaxWidth()
				.clipRectToBounds(),
		) {
			// Photoshop-style operation list: the chain that led to the current state. Every step stays
			// listed here even when the tree merges a linear run into one card, so this is where a step
			// inside a run is picked for checkout -- and continuing to edit from it starts a new branch.
			if (isOperationListOpen) {
				OperationListSidebar(
					chain = operationChain,
					annotations = state.historyAnnotations,
					enabled = !state.workspaceEditBusy,
					onCheckout = { viewModel.checkoutHistoryNode(it) },
					paintSession = viewModel.canvasEditor.paintSession,
					onJumpToPaintStroke = { viewModel.canvasEditor.jumpToPaintStroke(it) },
					compressed = compressed,
					groupOfNode = grouping.byNodeId,
					selectedNodeId = selectedNodeId,
				)
			}

			Box(
				modifier = Modifier
					.weight(1f)
					.fillMaxHeight()
					// clipToBounds() would keep this graph on a layer that ignores dock moves.
					.clipRectToBounds(),
			) {
				// Interactive tree canvas
				Box(
					modifier = Modifier
						.fillMaxSize()
						.onSizeChanged { viewportSize = it }
						.pointerHoverIcon(
							PointerIcon(
								if (isDragging) Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
								else Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
							)
						)
						.pointerInput(Unit) {
							detectDragGestures(
								onDragStart = { isDragging = true },
								onDragEnd = { isDragging = false },
								onDragCancel = { isDragging = false },
								onDrag = { change, dragAmount ->
									change.consume()
									panOffset = Offset(panOffset.x + dragAmount.x, panOffset.y + dragAmount.y)
								},
							)
						}
						.onPointerEvent(PointerEventType.Scroll) { event ->
							val change = event.changes.firstOrNull() ?: return@onPointerEvent
							val delta = change.scrollDelta.y
							if (delta != 0f) zoomAbout(if (delta < 0) ZOOM_STEP else 1f / ZOOM_STEP, change.position)
						},
				) {
					// Background grid and the edges between parent and child nodes
					val reusableEdgePath = remember { Path() }
					Canvas(modifier = Modifier.fillMaxSize()) {
						val gridSpacing = 24f * scale * densityFactor
						if (gridSpacing >= 12f) {
							val gridColor = colors.textPrimary.copy(alpha = 0.035f)
							val ox = (panOffset.x % gridSpacing + gridSpacing) % gridSpacing
							val oy = (panOffset.y % gridSpacing + gridSpacing) % gridSpacing
							var x = ox
							while (x < size.width) {
								drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
								x += gridSpacing
							}
							var y = oy
							while (y < size.height) {
								drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
								y += gridSpacing
							}
						}

						val lineScale = scale.coerceIn(0.6f, 1.6f) * densityFactor
						val headStroke = Stroke(width = 2f * lineScale, cap = StrokeCap.Round)
						val normalStroke = Stroke(width = 1.2f * lineScale, cap = StrokeCap.Round)
						val mutedEdgeColor = colors.textMuted.copy(alpha = 0.35f)
						for (parent in allLayoutNodes) {
							val px = worldToScreenX(parent.x + NODE_WIDTH_DP / 2f)
							val py = worldToScreenY(parent.y + NODE_HEIGHT_DP)
							for (child in parent.children) {
								val cx = worldToScreenX(child.x + NODE_WIDTH_DP / 2f)
								val cy = worldToScreenY(child.y)
								// The curve stays inside the box of its ends.
								if (maxOf(px, cx) < 0f || minOf(px, cx) > size.width || maxOf(py, cy) < 0f || minOf(py, cy) > size.height) continue
								reusableEdgePath.reset()
								reusableEdgePath.moveTo(px, py)
								reusableEdgePath.cubicTo(px, py + (cy - py) * 0.5f, cx, cy - (cy - py) * 0.5f, cx, cy)
								// The whole path to HEAD reads as one line, like the operation list.
								val onHeadLine = child.node.id in headLine
								drawPath(
									path = reusableEdgePath,
									color = if (onHeadLine) colors.highlight else mutedEdgeColor,
									style = if (onHeadLine) headStroke else normalStroke,
								)
							}
						}
					}

					val cardShape = RoundedCornerShape((4 * scale.coerceIn(0.5f, 1.2f)).dp)
					for (layoutNode in allLayoutNodes) {
						val group = grouping.byGroupId[layoutNode.node.id] ?: continue
						val cardX = worldToScreenX(layoutNode.x).roundToInt()
						val cardY = worldToScreenY(layoutNode.y).roundToInt()
						// Culling outside viewport
						if (cardX + (NODE_WIDTH_DP * scale * densityFactor) < -100 ||
							cardX > viewportSize.width + 100 ||
							cardY + (NODE_HEIGHT_DP * scale * densityFactor) < -100 ||
							cardY > viewportSize.height + 100
						) {
							continue
						}
						HistoryNodeCard(
							group = group,
							annotations = state.historyAnnotations,
							selected = group.id == selectedGroupId,
							dimmed = !group.matchesSearch(searchQuery, state.historyAnnotations),
							scale = scale,
							shape = cardShape,
							onClick = {
								viewModel.selectHistoryNode(group.target.id)
								isInspectionPanelOpen = true
							},
							onDoubleClick = {
								if (!group.target.isHead && !state.workspaceEditBusy) viewModel.checkoutHistoryNode(group.target.id)
							},
							modifier = Modifier
								.offset { IntOffset(cardX, cardY) }
								.size(width = (NODE_WIDTH_DP * scale).dp, height = (NODE_HEIGHT_DP * scale).dp),
						)
					}
				}

				// Bottom-left: node count and zoom, where the edit canvas keeps its stats pill.
				ZoomPill(
					nodeCount = historySnapshot.nodes.size,
					segmentCount = if (compressed) grouping.groups.size else null,
					scale = scale,
					onZoomOut = { zoomAbout(1f / ZOOM_STEP) },
					onZoomIn = { zoomAbout(ZOOM_STEP) },
					onReset = {
						scale = 1f
						panOffset = Offset.Zero
					},
					onFit = { fitToView() },
					modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
				)

				if (selectedNode != null && isInspectionPanelOpen) {
					NodeInspector(
						node = selectedNode,
						annotation = state.historyAnnotations[selectedNode.id] ?: HistoryAnnotation(),
						canCheckout = !state.workspaceEditBusy,
						onClose = { isInspectionPanelOpen = false },
						onApply = { title, note, hidden -> viewModel.editHistoryAnnotation(selectedNode.id, title, note, hidden) },
						onCheckout = { viewModel.checkoutHistoryNode(selectedNode.id) },
						modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
					)
				}
			}
		}
	}
}

/** Search, the operation list, undo and redo, the compact view and whether hidden nodes show. */
@Composable
private fun HistoryToolbar(
	operationListOpen: Boolean,
	onToggleOperationList: () -> Unit,
	showHidden: Boolean,
	onToggleHidden: () -> Unit,
	compressed: Boolean,
	onToggleCompressed: () -> Unit,
	searchQuery: String,
	onSearchChange: (String) -> Unit,
	onUndo: () -> Unit,
	onRedo: () -> Unit,
	latestEnabled: Boolean,
	onLatest: () -> Unit,
) {
	val colors = LocalToolColors.current
	// Labels appear in this order as the panel widens, each only once everything before it fits.
	val labels = listOf(tr("history.latest"), tr("history.operations"), tr("history.compact"), tr("project.historyShow"))
	PanelToolbar(
		labels = labels,
		search = PanelSearch(searchQuery, onSearchChange, tr("history.search")),
	) { labelsShown ->
		PanelToolButton(
			label = labels[0],
			showLabel = labelsShown > 0,
			onClick = onLatest,
			enabled = latestEnabled,
			tooltip = tr("history.latest.tooltip"),
		) {
			Text("⇥", style = LocalToolTypography.current.body.copy(fontSize = 12.sp), color = colors.textPrimary)
		}
		PanelToolbarSeparator()
		PanelToolButton(
			label = labels[1],
			showLabel = labelsShown > 1,
			onClick = onToggleOperationList,
			enabled = true,
			active = operationListOpen,
			tooltip = tr("history.operations"),
		) {
			IconOperationList(tint = if (operationListOpen) colors.accent else colors.textPrimary)
		}
		PanelToolbarSeparator()
		PanelIconButton(onClick = onUndo, tooltip = tr("project.undo")) {
			IconUndo(modifier = Modifier.size(12.dp), tint = colors.textPrimary)
		}
		PanelIconButton(onClick = onRedo, tooltip = tr("project.redo")) {
			IconRedo(modifier = Modifier.size(12.dp), tint = colors.textPrimary)
		}
		PanelToolbarSeparator()
		PanelToolButton(
			label = labels[2],
			showLabel = labelsShown > 2,
			onClick = onToggleCompressed,
			enabled = true,
			active = compressed,
			tooltip = tr("history.compact.tooltip"),
		) {
			IconCompactHistory(tint = if (compressed) colors.accent else colors.textPrimary)
		}
		PanelToolButton(
			label = labels[3],
			showLabel = labelsShown > 3,
			onClick = onToggleHidden,
			enabled = true,
			active = showHidden,
			tooltip = tr("project.historyShow"),
		) {
			IconEye(
				visible = showHidden,
				modifier = Modifier.size(12.dp),
				tint = if (showHidden) colors.accent else colors.textPrimary,
			)
		}
	}
}

/**
 * Hierarchical tree positioning algorithm for rooted append-only DAG.
 * Uses DP units to remain completely independent of display density.
 */
internal data class TreeCalculationResult(
	val roots: List<TreeNodeLayout>,
	val allNodes: List<TreeNodeLayout>,
	val width: Float,
	val height: Float,
)

internal fun calculateTreeLayout(nodes: List<WorkspaceHistoryNodeSnapshot>): TreeCalculationResult {
	if (nodes.isEmpty()) return TreeCalculationResult(emptyList(), emptyList(), 0f, 0f)

	val layoutNodeMap = nodes.associate { it.id to TreeNodeLayout(it) }
	val roots = mutableListOf<TreeNodeLayout>()

	for (node in nodes) {
		val layoutNode = layoutNodeMap.getValue(node.id)
		val parent = node.parentId?.let(layoutNodeMap::get)
		if (parent != null) {
			parent.children.add(layoutNode)
		} else {
			roots.add(layoutNode)
		}
	}

	// Two iterative passes keep long MCP histories stack-safe and linear in node count.
	val traversal = mutableListOf<TreeNodeLayout>()
	val pending = JavaArrayDeque<TreeNodeLayout>()
	val visited = mutableSetOf<String>()

	roots.forEach { pending.add(it) }
	while (pending.isNotEmpty()) {
		val node = pending.removeFirst()
		if (!visited.add(node.node.id)) continue
		traversal.add(node)
		node.children.forEach {
			it.y = node.y + NODE_HEIGHT_DP + VERTICAL_GAP_DP
			pending.add(it)
		}
	}

	// Handle any detached/cyclic nodes safely so they don't overlap at (0, 0)
	for (node in layoutNodeMap.values) {
		if (node.node.id !in visited) {
			roots.add(node)
			pending.add(node)
			while (pending.isNotEmpty()) {
				val n = pending.removeFirst()
				if (!visited.add(n.node.id)) continue
				traversal.add(n)
				n.children.forEach {
					it.y = n.y + NODE_HEIGHT_DP + VERTICAL_GAP_DP
					pending.add(it)
				}
			}
		}
	}

	val widths = mutableMapOf<String, Float>()
	traversal.asReversed().forEach { node ->
		val childrenWidthSum = node.children.sumOf { widths.getValue(it.node.id).toDouble() }.toFloat()
		val totalGaps = (node.children.size - 1).coerceAtLeast(0) * HORIZONTAL_GAP_DP
		widths[node.node.id] = max(NODE_WIDTH_DP, childrenWidthSum + totalGaps)
	}

	val starts = mutableMapOf<String, Float>()
	var currentRootX = 0f
	roots.forEach {
		starts[it.node.id] = currentRootX
		currentRootX += widths.getValue(it.node.id) + HORIZONTAL_GAP_DP * 2f
	}

	traversal.forEach { node ->
		val nodeWidth = widths.getValue(node.node.id)
		var start = starts.getValue(node.node.id)
		node.x = start + (nodeWidth - NODE_WIDTH_DP) / 2f
		node.children.forEach { child ->
			starts[child.node.id] = start
			start += widths.getValue(child.node.id) + HORIZONTAL_GAP_DP
		}
	}

	val allList = layoutNodeMap.values.toList()
	val maxX = allList.maxOfOrNull { it.x + NODE_WIDTH_DP } ?: 0f
	val maxY = allList.maxOfOrNull { it.y + NODE_HEIGHT_DP } ?: 0f
	return TreeCalculationResult(roots, allList, maxX, maxY)
}

/** Bounds clip without a graphics layer, so a dock resize cannot leave the graph behind. */
private fun Modifier.clipRectToBounds(): Modifier = drawWithContent {
	clipRect { this@drawWithContent.drawContent() }
}

/** Rounded clip without a graphics layer. Node cards pan inside the graph and must move with it. */
internal fun Modifier.clipShape(shape: Shape): Modifier = drawWithContent {
	val outline = shape.createOutline(size, layoutDirection, this)
	clipPath(Path().apply { addOutline(outline) }) {
		this@drawWithContent.drawContent()
	}
}
