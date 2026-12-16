package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.graph.LogicGraphScript
import io.github.psd2live.document.RigLogicGraphEdit
import io.github.psd2live.document.RigLogicMachine
import io.github.psd2live.document.RigLogicState
import io.github.psd2live.format.model.GraphOpIR
import io.github.psd2live.format.model.LogicGraphIR
import io.github.psd2live.format.model.SmStateIR
import io.github.psd2live.format.model.StateMachineIR
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import kotlin.math.roundToInt

private enum class GraphViewMode { SPLIT, NODES, SCRIPT }

private data class VisualNode(
	val id: String,
	val title: String,
	val subtitle: String,
	val kind: Int, // 0=input, 1=op, 2=output, 3=state
	val col: Int,
	val row: Int,
)

private data class VisualEdge(val fromId: String, val toId: String)

private const val SAMPLE_SCRIPT = """// Interactive pet logic (C/GLSL expression script -> AOT GRPH bytecode)
float stroke = smoothstep(0.1, 0.8, input.stroke_speed);
param.AngleZ += smooth_damp(stroke * 12.0, 0.15);
expr.blush = input.stroke_speed > 0.5;
if (input.cloth_tension > 0.6) {
    state.main = "annoyed";
}
"""

/**
 * Blender/UE-style dual-mode Logic Graph & State Machine dockable workspace page.
 * Supports live visual node-graph layout alongside C/GLSL expression script editing with real-time
 * AOT compilation into `LogicGraphIR` (`GRPH` chunk).
 */
@Composable
internal fun LogicGraphPanel(state: PSD2LiveState, viewModel: PSD2LiveViewModel) {
	val colors = LocalToolColors.current
	val typo = LocalToolTypography.current
	val saved = state.rigEdits.logicGraph

	var mode by remember { mutableStateOf(GraphViewMode.SPLIT) }
	var script by remember(saved) { mutableStateOf(saved?.script.orEmpty()) }
	var machines by remember(saved) {
		mutableStateOf(
			saved?.machines?.takeIf { it.isNotEmpty() } ?: listOf(
				RigLogicMachine(
					id = "main",
					initialState = "idle",
					states = listOf(RigLogicState("idle"), RigLogicState("annoyed")),
				),
			),
		)
	}

	val irMachines = remember(machines) {
		machines.map { sm ->
			StateMachineIR(
				id = sm.id,
				initialState = sm.initialState,
				states = sm.states.map { st ->
					SmStateIR(st.id, st.clipId, st.layer, st.fadeIn, st.onFinish, st.expressionId)
				},
			)
		}
	}
	val compiled = remember(script, irMachines) { LogicGraphScript.compile(script, irMachines) }
	val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
	val dirty = script != saved?.script.orEmpty() || (script.isNotBlank() && saved == null)

	Column(modifier = Modifier.fillMaxSize().background(colors.windowBackground)) {
		// Header toolbar
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.panelBackground)
				.border(1.dp, colors.border)
				.padding(horizontal = 10.dp, vertical = 6.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			BasicText(
				text = tr("logicGraph.page.tab"),
				style = typo.body.copy(color = colors.textPrimary, fontWeight = FontWeight.Medium),
			)
			Spacer(Modifier.width(8.dp))
			for (m in GraphViewMode.entries) {
				val label = when (m) {
					GraphViewMode.SPLIT -> tr("logicGraph.mode.split")
					GraphViewMode.NODES -> tr("logicGraph.mode.nodes")
					GraphViewMode.SCRIPT -> tr("logicGraph.mode.script")
				}
				CompactButton(
					text = label,
					onClick = { mode = m },
					isPrimary = mode == m,
					height = 24.dp,
				)
			}
			Spacer(Modifier.weight(1f))
			CompactButton(
				text = tr("logicGraph.insertTemplate"),
				onClick = { script = SAMPLE_SCRIPT },
				enabled = editable,
				height = 24.dp,
			)
			CompactButton(
				text = tr("logicGraph.apply"),
				onClick = {
					viewModel.updateLogicGraph(
						if (script.isBlank()) null else RigLogicGraphEdit(script = script, machines = machines),
					)
				},
				isPrimary = dirty && compiled.errors.isEmpty(),
				enabled = editable && compiled.errors.isEmpty(),
				height = 24.dp,
			)
		}

		// Main dual-mode workspace
		Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
			if (mode == GraphViewMode.SPLIT || mode == GraphViewMode.NODES) {
				Box(
					modifier = Modifier
						.weight(if (mode == GraphViewMode.SPLIT) 0.56f else 1f)
						.fillMaxHeight()
						.background(colors.codeBackground),
				) {
					VisualNodeGraphCanvas(compiled.graph)
				}
			}
			if (mode == GraphViewMode.SPLIT) {
				Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(colors.border))
			}
			if (mode == GraphViewMode.SPLIT || mode == GraphViewMode.SCRIPT) {
				Column(
					modifier = Modifier
						.weight(if (mode == GraphViewMode.SPLIT) 0.44f else 1f)
						.fillMaxHeight()
						.background(colors.windowBackground)
						.padding(10.dp),
				) {
					BasicText(
						text = tr("logicGraph.scriptHeader"),
						style = typo.caption.copy(color = colors.textMuted),
						modifier = Modifier.padding(bottom = 6.dp),
					)
					Box(
						modifier = Modifier
							.weight(1f)
							.fillMaxWidth()
							.clip(RoundedCornerShape(Corners.Control))
							.background(colors.codeBackground)
							.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
							.padding(10.dp),
					) {
						BasicTextField(
							value = script,
							onValueChange = { script = it },
							enabled = editable,
							textStyle = TextStyle(
								color = colors.textPrimary,
								fontFamily = FontFamily.Monospace,
								fontSize = 12.sp,
								lineHeight = 18.sp,
							),
							cursorBrush = SolidColor(colors.accent),
							modifier = Modifier.fillMaxSize(),
						)
						if (script.isEmpty()) {
							BasicText(
								text = tr("logicGraph.scriptPlaceholder"),
								style = typo.caption.copy(color = colors.textMuted, fontFamily = FontFamily.Monospace),
							)
						}
					}
				}
			}
		}

		// Compilation status bar
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.panelBackground)
				.border(1.dp, colors.border)
				.padding(horizontal = 10.dp, vertical = 4.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(12.dp),
		) {
			val statusText = if (compiled.errors.isNotEmpty()) {
				compiled.errors.first()
			} else {
				tr(
					"logicGraph.status.ok",
					compiled.graph.ops.size,
					compiled.graph.inputs.size,
					compiled.graph.machines.size,
				)
			}
			val statusColor = if (compiled.errors.isNotEmpty()) colors.error else colors.textMuted
			BasicText(text = statusText, style = typo.caption.copy(color = statusColor))
		}
	}
}

@Composable
private fun VisualNodeGraphCanvas(graph: LogicGraphIR) {
	val colors = LocalToolColors.current
	val typo = LocalToolTypography.current
	val (nodes, edges) = remember(graph) { buildVisualGraph(graph) }
	var pan by remember { mutableStateOf(Offset(24f, 24f)) }
	val offsets = remember(nodes) {
		mutableStateMapOf<String, Offset>().apply {
			for (n in nodes) {
				put(n.id, Offset(n.col * 200f, n.row * 86f))
			}
		}
	}

	Box(
		modifier = Modifier
			.fillMaxSize()
			.pointerInput(Unit) {
				detectDragGestures { change, dragAmount ->
					change.consume()
					pan += dragAmount
				}
			},
	) {
		val gridColor = colors.border.copy(alpha = 0.25f)
		val edgeColor = colors.accent.copy(alpha = 0.75f)
		Canvas(modifier = Modifier.fillMaxSize()) {
			val step = 28f
			var gx = pan.x % step
			while (gx < size.width) {
				drawLine(gridColor, Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 1f)
				gx += step
			}
			var gy = pan.y % step
			while (gy < size.height) {
				drawLine(gridColor, Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
				gy += step
			}
			val nodeW = 152f
			val nodeH = 52f
			for (e in edges) {
				val p0 = offsets[e.fromId] ?: continue
				val p1 = offsets[e.toId] ?: continue
				val start = Offset(pan.x + p0.x + nodeW, pan.y + p0.y + nodeH * 0.5f)
				val end = Offset(pan.x + p1.x, pan.y + p1.y + nodeH * 0.5f)
				val dx = ((end.x - start.x).coerceAtLeast(40f)) * 0.5f
				val path = Path().apply {
					moveTo(start.x, start.y)
					cubicTo(start.x + dx, start.y, end.x - dx, end.y, end.x, end.y)
				}
				drawPath(path, edgeColor, style = Stroke(width = 2f))
			}
		}

		for (node in nodes) {
			val pos = offsets[node.id] ?: Offset.Zero
			val headerColor = when (node.kind) {
				0 -> colors.accent.copy(alpha = 0.22f)
				2 -> colors.success.copy(alpha = 0.22f)
				3 -> colors.warning.copy(alpha = 0.22f)
				else -> colors.controlHover
			}
			Column(
				modifier = Modifier
					.offset { IntOffset((pan.x + pos.x).roundToInt(), (pan.y + pos.y).roundToInt()) }
					.width(152.dp)
					.clip(RoundedCornerShape(Corners.Control))
					.background(colors.panelElevated)
					.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
					.handCursor()
					.pointerInput(node.id) {
						detectDragGestures { change, dragAmount ->
							change.consume()
							offsets[node.id] = (offsets[node.id] ?: Offset.Zero) + dragAmount
						}
					},
			) {
				Box(
					modifier = Modifier
						.fillMaxWidth()
						.background(headerColor)
						.padding(horizontal = 8.dp, vertical = 4.dp),
				) {
					BasicText(
						text = node.title,
						style = typo.caption.copy(color = colors.textPrimary, fontWeight = FontWeight.Medium),
						maxLines = 1,
					)
				}
				Box(modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)) {
					BasicText(
						text = node.subtitle,
						style = typo.caption.copy(color = colors.textMuted, fontFamily = FontFamily.Monospace),
						maxLines = 1,
					)
				}
			}
		}
	}
}

private fun buildVisualGraph(graph: LogicGraphIR): Pair<List<VisualNode>, List<VisualEdge>> {
	val nodes = ArrayList<VisualNode>()
	val edges = ArrayList<VisualEdge>()
	val regOwner = HashMap<Int, String>()
	var col0Row = 0
	var col1Row = 0
	var col2Row = 0

	for ((idx, inp) in graph.inputs.withIndex()) {
		nodes += VisualNode("in_$idx", "Input", "input.${inp.name}", 0, 0, col0Row++)
	}
	for ((idx, op) in graph.ops.withIndex()) {
		val id = "op_$idx"
		when (op) {
			is GraphOpIR.ReadInput -> regOwner[op.dst] = "in_${op.slot}"
			is GraphOpIR.ReadParam -> {
				nodes += VisualNode(id, "Param", op.param, 0, 0, col0Row++)
				regOwner[op.dst] = id
			}
			is GraphOpIR.Const -> { /* folded visually into consumers */ }
			is GraphOpIR.Smoothstep -> {
				nodes += VisualNode(id, "Smoothstep", "r${op.dst}", 1, 1, col1Row++)
				regOwner[op.x]?.let { edges += VisualEdge(it, id) }
				regOwner[op.dst] = id
			}
			is GraphOpIR.SmoothDamp -> {
				nodes += VisualNode(id, "SmoothDamp", "slot ${op.stateSlot}", 1, 1, col1Row++)
				regOwner[op.target]?.let { edges += VisualEdge(it, id) }
				regOwner[op.dst] = id
			}
			is GraphOpIR.Spring -> {
				nodes += VisualNode(id, "Spring", "slot ${op.stateSlot}", 1, 1, col1Row++)
				regOwner[op.target]?.let { edges += VisualEdge(it, id) }
				regOwner[op.dst] = id
			}
			is GraphOpIR.Mul, is GraphOpIR.Add, is GraphOpIR.Sub, is GraphOpIR.Div,
			is GraphOpIR.Gt, is GraphOpIR.Lt, is GraphOpIR.Ge, is GraphOpIR.Le -> {
				val label = op::class.simpleName ?: "Op"
				nodes += VisualNode(id, label, "r${dstOf(op)}", 1, 1, col1Row++)
				for (src in srcsOf(op)) regOwner[src]?.let { edges += VisualEdge(it, id) }
				regOwner[dstOf(op)] = id
			}
			is GraphOpIR.WriteParam -> {
				nodes += VisualNode(id, "Write Param", "${op.param} (${op.mode.name})", 2, 2, col2Row++)
				regOwner[op.src]?.let { edges += VisualEdge(it, id) }
			}
			is GraphOpIR.SetExpression -> {
				nodes += VisualNode(id, "Expression", op.expression, 2, 2, col2Row++)
				regOwner[op.active]?.let { edges += VisualEdge(it, id) }
			}
			else -> {}
		}
	}
	var smRow = maxOf(col0Row, col1Row, col2Row)
	for (sm in graph.machines) {
		for ((si, st) in sm.states.withIndex()) {
			val sid = "sm_${sm.id}_${st.id}"
			nodes += VisualNode(sid, "State · ${sm.id}", st.id, 3, si.coerceAtMost(2), smRow)
		}
		for (tr in sm.transitions) {
			val toId = "sm_${sm.id}_${tr.to}"
			regOwner[tr.condReg]?.let { edges += VisualEdge(it, toId) }
		}
		smRow++
	}
	return nodes to edges
}

private fun dstOf(op: GraphOpIR): Int = when (op) {
	is GraphOpIR.Add -> op.dst; is GraphOpIR.Sub -> op.dst; is GraphOpIR.Mul -> op.dst; is GraphOpIR.Div -> op.dst
	is GraphOpIR.Gt -> op.dst; is GraphOpIR.Lt -> op.dst; is GraphOpIR.Ge -> op.dst; is GraphOpIR.Le -> op.dst
	else -> -1
}

private fun srcsOf(op: GraphOpIR): List<Int> = when (op) {
	is GraphOpIR.Add -> listOf(op.a, op.b); is GraphOpIR.Sub -> listOf(op.a, op.b)
	is GraphOpIR.Mul -> listOf(op.a, op.b); is GraphOpIR.Div -> listOf(op.a, op.b)
	is GraphOpIR.Gt -> listOf(op.a, op.b); is GraphOpIR.Lt -> listOf(op.a, op.b)
	is GraphOpIR.Ge -> listOf(op.a, op.b); is GraphOpIR.Le -> listOf(op.a, op.b)
	else -> emptyList()
}
