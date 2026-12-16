package io.github.psd2live.document

import kotlinx.serialization.json.*

/** Touch policy codes matching `p2lrt` ABI 1.6 (`P2L_TOUCH_*`). */
object TouchPolicy {
	const val PASSTHROUGH = 0
	const val INTERACTIVE = 1
	const val OCCLUDER = 2
}

/** An ArtMesh configured as a zero-tunneling 2D CCD collider for live XPBD cloth simulations. */
data class RigMeshCollider(
	val meshId: String,
	val friction: Float = 0.2f,
	val margin: Float = 1.0f,
	/** 0 = Exclude, 1 = SideEnvelope, 2 = OneWay barrier, 3 = Contain, 4 = ForceField cushion. */
	val mode: Int = 0,
	val extendTop: Float = 0f,
	val extendBottom: Float = 0f,
	val extendLeft: Float = 0f,
	val extendRight: Float = 0f,
	val stiffness: Float = 1f,
	val restitution: Float = 0f,
	val normalAngle: Float = 90f,
	/** Optional list of simulation IDs this collider affects; empty affects all simulations. */
	val simIds: List<String> = emptyList(),
	/** Boundary edge indices marked as pass-through openings instead of solid walls. */
	val openEdges: List<Int> = emptyList(),
	/** When true, flips wall blocking normals inward (keeps particles inside while passing through openEdges). */
	val inside: Boolean = false,
) {
	init {
		require(meshId.isNotBlank()) { "Mesh collider meshId must not be blank" }
		require(friction.isFinite() && friction in 0f..1f) { "Mesh collider friction must be in 0..1" }
		require(margin.isFinite() && margin >= 0f) { "Mesh collider margin must be >= 0" }
		require(mode in 0..4) { "Mesh collider mode must be in 0..4" }
		require(stiffness.isFinite() && stiffness in 0.05f..1f) { "Mesh collider stiffness must be in 0.05..1" }
		require(restitution.isFinite() && restitution in 0f..1f) { "Mesh collider restitution must be in 0..1" }
		require(normalAngle.isFinite()) { "Mesh collider normalAngle must be finite" }
	}
}

/** An embedded dynamic surface (phone/monitor/tablet screen) bound to an ArtMesh with 4-corner UV calibration. */
data class RigDynamicSurface(
	val id: String,
	val meshId: String,
	val tlU: Float = 0f, val tlV: Float = 0f,
	val trU: Float = 1f, val trV: Float = 0f,
	val brU: Float = 1f, val brV: Float = 1f,
	val blU: Float = 0f, val blV: Float = 1f,
) {
	init {
		require(id.isNotBlank()) { "Dynamic surface id must not be blank" }
		require(meshId.isNotBlank()) { "Dynamic surface meshId must not be blank" }
	}
}

/** One state node in an authored logic state machine (persisted with optional visual canvas coordinates). */
data class RigLogicState(
	val id: String,
	val clipId: String? = null,
	val layer: Int = 0,
	val fadeIn: Float = 0.2f,
	val onFinish: String? = null,
	val expressionId: String? = null,
	val x: Float = 0f,
	val y: Float = 0f,
) {
	init {
		require(id.isNotBlank()) { "Logic state id must not be blank" }
	}
}

/** One state machine authored alongside the C/GLSL expression script. */
data class RigLogicMachine(
	val id: String,
	val initialState: String,
	val states: List<RigLogicState>,
) {
	init {
		require(id.isNotBlank()) { "State machine id must not be blank" }
		require(states.isNotEmpty()) { "State machine $id needs at least one state" }
	}
}

/** One visual node in the Blender-style Logic Graph editor (persisted alongside compiled script). */
data class RigLogicNode(
	val id: String,
	val kind: String,
	val x: Float = 0f,
	val y: Float = 0f,
	val collapsed: Boolean = false,
	val muted: Boolean = false,
	val config: Map<String, String> = emptyMap(),
	val defaults: Map<String, Float> = emptyMap(),
) {
	init {
		require(id.isNotBlank()) { "Logic node id must not be blank" }
		require(kind.isNotBlank()) { "Logic node kind must not be blank" }
	}
}

/** One directed socket link between two visual logic nodes. */
data class RigLogicLink(
	val fromNode: String,
	val fromSocket: String,
	val toNode: String,
	val toSocket: String,
)

/** Authored dual-mode logic graph (C/GLSL expression script + visual nodes + state machines) persisted in [RigEditOverlay]. */
data class RigLogicGraphEdit(
	val script: String = "",
	val machines: List<RigLogicMachine> = emptyList(),
	val nodes: List<RigLogicNode> = emptyList(),
	val links: List<RigLogicLink> = emptyList(),
) {
	val isEmpty: Boolean get() = script.isBlank() && machines.isEmpty() && nodes.isEmpty()
}

internal object RuntimeExtensionSpecs {
	fun meshColliderToJson(c: RigMeshCollider): JsonObject = buildJsonObject {
		put("meshId", c.meshId)
		put("friction", c.friction)
		put("margin", c.margin)
		if (c.mode != 0) put("mode", c.mode)
		if (c.extendTop != 0f) put("extendTop", c.extendTop)
		if (c.extendBottom != 0f) put("extendBottom", c.extendBottom)
		if (c.extendLeft != 0f) put("extendLeft", c.extendLeft)
		if (c.extendRight != 0f) put("extendRight", c.extendRight)
		if (c.stiffness != 1f) put("stiffness", c.stiffness)
		if (c.restitution != 0f) put("restitution", c.restitution)
		if (c.normalAngle != 90f) put("normalAngle", c.normalAngle)
		if (c.simIds.isNotEmpty()) putJsonArray("simIds") { c.simIds.forEach { add(it) } }
		if (c.openEdges.isNotEmpty()) putJsonArray("openEdges") { c.openEdges.distinct().sorted().forEach { add(it) } }
		if (c.inside) put("inside", true)
	}

	fun meshColliderFromJson(json: JsonObject): RigMeshCollider = RigMeshCollider(
		meshId = json.getValue("meshId").jsonPrimitive.content,
		friction = json["friction"]?.jsonPrimitive?.floatOrNull ?: 0.2f,
		margin = json["margin"]?.jsonPrimitive?.floatOrNull ?: 1.0f,
		mode = json["mode"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 4) ?: 0,
		extendTop = json["extendTop"]?.jsonPrimitive?.floatOrNull ?: 0f,
		extendBottom = json["extendBottom"]?.jsonPrimitive?.floatOrNull ?: 0f,
		extendLeft = json["extendLeft"]?.jsonPrimitive?.floatOrNull ?: 0f,
		extendRight = json["extendRight"]?.jsonPrimitive?.floatOrNull ?: 0f,
		stiffness = (json["stiffness"]?.jsonPrimitive?.floatOrNull ?: 1f).coerceIn(0.05f, 1f),
		restitution = (json["restitution"]?.jsonPrimitive?.floatOrNull ?: 0f).coerceIn(0f, 1f),
		normalAngle = json["normalAngle"]?.jsonPrimitive?.floatOrNull ?: 90f,
		simIds = json["simIds"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
		openEdges = json["openEdges"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }.orEmpty(),
		inside = json["inside"]?.jsonPrimitive?.booleanOrNull ?: false,
	)

	fun surfaceToJson(s: RigDynamicSurface): JsonObject = buildJsonObject {
		put("id", s.id)
		put("meshId", s.meshId)
		put("tlU", s.tlU); put("tlV", s.tlV)
		put("trU", s.trU); put("trV", s.trV)
		put("brU", s.brU); put("brV", s.brV)
		put("blU", s.blU); put("blV", s.blV)
	}

	fun surfaceFromJson(json: JsonObject): RigDynamicSurface = RigDynamicSurface(
		id = json.getValue("id").jsonPrimitive.content,
		meshId = json.getValue("meshId").jsonPrimitive.content,
		tlU = json["tlU"]?.jsonPrimitive?.floatOrNull ?: 0f,
		tlV = json["tlV"]?.jsonPrimitive?.floatOrNull ?: 0f,
		trU = json["trU"]?.jsonPrimitive?.floatOrNull ?: 1f,
		trV = json["trV"]?.jsonPrimitive?.floatOrNull ?: 0f,
		brU = json["brU"]?.jsonPrimitive?.floatOrNull ?: 1f,
		brV = json["brV"]?.jsonPrimitive?.floatOrNull ?: 1f,
		blU = json["blU"]?.jsonPrimitive?.floatOrNull ?: 0f,
		blV = json["blV"]?.jsonPrimitive?.floatOrNull ?: 1f,
	)

	fun logicGraphToJson(g: RigLogicGraphEdit): JsonObject = buildJsonObject {
		put("script", g.script)
		if (g.machines.isNotEmpty()) {
			putJsonArray("machines") {
				for (sm in g.machines) {
					add(buildJsonObject {
						put("id", sm.id)
						put("initialState", sm.initialState)
						putJsonArray("states") {
							for (st in sm.states) {
								add(buildJsonObject {
									put("id", st.id)
									st.clipId?.let { put("clipId", it) }
									if (st.layer != 0) put("layer", st.layer)
									if (st.fadeIn != 0.2f) put("fadeIn", st.fadeIn)
									st.onFinish?.let { put("onFinish", it) }
									st.expressionId?.let { put("expressionId", it) }
									if (st.x != 0f) put("x", st.x)
									if (st.y != 0f) put("y", st.y)
								})
							}
						}
					})
				}
			}
		}
		if (g.nodes.isNotEmpty()) {
			putJsonArray("nodes") {
				for (n in g.nodes) {
					add(buildJsonObject {
						put("id", n.id)
						put("kind", n.kind)
						if (n.x != 0f) put("x", n.x)
						if (n.y != 0f) put("y", n.y)
						if (n.collapsed) put("collapsed", true)
						if (n.muted) put("muted", true)
						if (n.config.isNotEmpty()) putJsonObject("config") { n.config.forEach { (k, v) -> put(k, v) } }
						if (n.defaults.isNotEmpty()) putJsonObject("defaults") { n.defaults.forEach { (k, v) -> put(k, v) } }
					})
				}
			}
		}
		if (g.links.isNotEmpty()) {
			putJsonArray("links") {
				for (l in g.links) {
					add(buildJsonObject {
						put("fromNode", l.fromNode)
						put("fromSocket", l.fromSocket)
						put("toNode", l.toNode)
						put("toSocket", l.toSocket)
					})
				}
			}
		}
	}

	fun logicGraphFromJson(json: JsonObject): RigLogicGraphEdit = RigLogicGraphEdit(
		script = json["script"]?.jsonPrimitive?.contentOrNull.orEmpty(),
		machines = json["machines"]?.jsonArray?.map { smEl ->
			val sm = smEl.jsonObject
			RigLogicMachine(
				id = sm.getValue("id").jsonPrimitive.content,
				initialState = sm.getValue("initialState").jsonPrimitive.content,
				states = sm.getValue("states").jsonArray.map { stEl ->
					val st = stEl.jsonObject
					RigLogicState(
						id = st.getValue("id").jsonPrimitive.content,
						clipId = st["clipId"]?.jsonPrimitive?.contentOrNull,
						layer = st["layer"]?.jsonPrimitive?.intOrNull ?: 0,
						fadeIn = st["fadeIn"]?.jsonPrimitive?.floatOrNull ?: 0.2f,
						onFinish = st["onFinish"]?.jsonPrimitive?.contentOrNull,
						expressionId = st["expressionId"]?.jsonPrimitive?.contentOrNull,
						x = st["x"]?.jsonPrimitive?.floatOrNull ?: 0f,
						y = st["y"]?.jsonPrimitive?.floatOrNull ?: 0f,
					)
				},
			)
		}.orEmpty(),
		nodes = json["nodes"]?.jsonArray?.map { nEl ->
			val n = nEl.jsonObject
			RigLogicNode(
				id = n.getValue("id").jsonPrimitive.content,
				kind = n.getValue("kind").jsonPrimitive.content,
				x = n["x"]?.jsonPrimitive?.floatOrNull ?: 0f,
				y = n["y"]?.jsonPrimitive?.floatOrNull ?: 0f,
				collapsed = n["collapsed"]?.jsonPrimitive?.booleanOrNull ?: false,
				muted = n["muted"]?.jsonPrimitive?.booleanOrNull ?: false,
				config = n["config"]?.jsonObject?.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }.orEmpty(),
				defaults = n["defaults"]?.jsonObject?.mapValues { it.value.jsonPrimitive.floatOrNull ?: 0f }.orEmpty(),
			)
		}.orEmpty(),
		links = json["links"]?.jsonArray?.map { lEl ->
			val l = lEl.jsonObject
			RigLogicLink(
				fromNode = l.getValue("fromNode").jsonPrimitive.content,
				fromSocket = l.getValue("fromSocket").jsonPrimitive.content,
				toNode = l.getValue("toNode").jsonPrimitive.content,
				toSocket = l.getValue("toSocket").jsonPrimitive.content,
			)
		}.orEmpty(),
	)
}
