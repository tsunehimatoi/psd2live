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
	/** 0 = Exclude (full 2D solid), 1 = SideEnvelope (2.5D layered cloth-over-body), 2 = OneWayFloor. */
	val mode: Int = 0,
	val extendTop: Float = 0f,
	val extendBottom: Float = 0f,
	val extendLeft: Float = 0f,
	val extendRight: Float = 0f,
) {
	init {
		require(meshId.isNotBlank()) { "Mesh collider meshId must not be blank" }
		require(friction.isFinite() && friction in 0f..1f) { "Mesh collider friction must be in 0..1" }
		require(margin.isFinite() && margin >= 0f) { "Mesh collider margin must be >= 0" }
		require(mode in 0..2) { "Mesh collider mode must be in 0..2" }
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

/** Authored dual-mode logic graph (C/GLSL expression script + state machines) persisted in [RigEditOverlay]. */
data class RigLogicGraphEdit(
	val script: String = "",
	val machines: List<RigLogicMachine> = emptyList(),
) {
	val isEmpty: Boolean get() = script.isBlank() && machines.isEmpty()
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
	}

	fun meshColliderFromJson(json: JsonObject): RigMeshCollider = RigMeshCollider(
		meshId = json.getValue("meshId").jsonPrimitive.content,
		friction = json["friction"]?.jsonPrimitive?.floatOrNull ?: 0.2f,
		margin = json["margin"]?.jsonPrimitive?.floatOrNull ?: 1.0f,
		mode = json["mode"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 2) ?: 0,
		extendTop = json["extendTop"]?.jsonPrimitive?.floatOrNull ?: 0f,
		extendBottom = json["extendBottom"]?.jsonPrimitive?.floatOrNull ?: 0f,
		extendLeft = json["extendLeft"]?.jsonPrimitive?.floatOrNull ?: 0f,
		extendRight = json["extendRight"]?.jsonPrimitive?.floatOrNull ?: 0f,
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
	)
}
