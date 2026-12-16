package io.github.psd2live.core.graph

import io.github.psd2live.document.RigLogicGraphEdit
import io.github.psd2live.document.RigLogicLink
import io.github.psd2live.document.RigLogicMachine
import io.github.psd2live.document.RigLogicNode
import io.github.psd2live.document.RigLogicState
import io.github.psd2live.format.model.GraphOpIR
import io.github.psd2live.format.model.GraphWriteMode
import io.github.psd2live.format.model.LogicGraphIR
import io.github.psd2live.format.model.SmStateIR
import io.github.psd2live.format.model.StateMachineIR
import kotlin.math.max

/** Data type of a visual node socket, used for color-coding and connection hints. */
enum class LogicSocketType { FLOAT, BOOL }

/** Static description of one input or output socket on a node. */
data class LogicSocketDef(
	val name: String,
	val label: String,
	val type: LogicSocketType = LogicSocketType.FLOAT,
	val defaultValue: Float = 0f,
	val minValue: Float = -1000f,
	val maxValue: Float = 1000f,
	val step: Float = 0.05f,
)

/** High-level category for Blender-style Shift+A Add Node menus and header tinting. */
enum class LogicNodeCategory { INPUT, MATH, LOGIC, DYNAMICS, OUTPUT }

/** Every visual node kind supported by the Blender-style Logic Graph editor. */
enum class LogicNodeKind(
	val id: String,
	val category: LogicNodeCategory,
	val titleKey: String,
) {
	INPUT("input", LogicNodeCategory.INPUT, "logicGraph.node.input"),
	READ_PARAM("read_param", LogicNodeCategory.INPUT, "logicGraph.node.readParam"),
	CONST("const", LogicNodeCategory.INPUT, "logicGraph.node.const"),
	TIME("time", LogicNodeCategory.INPUT, "logicGraph.node.time"),
	MATH("math", LogicNodeCategory.MATH, "logicGraph.node.math"),
	CLAMP("clamp", LogicNodeCategory.MATH, "logicGraph.node.clamp"),
	MIX("mix", LogicNodeCategory.MATH, "logicGraph.node.mix"),
	SMOOTHSTEP("smoothstep", LogicNodeCategory.MATH, "logicGraph.node.smoothstep"),
	COMPARE("compare", LogicNodeCategory.LOGIC, "logicGraph.node.compare"),
	LOGIC("logic", LogicNodeCategory.LOGIC, "logicGraph.node.logic"),
	SELECT("select", LogicNodeCategory.LOGIC, "logicGraph.node.select"),
	SMOOTH_DAMP("smooth_damp", LogicNodeCategory.DYNAMICS, "logicGraph.node.smoothDamp"),
	SPRING("spring", LogicNodeCategory.DYNAMICS, "logicGraph.node.spring"),
	WRITE_PARAM("write_param", LogicNodeCategory.OUTPUT, "logicGraph.node.writeParam"),
	SET_EXPRESSION("set_expression", LogicNodeCategory.OUTPUT, "logicGraph.node.setExpression"),
	STATE_TRANSITION("state_transition", LogicNodeCategory.OUTPUT, "logicGraph.node.stateTransition");

	companion object {
		fun parse(id: String): LogicNodeKind = entries.firstOrNull { it.id == id } ?: CONST
	}
}

/** Complete editable visual node graph paired with state machines, bidirectionally synced with [LogicGraphScript]. */
data class LogicGraphDocument(
	val nodes: List<RigLogicNode> = emptyList(),
	val links: List<RigLogicLink> = emptyList(),
	val machines: List<RigLogicMachine> = emptyList(),
) {
	fun nodeById(id: String): RigLogicNode? = nodes.firstOrNull { it.id == id }

	fun incomingLink(nodeId: String, socketName: String): RigLogicLink? =
		links.firstOrNull { it.toNode == nodeId && it.toSocket == socketName }

	/** Returns true if adding edge `fromNode -> toNode` would introduce a cycle. */
	fun wouldCreateCycle(fromNode: String, toNode: String): Boolean {
		if (fromNode == toNode) return true
		val adj = HashMap<String, MutableList<String>>()
		for (l in links) adj.getOrPut(l.fromNode) { ArrayList() }.add(l.toNode)
		val visited = HashSet<String>()
		val stack = ArrayDeque<String>()
		stack.addLast(toNode)
		while (stack.isNotEmpty()) {
			val cur = stack.removeLast()
			if (cur == fromNode) return true
			if (!visited.add(cur)) continue
			adj[cur]?.forEach { stack.addLast(it) }
		}
		return false
	}

	/** Connects `(fromNode, fromSocket) -> (toNode, toSocket)`, replacing any prior link on that input socket. */
	fun connect(fromNode: String, fromSocket: String, toNode: String, toSocket: String): LogicGraphDocument {
		if (fromNode == toNode || wouldCreateCycle(fromNode, toNode)) return this
		if (nodeById(fromNode) == null || nodeById(toNode) == null) return this
		val filtered = links.filterNot { it.toNode == toNode && it.toSocket == toSocket }
		return copy(links = filtered + RigLogicLink(fromNode, fromSocket, toNode, toSocket))
	}

	fun disconnectInput(toNode: String, toSocket: String): LogicGraphDocument =
		copy(links = links.filterNot { it.toNode == toNode && it.toSocket == toSocket })

	fun removeLinks(predicate: (RigLogicLink) -> Boolean): LogicGraphDocument =
		copy(links = links.filterNot(predicate))

	fun updateNode(id: String, transform: (RigLogicNode) -> RigLogicNode): LogicGraphDocument =
		copy(nodes = nodes.map { if (it.id == id) transform(it) else it })

	fun moveNodes(ids: Set<String>, dx: Float, dy: Float): LogicGraphDocument =
		copy(nodes = nodes.map { if (it.id in ids) it.copy(x = it.x + dx, y = it.y + dy) else it })

	fun addNode(
		kind: LogicNodeKind,
		x: Float,
		y: Float,
		config: Map<String, String> = emptyMap(),
		defaults: Map<String, Float> = emptyMap(),
	): Pair<LogicGraphDocument, RigLogicNode> {
		val id = nextNodeId()
		val baseConfig = LogicGraphModel.defaultConfig(kind) + config
		val baseDefaults = LogicGraphModel.defaultValues(kind) + defaults
		val node = RigLogicNode(id = id, kind = kind.id, x = x, y = y, config = baseConfig, defaults = baseDefaults)
		return copy(nodes = nodes + node) to node
	}

	fun deleteNodes(ids: Set<String>): LogicGraphDocument {
		if (ids.isEmpty()) return this
		return copy(
			nodes = nodes.filterNot { it.id in ids },
			links = links.filterNot { it.fromNode in ids || it.toNode in ids },
		)
	}

	fun duplicateNodes(ids: Set<String>, dx: Float = 36f, dy: Float = 36f): Pair<LogicGraphDocument, Set<String>> {
		if (ids.isEmpty()) return this to emptySet()
		val idMap = HashMap<String, String>()
		var cursor = nextNumericIndex()
		val newNodes = ArrayList<RigLogicNode>()
		for (n in nodes) {
			if (n.id in ids) {
				val nid = "n${cursor++}"
				idMap[n.id] = nid
				newNodes += n.copy(id = nid, x = n.x + dx, y = n.y + dy)
			}
		}
		val newLinks = links.mapNotNull { l ->
			val nf = idMap[l.fromNode]
			val nt = idMap[l.toNode]
			if (nf != null && nt != null) RigLogicLink(nf, l.fromSocket, nt, l.toSocket) else null
		}
		return copy(nodes = nodes + newNodes, links = links + newLinks) to idMap.values.toSet()
	}

	fun toggleMute(ids: Set<String>): LogicGraphDocument {
		if (ids.isEmpty()) return this
		val allMuted = nodes.filter { it.id in ids }.all { it.muted }
		return copy(nodes = nodes.map { if (it.id in ids) it.copy(muted = !allMuted) else it })
	}

	fun autoLayout(): LogicGraphDocument = LogicGraphModel.autoLayout(this)

	fun toScript(): String = LogicGraphModel.toScript(this)

	fun toEdit(): RigLogicGraphEdit = RigLogicGraphEdit(
		script = toScript(),
		machines = machines,
		nodes = nodes,
		links = links,
	)

	private fun nextNumericIndex(): Int {
		var maxId = 0
		for (n in nodes) {
			val num = n.id.removePrefix("n").toIntOrNull()
			if (num != null && num > maxId) maxId = num
		}
		return maxId + 1
	}

	private fun nextNodeId(): String = "n${nextNumericIndex()}"
}

/** Node socket metadata, bidirectional script codegen/import, and topological layout. */
object LogicGraphModel {

	val COMMON_INPUTS: List<String> = listOf(
		"stroke_speed",
		"tap_pulse",
		"eye_tap",
		"cloth_tension",
		"landing_impact",
		"rest_mode",
		"show_screen",
	)

	val MATH_OPS: List<Pair<String, String>> = listOf(
		"add" to "Add (+)",
		"sub" to "Subtract (−)",
		"mul" to "Multiply (×)",
		"div" to "Divide (÷)",
		"min" to "Min",
		"max" to "Max",
		"abs" to "Abs",
		"neg" to "Negate (−x)",
		"sin" to "Sin",
		"cos" to "Cos",
		"sqrt" to "Sqrt",
	)

	val UNARY_MATH_OPS: Set<String> = setOf("abs", "neg", "sin", "cos", "sqrt")

	val COMPARE_OPS: List<Pair<String, String>> = listOf(
		"gt" to ">",
		"ge" to ">=",
		"lt" to "<",
		"le" to "<=",
	)

	val LOGIC_OPS: List<Pair<String, String>> = listOf(
		"and" to "AND (&&)",
		"or" to "OR (||)",
		"not" to "NOT (!)",
	)

	val WRITE_MODES: List<Pair<String, String>> = listOf(
		"add" to "+= Add",
		"overwrite" to "= Set",
		"multiply" to "*= Multiply",
	)

	fun defaultConfig(kind: LogicNodeKind): Map<String, String> = when (kind) {
		LogicNodeKind.INPUT -> mapOf("name" to "stroke_speed")
		LogicNodeKind.READ_PARAM -> mapOf("param" to "ParamAngleZ")
		LogicNodeKind.MATH -> mapOf("op" to "mul")
		LogicNodeKind.COMPARE -> mapOf("op" to "gt")
		LogicNodeKind.LOGIC -> mapOf("op" to "and")
		LogicNodeKind.WRITE_PARAM -> mapOf("param" to "ParamAngleZ", "mode" to "add")
		LogicNodeKind.SET_EXPRESSION -> mapOf("expression" to "blush")
		LogicNodeKind.STATE_TRANSITION -> mapOf("machine" to "main", "state" to "annoyed")
		else -> emptyMap()
	}

	fun defaultValues(kind: LogicNodeKind): Map<String, Float> = when (kind) {
		LogicNodeKind.CONST -> mapOf("value" to 1f)
		LogicNodeKind.MATH -> mapOf("a" to 0f, "b" to 1f)
		LogicNodeKind.CLAMP -> mapOf("x" to 0f, "min" to 0f, "max" to 1f)
		LogicNodeKind.MIX -> mapOf("a" to 0f, "b" to 1f, "t" to 0.5f)
		LogicNodeKind.SMOOTHSTEP -> mapOf("edge0" to 0.1f, "edge1" to 0.8f, "x" to 0f)
		LogicNodeKind.COMPARE -> mapOf("a" to 0f, "b" to 0.5f)
		LogicNodeKind.LOGIC -> mapOf("a" to 0f, "b" to 0f)
		LogicNodeKind.SELECT -> mapOf("cond" to 0f, "trueVal" to 1f, "falseVal" to 0f)
		LogicNodeKind.SMOOTH_DAMP -> mapOf("target" to 0f, "smoothTime" to 0.15f)
		LogicNodeKind.SPRING -> mapOf("target" to 0f, "stiffness" to 120f, "damping" to 14f)
		LogicNodeKind.WRITE_PARAM -> mapOf("value" to 0f)
		LogicNodeKind.SET_EXPRESSION -> mapOf("active" to 0f)
		LogicNodeKind.STATE_TRANSITION -> mapOf("cond" to 0f)
		else -> emptyMap()
	}

	fun inputSockets(node: RigLogicNode): List<LogicSocketDef> = when (LogicNodeKind.parse(node.kind)) {
		LogicNodeKind.INPUT, LogicNodeKind.READ_PARAM, LogicNodeKind.TIME -> emptyList()
		LogicNodeKind.CONST -> emptyList()
		LogicNodeKind.MATH -> {
			val op = node.config["op"] ?: "add"
			if (op in UNARY_MATH_OPS) listOf(LogicSocketDef("a", "Value", LogicSocketType.FLOAT, 0f))
			else listOf(
				LogicSocketDef("a", "A", LogicSocketType.FLOAT, 0f),
				LogicSocketDef("b", "B", LogicSocketType.FLOAT, if (op == "mul" || op == "div") 1f else 0f),
			)
		}
		LogicNodeKind.CLAMP -> listOf(
			LogicSocketDef("x", "Value", LogicSocketType.FLOAT, 0f),
			LogicSocketDef("min", "Min", LogicSocketType.FLOAT, 0f),
			LogicSocketDef("max", "Max", LogicSocketType.FLOAT, 1f),
		)
		LogicNodeKind.MIX -> listOf(
			LogicSocketDef("a", "A", LogicSocketType.FLOAT, 0f),
			LogicSocketDef("b", "B", LogicSocketType.FLOAT, 1f),
			LogicSocketDef("t", "Factor", LogicSocketType.FLOAT, 0.5f, 0f, 1f, 0.02f),
		)
		LogicNodeKind.SMOOTHSTEP -> listOf(
			LogicSocketDef("edge0", "Edge 0", LogicSocketType.FLOAT, 0.1f, -100f, 100f, 0.02f),
			LogicSocketDef("edge1", "Edge 1", LogicSocketType.FLOAT, 0.8f, -100f, 100f, 0.02f),
			LogicSocketDef("x", "Value", LogicSocketType.FLOAT, 0f),
		)
		LogicNodeKind.COMPARE -> listOf(
			LogicSocketDef("a", "A", LogicSocketType.FLOAT, 0f),
			LogicSocketDef("b", "B", LogicSocketType.FLOAT, 0.5f),
		)
		LogicNodeKind.LOGIC -> {
			val op = node.config["op"] ?: "and"
			if (op == "not") listOf(LogicSocketDef("a", "Cond", LogicSocketType.BOOL, 0f, 0f, 1f, 1f))
			else listOf(
				LogicSocketDef("a", "A", LogicSocketType.BOOL, 0f, 0f, 1f, 1f),
				LogicSocketDef("b", "B", LogicSocketType.BOOL, 0f, 0f, 1f, 1f),
			)
		}
		LogicNodeKind.SELECT -> listOf(
			LogicSocketDef("cond", "Cond", LogicSocketType.BOOL, 0f, 0f, 1f, 1f),
			LogicSocketDef("trueVal", "True", LogicSocketType.FLOAT, 1f),
			LogicSocketDef("falseVal", "False", LogicSocketType.FLOAT, 0f),
		)
		LogicNodeKind.SMOOTH_DAMP -> listOf(
			LogicSocketDef("target", "Target", LogicSocketType.FLOAT, 0f),
			LogicSocketDef("smoothTime", "Smooth (s)", LogicSocketType.FLOAT, 0.15f, 0.01f, 5f, 0.02f),
		)
		LogicNodeKind.SPRING -> listOf(
			LogicSocketDef("target", "Target", LogicSocketType.FLOAT, 0f),
			LogicSocketDef("stiffness", "Stiffness", LogicSocketType.FLOAT, 120f, 1f, 1000f, 5f),
			LogicSocketDef("damping", "Damping", LogicSocketType.FLOAT, 14f, 0.1f, 200f, 0.5f),
		)
		LogicNodeKind.WRITE_PARAM -> listOf(
			LogicSocketDef("value", "Value", LogicSocketType.FLOAT, 0f),
		)
		LogicNodeKind.SET_EXPRESSION -> listOf(
			LogicSocketDef("active", "Active", LogicSocketType.BOOL, 0f, 0f, 1f, 1f),
		)
		LogicNodeKind.STATE_TRANSITION -> listOf(
			LogicSocketDef("cond", "Condition", LogicSocketType.BOOL, 0f, 0f, 1f, 1f),
		)
	}

	fun outputSockets(node: RigLogicNode): List<LogicSocketDef> = when (LogicNodeKind.parse(node.kind)) {
		LogicNodeKind.INPUT, LogicNodeKind.READ_PARAM, LogicNodeKind.CONST ->
			listOf(LogicSocketDef("out", "Value", LogicSocketType.FLOAT))
		LogicNodeKind.TIME -> listOf(
			LogicSocketDef("time", "Time", LogicSocketType.FLOAT),
			LogicSocketDef("dt", "Delta", LogicSocketType.FLOAT),
		)
		LogicNodeKind.MATH, LogicNodeKind.CLAMP, LogicNodeKind.MIX, LogicNodeKind.SMOOTHSTEP,
		LogicNodeKind.SELECT, LogicNodeKind.SMOOTH_DAMP, LogicNodeKind.SPRING ->
			listOf(LogicSocketDef("out", "Result", LogicSocketType.FLOAT))
		LogicNodeKind.COMPARE, LogicNodeKind.LOGIC ->
			listOf(LogicSocketDef("out", "Bool", LogicSocketType.BOOL))
		LogicNodeKind.WRITE_PARAM, LogicNodeKind.SET_EXPRESSION, LogicNodeKind.STATE_TRANSITION -> emptyList()
	}

	/** Loads an editable [LogicGraphDocument] from a persisted [RigLogicGraphEdit] (or compiles script if visual nodes absent). */
	fun fromEdit(edit: RigLogicGraphEdit?): LogicGraphDocument {
		val defaultMachines = listOf(
			RigLogicMachine(
				id = "main",
				initialState = "idle",
				states = listOf(RigLogicState("idle"), RigLogicState("annoyed")),
			),
		)
		if (edit == null || edit.isEmpty) {
			return LogicGraphDocument(machines = defaultMachines)
		}
		val machines = edit.machines.ifEmpty { defaultMachines }
		if (edit.nodes.isNotEmpty()) {
			return LogicGraphDocument(edit.nodes, edit.links, machines)
		}
		return fromScript(edit.script, machines)
	}

	/** Lifts C/GLSL script into editable visual nodes & links, preserving existing coordinates where IDs match. */
	fun fromScript(
		script: String,
		machines: List<RigLogicMachine>,
		existingNodes: List<RigLogicNode> = emptyList(),
	): LogicGraphDocument {
		val irMachines = machines.map { sm ->
			StateMachineIR(
				id = sm.id,
				initialState = sm.initialState,
				states = sm.states.map { SmStateIR(it.id, it.clipId, it.layer, it.fadeIn, it.onFinish, it.expressionId) },
			)
		}
		val compiled = LogicGraphScript.compile(script, irMachines)
		return fromIr(compiled.graph, machines, existingNodes)
	}

	fun fromIr(
		graph: LogicGraphIR,
		machines: List<RigLogicMachine>,
		existingNodes: List<RigLogicNode> = emptyList(),
	): LogicGraphDocument {
		val nodes = ArrayList<RigLogicNode>()
		val links = ArrayList<RigLogicLink>()
		val constReg = HashMap<Int, Float>()
		val regSource = HashMap<Int, Pair<String, String>>() // reg -> (nodeId, socketName)
		val inputNodeBySlot = HashMap<Int, String>()
		var timeNodeId: String? = null
		var seq = 1
		fun allocId() = "n${seq++}"

		for ((slot, inp) in graph.inputs.withIndex()) {
			val id = allocId()
			inputNodeBySlot[slot] = id
			nodes += RigLogicNode(id = id, kind = LogicNodeKind.INPUT.id, config = mapOf("name" to inp.name))
		}

		fun bindArg(reg: Int, targetNode: String, targetSocket: String, defaults: MutableMap<String, Float>) {
			val c = constReg[reg]
			if (c != null) {
				defaults[targetSocket] = c
				return
			}
			val src = regSource[reg]
			if (src != null) {
				links += RigLogicLink(src.first, src.second, targetNode, targetSocket)
			}
		}

		for (op in graph.ops) {
			when (op) {
				is GraphOpIR.Const -> constReg[op.dst] = op.value
				is GraphOpIR.ReadInput -> {
					val id = inputNodeBySlot[op.slot] ?: allocId().also {
						inputNodeBySlot[op.slot] = it
						nodes += RigLogicNode(it, LogicNodeKind.INPUT.id, config = mapOf("name" to "in${op.slot}"))
					}
					regSource[op.dst] = id to "out"
				}
				is GraphOpIR.ReadTime -> {
					val id = timeNodeId ?: allocId().also {
						timeNodeId = it
						nodes += RigLogicNode(it, LogicNodeKind.TIME.id)
					}
					regSource[op.dst] = id to "time"
				}
				is GraphOpIR.ReadDt -> {
					val id = timeNodeId ?: allocId().also {
						timeNodeId = it
						nodes += RigLogicNode(it, LogicNodeKind.TIME.id)
					}
					regSource[op.dst] = id to "dt"
				}
				is GraphOpIR.ReadParam -> {
					val id = allocId()
					nodes += RigLogicNode(id, LogicNodeKind.READ_PARAM.id, config = mapOf("param" to op.param))
					regSource[op.dst] = id to "out"
				}
				is GraphOpIR.Add, is GraphOpIR.Sub, is GraphOpIR.Mul, is GraphOpIR.Div,
				is GraphOpIR.Min, is GraphOpIR.Max -> {
					val id = allocId()
					val (opName, a, b, dst) = when (op) {
						is GraphOpIR.Add -> Quad("add", op.a, op.b, op.dst)
						is GraphOpIR.Sub -> Quad("sub", op.a, op.b, op.dst)
						is GraphOpIR.Mul -> Quad("mul", op.a, op.b, op.dst)
						is GraphOpIR.Div -> Quad("div", op.a, op.b, op.dst)
						is GraphOpIR.Min -> Quad("min", op.a, op.b, op.dst)
						is GraphOpIR.Max -> Quad("max", op.a, op.b, op.dst)
						else -> error("unreachable")
					}
					val defs = LinkedHashMap<String, Float>()
					bindArg(a, id, "a", defs)
					bindArg(b, id, "b", defs)
					nodes += RigLogicNode(id, LogicNodeKind.MATH.id, config = mapOf("op" to opName), defaults = defs)
					regSource[dst] = id to "out"
				}
				is GraphOpIR.Neg, is GraphOpIR.Abs, is GraphOpIR.Sin, is GraphOpIR.Cos, is GraphOpIR.Sqrt -> {
					val id = allocId()
					val (opName, a, dst) = when (op) {
						is GraphOpIR.Neg -> Triple("neg", op.a, op.dst)
						is GraphOpIR.Abs -> Triple("abs", op.a, op.dst)
						is GraphOpIR.Sin -> Triple("sin", op.a, op.dst)
						is GraphOpIR.Cos -> Triple("cos", op.a, op.dst)
						is GraphOpIR.Sqrt -> Triple("sqrt", op.a, op.dst)
						else -> error("unreachable")
					}
					val defs = LinkedHashMap<String, Float>()
					bindArg(a, id, "a", defs)
					nodes += RigLogicNode(id, LogicNodeKind.MATH.id, config = mapOf("op" to opName), defaults = defs)
					regSource[dst] = id to "out"
				}
				is GraphOpIR.Clamp -> {
					val id = allocId()
					val defs = LinkedHashMap<String, Float>()
					bindArg(op.x, id, "x", defs)
					bindArg(op.lo, id, "min", defs)
					bindArg(op.hi, id, "max", defs)
					nodes += RigLogicNode(id, LogicNodeKind.CLAMP.id, defaults = defs)
					regSource[op.dst] = id to "out"
				}
				is GraphOpIR.Mix -> {
					val id = allocId()
					val defs = LinkedHashMap<String, Float>()
					bindArg(op.a, id, "a", defs)
					bindArg(op.b, id, "b", defs)
					bindArg(op.t, id, "t", defs)
					nodes += RigLogicNode(id, LogicNodeKind.MIX.id, defaults = defs)
					regSource[op.dst] = id to "out"
				}
				is GraphOpIR.Smoothstep -> {
					val id = allocId()
					val defs = LinkedHashMap<String, Float>()
					bindArg(op.edge0, id, "edge0", defs)
					bindArg(op.edge1, id, "edge1", defs)
					bindArg(op.x, id, "x", defs)
					nodes += RigLogicNode(id, LogicNodeKind.SMOOTHSTEP.id, defaults = defs)
					regSource[op.dst] = id to "out"
				}
				is GraphOpIR.Lt, is GraphOpIR.Le, is GraphOpIR.Gt, is GraphOpIR.Ge -> {
					val id = allocId()
					val (opName, a, b, dst) = when (op) {
						is GraphOpIR.Lt -> Quad("lt", op.a, op.b, op.dst)
						is GraphOpIR.Le -> Quad("le", op.a, op.b, op.dst)
						is GraphOpIR.Gt -> Quad("gt", op.a, op.b, op.dst)
						is GraphOpIR.Ge -> Quad("ge", op.a, op.b, op.dst)
						else -> error("unreachable")
					}
					val defs = LinkedHashMap<String, Float>()
					bindArg(a, id, "a", defs)
					bindArg(b, id, "b", defs)
					nodes += RigLogicNode(id, LogicNodeKind.COMPARE.id, config = mapOf("op" to opName), defaults = defs)
					regSource[dst] = id to "out"
				}
				is GraphOpIR.And, is GraphOpIR.Or -> {
					val id = allocId()
					val (opName, a, b, dst) = when (op) {
						is GraphOpIR.And -> Quad("and", op.a, op.b, op.dst)
						is GraphOpIR.Or -> Quad("or", op.a, op.b, op.dst)
						else -> error("unreachable")
					}
					val defs = LinkedHashMap<String, Float>()
					bindArg(a, id, "a", defs)
					bindArg(b, id, "b", defs)
					nodes += RigLogicNode(id, LogicNodeKind.LOGIC.id, config = mapOf("op" to opName), defaults = defs)
					regSource[dst] = id to "out"
				}
				is GraphOpIR.Not -> {
					val id = allocId()
					val defs = LinkedHashMap<String, Float>()
					bindArg(op.a, id, "a", defs)
					nodes += RigLogicNode(id, LogicNodeKind.LOGIC.id, config = mapOf("op" to "not"), defaults = defs)
					regSource[op.dst] = id to "out"
				}
				is GraphOpIR.Select -> {
					val id = allocId()
					val defs = LinkedHashMap<String, Float>()
					bindArg(op.cond, id, "cond", defs)
					bindArg(op.tVal, id, "trueVal", defs)
					bindArg(op.fVal, id, "falseVal", defs)
					nodes += RigLogicNode(id, LogicNodeKind.SELECT.id, defaults = defs)
					regSource[op.dst] = id to "out"
				}
				is GraphOpIR.SmoothDamp -> {
					val id = allocId()
					val defs = LinkedHashMap<String, Float>()
					bindArg(op.target, id, "target", defs)
					bindArg(op.smoothTime, id, "smoothTime", defs)
					nodes += RigLogicNode(id, LogicNodeKind.SMOOTH_DAMP.id, defaults = defs)
					regSource[op.dst] = id to "out"
				}
				is GraphOpIR.Spring -> {
					val id = allocId()
					val defs = LinkedHashMap<String, Float>()
					bindArg(op.target, id, "target", defs)
					bindArg(op.stiffness, id, "stiffness", defs)
					bindArg(op.damping, id, "damping", defs)
					nodes += RigLogicNode(id, LogicNodeKind.SPRING.id, defaults = defs)
					regSource[op.dst] = id to "out"
				}
				is GraphOpIR.WriteParam -> {
					val id = allocId()
					val modeName = when (op.mode) {
						GraphWriteMode.ADD -> "add"
						GraphWriteMode.MULTIPLY -> "multiply"
						GraphWriteMode.OVERWRITE -> "overwrite"
					}
					val defs = LinkedHashMap<String, Float>()
					bindArg(op.src, id, "value", defs)
					nodes += RigLogicNode(
						id,
						LogicNodeKind.WRITE_PARAM.id,
						config = mapOf("param" to op.param, "mode" to modeName),
						defaults = defs,
					)
				}
				is GraphOpIR.SetExpression -> {
					val id = allocId()
					val defs = LinkedHashMap<String, Float>()
					bindArg(op.active, id, "active", defs)
					nodes += RigLogicNode(
						id,
						LogicNodeKind.SET_EXPRESSION.id,
						config = mapOf("expression" to op.expression),
						defaults = defs,
					)
				}
				else -> {}
			}
		}

		for (sm in graph.machines) {
			for (tr in sm.transitions) {
				val id = allocId()
				val defs = LinkedHashMap<String, Float>()
				bindArg(tr.condReg, id, "cond", defs)
				nodes += RigLogicNode(
					id,
					LogicNodeKind.STATE_TRANSITION.id,
					config = mapOf("machine" to sm.id, "state" to tr.to),
					defaults = defs,
				)
			}
		}

		val doc = autoLayout(LogicGraphDocument(nodes, links, machines))
		if (existingNodes.isEmpty()) return doc
		val oldById = existingNodes.associateBy { it.id }
		return doc.copy(nodes = doc.nodes.map { n ->
			val old = oldById[n.id]
			if (old != null && old.kind == n.kind) n.copy(x = old.x, y = old.y, collapsed = old.collapsed, muted = old.muted)
			else n
		})
	}

	/** Generates clean canonical C/GLSL expression script from a visual [LogicGraphDocument]. */
	fun toScript(doc: LogicGraphDocument): String {
		val nodeMap = doc.nodes.associateBy { it.id }
		val incoming = doc.links.associateBy { it.toNode to it.toSocket }
		val useCount = HashMap<String, Int>()
		for (l in doc.links) useCount[l.fromNode] = (useCount[l.fromNode] ?: 0) + 1

		val sb = StringBuilder()
		val localVar = HashMap<String, String>()
		var varSeq = 1
		val visiting = HashSet<String>()

		fun fmt(v: Float): String {
			if (!v.isFinite()) return "0.0"
			val s = if (v == v.toInt().toFloat()) "${v.toInt()}.0" else v.toString()
			return if ('.' in s || 'E' in s || 'e' in s) s else "$s.0"
		}

		val emitter = object {
			fun evalInput(node: RigLogicNode, socket: String, fallback: Float = 0f): String {
				val link = incoming[node.id to socket]
				if (link != null) {
					val src = nodeMap[link.fromNode]
					if (src != null) return evalNode(src, link.fromSocket)
				}
				val def = node.defaults[socket]
					?: inputSockets(node).firstOrNull { it.name == socket }?.defaultValue
					?: fallback
				return fmt(def)
			}

			fun evalNode(node: RigLogicNode, outSocket: String): String {
				val cacheKey = "${node.id}:$outSocket"
				localVar[cacheKey]?.let { return it }
				if (!visiting.add(cacheKey)) return "0.0"
				val kind = LogicNodeKind.parse(node.kind)
				// Muted processing nodes pass through their primary input cleanly (Blender M-key mute behavior).
				if (node.muted && kind.category != LogicNodeCategory.INPUT && kind.category != LogicNodeCategory.OUTPUT) {
					val firstIn = inputSockets(node).firstOrNull()?.name
					val pass = if (firstIn != null) evalInput(node, firstIn) else "0.0"
					visiting.remove(cacheKey)
					return pass
				}
				val expr = when (kind) {
					LogicNodeKind.INPUT -> if (node.muted) "0.0" else "input.${sanitizeIdent(node.config["name"] ?: "stroke_speed")}"
					LogicNodeKind.READ_PARAM -> if (node.muted) "0.0" else "param.${sanitizeIdent(node.config["param"] ?: "ParamAngleZ")}"
					LogicNodeKind.CONST -> if (node.muted) "0.0" else fmt(node.defaults["value"] ?: 1f)
					LogicNodeKind.TIME -> if (node.muted) "0.0" else if (outSocket == "dt") "dt" else "time"
					LogicNodeKind.MATH -> {
						val op = node.config["op"] ?: "add"
						val a = evalInput(node, "a")
						when (op) {
							"add" -> "($a + ${evalInput(node, "b")})"
							"sub" -> "($a - ${evalInput(node, "b")})"
							"mul" -> "($a * ${evalInput(node, "b", 1f)})"
							"div" -> "($a / ${evalInput(node, "b", 1f)})"
							"min" -> "min($a, ${evalInput(node, "b")})"
							"max" -> "max($a, ${evalInput(node, "b")})"
							"abs" -> "abs($a)"
							"neg" -> "(-$a)"
							"sin" -> "sin($a)"
							"cos" -> "cos($a)"
							"sqrt" -> "sqrt($a)"
							else -> "($a + ${evalInput(node, "b")})"
						}
					}
					LogicNodeKind.CLAMP -> "clamp(${evalInput(node, "x")}, ${evalInput(node, "min")}, ${evalInput(node, "max", 1f)})"
					LogicNodeKind.MIX -> "mix(${evalInput(node, "a")}, ${evalInput(node, "b", 1f)}, ${evalInput(node, "t", 0.5f)})"
					LogicNodeKind.SMOOTHSTEP -> "smoothstep(${evalInput(node, "edge0", 0.1f)}, ${evalInput(node, "edge1", 0.8f)}, ${evalInput(node, "x")})"
					LogicNodeKind.COMPARE -> {
						val sym = when (node.config["op"] ?: "gt") {
							"lt" -> "<"
							"le" -> "<="
							"ge" -> ">="
							else -> ">"
						}
						"(${evalInput(node, "a")} $sym ${evalInput(node, "b", 0.5f)})"
					}
					LogicNodeKind.LOGIC -> when (node.config["op"] ?: "and") {
						"or" -> "(${evalInput(node, "a")} || ${evalInput(node, "b")})"
						"not" -> "(!${evalInput(node, "a")})"
						else -> "(${evalInput(node, "a")} && ${evalInput(node, "b")})"
					}
					LogicNodeKind.SELECT -> "(${evalInput(node, "cond")} ? ${evalInput(node, "trueVal", 1f)} : ${evalInput(node, "falseVal")})"
					LogicNodeKind.SMOOTH_DAMP -> "smooth_damp(${evalInput(node, "target")}, ${evalInput(node, "smoothTime", 0.15f)})"
					LogicNodeKind.SPRING -> "spring(${evalInput(node, "target")}, ${evalInput(node, "stiffness", 120f)}, ${evalInput(node, "damping", 14f)})"
					else -> "0.0"
				}
				visiting.remove(cacheKey)
				val needsLocal = (useCount[node.id] ?: 0) > 1 || kind == LogicNodeKind.SMOOTH_DAMP || kind == LogicNodeKind.SPRING
				if (needsLocal && kind != LogicNodeKind.INPUT && kind != LogicNodeKind.CONST && kind != LogicNodeKind.TIME) {
					val v = "v${varSeq++}"
					sb.append("float ").append(v).append(" = ").append(expr).append(";\n")
					localVar[cacheKey] = v
					return v
				}
				return expr
			}
		}

		// Emit every non-muted output node in stable canvas top-to-bottom order.
		val outputs = doc.nodes
			.filter { LogicNodeKind.parse(it.kind).category == LogicNodeCategory.OUTPUT && !it.muted }
			.sortedWith(compareBy<RigLogicNode> { it.y }.thenBy { it.x }.thenBy { it.id })

		for (out in outputs) {
			when (LogicNodeKind.parse(out.kind)) {
				LogicNodeKind.WRITE_PARAM -> {
					val param = sanitizeIdent(out.config["param"] ?: "ParamAngleZ")
					val op = when (out.config["mode"] ?: "add") {
						"overwrite" -> "="
						"multiply" -> "*="
						else -> "+="
					}
					val rhs = emitter.evalInput(out, "value")
					sb.append("param.").append(param).append(' ').append(op).append(' ').append(rhs).append(";\n")
				}
				LogicNodeKind.SET_EXPRESSION -> {
					val exprId = sanitizeIdent(out.config["expression"] ?: "blush")
					val rhs = emitter.evalInput(out, "active")
					sb.append("expr.").append(exprId).append(" = ").append(rhs).append(";\n")
				}
				LogicNodeKind.STATE_TRANSITION -> {
					val sm = sanitizeIdent(out.config["machine"] ?: "main")
					val st = (out.config["state"] ?: "annoyed").replace("\"", "")
					val cond = emitter.evalInput(out, "cond")
					sb.append("if (").append(cond).append(") { state.").append(sm).append(" = \"").append(st).append("\"; }\n")
				}
				else -> {}
			}
		}
		return sb.toString()
	}

	/** Computes a clean left-to-right layered topological layout with generous spacing. */
	fun autoLayout(doc: LogicGraphDocument): LogicGraphDocument {
		if (doc.nodes.isEmpty()) return doc
		val depth = HashMap<String, Int>()
		val incomingByNode = doc.links.groupBy { it.toNode }
		val visiting = HashSet<String>()

		fun computeDepth(id: String): Int {
			depth[id]?.let { return it }
			if (!visiting.add(id)) return 0
			val node = doc.nodeById(id)
			val kind = node?.let { LogicNodeKind.parse(it.kind) }
			val preds = incomingByNode[id].orEmpty()
			val d = if (preds.isEmpty()) {
				when (kind?.category) {
					LogicNodeCategory.OUTPUT -> 2
					LogicNodeCategory.INPUT -> 0
					else -> 1
				}
			} else {
				preds.maxOf { computeDepth(it.fromNode) + 1 }
			}
			visiting.remove(id)
			depth[id] = d
			return d
		}

		for (n in doc.nodes) computeDepth(n.id)
		val maxDepth = (depth.values.maxOrNull() ?: 0).coerceAtLeast(1)
		// Align all Output nodes cleanly into the rightmost column.
		for (n in doc.nodes) {
			if (LogicNodeKind.parse(n.kind).category == LogicNodeCategory.OUTPUT) {
				depth[n.id] = max(depth[n.id] ?: maxDepth, maxDepth)
			}
		}

		val columns = doc.nodes.groupBy { depth[it.id] ?: 0 }
		val placed = HashMap<String, Pair<Float, Float>>()
		val colStepX = 248f
		val rowPadY = 26f
		for ((col, colNodes) in columns.toSortedMap()) {
			var curY = 28f
			for (n in colNodes) {
				placed[n.id] = (28f + col * colStepX) to curY
				curY += estimateNodeHeight(n) + rowPadY
			}
		}
		return doc.copy(nodes = doc.nodes.map { n ->
			val (nx, ny) = placed[n.id] ?: (n.x to n.y)
			n.copy(x = nx, y = ny)
		})
	}

	fun estimateNodeHeight(node: RigLogicNode): Float {
		if (node.collapsed) return 30f
		val kind = LogicNodeKind.parse(node.kind)
		val headerH = 26f
		val configRows = when (kind) {
			LogicNodeKind.INPUT, LogicNodeKind.READ_PARAM, LogicNodeKind.CONST,
			LogicNodeKind.MATH, LogicNodeKind.COMPARE, LogicNodeKind.LOGIC,
			LogicNodeKind.SET_EXPRESSION -> 1
			LogicNodeKind.WRITE_PARAM, LogicNodeKind.STATE_TRANSITION -> 2
			else -> 0
		}
		val inCount = inputSockets(node).size
		val outCount = outputSockets(node).size
		return headerH + 10f + configRows * 24f + (inCount + outCount) * 24f
	}

	private fun sanitizeIdent(raw: String): String {
		val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9_]"), "_")
		return cleaned.ifEmpty { "v" }
	}

	private data class Quad(val op: String, val a: Int, val b: Int, val dst: Int)
}
