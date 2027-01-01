package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.core.graph.LogicGraphDocument
import io.github.psd2live.core.graph.LogicGraphModel
import io.github.psd2live.core.graph.LogicNodeCategory
import io.github.psd2live.core.graph.LogicNodeKind
import io.github.psd2live.core.graph.LogicSocketDef
import io.github.psd2live.core.graph.LogicSocketType
import io.github.psd2live.document.RigLogicLink
import io.github.psd2live.document.RigLogicNode
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.AUTO_MULTI_COLUMN_THRESHOLD
import io.github.psd2live.ui.components.AUTO_SEARCH_THRESHOLD
import io.github.psd2live.ui.components.CategorizedMenuGrid
import io.github.psd2live.ui.components.MenuCategoryColumn
import io.github.psd2live.ui.components.MenuCategoryGroup
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.distributeMenuColumns
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.theme.handCursor
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val NODE_WIDTH = 192f
private const val HEADER_H = 26f
private const val ROW_H = 24f
private const val BODY_PAD = 6f
private const val SOCKET_R = 5.2f
private const val SOCKET_HIT_R = 16f
private const val MIN_ZOOM = 0.35f
private const val MAX_ZOOM = 2.0f

private val SocketFloatColor = Color(0xFF4CC2FF)
private val SocketBoolColor = Color(0xFFF5B942)
private val KnifeCutColor = Color(0xFFF05252)
private val KnifeDash = PathEffect.dashPathEffect(floatArrayOf(6f, 4f), 0f)

internal class LogicGraphCanvasState {
	var pan by mutableStateOf(Offset(32f, 32f))
	var zoom by mutableStateOf(1f)
	var selectedIds by mutableStateOf<Set<String>>(emptySet())
	var showAddMenuAt by mutableStateOf<Offset?>(null)
	var contextMenuNode by mutableStateOf<Pair<String, Offset>?>(null)

	fun screenToGraph(screen: Offset): Offset = Offset((screen.x - pan.x) / zoom, (screen.y - pan.y) / zoom)
	fun graphToScreen(graph: Offset): Offset = Offset(graph.x * zoom + pan.x, graph.y * zoom + pan.y)

	fun frameAll(nodes: List<RigLogicNode>, viewport: IntSize) {
		if (nodes.isEmpty() || viewport.width <= 0 || viewport.height <= 0) {
			pan = Offset(32f, 32f)
			zoom = 1f
			return
		}
		var minX = Float.POSITIVE_INFINITY
		var minY = Float.POSITIVE_INFINITY
		var maxX = Float.NEGATIVE_INFINITY
		var maxY = Float.NEGATIVE_INFINITY
		for (n in nodes) {
			minX = min(minX, n.x)
			minY = min(minY, n.y)
			maxX = max(maxX, n.x + NODE_WIDTH)
			maxY = max(maxY, n.y + nodeHeight(n))
		}
		val pad = 48f
		val bw = (maxX - minX).coerceAtLeast(100f) + pad * 2f
		val bh = (maxY - minY).coerceAtLeast(80f) + pad * 2f
		val nextZoom = min(viewport.width / bw, viewport.height / bh).coerceIn(0.45f, 1.25f)
		val cx = (minX + maxX) * 0.5f
		val cy = (minY + maxY) * 0.5f
		zoom = nextZoom
		pan = Offset(viewport.width * 0.5f - cx * nextZoom, viewport.height * 0.5f - cy * nextZoom)
	}
}

private sealed interface DragOp {
	data class Pan(val startScreen: Offset, val startPan: Offset) : DragOp
	data class MoveNodes(val ids: Set<String>, val startGraph: Offset, val origPos: Map<String, Offset>) : DragOp
	data class Wire(
		val anchorNode: String,
		val anchorSocket: String,
		val fromOutput: Boolean,
		val socketType: LogicSocketType,
		val pointerGraph: Offset,
	) : DragOp
	data class BoxSelect(val startScreen: Offset, val currentScreen: Offset, val additive: Boolean) : DragOp
	data class KnifeCut(val points: List<Offset>) : DragOp
	data class ValueScrub(
		val nodeId: String,
		val socketName: String,
		val isConstNode: Boolean,
		val startScreenX: Float,
		val startValue: Float,
		val step: Float,
		val minVal: Float,
		val maxVal: Float,
	) : DragOp
}

private data class SocketHit(
	val nodeId: String,
	val socket: LogicSocketDef,
	val isOutput: Boolean,
	val worldPos: Offset,
)

private data class ConfigRowHit(
	val nodeId: String,
	val key: String,
	val screenPos: Offset,
)

/**
 * Blender-style interactive Node Graph Canvas:
 * - Infinite pan (MMB / Alt+LMB / Space+LMB) & cursor-centered wheel zoom (0.35x..2.0x)
 * - Typed color-coded sockets with live Bezier noodle wiring & magnetic snap
 * - Ctrl + Right-Drag Knife tool to slice across multiple links
 * - Left-drag empty space for Box Selection; click/Shift+click multi-node move (Ctrl grid-snap)
 * - Inline value scrub pills on unconnected numeric sockets & clickable config selectors
 * - Shift+A / Right-Click searchable categorized Add Node popup
 * - Shortcuts: Shift+A, X/Delete, Shift+D (duplicate), M (mute), H (collapse), A (select all), Home/F (frame all), N (inspector)
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun LogicGraphCanvas(
	document: LogicGraphDocument,
	canvasState: LogicGraphCanvasState,
	editable: Boolean,
	parameterIds: List<String>,
	expressionIds: List<String>,
	liveInputValues: Map<String, Float> = emptyMap(),
	onDocumentChange: (LogicGraphDocument) -> Unit,
	onToggleInspector: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typo = LocalToolTypography.current
	val textMeasurer = rememberTextMeasurer()
	val focusRequester = remember { FocusRequester() }
	var viewport by remember { mutableStateOf(IntSize.Zero) }
	var dragOp by remember { mutableStateOf<DragOp?>(null) }
	var hoverSocket by remember { mutableStateOf<SocketHit?>(null) }
	var lastPointerScreen by remember { mutableStateOf(Offset(160f, 120f)) }
	var spaceHeld by remember { mutableStateOf(false) }
	var lastHeaderClick by remember { mutableStateOf<Pair<String, Long>?>(null) }
	var inlineChoiceMenu by remember { mutableStateOf<ConfigRowHit?>(null) }

	val currentDoc by rememberUpdatedState(document)
	val currentEditable by rememberUpdatedState(editable)
	val currentOnChange by rememberUpdatedState(onDocumentChange)

	// Reconcile selection when nodes are deleted externally
	LaunchedEffect(document.nodes) {
		val existing = document.nodes.mapTo(HashSet()) { it.id }
		if (canvasState.selectedIds.any { it !in existing }) {
			canvasState.selectedIds = canvasState.selectedIds.filterTo(HashSet()) { it in existing }
		}
	}

	fun hitSocketAt(graphPos: Offset, onlyOutput: Boolean? = null): SocketHit? {
		val reach = SOCKET_HIT_R / canvasState.zoom
		var best: SocketHit? = null
		var bestDist = reach
		for (n in currentDoc.nodes.asReversed()) {
			if (onlyOutput != false) {
				for ((idx, s) in LogicGraphModel.outputSockets(n).withIndex()) {
					val pos = outputSocketPos(n, idx)
					val d = hypot(graphPos.x - pos.x, graphPos.y - pos.y)
					if (d <= bestDist) {
						bestDist = d
						best = SocketHit(n.id, s, true, pos)
					}
				}
			}
			if (onlyOutput != true) {
				for ((idx, s) in LogicGraphModel.inputSockets(n).withIndex()) {
					val pos = inputSocketPos(n, idx)
					val d = hypot(graphPos.x - pos.x, graphPos.y - pos.y)
					if (d <= bestDist) {
						bestDist = d
						best = SocketHit(n.id, s, false, pos)
					}
				}
			}
		}
		return best
	}

	fun hitNodeAt(graphPos: Offset): RigLogicNode? {
		for (n in currentDoc.nodes.asReversed()) {
			val h = nodeHeight(n)
			if (graphPos.x in n.x..(n.x + NODE_WIDTH) && graphPos.y in n.y..(n.y + h)) {
				return n
			}
		}
		return null
	}

	Box(
		modifier = modifier
			.fillMaxSize()
			.background(colors.codeBackground)
			.onSizeChanged { viewport = it }
			.focusRequester(focusRequester)
			.focusable()
			.onPreviewKeyEvent { ev ->
				if (ev.key == Key.Spacebar) {
					spaceHeld = ev.type == KeyEventType.KeyDown
					return@onPreviewKeyEvent false
				}
				if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
				if (canvasState.showAddMenuAt != null) {
					if (ev.key == Key.Escape) {
						canvasState.showAddMenuAt = null
						return@onPreviewKeyEvent true
					}
					return@onPreviewKeyEvent false
				}
				when {
					ev.key == Key.A && ev.isShiftPressed && currentEditable -> {
						canvasState.showAddMenuAt = lastPointerScreen
						true
					}
					ev.key == Key.A && ev.isAltPressed -> {
						canvasState.selectedIds = emptySet()
						true
					}
					ev.key == Key.A && !ev.isCtrlPressed && !ev.isMetaPressed -> {
						val all = currentDoc.nodes.mapTo(HashSet()) { it.id }
						canvasState.selectedIds = if (canvasState.selectedIds == all) emptySet() else all
						true
					}
					(ev.key == Key.Delete || ev.key == Key.Backspace || ev.key == Key.X) && currentEditable -> {
						if (canvasState.selectedIds.isNotEmpty()) {
							currentOnChange(currentDoc.deleteNodes(canvasState.selectedIds))
							canvasState.selectedIds = emptySet()
							true
						} else false
					}
					ev.key == Key.D && ev.isShiftPressed && currentEditable -> {
						if (canvasState.selectedIds.isNotEmpty()) {
							val (next, dupIds) = currentDoc.duplicateNodes(canvasState.selectedIds)
							currentOnChange(next)
							canvasState.selectedIds = dupIds
							true
						} else false
					}
					ev.key == Key.M && currentEditable -> {
						if (canvasState.selectedIds.isNotEmpty()) {
							currentOnChange(currentDoc.toggleMute(canvasState.selectedIds))
							true
						} else false
					}
					ev.key == Key.H && currentEditable -> {
						if (canvasState.selectedIds.isNotEmpty()) {
							val allCol = currentDoc.nodes.filter { it.id in canvasState.selectedIds }.all { it.collapsed }
							var next = currentDoc
							for (id in canvasState.selectedIds) {
								next = next.updateNode(id) { it.copy(collapsed = !allCol) }
							}
							currentOnChange(next)
							true
						} else false
					}
					ev.key == Key.MoveHome || ev.key == Key.F -> {
						canvasState.frameAll(currentDoc.nodes, viewport)
						true
					}
					ev.key == Key.N -> {
						onToggleInspector()
						true
					}
					ev.key == Key.Escape -> {
						dragOp = null
						canvasState.showAddMenuAt = null
						canvasState.contextMenuNode = null
						inlineChoiceMenu = null
						canvasState.selectedIds = emptySet()
						true
					}
					else -> false
				}
			}
			.onPointerEvent(PointerEventType.Scroll) { ev ->
				val change = ev.changes.firstOrNull() ?: return@onPointerEvent
				val dy = if (change.scrollDelta.y != 0f) change.scrollDelta.y else change.scrollDelta.x
				if (dy == 0f) return@onPointerEvent
				val factor = if (dy < 0f) 1.1f else 1f / 1.1f
				val oldZoom = canvasState.zoom
				val newZoom = (oldZoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
				val cursor = change.position
				val graphAtCursor = Offset((cursor.x - canvasState.pan.x) / oldZoom, (cursor.y - canvasState.pan.y) / oldZoom)
				canvasState.zoom = newZoom
				canvasState.pan = Offset(cursor.x - graphAtCursor.x * newZoom, cursor.y - graphAtCursor.y * newZoom)
				change.consume()
			}
			.onPointerEvent(PointerEventType.Press) { ev ->
				val change = ev.changes.firstOrNull() ?: return@onPointerEvent
				val screenPos = change.position
				lastPointerScreen = screenPos
				focusRequester.requestFocus()
				canvasState.showAddMenuAt = null
				canvasState.contextMenuNode = null
				inlineChoiceMenu = null

				val graphPos = canvasState.screenToGraph(screenPos)
				val shift = ev.keyboardModifiers.isShiftPressed
				val ctrl = ev.keyboardModifiers.isCtrlPressed || ev.keyboardModifiers.isMetaPressed
				val alt = ev.keyboardModifiers.isAltPressed

				// Middle-drag or Alt+Left or Space+Left -> Pan
				if (ev.button == PointerButton.Tertiary ||
					(ev.button == PointerButton.Primary && (alt || spaceHeld))
				) {
					dragOp = DragOp.Pan(screenPos, canvasState.pan)
					change.consume()
					return@onPointerEvent
				}

				// Ctrl + Right-Drag -> Blender Knife Cut Links!
				if (ev.button == PointerButton.Secondary && ctrl && currentEditable) {
					dragOp = DragOp.KnifeCut(listOf(graphPos))
					change.consume()
					return@onPointerEvent
				}

				// Right-Click -> Node context menu or Add Node menu at cursor
				if (ev.button == PointerButton.Secondary && currentEditable) {
					val hitN = hitNodeAt(graphPos)
					if (hitN != null) {
						if (hitN.id !in canvasState.selectedIds) canvasState.selectedIds = setOf(hitN.id)
						canvasState.contextMenuNode = hitN.id to screenPos
					} else {
						canvasState.showAddMenuAt = screenPos
					}
					change.consume()
					return@onPointerEvent
				}

				if (ev.button != PointerButton.Primary) return@onPointerEvent

				// 1. Socket wiring hit
				if (currentEditable) {
					val sHit = hitSocketAt(graphPos)
					if (sHit != null) {
						if (!sHit.isOutput) {
							// Dragging from an already-connected input detaches the wire and drags from its original output!
							val existing = currentDoc.incomingLink(sHit.nodeId, sHit.socket.name)
							if (existing != null) {
								val srcNode = currentDoc.nodeById(existing.fromNode)
								val srcOut = srcNode?.let { LogicGraphModel.outputSockets(it).firstOrNull { s -> s.name == existing.fromSocket } }
								currentOnChange(currentDoc.disconnectInput(sHit.nodeId, sHit.socket.name))
								dragOp = DragOp.Wire(
									anchorNode = existing.fromNode,
									anchorSocket = existing.fromSocket,
									fromOutput = true,
									socketType = srcOut?.type ?: sHit.socket.type,
									pointerGraph = graphPos,
								)
							} else {
								dragOp = DragOp.Wire(sHit.nodeId, sHit.socket.name, false, sHit.socket.type, graphPos)
							}
						} else {
							dragOp = DragOp.Wire(sHit.nodeId, sHit.socket.name, true, sHit.socket.type, graphPos)
						}
						change.consume()
						return@onPointerEvent
					}
				}

				// 2. Node hit: collapse chevron, header double-click, config pill, inline value scrub pill, or drag node
				val hitN = hitNodeAt(graphPos)
				if (hitN != null) {
					val localX = graphPos.x - hitN.x
					val localY = graphPos.y - hitN.y
					// Header hit
					if (localY <= HEADER_H) {
						// Collapse chevron on left side of header
						if (localX <= 22f && currentEditable) {
							currentOnChange(currentDoc.updateNode(hitN.id) { it.copy(collapsed = !it.collapsed) })
							change.consume()
							return@onPointerEvent
						}
						val now = System.currentTimeMillis()
						val prev = lastHeaderClick
						if (prev != null && prev.first == hitN.id && now - prev.second < 360L && currentEditable) {
							lastHeaderClick = null
							currentOnChange(currentDoc.updateNode(hitN.id) { it.copy(collapsed = !it.collapsed) })
							change.consume()
							return@onPointerEvent
						}
						lastHeaderClick = hitN.id to now
					} else if (!hitN.collapsed && currentEditable) {
						// Check config rows (dropdown pills)
						val configRows = nodeConfigRows(hitN)
						var rowY = HEADER_H + BODY_PAD
						for ((key, _) in configRows) {
							if (localY in rowY..(rowY + ROW_H - 2f)) {
								canvasState.selectedIds = setOf(hitN.id)
								if (LogicNodeKind.parse(hitN.kind) == LogicNodeKind.CONST && key == "value") {
									val v = hitN.defaults["value"] ?: 1f
									dragOp = DragOp.ValueScrub(hitN.id, "value", true, screenPos.x, v, 0.05f, -1000f, 1000f)
								} else {
									inlineChoiceMenu = ConfigRowHit(hitN.id, key, screenPos)
								}
								change.consume()
								return@onPointerEvent
							}
							rowY += ROW_H
						}
						// Skip output socket rows
						rowY += LogicGraphModel.outputSockets(hitN).size * ROW_H
						// Check unconnected input socket rows for inline Blender number scrub
						for (inp in LogicGraphModel.inputSockets(hitN)) {
							if (localY in rowY..(rowY + ROW_H - 2f)) {
								val linked = currentDoc.incomingLink(hitN.id, inp.name) != null
								if (!linked && localX > 18f && localX < NODE_WIDTH - 8f) {
									canvasState.selectedIds = setOf(hitN.id)
									val curVal = hitN.defaults[inp.name] ?: inp.defaultValue
									dragOp = DragOp.ValueScrub(hitN.id, inp.name, false, screenPos.x, curVal, inp.step, inp.minValue, inp.maxValue)
									change.consume()
									return@onPointerEvent
								}
							}
							rowY += ROW_H
						}
					}

					// Select & start moving node(s)
					val nextSel = when {
						shift && hitN.id in canvasState.selectedIds -> canvasState.selectedIds - hitN.id
						shift -> canvasState.selectedIds + hitN.id
						hitN.id in canvasState.selectedIds -> canvasState.selectedIds
						else -> setOf(hitN.id)
					}
					canvasState.selectedIds = nextSel
					if (currentEditable && hitN.id in nextSel) {
						val origPos = currentDoc.nodes.filter { it.id in nextSel }.associate { it.id to Offset(it.x, it.y) }
						dragOp = DragOp.MoveNodes(nextSel, graphPos, origPos)
					}
					change.consume()
					return@onPointerEvent
				}

				// 3. Empty canvas press -> Box Selection
				if (!shift) canvasState.selectedIds = emptySet()
				dragOp = DragOp.BoxSelect(screenPos, screenPos, additive = shift)
				change.consume()
			}
			.onPointerEvent(PointerEventType.Move) { ev ->
				val change = ev.changes.firstOrNull() ?: return@onPointerEvent
				val screenPos = change.position
				lastPointerScreen = screenPos
				val graphPos = canvasState.screenToGraph(screenPos)
				val ctrl = ev.keyboardModifiers.isCtrlPressed || ev.keyboardModifiers.isMetaPressed
				val op = dragOp
				if (op == null) {
					hoverSocket = hitSocketAt(graphPos)
					return@onPointerEvent
				}
				when (op) {
					is DragOp.Pan -> {
						canvasState.pan = op.startPan + (screenPos - op.startScreen)
					}
					is DragOp.MoveNodes -> {
						val delta = graphPos - op.startGraph
						val updated = currentDoc.nodes.map { n ->
							val orig = op.origPos[n.id] ?: return@map n
							var nx = orig.x + delta.x
							var ny = orig.y + delta.y
							if (ctrl) {
								nx = (nx / 16f).roundToInt() * 16f
								ny = (ny / 16f).roundToInt() * 16f
							}
							n.copy(x = nx, y = ny)
						}
						currentOnChange(currentDoc.copy(nodes = updated))
					}
					is DragOp.Wire -> {
						hoverSocket = hitSocketAt(graphPos, onlyOutput = !op.fromOutput)
							?.takeIf { it.nodeId != op.anchorNode }
						dragOp = op.copy(pointerGraph = graphPos)
					}
					is DragOp.BoxSelect -> {
						dragOp = op.copy(currentScreen = screenPos)
					}
					is DragOp.KnifeCut -> {
						if (op.points.isEmpty() || (op.points.last() - graphPos).getDistance() > 3f) {
							dragOp = DragOp.KnifeCut(op.points + graphPos)
						}
					}
					is DragOp.ValueScrub -> {
						val dx = screenPos.x - op.startScreenX
						val sensitivity = if (ev.keyboardModifiers.isShiftPressed) 0.15f else 1f
						val raw = op.startValue + (dx / 6f) * op.step * sensitivity
						val rounded = ((raw * 100f).roundToInt() / 100f).coerceIn(op.minVal, op.maxVal)
						currentOnChange(currentDoc.updateNode(op.nodeId) { n ->
							n.copy(defaults = n.defaults + (op.socketName to rounded))
						})
					}
				}
				change.consume()
			}
			.onPointerEvent(PointerEventType.Release) { ev ->
				val op = dragOp ?: return@onPointerEvent
				dragOp = null
				when (op) {
					is DragOp.Wire -> {
						val target = hoverSocket ?: hitSocketAt(op.pointerGraph, onlyOutput = !op.fromOutput)
						if (target != null && target.nodeId != op.anchorNode) {
							val next = if (op.fromOutput) {
								currentDoc.connect(op.anchorNode, op.anchorSocket, target.nodeId, target.socket.name)
							} else {
								currentDoc.connect(target.nodeId, target.socket.name, op.anchorNode, op.anchorSocket)
							}
							if (next != currentDoc) currentOnChange(next)
						}
					}
					is DragOp.BoxSelect -> {
						val r = Rect(
							min(op.startScreen.x, op.currentScreen.x),
							min(op.startScreen.y, op.currentScreen.y),
							max(op.startScreen.x, op.currentScreen.x),
							max(op.startScreen.y, op.currentScreen.y),
						)
						if (r.width > 4f || r.height > 4f) {
							val gMin = canvasState.screenToGraph(r.topLeft)
							val gMax = canvasState.screenToGraph(r.bottomRight)
							val gRect = Rect(gMin.x, gMin.y, gMax.x, gMax.y)
							val hitIds = currentDoc.nodes.filter { n ->
								val nr = Rect(n.x, n.y, n.x + NODE_WIDTH, n.y + nodeHeight(n))
								nr.overlaps(gRect)
							}.mapTo(HashSet()) { it.id }
							canvasState.selectedIds = if (op.additive) canvasState.selectedIds + hitIds else hitIds
						}
					}
					is DragOp.KnifeCut -> {
						if (op.points.size >= 2) {
							val nodeMap = currentDoc.nodes.associateBy { it.id }
							val toCut = HashSet<RigLogicLink>()
							for (l in currentDoc.links) {
								val fn = nodeMap[l.fromNode] ?: continue
								val tn = nodeMap[l.toNode] ?: continue
								val p0 = outputSocketPosByName(fn, l.fromSocket)
								val p1 = inputSocketPosByName(tn, l.toSocket)
								if (knifeCrossesBezier(op.points, p0, p1)) {
									toCut += l
								}
							}
							if (toCut.isNotEmpty()) {
								currentOnChange(currentDoc.removeLinks { it in toCut })
							}
						}
					}
					else -> {}
				}
				hoverSocket = null
				ev.changes.firstOrNull()?.consume()
			},
	) {
		val pan = canvasState.pan
		val zoom = canvasState.zoom
		val selectedIds = canvasState.selectedIds
		val activeDrag = dragOp
		val activeHover = hoverSocket

		Canvas(modifier = Modifier.fillMaxSize()) {
			drawBlenderGrid(pan, zoom, colors)

			val nodeMap = document.nodes.associateBy { it.id }
			val knifePoints = (activeDrag as? DragOp.KnifeCut)?.points

			// 1. Draw all Bezier links (noodles)
			for (link in document.links) {
				val fn = nodeMap[link.fromNode] ?: continue
				val tn = nodeMap[link.toNode] ?: continue
				val outIdx = LogicGraphModel.outputSockets(fn).indexOfFirst { it.name == link.fromSocket }.coerceAtLeast(0)
				val outDef = LogicGraphModel.outputSockets(fn).getOrNull(outIdx)
				val g0 = outputSocketPos(fn, outIdx)
				val g1 = inputSocketPosByName(tn, link.toSocket)
				val s0 = canvasState.graphToScreen(g0)
				val s1 = canvasState.graphToScreen(g1)
				val beingCut = knifePoints != null && knifePoints.size >= 2 && knifeCrossesBezier(knifePoints, g0, g1)
				val highlight = link.fromNode in selectedIds || link.toNode in selectedIds
				val mutedLink = fn.muted || tn.muted
				val baseColor = when {
					beingCut -> KnifeCutColor
					outDef?.type == LogicSocketType.BOOL -> SocketBoolColor
					else -> SocketFloatColor
				}
				val alpha = when {
					beingCut -> 0.95f
					mutedLink -> 0.3f
					highlight -> 0.95f
					else -> 0.72f
				}
				drawBezierNoodle(s0, s1, baseColor.copy(alpha = alpha), strokeWidth = (if (highlight || beingCut) 2.5f else 1.9f) * zoom.coerceIn(0.75f, 1.3f))
			}

			// 2. Draw active wire preview
			if (activeDrag is DragOp.Wire) {
				val anchor = nodeMap[activeDrag.anchorNode]
				if (anchor != null) {
					val aPos = if (activeDrag.fromOutput) outputSocketPosByName(anchor, activeDrag.anchorSocket)
					else inputSocketPosByName(anchor, activeDrag.anchorSocket)
					val targetPos = activeHover?.worldPos ?: activeDrag.pointerGraph
					val (s0, s1) = if (activeDrag.fromOutput) {
						canvasState.graphToScreen(aPos) to canvasState.graphToScreen(targetPos)
					} else {
						canvasState.graphToScreen(targetPos) to canvasState.graphToScreen(aPos)
					}
					val col = if (activeDrag.socketType == LogicSocketType.BOOL) SocketBoolColor else SocketFloatColor
					drawBezierNoodle(s0, s1, col, strokeWidth = 2.4f * zoom.coerceIn(0.75f, 1.3f))
				}
			}

			// 3. Draw every node card
			for (node in document.nodes) {
				drawNodeCard(
					node = node,
					document = document,
					selected = node.id in selectedIds,
					pan = pan,
					zoom = zoom,
					colors = colors,
					textMeasurer = textMeasurer,
					hoverSocket = activeHover,
					liveInputValues = liveInputValues,
				)
			}

			// 4. Draw Box Selection marquee
			if (activeDrag is DragOp.BoxSelect) {
				val r = Rect(
					min(activeDrag.startScreen.x, activeDrag.currentScreen.x),
					min(activeDrag.startScreen.y, activeDrag.currentScreen.y),
					max(activeDrag.startScreen.x, activeDrag.currentScreen.x),
					max(activeDrag.startScreen.y, activeDrag.currentScreen.y),
				)
				drawRect(colors.accent.copy(alpha = 0.14f), r.topLeft, r.size)
				drawRect(colors.accent.copy(alpha = 0.85f), r.topLeft, r.size, style = Stroke(1.2f, pathEffect = KnifeDash))
			}

			// 5. Draw Ctrl+Right-Drag Knife Cut stroke
			if (knifePoints != null && knifePoints.size >= 2) {
				val path = Path()
				val first = canvasState.graphToScreen(knifePoints.first())
				path.moveTo(first.x, first.y)
				for (i in 1 until knifePoints.size) {
					val pt = canvasState.graphToScreen(knifePoints[i])
					path.lineTo(pt.x, pt.y)
				}
				drawPath(path, KnifeCutColor, style = Stroke(2.2f, cap = StrokeCap.Round, pathEffect = KnifeDash))
			}
		}

		// Empty canvas gentle hint
		if (document.nodes.isEmpty()) {
			Box(Modifier.align(Alignment.Center)) {
				Text(
					text = tr("logicGraph.canvas.emptyHint"),
					style = typo.caption,
					color = colors.textMuted,
				)
			}
		}

		// Searchable Categorized Add Node Popup (Shift+A or Right-Click)
		val addAt = canvasState.showAddMenuAt
		if (addAt != null && editable) {
			Popup(
				offset = IntOffset(addAt.x.roundToInt(), addAt.y.roundToInt()),
				onDismissRequest = { canvasState.showAddMenuAt = null },
				properties = PopupProperties(focusable = true),
			) {
				AddNodeMenuPopup(
					onPick = { kind ->
						val gPos = canvasState.screenToGraph(addAt)
						val extraConfig = when (kind) {
							LogicNodeKind.READ_PARAM, LogicNodeKind.WRITE_PARAM ->
								parameterIds.firstOrNull()?.let { mapOf("param" to it) }.orEmpty()
							LogicNodeKind.SET_EXPRESSION ->
								expressionIds.firstOrNull()?.let { mapOf("expression" to it) }.orEmpty()
							LogicNodeKind.STATE_TRANSITION -> {
								val sm = document.machines.firstOrNull()
								if (sm != null) mapOf("machine" to sm.id, "state" to (sm.states.lastOrNull()?.id ?: "annoyed"))
								else emptyMap()
							}
							else -> emptyMap()
						}
						val (next, added) = document.addNode(kind, gPos.x, gPos.y, extraConfig)
						onDocumentChange(next)
						canvasState.selectedIds = setOf(added.id)
						canvasState.showAddMenuAt = null
					},
				)
			}
		}

		// Right-click Node Context Menu
		val ctx = canvasState.contextMenuNode
		if (ctx != null && editable) {
			val (nodeId, at) = ctx
			val node = document.nodeById(nodeId)
			if (node != null) {
				Popup(
					offset = IntOffset(at.x.roundToInt(), at.y.roundToInt()),
					onDismissRequest = { canvasState.contextMenuNode = null },
					properties = PopupProperties(focusable = true),
				) {
					Column(
						modifier = Modifier
							.width(172.dp)
							.clip(RoundedCornerShape(Corners.Control))
							.background(colors.panelElevated)
							.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
							.padding(4.dp),
						verticalArrangement = Arrangement.spacedBy(2.dp),
					) {
						MenuActionRow(tr("logicGraph.ctx.duplicate")) {
							val ids = if (nodeId in canvasState.selectedIds) canvasState.selectedIds else setOf(nodeId)
							val (next, dupIds) = document.duplicateNodes(ids)
							onDocumentChange(next)
							canvasState.selectedIds = dupIds
							canvasState.contextMenuNode = null
						}
						MenuActionRow(tr(if (node.muted) "logicGraph.ctx.unmute" else "logicGraph.ctx.mute")) {
							val ids = if (nodeId in canvasState.selectedIds) canvasState.selectedIds else setOf(nodeId)
							onDocumentChange(document.toggleMute(ids))
							canvasState.contextMenuNode = null
						}
						MenuActionRow(tr(if (node.collapsed) "logicGraph.ctx.expand" else "logicGraph.ctx.collapse")) {
							onDocumentChange(document.updateNode(nodeId) { it.copy(collapsed = !it.collapsed) })
							canvasState.contextMenuNode = null
						}
						MenuActionRow(tr("logicGraph.ctx.disconnect")) {
							onDocumentChange(document.removeLinks { it.fromNode == nodeId || it.toNode == nodeId })
							canvasState.contextMenuNode = null
						}
						MenuActionRow(tr("logicGraph.ctx.delete"), danger = true) {
							val ids = if (nodeId in canvasState.selectedIds) canvasState.selectedIds else setOf(nodeId)
							onDocumentChange(document.deleteNodes(ids))
							canvasState.selectedIds = emptySet()
							canvasState.contextMenuNode = null
						}
					}
				}
			}
		}

		// Inline Config Choice Dropdown Popup (clicking op / param / input / expression / state pill on a node)
		val choiceHit = inlineChoiceMenu
		if (choiceHit != null && editable) {
			val node = document.nodeById(choiceHit.nodeId)
			if (node != null) {
				val options = configChoicesFor(node, choiceHit.key, parameterIds, expressionIds, document)
				if (options.isNotEmpty()) {
					val currentVal = node.config[choiceHit.key]
					Popup(
						offset = IntOffset(choiceHit.screenPos.x.roundToInt(), choiceHit.screenPos.y.roundToInt()),
						onDismissRequest = { inlineChoiceMenu = null },
						properties = PopupProperties(focusable = true),
					) {
						Box(
							modifier = Modifier
								.clip(RoundedCornerShape(Corners.Panel))
								.background(colors.panelElevated)
								.border(1.dp, colors.border, RoundedCornerShape(Corners.Panel))
								.padding(4.dp),
						) {
							CategorizedMenuGrid(
								columns = distributeMenuColumns(options),
								isSelected = { it.first == currentVal },
								label = { it.second },
								onSelect = { (value, _) ->
									onDocumentChange(document.updateNode(node.id) { n ->
										n.copy(config = n.config + (choiceHit.key to value))
									})
									inlineChoiceMenu = null
								},
								columnWidth = if (options.size > AUTO_MULTI_COLUMN_THRESHOLD) 152.dp else 184.dp,
								maxHeight = 320.dp,
								searchable = options.size > AUTO_SEARCH_THRESHOLD,
							)
						}
					}
				}
			}
		}
	}
}

@Composable
private fun AddNodeMenuPopup(
	onPick: (LogicNodeKind) -> Unit,
) {
	val colors = LocalToolColors.current
	val columns = remember {
		listOf(
			MenuCategoryColumn(
				listOf(
					MenuCategoryGroup(
						title = categoryLabel(LogicNodeCategory.INPUT),
						items = LogicNodeKind.entries.filter { it.category == LogicNodeCategory.INPUT },
					),
				),
			),
			MenuCategoryColumn(
				listOf(
					MenuCategoryGroup(
						title = categoryLabel(LogicNodeCategory.MATH),
						items = LogicNodeKind.entries.filter { it.category == LogicNodeCategory.MATH },
					),
				),
			),
			MenuCategoryColumn(
				listOf(
					MenuCategoryGroup(
						title = categoryLabel(LogicNodeCategory.LOGIC),
						items = LogicNodeKind.entries.filter { it.category == LogicNodeCategory.LOGIC },
					),
					MenuCategoryGroup(
						title = categoryLabel(LogicNodeCategory.DYNAMICS),
						items = LogicNodeKind.entries.filter { it.category == LogicNodeCategory.DYNAMICS },
					),
				),
			),
			MenuCategoryColumn(
				listOf(
					MenuCategoryGroup(
						title = categoryLabel(LogicNodeCategory.OUTPUT),
						items = LogicNodeKind.entries.filter { it.category == LogicNodeCategory.OUTPUT },
					),
				),
			),
		)
	}
	Box(
		modifier = Modifier
			.clip(RoundedCornerShape(Corners.Panel))
			.background(colors.panelElevated)
			.border(1.dp, colors.border, RoundedCornerShape(Corners.Panel))
			.padding(6.dp),
	) {
		CategorizedMenuGrid(
			columns = columns,
			isSelected = { false },
			label = { tr(it.titleKey) },
			onSelect = onPick,
			columnWidth = 136.dp,
			maxHeight = 360.dp,
			searchable = true,
			searchPlaceholder = tr("logicGraph.addNode.search"),
			searchMatcher = { kind, q ->
				tr(kind.titleKey).lowercase().contains(q) ||
					kind.id.contains(q) ||
					kind.category.name.lowercase().contains(q) ||
					categoryLabel(kind.category).lowercase().contains(q)
			},
			showCheckSlot = false,
		)
	}
}

@Composable
private fun MenuActionRow(
	label: String,
	selected: Boolean = false,
	danger: Boolean = false,
	onClick: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typo = LocalToolTypography.current
	Box(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(3.dp))
			.background(if (selected) colors.selection.copy(alpha = 0.45f) else Color.Transparent)
			.handCursor()
			.clickable(onClick = onClick)
			.padding(horizontal = 8.dp, vertical = 4.dp),
	) {
		Text(
			text = label,
			style = typo.caption,
			color = when {
				danger -> colors.error
				selected -> colors.accent
				else -> colors.textPrimary
			},
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
		)
	}
}

private fun categoryLabel(cat: LogicNodeCategory): String = when (cat) {
	LogicNodeCategory.INPUT -> tr("logicGraph.cat.input")
	LogicNodeCategory.MATH -> tr("logicGraph.cat.math")
	LogicNodeCategory.LOGIC -> tr("logicGraph.cat.logic")
	LogicNodeCategory.DYNAMICS -> tr("logicGraph.cat.dynamics")
	LogicNodeCategory.OUTPUT -> tr("logicGraph.cat.output")
}

private fun categoryHeaderColor(cat: LogicNodeCategory, colors: ToolColors): Color = when (cat) {
	LogicNodeCategory.INPUT -> colors.accent.copy(alpha = 0.34f)
	LogicNodeCategory.MATH -> Color(0xFF4A78B8).copy(alpha = 0.36f)
	LogicNodeCategory.LOGIC -> Color(0xFF8B5CF6).copy(alpha = 0.34f)
	LogicNodeCategory.DYNAMICS -> colors.warning.copy(alpha = 0.32f)
	LogicNodeCategory.OUTPUT -> colors.success.copy(alpha = 0.34f)
}

internal fun nodeConfigRows(node: RigLogicNode): List<Pair<String, String>> = when (LogicNodeKind.parse(node.kind)) {
	LogicNodeKind.INPUT -> listOf("name" to (node.config["name"] ?: "stroke_speed"))
	LogicNodeKind.READ_PARAM -> listOf("param" to (node.config["param"] ?: "ParamAngleZ"))
	LogicNodeKind.CONST -> listOf("value" to formatCompact(node.defaults["value"] ?: 1f))
	LogicNodeKind.MATH -> {
		val op = node.config["op"] ?: "mul"
		listOf("op" to (LogicGraphModel.MATH_OPS.firstOrNull { it.first == op }?.second ?: op))
	}
	LogicNodeKind.COMPARE -> {
		val op = node.config["op"] ?: "gt"
		listOf("op" to (LogicGraphModel.COMPARE_OPS.firstOrNull { it.first == op }?.second ?: op))
	}
	LogicNodeKind.LOGIC -> {
		val op = node.config["op"] ?: "and"
		listOf("op" to (LogicGraphModel.LOGIC_OPS.firstOrNull { it.first == op }?.second ?: op))
	}
	LogicNodeKind.WRITE_PARAM -> {
		val mode = node.config["mode"] ?: "add"
		val modeLabel = LogicGraphModel.WRITE_MODES.firstOrNull { it.first == mode }?.second ?: mode
		listOf(
			"param" to (node.config["param"] ?: "ParamAngleZ"),
			"mode" to modeLabel,
		)
	}
	LogicNodeKind.SET_EXPRESSION -> listOf("expression" to (node.config["expression"] ?: "blush"))
	LogicNodeKind.STATE_TRANSITION -> listOf(
		"machine" to (node.config["machine"] ?: "main"),
		"state" to (node.config["state"] ?: "annoyed"),
	)
	else -> emptyList()
}

private fun configChoicesFor(
	node: RigLogicNode,
	key: String,
	parameterIds: List<String>,
	expressionIds: List<String>,
	doc: LogicGraphDocument,
): List<Pair<String, String>> = when (key) {
	"name" -> (LogicGraphModel.COMMON_INPUTS + listOfNotNull(node.config["name"])).distinct().map { it to "input.$it" }
	"param" -> (parameterIds + listOfNotNull(node.config["param"])).distinct().map { it to it }
	"expression" -> (expressionIds + listOfNotNull(node.config["expression"])).distinct().map { it to it }
	"op" -> when (LogicNodeKind.parse(node.kind)) {
		LogicNodeKind.MATH -> LogicGraphModel.MATH_OPS
		LogicNodeKind.COMPARE -> LogicGraphModel.COMPARE_OPS
		LogicNodeKind.LOGIC -> LogicGraphModel.LOGIC_OPS
		else -> emptyList()
	}
	"mode" -> LogicGraphModel.WRITE_MODES
	"machine" -> doc.machines.map { it.id to it.id }
	"state" -> {
		val smId = node.config["machine"] ?: doc.machines.firstOrNull()?.id
		val sm = doc.machines.firstOrNull { it.id == smId }
		sm?.states?.map { it.id to it.id }.orEmpty()
	}
	else -> emptyList()
}

private fun nodeHeight(node: RigLogicNode): Float {
	if (node.collapsed) return HEADER_H
	val cfgCount = nodeConfigRows(node).size
	val inCount = LogicGraphModel.inputSockets(node).size
	val outCount = LogicGraphModel.outputSockets(node).size
	return HEADER_H + BODY_PAD * 2f + (cfgCount + inCount + outCount) * ROW_H
}

private fun outputSocketPos(node: RigLogicNode, index: Int): Offset {
	if (node.collapsed) return Offset(node.x + NODE_WIDTH, node.y + HEADER_H * 0.5f)
	val cfgCount = nodeConfigRows(node).size
	val y = node.y + HEADER_H + BODY_PAD + (cfgCount + index) * ROW_H + ROW_H * 0.5f
	return Offset(node.x + NODE_WIDTH, y)
}

private fun inputSocketPos(node: RigLogicNode, index: Int): Offset {
	if (node.collapsed) return Offset(node.x, node.y + HEADER_H * 0.5f)
	val cfgCount = nodeConfigRows(node).size
	val outCount = LogicGraphModel.outputSockets(node).size
	val y = node.y + HEADER_H + BODY_PAD + (cfgCount + outCount + index) * ROW_H + ROW_H * 0.5f
	return Offset(node.x, y)
}

private fun outputSocketPosByName(node: RigLogicNode, name: String): Offset {
	val idx = LogicGraphModel.outputSockets(node).indexOfFirst { it.name == name }.coerceAtLeast(0)
	return outputSocketPos(node, idx)
}

private fun inputSocketPosByName(node: RigLogicNode, name: String): Offset {
	val idx = LogicGraphModel.inputSockets(node).indexOfFirst { it.name == name }.coerceAtLeast(0)
	return inputSocketPos(node, idx)
}

private fun DrawScope.drawBlenderGrid(pan: Offset, zoom: Float, colors: ToolColors) {
	val minorStep = 24f * zoom
	val majorStep = minorStep * 5f
	val dotColor = colors.border.copy(alpha = 0.32f)
	val majorColor = colors.border.copy(alpha = 0.42f)
	if (minorStep >= 10f) {
		val startX = pan.x - floor(pan.x / minorStep) * minorStep
		val startY = pan.y - floor(pan.y / minorStep) * minorStep
		var x = startX
		while (x < size.width) {
			var y = startY
			while (y < size.height) {
				drawCircle(dotColor, radius = 1.1f, center = Offset(x, y))
				y += minorStep
			}
			x += minorStep
		}
	}
	var gx = pan.x - floor(pan.x / majorStep) * majorStep
	while (gx < size.width) {
		drawLine(majorColor, Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 0.8f)
		gx += majorStep
	}
	var gy = pan.y - floor(pan.y / majorStep) * majorStep
	while (gy < size.height) {
		drawLine(majorColor, Offset(0f, gy), Offset(size.width, gy), strokeWidth = 0.8f)
		gy += majorStep
	}
}

private fun DrawScope.drawBezierNoodle(start: Offset, end: Offset, color: Color, strokeWidth: Float) {
	val dist = abs(end.x - start.x)
	val handle = max(42f, dist * 0.5f)
	val path = Path().apply {
		moveTo(start.x, start.y)
		cubicTo(start.x + handle, start.y, end.x - handle, end.y, end.x, end.y)
	}
	drawPath(path, Color.Black.copy(alpha = 0.32f), style = Stroke(strokeWidth + 2f, cap = StrokeCap.Round))
	drawPath(path, color, style = Stroke(strokeWidth, cap = StrokeCap.Round))
}

private fun DrawScope.drawNodeCard(
	node: RigLogicNode,
	document: LogicGraphDocument,
	selected: Boolean,
	pan: Offset,
	zoom: Float,
	colors: ToolColors,
	textMeasurer: TextMeasurer,
	hoverSocket: SocketHit?,
	liveInputValues: Map<String, Float>,
) {
	val kind = LogicNodeKind.parse(node.kind)
	val x = node.x * zoom + pan.x
	val y = node.y * zoom + pan.y
	val w = NODE_WIDTH * zoom
	val h = nodeHeight(node) * zoom
	val corner = CornerRadius(5f * zoom, 5f * zoom)
	val cardAlpha = if (node.muted) 0.55f else 1f

	// Drop shadow
	drawRoundRect(
		color = Color.Black.copy(alpha = 0.28f * cardAlpha),
		topLeft = Offset(x + 2f * zoom, y + 3f * zoom),
		size = Size(w, h),
		cornerRadius = corner,
	)
	// Card body
	drawRoundRect(
		color = colors.panelElevated.copy(alpha = 0.96f * cardAlpha),
		topLeft = Offset(x, y),
		size = Size(w, h),
		cornerRadius = corner,
	)
	// Header bar
	val headerH = HEADER_H * zoom
	drawRoundRect(
		color = categoryHeaderColor(kind.category, colors).copy(alpha = if (node.muted) 0.22f else 0.72f),
		topLeft = Offset(x, y),
		size = Size(w, headerH),
		cornerRadius = corner,
	)
	if (!node.collapsed) {
		drawLine(colors.border.copy(alpha = 0.5f), Offset(x, y + headerH), Offset(x + w, y + headerH), strokeWidth = 1f)
	}

	// Selection / Mute border
	val borderColor = when {
		selected -> colors.accent
		node.muted -> colors.warning.copy(alpha = 0.65f)
		else -> colors.border
	}
	drawRoundRect(
		color = borderColor,
		topLeft = Offset(x, y),
		size = Size(w, h),
		cornerRadius = corner,
		style = Stroke(width = if (selected) 1.8f else 1f),
	)

	val fontSize = (11f * zoom).coerceIn(7f, 18f).sp
	val smallFont = (10f * zoom).coerceIn(6.5f, 16f).sp

	// Collapse chevron + Node title
	val chevron = if (node.collapsed) "▸" else "▾"
	val title = tr(kind.titleKey) + if (node.muted) " [M]" else ""
	val titleRes = textMeasurer.measure(
		text = "$chevron $title",
		style = TextStyle(color = colors.textPrimary.copy(alpha = cardAlpha), fontSize = fontSize, fontWeight = FontWeight.Medium),
		maxLines = 1,
		overflow = TextOverflow.Ellipsis,
	)
	drawText(titleRes, topLeft = Offset(x + 7f * zoom, y + (headerH - titleRes.size.height) * 0.5f))

	// Live value pill on INPUT nodes when preview interactive mode feeds values
	if (kind == LogicNodeKind.INPUT && !node.collapsed) {
		val inName = node.config["name"]
		val live = inName?.let { liveInputValues[it] }
		if (live != null) {
			val badge = textMeasurer.measure(
				text = String.format(Locale.US, "%.2f", live),
				style = TextStyle(color = SocketFloatColor, fontSize = smallFont, fontFamily = FontFamily.Monospace),
				maxLines = 1,
			)
			drawText(badge, topLeft = Offset(x + w - badge.size.width - 8f * zoom, y + (headerH - badge.size.height) * 0.5f))
		}
	}

	if (!node.collapsed) {
		var rowY = y + headerH + BODY_PAD * zoom
		val rowH = ROW_H * zoom

		// Config rows (clickable pills)
		for ((_, displayVal) in nodeConfigRows(node)) {
			val pillTop = rowY + 2f * zoom
			val pillH = (ROW_H - 4f) * zoom
			drawRoundRect(
				color = colors.controlBackground.copy(alpha = cardAlpha),
				topLeft = Offset(x + 8f * zoom, pillTop),
				size = Size(w - 16f * zoom, pillH),
				cornerRadius = CornerRadius(3f * zoom, 3f * zoom),
			)
			drawRoundRect(
				color = colors.border.copy(alpha = 0.7f),
				topLeft = Offset(x + 8f * zoom, pillTop),
				size = Size(w - 16f * zoom, pillH),
				cornerRadius = CornerRadius(3f * zoom, 3f * zoom),
				style = Stroke(0.8f),
			)
			val res = textMeasurer.measure(
				text = displayVal,
				style = TextStyle(color = colors.textPrimary.copy(alpha = cardAlpha), fontSize = smallFont, fontFamily = FontFamily.Monospace),
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
			drawText(res, topLeft = Offset(x + 13f * zoom, pillTop + (pillH - res.size.height) * 0.5f))
			rowY += rowH
		}

		// Output sockets
		val outs = LogicGraphModel.outputSockets(node)
		for ((idx, out) in outs.withIndex()) {
			val res = textMeasurer.measure(
				text = out.label,
				style = TextStyle(color = colors.textMuted.copy(alpha = cardAlpha), fontSize = smallFont),
				maxLines = 1,
			)
			drawText(res, topLeft = Offset(x + w - res.size.width - 12f * zoom, rowY + (rowH - res.size.height) * 0.5f))
			val pos = outputSocketPos(node, idx)
			val sPos = Offset(pos.x * zoom + pan.x, pos.y * zoom + pan.y)
			val hovered = hoverSocket?.nodeId == node.id && hoverSocket.isOutput && hoverSocket.socket.name == out.name
			drawSocketDot(sPos, out.type, zoom, hovered, connected = document.links.any { it.fromNode == node.id && it.fromSocket == out.name })
			rowY += rowH
		}

		// Input sockets (with inline Blender drag-number pill when unconnected!)
		val ins = LogicGraphModel.inputSockets(node)
		for ((idx, inp) in ins.withIndex()) {
			val connected = document.incomingLink(node.id, inp.name) != null
			if (connected) {
				val res = textMeasurer.measure(
					text = inp.label,
					style = TextStyle(color = colors.textMuted.copy(alpha = cardAlpha), fontSize = smallFont),
					maxLines = 1,
				)
				drawText(res, topLeft = Offset(x + 12f * zoom, rowY + (rowH - res.size.height) * 0.5f))
			} else {
				val pillTop = rowY + 2f * zoom
				val pillH = (ROW_H - 4f) * zoom
				drawRoundRect(
					color = colors.controlHover.copy(alpha = 0.55f * cardAlpha),
					topLeft = Offset(x + 10f * zoom, pillTop),
					size = Size(w - 18f * zoom, pillH),
					cornerRadius = CornerRadius(3f * zoom, 3f * zoom),
				)
				val labelRes = textMeasurer.measure(
					text = inp.label,
					style = TextStyle(color = colors.textMuted.copy(alpha = cardAlpha), fontSize = smallFont),
					maxLines = 1,
				)
				val v = node.defaults[inp.name] ?: inp.defaultValue
				val valRes = textMeasurer.measure(
					text = formatCompact(v),
					style = TextStyle(color = colors.textPrimary.copy(alpha = cardAlpha), fontSize = smallFont, fontFamily = FontFamily.Monospace),
					maxLines = 1,
				)
				drawText(labelRes, topLeft = Offset(x + 15f * zoom, pillTop + (pillH - labelRes.size.height) * 0.5f))
				drawText(valRes, topLeft = Offset(x + w - valRes.size.width - 13f * zoom, pillTop + (pillH - valRes.size.height) * 0.5f))
			}
			val pos = inputSocketPos(node, idx)
			val sPos = Offset(pos.x * zoom + pan.x, pos.y * zoom + pan.y)
			val hovered = hoverSocket?.nodeId == node.id && !hoverSocket.isOutput && hoverSocket.socket.name == inp.name
			drawSocketDot(sPos, inp.type, zoom, hovered, connected)
			rowY += rowH
		}
	} else {
		// Collapsed node still renders compact left/right socket stubs
		val outs = LogicGraphModel.outputSockets(node)
		if (outs.isNotEmpty()) {
			val sPos = Offset((node.x + NODE_WIDTH) * zoom + pan.x, (node.y + HEADER_H * 0.5f) * zoom + pan.y)
			drawSocketDot(sPos, outs.first().type, zoom, hovered = false, connected = document.links.any { it.fromNode == node.id })
		}
		val ins = LogicGraphModel.inputSockets(node)
		if (ins.isNotEmpty()) {
			val sPos = Offset(node.x * zoom + pan.x, (node.y + HEADER_H * 0.5f) * zoom + pan.y)
			drawSocketDot(sPos, ins.first().type, zoom, hovered = false, connected = document.links.any { it.toNode == node.id })
		}
	}
}

private fun DrawScope.drawSocketDot(center: Offset, type: LogicSocketType, zoom: Float, hovered: Boolean, connected: Boolean) {
	val col = if (type == LogicSocketType.BOOL) SocketBoolColor else SocketFloatColor
	val r = (if (hovered) SOCKET_R * 1.32f else SOCKET_R) * zoom.coerceIn(0.7f, 1.3f)
	drawCircle(Color(0xFF15181E), radius = r + 1.5f, center = center)
	if (connected || hovered) {
		drawCircle(col, radius = r, center = center)
	} else {
		drawCircle(Color(0xFF232833), radius = r, center = center)
		drawCircle(col, radius = r, center = center, style = Stroke(1.5f))
	}
}

private fun formatCompact(v: Float): String {
	if (!v.isFinite()) return "0"
	val s = String.format(Locale.US, "%.2f", v)
	return s.trimEnd('0').trimEnd('.')
}

private fun knifeCrossesBezier(knife: List<Offset>, p0: Offset, p3: Offset): Boolean {
	val handle = max(42f, abs(p3.x - p0.x) * 0.5f)
	val p1 = Offset(p0.x + handle, p0.y)
	val p2 = Offset(p3.x - handle, p3.y)
	val steps = 16
	var prev = p0
	for (s in 1..steps) {
		val t = s.toFloat() / steps
		val mt = 1f - t
		val cur = Offset(
			mt * mt * mt * p0.x + 3f * mt * mt * t * p1.x + 3f * mt * t * t * p2.x + t * t * t * p3.x,
			mt * mt * mt * p0.y + 3f * mt * mt * t * p1.y + 3f * mt * t * t * p2.y + t * t * t * p3.y,
		)
		for (k in 0 until knife.size - 1) {
			if (segmentsIntersect(knife[k], knife[k + 1], prev, cur)) return true
		}
		prev = cur
	}
	return false
}

private fun segmentsIntersect(a: Offset, b: Offset, c: Offset, d: Offset): Boolean {
	fun cross(p: Offset, q: Offset, r: Offset): Float = (q.x - p.x) * (r.y - p.y) - (q.y - p.y) * (r.x - p.x)
	val d1 = cross(a, b, c)
	val d2 = cross(a, b, d)
	val d3 = cross(c, d, a)
	val d4 = cross(c, d, b)
	return ((d1 > 0f && d2 < 0f) || (d1 < 0f && d2 > 0f)) && ((d3 > 0f && d4 < 0f) || (d3 < 0f && d4 > 0f))
}
