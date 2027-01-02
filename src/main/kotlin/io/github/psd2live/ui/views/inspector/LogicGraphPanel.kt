/** Dockable dual-mode Logic Graph and state machine editor with live script sync and AOT compilation. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.graph.LogicGraphDocument
import io.github.psd2live.core.graph.LogicGraphModel
import io.github.psd2live.core.graph.LogicGraphScript
import io.github.psd2live.core.graph.LogicNodeKind
import io.github.psd2live.document.RigLogicGraphEdit
import io.github.psd2live.document.RigLogicMachine
import io.github.psd2live.document.RigLogicNode
import io.github.psd2live.document.RigLogicState
import io.github.psd2live.format.model.SmStateIR
import io.github.psd2live.format.model.StateMachineIR
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlin.math.roundToInt

private enum class GraphViewMode { NODES, SPLIT, SCRIPT }

private const val SAMPLE_SCRIPT = """// Interactive pet logic (C/GLSL expression script -> AOT GRPH bytecode)
float stroke = smoothstep(0.1, 0.8, input.stroke_speed);
param.ParamAngleZ += smooth_damp(stroke * 12.0, 0.15);
expr.blush = input.stroke_speed > 0.5;
if (input.cloth_tension > 0.6) {
    state.main = "annoyed";
}
"""

/**
 * Native dockable Blender-style dual-mode Logic Graph & State Machine editor module.
 * Integrates seamlessly into the workspace dock alongside Animation Editor, Canvas, and Simulation,
 * supporting interactive visual node editing, bidirectional C/GLSL script synchronization,
 * state machine authoring, and real-time AOT compilation to `.p2lrt` (`GRPH` chunk).
 */
@Composable
internal fun LogicGraphPanel(state: PSD2LiveState, viewModel: PSD2LiveViewModel) {
	val colors = LocalToolColors.current
	val typo = LocalToolTypography.current
	val saved = state.rigEdits.logicGraph

	var mode by remember { mutableStateOf(GraphViewMode.NODES) }
	var showInspector by remember { mutableStateOf(true) }
	var graphDoc by remember(saved) { mutableStateOf(LogicGraphModel.fromEdit(saved)) }
	val initialScript = remember(saved) {
		saved?.script?.takeIf { it.isNotBlank() } ?: LogicGraphModel.toScript(LogicGraphModel.fromEdit(saved))
	}
	val scriptState = remember(saved) { TextFieldState(initialText = initialScript) }
	var syncedScript by remember(saved) { mutableStateOf(initialScript) }
	val script = scriptState.text.toString()
	val canvasState = remember { LogicGraphCanvasState() }
	var canvasSize by remember { mutableStateOf(IntSize.Zero) }

	val puppet = state.previewModel?.rig?.puppet
	val parameterIds = remember(puppet) {
		puppet?.parameters?.map { it.id.raw }.orEmpty().ifEmpty {
			listOf("ParamAngleX", "ParamAngleY", "ParamAngleZ", "ParamBodyAngleX", "ParamBodyAngleZ", "ParamEyeLSmile", "ParamMouthForm")
		}
	}
	val expressionIds = remember(state.rigEdits.expressions) {
		state.rigEdits.expressions?.map { it.id }.orEmpty().ifEmpty { listOf("blush", "smile", "shy", "surprised") }
	}
	val clipIds = remember(state.rigEdits.motionClips) {
		state.rigEdits.motionClips.map { it.id }
	}

	val irMachines = remember(graphDoc.machines) {
		graphDoc.machines.map { sm ->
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
	val candidateEdit = remember(script, graphDoc) {
		if (script.isBlank() && graphDoc.nodes.isEmpty()) null
		else RigLogicGraphEdit(
			script = script,
			machines = graphDoc.machines,
			nodes = graphDoc.nodes,
			links = graphDoc.links,
		)
	}
	val dirty = candidateEdit != saved

	fun applyGraphChange(next: LogicGraphDocument) {
		graphDoc = next
		val nextScript = next.toScript()
		syncedScript = nextScript
		if (scriptState.text.toString() != nextScript) {
			scriptState.setTextAndPlaceCursorAtEnd(nextScript)
		}
	}

	LaunchedEffect(scriptState, irMachines) {
		snapshotFlow { scriptState.text.toString() }.collect { nextScript ->
			if (nextScript == syncedScript) return@collect
			syncedScript = nextScript
			val check = LogicGraphScript.compile(nextScript, irMachines)
			if (check.errors.isEmpty()) {
				graphDoc = LogicGraphModel.fromIr(check.graph, graphDoc.machines, graphDoc.nodes)
			}
		}
	}

	Column(modifier = Modifier.fillMaxSize().background(colors.panelBackground)) {
		// Native 28dp PanelToolbar consistent with every other dock module in PSD2Live
		PanelToolbar {
			CompactButton(
				text = "+ " + tr("logicGraph.addNode"),
				onClick = {
					canvasState.showAddMenuAt = Offset(
						(canvasSize.width * 0.25f).coerceAtLeast(36f),
						(canvasSize.height * 0.25f).coerceAtLeast(36f),
					)
				},
				enabled = editable && mode != GraphViewMode.SCRIPT,
				height = PanelToolHeight,
			)
			PanelToolbarSeparator()
			for (m in GraphViewMode.entries) {
				val label = when (m) {
					GraphViewMode.NODES -> tr("logicGraph.mode.nodes")
					GraphViewMode.SPLIT -> tr("logicGraph.mode.split")
					GraphViewMode.SCRIPT -> tr("logicGraph.mode.script")
				}
				CompactButton(
					text = label,
					onClick = { mode = m },
					isPrimary = mode == m,
					height = PanelToolHeight,
				)
			}
			if (mode != GraphViewMode.SCRIPT) {
				PanelToolbarSeparator()
				CompactButton(
					text = tr("logicGraph.autoLayout"),
					onClick = { applyGraphChange(graphDoc.autoLayout()) },
					enabled = editable && graphDoc.nodes.isNotEmpty(),
					height = PanelToolHeight,
				)
				CompactButton(
					text = tr("logicGraph.frameAll"),
					onClick = { canvasState.frameAll(graphDoc.nodes, canvasSize) },
					height = PanelToolHeight,
				)
				CompactButton(
					text = tr("logicGraph.inspector"),
					onClick = { showInspector = !showInspector },
					isPrimary = showInspector,
					height = PanelToolHeight,
				)
			}
			Spacer(Modifier.weight(1f))
			CompactButton(
				text = tr("logicGraph.insertTemplate"),
				onClick = {
					val templateParam = parameterIds.firstOrNull { it.contains("AngleZ", ignoreCase = true) }
						?: parameterIds.firstOrNull() ?: "ParamAngleZ"
					val templateExpr = expressionIds.firstOrNull() ?: "blush"
					val template = SAMPLE_SCRIPT
						.replace("ParamAngleZ", templateParam)
						.replace("expr.blush", "expr.$templateExpr")
					syncedScript = template
					scriptState.setTextAndPlaceCursorAtEnd(template)
					val parsed = LogicGraphModel.fromScript(template, graphDoc.machines)
					graphDoc = parsed
					canvasState.frameAll(parsed.nodes, canvasSize)
				},
				enabled = editable,
				height = PanelToolHeight,
			)
			CompactButton(
				text = tr("logicGraph.apply"),
				onClick = { viewModel.updateLogicGraph(candidateEdit) },
				isPrimary = dirty && compiled.errors.isEmpty(),
				enabled = editable && compiled.errors.isEmpty(),
				height = PanelToolHeight,
			)
		}

		// Main workspace: Node Canvas + Optional N-Inspector + Optional Script Editor
		Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
			if (mode == GraphViewMode.NODES || mode == GraphViewMode.SPLIT) {
				Box(
					modifier = Modifier
						.weight(if (mode == GraphViewMode.SPLIT) 0.58f else 1f)
						.fillMaxHeight()
						.onSizeChanged { canvasSize = it },
				) {
					LogicGraphCanvas(
						document = graphDoc,
						canvasState = canvasState,
						editable = editable,
						parameterIds = parameterIds,
						expressionIds = expressionIds,
						liveInputValues = viewModel.interactiveSnapshot?.graphInputs.orEmpty(),
						onDocumentChange = ::applyGraphChange,
						onToggleInspector = { showInspector = !showInspector },
					)
				}
			}

			if (mode != GraphViewMode.SCRIPT && showInspector) {
				Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(colors.divider))
				LogicGraphInspectorSidebar(
					document = graphDoc,
					selectedIds = canvasState.selectedIds,
					parameterIds = parameterIds,
					expressionIds = expressionIds,
					clipIds = clipIds,
					editable = editable,
					onDocumentChange = ::applyGraphChange,
					modifier = Modifier.width(236.dp).fillMaxHeight(),
				)
			}

			if (mode == GraphViewMode.SPLIT) {
				Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(colors.divider))
			}

			if (mode == GraphViewMode.SPLIT || mode == GraphViewMode.SCRIPT) {
				Column(
					modifier = Modifier
						.weight(if (mode == GraphViewMode.SPLIT) 0.42f else 1f)
						.fillMaxHeight()
						.background(colors.windowBackground)
						.padding(8.dp),
				) {
					Text(
						text = tr("logicGraph.scriptHeader"),
						style = typo.caption,
						color = colors.textMuted,
						modifier = Modifier.padding(bottom = 5.dp),
					)
					Box(
						modifier = Modifier
							.weight(1f)
							.fillMaxWidth()
							.clip(RoundedCornerShape(Corners.Control))
							.background(colors.codeBackground)
							.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
							.padding(8.dp),
					) {
						BasicTextField(
							state = scriptState,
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

		Divider(color = colors.divider)
		// Footer status bar: compile diagnostics + zoom + Blender shortcut hints
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.panelBackground)
				.padding(horizontal = 10.dp, vertical = 4.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(10.dp),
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
			Text(
				text = statusText,
				style = typo.caption,
				color = if (compiled.errors.isNotEmpty()) colors.error else colors.textMuted,
				modifier = Modifier.weight(1f),
				maxLines = 1,
			)
			if (mode != GraphViewMode.SCRIPT) {
				Text(
					text = tr("logicGraph.canvas.hints"),
					style = typo.caption.copy(fontSize = 9.5.sp),
					color = colors.textMuted,
					maxLines = 1,
				)
				Text(
					text = "${(canvasState.zoom * 100f).roundToInt()}%",
					style = typo.monoSmall,
					color = colors.textMuted,
					maxLines = 1,
				)
			}
		}
	}
}

@Composable
private fun LogicGraphInspectorSidebar(
	document: LogicGraphDocument,
	selectedIds: Set<String>,
	parameterIds: List<String>,
	expressionIds: List<String>,
	clipIds: List<String>,
	editable: Boolean,
	onDocumentChange: (LogicGraphDocument) -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typo = LocalToolTypography.current
	val selectedNode = selectedIds.singleOrNull()?.let { document.nodeById(it) }

	Column(
		modifier = modifier
			.background(colors.panelBackground)
			.verticalScroll(rememberScrollState())
			.padding(8.dp),
		verticalArrangement = Arrangement.spacedBy(6.dp),
	) {
		Text(
			text = tr("logicGraph.inspector.nodeSection"),
			style = typo.caption.copy(fontWeight = FontWeight.SemiBold),
			color = colors.textMuted,
		)
		if (selectedNode == null) {
			Text(
				text = if (selectedIds.size > 1) tr("logicGraph.inspector.multiSelected", selectedIds.size)
				else tr("logicGraph.inspector.noneSelected"),
				style = typo.caption,
				color = colors.textMuted,
			)
		} else {
			NodePropertyEditor(
				node = selectedNode,
				document = document,
				parameterIds = parameterIds,
				expressionIds = expressionIds,
				editable = editable,
				onUpdate = { nextNode ->
					onDocumentChange(document.updateNode(selectedNode.id) { nextNode })
				},
			)
		}

		Spacer(Modifier.height(4.dp))
		Divider(color = colors.divider)
		Spacer(Modifier.height(2.dp))

		// State Machine authoring section
		StateMachineEditorSection(
			machines = document.machines,
			expressionIds = expressionIds,
			clipIds = clipIds,
			editable = editable,
			onMachinesChange = { nextMachines ->
				onDocumentChange(document.copy(machines = nextMachines))
			},
		)
	}
}

@Composable
private fun NodePropertyEditor(
	node: RigLogicNode,
	document: LogicGraphDocument,
	parameterIds: List<String>,
	expressionIds: List<String>,
	editable: Boolean,
	onUpdate: (RigLogicNode) -> Unit,
) {
	val colors = LocalToolColors.current
	val typo = LocalToolTypography.current
	val kind = LogicNodeKind.parse(node.kind)

	Column(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(Corners.Control))
			.background(colors.controlHover.copy(alpha = 0.22f))
			.padding(6.dp),
		verticalArrangement = Arrangement.spacedBy(5.dp),
	) {
		Text(
			text = "${tr(kind.titleKey)} (${node.id})",
			style = typo.caption.copy(fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
		)

		Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
			CompactCheckbox(
				checked = node.muted,
				onCheckedChange = { onUpdate(node.copy(muted = it)) },
				label = tr("logicGraph.node.mute"),
				enabled = editable,
			)
			CompactCheckbox(
				checked = node.collapsed,
				onCheckedChange = { onUpdate(node.copy(collapsed = it)) },
				label = tr("logicGraph.node.collapse"),
				enabled = editable,
			)
		}

		when (kind) {
			LogicNodeKind.INPUT -> {
				var name by remember(node.id, node.config["name"]) { mutableStateOf(node.config["name"] ?: "stroke_speed") }
				CompactDropdown(
					items = (LogicGraphModel.COMMON_INPUTS + name).distinct(),
					selectedItem = name,
					onItemSelected = { picked ->
						name = picked
						onUpdate(node.copy(config = node.config + ("name" to picked)))
					},
					itemLabel = { "input.$it" },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
				CompactTextField(
					value = name,
					onValueChange = { name = it },
					onEditEnd = {
						val trimmed = name.trim()
						if (trimmed.isNotEmpty()) onUpdate(node.copy(config = node.config + ("name" to trimmed)))
					},
					enabled = editable,
					isMono = true,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			LogicNodeKind.READ_PARAM -> {
				val cur = node.config["param"] ?: parameterIds.firstOrNull().orEmpty()
				CompactDropdown(
					items = (parameterIds + cur).distinct(),
					selectedItem = cur,
					onItemSelected = { onUpdate(node.copy(config = node.config + ("param" to it))) },
					itemLabel = { it },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			LogicNodeKind.CONST -> {
				val v = node.defaults["value"] ?: 1f
				NodeDefaultSpinner(tr("logicGraph.node.const"), v, -1000f, 1000f, 0.1, editable) {
					onUpdate(node.copy(defaults = node.defaults + ("value" to it)))
				}
			}
			LogicNodeKind.MATH -> {
				val cur = node.config["op"] ?: "mul"
				CompactDropdown(
					items = LogicGraphModel.MATH_OPS.map { it.first },
					selectedItem = cur,
					onItemSelected = { onUpdate(node.copy(config = node.config + ("op" to it))) },
					itemLabel = { k -> LogicGraphModel.MATH_OPS.firstOrNull { it.first == k }?.second ?: k },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			LogicNodeKind.COMPARE -> {
				val cur = node.config["op"] ?: "gt"
				CompactDropdown(
					items = LogicGraphModel.COMPARE_OPS.map { it.first },
					selectedItem = cur,
					onItemSelected = { onUpdate(node.copy(config = node.config + ("op" to it))) },
					itemLabel = { k -> LogicGraphModel.COMPARE_OPS.firstOrNull { it.first == k }?.second ?: k },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			LogicNodeKind.LOGIC -> {
				val cur = node.config["op"] ?: "and"
				CompactDropdown(
					items = LogicGraphModel.LOGIC_OPS.map { it.first },
					selectedItem = cur,
					onItemSelected = { onUpdate(node.copy(config = node.config + ("op" to it))) },
					itemLabel = { k -> LogicGraphModel.LOGIC_OPS.firstOrNull { it.first == k }?.second ?: k },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			LogicNodeKind.WRITE_PARAM -> {
				val curParam = node.config["param"] ?: parameterIds.firstOrNull().orEmpty()
				val curMode = node.config["mode"] ?: "add"
				CompactDropdown(
					items = (parameterIds + curParam).distinct(),
					selectedItem = curParam,
					onItemSelected = { onUpdate(node.copy(config = node.config + ("param" to it))) },
					itemLabel = { it },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
				CompactDropdown(
					items = LogicGraphModel.WRITE_MODES.map { it.first },
					selectedItem = curMode,
					onItemSelected = { onUpdate(node.copy(config = node.config + ("mode" to it))) },
					itemLabel = { k -> LogicGraphModel.WRITE_MODES.firstOrNull { it.first == k }?.second ?: k },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			LogicNodeKind.SET_EXPRESSION -> {
				val cur = node.config["expression"] ?: expressionIds.firstOrNull().orEmpty()
				CompactDropdown(
					items = (expressionIds + cur).distinct(),
					selectedItem = cur,
					onItemSelected = { onUpdate(node.copy(config = node.config + ("expression" to it))) },
					itemLabel = { it },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			LogicNodeKind.STATE_TRANSITION -> {
				val curSm = node.config["machine"] ?: document.machines.firstOrNull()?.id ?: "main"
				val sm = document.machines.firstOrNull { it.id == curSm }
				val states = sm?.states?.map { it.id }.orEmpty().ifEmpty { listOf("idle", "annoyed") }
				val curState = node.config["state"] ?: states.last()
				CompactDropdown(
					items = (document.machines.map { it.id } + curSm).distinct(),
					selectedItem = curSm,
					onItemSelected = { onUpdate(node.copy(config = node.config + ("machine" to it))) },
					itemLabel = { it },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
				CompactDropdown(
					items = (states + curState).distinct(),
					selectedItem = curState,
					onItemSelected = { onUpdate(node.copy(config = node.config + ("state" to it))) },
					itemLabel = { it },
					enabled = editable,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			else -> {}
		}

		// Editable defaults for unconnected input sockets
		for (inp in LogicGraphModel.inputSockets(node)) {
			if (document.incomingLink(node.id, inp.name) == null) {
				val curVal = node.defaults[inp.name] ?: inp.defaultValue
				NodeDefaultSpinner(inp.label, curVal, inp.minValue, inp.maxValue, inp.step.toDouble(), editable) {
					onUpdate(node.copy(defaults = node.defaults + (inp.name to it)))
				}
			}
		}
	}
}

@Composable
private fun NodeDefaultSpinner(
	label: String,
	value: Float,
	min: Float,
	max: Float,
	step: Double,
	enabled: Boolean,
	onCommit: (Float) -> Unit,
) {
	val colors = LocalToolColors.current
	val typo = LocalToolTypography.current
	var draft by remember(label, value) { mutableStateOf(value) }
	Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
		Text(label, style = typo.caption, color = colors.textMuted, modifier = Modifier.width(64.dp), maxLines = 1)
		CompactNumberSpinner(
			value = draft.toDouble(),
			onValueChange = { draft = it.toFloat() },
			onEditEnd = { if (draft != value) onCommit(draft) },
			min = min.toDouble(),
			max = max.toDouble(),
			step = step,
			decimals = 2,
			enabled = enabled,
			modifier = Modifier.weight(1f),
			height = 20.dp,
		)
	}
}

@Composable
private fun StateMachineEditorSection(
	machines: List<RigLogicMachine>,
	expressionIds: List<String>,
	clipIds: List<String>,
	editable: Boolean,
	onMachinesChange: (List<RigLogicMachine>) -> Unit,
) {
	val colors = LocalToolColors.current
	val typo = LocalToolTypography.current
	var newStateName by remember { mutableStateOf("") }

	Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
		Text(
			text = tr("logicGraph.sm.header"),
			style = typo.caption.copy(fontWeight = FontWeight.SemiBold),
			color = colors.textMuted,
			modifier = Modifier.weight(1f),
		)
		CompactIconButton(
			onClick = {
				val nextId = "sm_${machines.size + 1}"
				onMachinesChange(machines + RigLogicMachine(nextId, "idle", listOf(RigLogicState("idle"))))
			},
			tooltip = tr("logicGraph.sm.addMachine"),
			enabled = editable,
			size = 18.dp,
		) {
			IconAdd(Modifier.size(10.dp), colors.textMuted)
		}
	}

	for ((mIdx, sm) in machines.withIndex()) {
		Column(
			modifier = Modifier
				.fillMaxWidth()
				.clip(RoundedCornerShape(Corners.Control))
				.background(colors.controlHover.copy(alpha = 0.2f))
				.padding(6.dp),
			verticalArrangement = Arrangement.spacedBy(4.dp),
		) {
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
				Text(
					text = sm.id,
					style = typo.caption.copy(fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace),
					color = colors.textPrimary,
					modifier = Modifier.weight(1f),
				)
				if (machines.size > 1) {
					CompactIconButton(
						onClick = { onMachinesChange(machines.filterIndexed { i, _ -> i != mIdx }) },
						tooltip = tr("sim.remove"),
						enabled = editable,
						size = 18.dp,
					) {
						IconClose(Modifier.size(9.dp), colors.textMuted)
					}
				}
			}

			// Initial state picker
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
				Text(tr("logicGraph.sm.initial"), style = typo.caption, color = colors.textMuted, modifier = Modifier.width(56.dp))
				CompactDropdown(
					items = sm.states.map { it.id },
					selectedItem = sm.initialState,
					onItemSelected = { nextInit ->
						onMachinesChange(machines.mapIndexed { i, m -> if (i == mIdx) m.copy(initialState = nextInit) else m })
					},
					itemLabel = { it },
					enabled = editable,
					modifier = Modifier.weight(1f),
					height = 20.dp,
				)
			}

			// States list with expression & clip binding
			for ((sIdx, st) in sm.states.withIndex()) {
				Column(
					modifier = Modifier
						.fillMaxWidth()
						.clip(RoundedCornerShape(3.dp))
						.background(colors.panelBackground.copy(alpha = 0.65f))
						.padding(4.dp),
					verticalArrangement = Arrangement.spacedBy(3.dp),
				) {
					Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
						Text(
							text = st.id,
							style = typo.caption.copy(fontFamily = FontFamily.Monospace),
							color = if (st.id == sm.initialState) colors.accent else colors.textPrimary,
							modifier = Modifier.weight(1f),
						)
						if (sm.states.size > 1) {
							CompactIconButton(
								onClick = {
									val nextStates = sm.states.filterIndexed { i, _ -> i != sIdx }
									val nextInit = if (sm.initialState == st.id) nextStates.first().id else sm.initialState
									onMachinesChange(machines.mapIndexed { i, m ->
										if (i == mIdx) m.copy(initialState = nextInit, states = nextStates) else m
									})
								},
								tooltip = tr("sim.remove"),
								enabled = editable,
								size = 16.dp,
							) {
								IconClose(Modifier.size(8.dp), colors.textMuted)
							}
						}
					}
					if (expressionIds.isNotEmpty()) {
						CompactDropdown(
							items = listOf<String?>(null) + expressionIds,
							selectedItem = st.expressionId,
							onItemSelected = { exprId ->
								val nextStates = sm.states.mapIndexed { i, old -> if (i == sIdx) old.copy(expressionId = exprId) else old }
								onMachinesChange(machines.mapIndexed { i, m -> if (i == mIdx) m.copy(states = nextStates) else m })
							},
							itemLabel = { it ?: tr("logicGraph.sm.noExpression") },
							enabled = editable,
							modifier = Modifier.fillMaxWidth(),
							height = 19.dp,
						)
					}
					if (clipIds.isNotEmpty()) {
						CompactDropdown(
							items = listOf<String?>(null) + clipIds,
							selectedItem = st.clipId,
							onItemSelected = { clipId ->
								val nextStates = sm.states.mapIndexed { i, old -> if (i == sIdx) old.copy(clipId = clipId) else old }
								onMachinesChange(machines.mapIndexed { i, m -> if (i == mIdx) m.copy(states = nextStates) else m })
							},
							itemLabel = { it ?: tr("logicGraph.sm.noClip") },
							enabled = editable,
							modifier = Modifier.fillMaxWidth(),
							height = 19.dp,
						)
					}
				}
			}

			// Add new state row
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
				CompactTextField(
					value = newStateName,
					onValueChange = { newStateName = it },
					placeholder = tr("logicGraph.sm.newStatePlaceholder"),
					enabled = editable,
					isMono = true,
					modifier = Modifier.weight(1f),
					height = 20.dp,
				)
				CompactButton(
					text = "+",
					onClick = {
						val trimmed = newStateName.trim()
						if (trimmed.isNotEmpty() && sm.states.none { it.id == trimmed }) {
							onMachinesChange(machines.mapIndexed { i, m ->
								if (i == mIdx) m.copy(states = m.states + RigLogicState(trimmed)) else m
							})
							newStateName = ""
						}
					},
					enabled = editable && newStateName.trim().isNotEmpty(),
					height = 20.dp,
				)
			}
		}
	}
}
