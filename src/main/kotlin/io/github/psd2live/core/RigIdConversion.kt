package io.github.psd2live.core

import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.algorithms.swing.*
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.*
import io.github.psd2live.document.interior.NativeInteriorEffect
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.*

/**
 * Cubism's ID conversion as a journal entry: objects take new IDs where the entry replays, and every reference the rig
 * holds follows ([ModelIdRemap]). Entries before it keep the IDs they were recorded with and replay before it; entries
 * after it use the new ones. What replays after the journal - generated overrides and deferred panel edits - is
 * [forwarded] through the conversions recorded after it, and generators that name standard parameters by their
 * standard IDs (physics presets, motion presets, expressions) read [Renames.parameters] to find them again.
 *
 * `{"op": "convert_id", "renames": [{"kind": "parameter"|"param_group"|"mesh"|"warp"|"rotation"|"part", "from", "to"}]}`
 */
internal object RigIdConversion {
	const val OP = "convert_id"
	val KINDS = listOf("parameter", "param_group", "mesh", "warp", "rotation", "part")
	/** Cubism's ID alphabet, as parameter creation already requires. */
	val ID_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")

	data class Rename(val kind: String, val from: String, val to: String) {
		/** Warps and rotations share one namespace. */
		val namespace: String get() = if (kind == "warp" || kind == "rotation") "deformer" else kind
	}

	fun renames(command: JsonObject): List<Rename> = command.getValue("renames").jsonArray.map { element ->
		val o = element.jsonObject
		Rename(o.getValue("kind").jsonPrimitive.content, o.getValue("from").jsonPrimitive.content, o.getValue("to").jsonPrimitive.content)
	}

	fun encode(renames: List<Rename>): JsonObject = buildJsonObject {
		put("op", OP)
		putJsonArray("renames") { renames.forEach { r -> add(buildJsonObject { put("kind", r.kind); put("from", r.from); put("to", r.to) }) } }
	}

	/** The IDs [model] holds in [namespace]. */
	fun ids(model: PuppetModel, namespace: String): Set<String> = when (namespace) {
		"parameter" -> model.parameters.mapTo(HashSet()) { it.id.raw }
		"param_group" -> HashSet<String>().also { out -> fun walk(nodes: List<ParameterNode>) { for (n in nodes) if (n is ParameterNode.Group) { out += n.id.raw; walk(n.children) } }; walk(model.parameterTree) }
		"mesh" -> model.drawables.mapTo(HashSet()) { it.id.raw }
		"deformer" -> model.deformers.mapTo(HashSet()) { it.id.raw }
		"part" -> model.parts.mapTo(HashSet()) { it.id.raw }
		else -> throw IllegalArgumentException("Unknown object kind: $namespace")
	}

	private fun exists(model: PuppetModel, rename: Rename): Boolean = when (rename.kind) {
		"warp" -> model.deformers.any { it.id.raw == rename.from && it is Deformer.Warp }
		"rotation" -> model.deformers.any { it.id.raw == rename.from && it is Deformer.Rotation }
		else -> rename.from in ids(model, rename.namespace)
	}

	/** Why [renames] cannot apply to [model], or null. */
	fun problem(model: PuppetModel, renames: List<Rename>): String? = refusal(model, renames)?.message

	/** Why [renames] cannot apply to [model], as the refusal a caller tells apart by its code; null when they can. */
	fun refusal(model: PuppetModel, renames: List<Rename>): IllegalArgumentException? {
		if (renames.isEmpty() || renames.size > 4096) return IllegalArgumentException("Use 1..4096 renames")
		for (r in renames) {
			if (r.kind !in KINDS) return IllegalArgumentException("Unknown object kind: ${r.kind}")
			if (!ID_PATTERN.matches(r.to)) return IllegalArgumentException("ID ${r.to} must be 1-64 ASCII letters, digits or underscores and start with a letter")
			if (!exists(model, r)) return RigRefusal(RigRefusal.Code.NOT_FOUND, "${r.kind} not found: ${r.from}", "${r.kind}:${r.from}")
			if (r.from == r.to) return IllegalArgumentException("${r.kind} ${r.from} already has that ID")
		}
		for ((namespace, group) in renames.groupBy { it.namespace }) {
			if (group.map { it.from }.distinct().size != group.size) return IllegalArgumentException("Each object is converted once per entry")
			group.groupBy { it.to }.filterValues { it.size > 1 }.entries.firstOrNull()?.let { (id, pair) ->
				return RigRefusal(RigRefusal.Code.ID_CONFLICT, "Two objects cannot take the same ID $id", "${pair.first().kind}:${pair.first().from}")
			}
			val taken = ids(model, namespace) - group.mapTo(HashSet()) { it.from }
			group.firstOrNull { it.to in taken || it.to in group.map { r -> r.from } }?.let {
				return RigRefusal(RigRefusal.Code.ID_CONFLICT, "ID already exists: ${it.to}", "${it.kind}:${it.from}")
			}
		}
		return null
	}

	fun remap(renames: List<Rename>): RigModelIdRemap {
		fun of(namespace: String) = renames.filter { it.namespace == namespace }.associate { it.from to it.to }
		return RigModelIdRemap(
			parameters = of("parameter").entries.associate { ParameterId(it.key) to ParameterId(it.value) },
			groups = of("param_group").entries.associate { ParameterGroupId(it.key) to ParameterGroupId(it.value) },
			drawables = of("mesh").entries.associate { DrawableId(it.key) to DrawableId(it.value) },
			deformers = of("deformer").entries.associate { DeformerId(it.key) to DeformerId(it.value) },
			parts = of("part").entries.associate { PartId(it.key) to PartId(it.value) },
		)
	}

	fun remap(renames: Renames): RigModelIdRemap = RigModelIdRemap(
		parameters = renames.of("parameter").entries.associate { ParameterId(it.key) to ParameterId(it.value) },
		groups = renames.of("param_group").entries.associate { ParameterGroupId(it.key) to ParameterGroupId(it.value) },
		drawables = renames.of("mesh").entries.associate { DrawableId(it.key) to DrawableId(it.value) },
		deformers = renames.of("deformer").entries.associate { DeformerId(it.key) to DeformerId(it.value) },
		parts = renames.of("part").entries.associate { PartId(it.key) to PartId(it.value) },
	)

	/**
	 * [generated] - a rig as the generators make it, under the IDs they give - with the conversions in [journal]
	 * applied: under the IDs the authored rig holds, so a regeneration merge matches a converted object with its
	 * generated self rather than reading it as deleted and made anew.
	 */
	fun converted(generated: PuppetModel, journal: List<JsonObject>): PuppetModel {
		val renames = renames(journal)
		return if (renames.isEmpty) generated else remap(renames).model(generated)
	}

	fun apply(model: PuppetModel, command: JsonObject): PuppetModel {
		require(command.keys == setOf("op", "renames")) { "Invalid ID conversion" }
		val renames = renames(command)
		problem(model, renames)?.let { throw IllegalArgumentException(it) }
		return remap(renames).model(model)
	}

	/** Where each ID the journal converted ended up, by namespace: original ID to the current one, through every conversion. */
	data class Renames(val byNamespace: Map<String, Map<String, String>>) {
		val parameters: Map<String, String> get() = byNamespace["parameter"].orEmpty()
		val isEmpty: Boolean get() = byNamespace.values.all { it.isEmpty() }
		fun of(namespace: String): Map<String, String> = byNamespace[namespace].orEmpty()
		/** [id] in [namespace] as it is called now. */
		fun current(namespace: String, id: String): String = byNamespace[namespace]?.get(id) ?: id

		/** These renames, then [later]. */
		fun then(later: Renames): Renames = Renames((byNamespace.keys + later.byNamespace.keys).associateWith { namespace ->
			val first = of(namespace); val second = later.of(namespace)
			val composed = LinkedHashMap<String, String>()
			for ((from, to) in first) composed[from] = second[to] ?: to
			for ((from, to) in second) if (from !in composed && from !in first.values) composed[from] = to
			composed.filter { it.key != it.value }
		})

		companion object {
			val None = Renames(emptyMap())
			fun of(renames: List<Rename>) = Renames(renames.groupBy { it.namespace }.mapValues { (_, group) -> group.associate { it.from to it.to } })
		}
	}

	fun isConversion(command: JsonObject) = command["op"]?.jsonPrimitive?.contentOrNull == OP

	/** Every conversion in [journal], composed in order. */
	fun renames(journal: List<JsonObject>): Renames =
		journal.filter(::isConversion).fold(Renames.None) { acc, command -> acc.then(Renames.of(renames(command))) }

	/**
	 * [journal] with each entry that replays after the journal - a generated override or a deferred panel edit - naming
	 * the IDs the conversions recorded after it gave its objects. Without conversions, [journal] itself.
	 */
	fun forwarded(journal: List<JsonObject>): List<JsonObject> {
		if (journal.none(::isConversion)) return journal
		val out = ArrayList<JsonObject>(journal.size)
		var later = Renames.None
		for (command in journal.asReversed()) {
			if (isConversion(command)) {
				later = Renames.of(renames(command)).then(later)
				out += command
				continue
			}
			out += if (later.isEmpty) command else forward(command, later)
		}
		return out.asReversed()
	}

	private fun forward(command: JsonObject, renames: Renames): JsonObject = when (command["op"]?.jsonPrimitive?.contentOrNull) {
		GeneratedOverrides.OP -> {
			val target = command.getValue("target").jsonPrimitive.content
			val kind = target.substringBefore(':'); val id = target.substringAfter(':')
			val namespace = if (kind == "warp") "deformer" else "mesh"
			val key = command.getValue("key").jsonObject.mapKeys { renames.current("parameter", it.key) }
			JsonObject(command + ("target" to JsonPrimitive("$kind:${renames.current(namespace, id)}")) + ("key" to JsonObject(key)))
		}
		"structure" -> JsonObject(command + ("edits" to JsonArray(command.getValue("edits").jsonArray.map { forwardStructure(it.jsonObject, renames) })))
		else -> command
	}

	private fun forwardStructure(edit: JsonObject, renames: Renames): JsonObject {
		val kind = edit["kind"]?.jsonPrimitive?.contentOrNull ?: return edit
		if (kind != "parameter" && kind != "param_group") return edit
		fun panel(id: String, refKind: String?) = renames.current(if (refKind == "param_group") "param_group" else "parameter", id)
		val out = edit.toMutableMap()
		edit["id"]?.jsonPrimitive?.contentOrNull?.let { out["id"] = JsonPrimitive(panel(it, kind)) }
		edit["partner_id"]?.jsonPrimitive?.contentOrNull?.let { out["partner_id"] = JsonPrimitive(renames.current("parameter", it)) }
		edit["before_id"]?.jsonPrimitive?.contentOrNull?.let { out["before_id"] = JsonPrimitive(panel(it, edit["before_kind"]?.jsonPrimitive?.contentOrNull)) }
		edit["parent_id"]?.jsonPrimitive?.contentOrNull?.let { out["parent_id"] = JsonPrimitive(renames.current("param_group", it)) }
		return JsonObject(out)
	}

	/** [edit] with its parameters named as [renames] has them now: generated groups name standard parameters by their standard IDs. */
	fun forward(edit: RigPhysicsEdit, renames: Map<String, String>): RigPhysicsEdit =
		if (renames.isEmpty() || edit.parameters.none { it in renames }) edit
		else edit.copy(inputs = edit.inputs.map { it.copy(parameter = renames[it.parameter] ?: it.parameter) },
			outputs = edit.outputs.map { it.copy(parameter = renames[it.parameter] ?: it.parameter) })

	fun forwardTargetRef(ref: RigTargetRef, meshes: Map<String, String>, deformers: Map<String, String>, parts: Map<String, String>): RigTargetRef = when (ref.kind) {
		RigTargetKind.ART_MESH -> meshes[ref.id]?.let { ref.copy(id = it) } ?: ref
		RigTargetKind.WARP_DEFORMER, RigTargetKind.ROTATION_DEFORMER -> deformers[ref.id]?.let { ref.copy(id = it) } ?: ref
		RigTargetKind.PART -> parts[ref.id]?.let { ref.copy(id = it) } ?: ref
		RigTargetKind.GLUE -> {
			val nextA = meshes[ref.id] ?: ref.id
			val nextB = ref.secondaryId?.let { meshes[it] ?: it }
			if (nextA == ref.id && nextB == ref.secondaryId) ref else ref.copy(id = nextA, secondaryId = nextB)
		}
	}

	fun forwardBake(bake: SimBakeResult, meshes: Map<String, String>, parameters: Map<String, String>): SimBakeResult {
		if (meshes.isEmpty() && parameters.isEmpty()) return bake
		fun remapMesh(id: String) = meshes[id] ?: id
		fun remapParam(id: String) = parameters[id] ?: id
		fun forwardAxis(axis: SimBakedAxis): SimBakedAxis = SimBakedAxis(
			parameter = remapParam(axis.parameter),
			keys = axis.keys,
			offsets = if (meshes.isEmpty()) axis.offsets else axis.offsets.entries.associate { (m, per) -> remapMesh(m) to per },
			limits = if (parameters.isEmpty()) axis.limits else axis.limits.map { l ->
				if (l.parameter in parameters) io.github.psd2live.format.model.BlendLimit(remapParam(l.parameter), l.points) else l
			},
			normalWeight = axis.normalWeight,
		)
		return SimBakeResult(
			fingerprint = bake.fingerprint,
			vertexCounts = if (meshes.isEmpty()) bake.vertexCounts else bake.vertexCounts.entries.associate { (m, c) -> remapMesh(m) to c },
			statics = bake.statics.map(::forwardAxis),
			modes = bake.modes.map { it.withAxis(forwardAxis(it.axis)) },
			physics = bake.physics?.let { forward(it, parameters) },
			fit = bake.fit,
			maxErrorPx = bake.maxErrorPx,
			peak = bake.peak,
			clipped = bake.clipped,
			jerk = bake.jerk,
			extraPhysics = bake.extraPhysics.map { forward(it, parameters) },
			inputs = if (parameters.isEmpty()) bake.inputs else bake.inputs.map { chk ->
				if (chk.parameter in parameters) SimInputCheck(remapParam(chk.parameter), chk.motionPx, chk.rigid, chk.group, chk.forced) else chk
			},
			visual = bake.visual,
			method = bake.method,
		)
	}

	fun forwardSimEdit(sim: RigSimEdit, meshes: Map<String, String>, parameters: Map<String, String>): RigSimEdit {
		if (meshes.isEmpty() && parameters.isEmpty()) return sim
		fun remapMesh(id: String) = meshes[id] ?: id
		fun remapParam(id: String) = parameters[id] ?: id
		val nextGlueRoles = if (meshes.isEmpty() || sim.glueRoles.isEmpty()) sim.glueRoles else sim.glueRoles.entries.associate { (key, role) ->
			val parts = key.split('|')
			val nextKey = if (parts.size == 2) {
				val a = remapMesh(parts[0]); val b = remapMesh(parts[1])
				if (a <= b) "$a|$b" else "$b|$a"
			} else key
			nextKey to role
		}
		return sim.copy(
			targets = if (meshes.isEmpty()) sim.targets else sim.targets.map(::remapMesh),
			glueRoles = nextGlueRoles,
			inputs = if (parameters.isEmpty()) sim.inputs else sim.inputs.map { if (it.parameter in parameters) it.copy(parameter = remapParam(it.parameter)) else it },
			inputRanges = if (parameters.isEmpty()) sim.inputRanges else sim.inputRanges.entries.associate { (k, v) -> remapParam(k) to v },
			staticInputs = if (parameters.isEmpty()) sim.staticInputs else sim.staticInputs?.map(::remapParam),
			forcedInputs = if (parameters.isEmpty()) sim.forcedInputs else sim.forcedInputs.map(::remapParam),
			outputNames = if (parameters.isEmpty()) sim.outputNames else sim.outputNames.entries.associate { (k, v) -> remapParam(k) to v },
			outputs = if (parameters.isEmpty()) sim.outputs else sim.outputs.entries.associate { (k, v) ->
				remapParam(k) to (v.id?.let { id -> if (id in parameters) v.copy(id = remapParam(id)) else v } ?: v)
			},
			colliders = if (meshes.isEmpty()) sim.colliders else sim.colliders.map { if (it.mesh in meshes) it.copy(mesh = remapMesh(it.mesh)) else it },
			textureDirections = if (meshes.isEmpty()) sim.textureDirections else sim.textureDirections.map { if (it.mesh in meshes) it.copy(mesh = remapMesh(it.mesh)) else it },
			collisionPaint = if (meshes.isEmpty()) sim.collisionPaint else sim.collisionPaint.map { if (it.mesh in meshes) it.copy(mesh = remapMesh(it.mesh)) else it },
			walls = if (meshes.isEmpty()) sim.walls else sim.walls.map { w -> w.mesh?.let { m -> if (m in meshes) w.copy(mesh = remapMesh(m)) else w } ?: w },
			bake = sim.bake?.let { forwardBake(it, meshes, parameters) },
		)
	}

	fun forwardInteriorEffect(effect: NativeInteriorEffect, meshes: Map<String, String>, parameters: Map<String, String>): NativeInteriorEffect {
		val nextTarget = meshes[effect.target] ?: effect.target
		val touchesParams = parameters.isNotEmpty() && (
			effect.sources.any { it.id in parameters } ||
			effect.created.any { it in parameters } ||
			effect.generated.any { it.id in parameters } ||
			effect.bindings.any { b -> b.parameter in parameters || b.limits.any { it.parameter in parameters } } ||
			effect.groups.any { g -> g.parameters.any { it in parameters } }
		)
		if (nextTarget == effect.target && !touchesParams) return effect
		fun remapParam(id: String) = parameters[id] ?: id
		fun remapParamDef(p: io.github.psd2live.format.model.Parameter) = if (p.id in parameters) p.copy(id = remapParam(p.id)) else p
		return NativeInteriorEffect(
			id = effect.id,
			target = nextTarget,
			name = effect.name,
			enabled = effect.enabled,
			settings = effect.settings,
			motion = effect.motion,
			sources = if (!touchesParams) effect.sources else effect.sources.map(::remapParamDef),
			created = if (!touchesParams) effect.created else effect.created.mapTo(LinkedHashSet(), ::remapParam),
			generated = if (!touchesParams) effect.generated else effect.generated.map(::remapParamDef),
			bindings = if (!touchesParams) effect.bindings else effect.bindings.map { b ->
				b.copy(
					parameter = remapParam(b.parameter),
					limits = b.limits.map { l -> if (l.parameter in parameters) l.copy(parameter = remapParam(l.parameter)) else l },
				)
			},
			groups = if (!touchesParams) effect.groups else effect.groups.map { forward(it, parameters) },
			meshStamp = effect.meshStamp,
			guides = effect.guides,
			errorPixels = effect.errorPixels,
			tolerancePixels = effect.tolerancePixels,
			sourceHash = effect.sourceHash,
		)
	}

	fun forwardLogicGraph(graph: RigLogicGraphEdit, parameters: Map<String, String>): RigLogicGraphEdit {
		if (parameters.isEmpty()) return graph
		var nextScript = graph.script
		if (nextScript.isNotBlank()) {
			val tokenPattern = Regex("\\b(${parameters.keys.joinToString("|") { Regex.escape(it) }})\\b")
			nextScript = tokenPattern.replace(nextScript) { m -> parameters[m.value] ?: m.value }
		}
		val nextNodes = graph.nodes.map { node ->
			val cfg = if (node.config.values.none { it in parameters }) node.config
			else node.config.mapValues { (k, v) ->
				if (k in setOf("param", "parameter", "parameterId", "target", "input", "output") && v in parameters) parameters.getValue(v) else v
			}
			val defs = if (node.defaults.keys.none { it in parameters }) node.defaults
			else node.defaults.entries.associate { (k, v) -> (parameters[k] ?: k) to v }
			if (cfg === node.config && defs === node.defaults) node else node.copy(config = cfg, defaults = defs)
		}
		return if (nextScript == graph.script && nextNodes == graph.nodes) graph else graph.copy(script = nextScript, nodes = nextNodes)
	}

	/** Unified side-table ID forwarding across every reference held by [RigEditOverlay]. */
	fun forwardOverlay(overlay: RigEditOverlay, renames: List<Rename>): RigEditOverlay {
		if (renames.isEmpty()) return overlay
		val parameters = renames.filter { it.kind == "parameter" }.associate { it.from to it.to }
		val deformers = renames.filter { it.namespace == "deformer" }.associate { it.from to it.to }
		val meshes = renames.filter { it.kind == "mesh" }.associate { it.from to it.to }
		val parts = renames.filter { it.kind == "part" }.associate { it.from to it.to }

		var next = overlay
		for (rename in renames) {
			if (rename.kind == "parameter" || rename.kind == "part") {
				next = ModelSidecars.withIdRenamed(next, rename.kind, rename.from, rename.to)
			}
		}
		if (meshes.isNotEmpty()) {
			next = RigHitAreas.replacingMeshes(next, meshes.mapValues { listOf(it.value) })
		}

		val nextModifierStack = next.modifierStack?.let { raw ->
			val replacements = renames.mapNotNull { rename ->
				val kind = rename.namespace.takeIf { it in setOf("mesh", "deformer", "part") } ?: return@mapNotNull null
				ModifierTarget(kind, rename.from) to listOf(ModifierTarget(kind, rename.to))
			}.toMap()
			RigModifierStack.fromJson(raw)
				.let { if (replacements.isEmpty()) it else it.retarget(replacements) }
				.let { if (parameters.isEmpty()) it else it.forwardParameters(parameters) }
				.toJson()
		}

		val nextSkeleton = next.skeleton?.let { sk ->
			if (next.modifierStack == null || (meshes.isEmpty() && parameters.isEmpty())) sk
			else sk.copy(
				bones = if (meshes.isEmpty()) sk.bones else sk.bones.map { b ->
					if (b.drawableIds.none { it in meshes }) b else b.copy(drawableIds = b.drawableIds.map { meshes[it] ?: it })
				},
				manualWeights = if (meshes.isEmpty() || sk.manualWeights.keys.none { it in meshes }) sk.manualWeights
				else sk.manualWeights.entries.associate { (m, w) -> (meshes[m] ?: m) to w },
				savedPoses = if (parameters.isEmpty()) sk.savedPoses else sk.savedPoses.mapValues { (_, poseMap) ->
					if (poseMap.keys.none { it in parameters }) poseMap else poseMap.entries.associate { (p, v) -> (parameters[p] ?: p) to v }
				},
			)
		}

		return next.copy(
			skeleton = nextSkeleton,
			parameterEdits = if (parameters.isEmpty()) next.parameterEdits else next.parameterEdits.map { if (it.id in parameters) it.copy(id = parameters.getValue(it.id)) else it },
			deletedParameterIds = if (parameters.isEmpty()) next.deletedParameterIds else next.deletedParameterIds - parameters.values.toSet(),
			keyformSetEdits = next.keyformSetEdits.map { s ->
				s.copy(
					target = forwardTargetRef(s.target, meshes, deformers, parts),
					coordinate = if (parameters.isEmpty() || s.coordinate.keys.none { it in parameters }) s.coordinate
					else s.coordinate.entries.associate { (k, v) -> (parameters[k] ?: k) to v },
				)
			},
			keyformDeleteEdits = next.keyformDeleteEdits.map { d ->
				d.copy(
					target = forwardTargetRef(d.target, meshes, deformers, parts),
					parameterId = parameters[d.parameterId] ?: d.parameterId,
				)
			},
			keyformCopyEdits = next.keyformCopyEdits.map { c ->
				c.copy(
					sourceTarget = forwardTargetRef(c.sourceTarget, meshes, deformers, parts),
					sourceCoordinate = if (parameters.isEmpty() || c.sourceCoordinate.keys.none { it in parameters }) c.sourceCoordinate
					else c.sourceCoordinate.entries.associate { (k, v) -> (parameters[k] ?: k) to v },
					destinationTarget = forwardTargetRef(c.destinationTarget, meshes, deformers, parts),
					destinationCoordinate = if (parameters.isEmpty() || c.destinationCoordinate.keys.none { it in parameters }) c.destinationCoordinate
					else c.destinationCoordinate.entries.associate { (k, v) -> (parameters[k] ?: k) to v },
				)
			},
			warpEdits = if (deformers.isEmpty() && meshes.isEmpty()) next.warpEdits else next.warpEdits.map { w ->
				w.copy(
					id = deformers[w.id] ?: w.id,
					parentId = deformers[w.parentId] ?: w.parentId,
					meshIds = if (meshes.isEmpty()) w.meshIds else w.meshIds.map { meshes[it] ?: it },
				)
			},
			physicsEdits = if (parameters.isEmpty()) next.physicsEdits else next.physicsEdits.map { forward(it, parameters) },
			swingEdits = if (deformers.isEmpty() && parameters.isEmpty()) next.swingEdits else next.swingEdits.map { sw ->
				sw.copy(
					targets = if (deformers.isEmpty()) sw.targets else sw.targets.map { deformers[it] ?: it },
					motions = if (parameters.isEmpty()) sw.motions else sw.motions.map { m ->
						if (m.parameterIds.none { it in parameters }) m else m.copy(parameterIds = m.parameterIds.map { parameters[it] ?: it })
					},
				)
			},
			simEdits = if (meshes.isEmpty() && parameters.isEmpty()) next.simEdits else next.simEdits.map { forwardSimEdit(it, meshes, parameters) },
			interiorEffects = if (meshes.isEmpty() && parameters.isEmpty()) next.interiorEffects else next.interiorEffects.map { forwardInteriorEffect(it, meshes, parameters) },
			modifierStack = nextModifierStack,
			touchPolicies = if (meshes.isEmpty() || next.touchPolicies.keys.none { it in meshes }) next.touchPolicies
			else next.touchPolicies.entries.associate { (m, p) -> (meshes[m] ?: m) to p },
			meshColliders = if (meshes.isEmpty()) next.meshColliders else next.meshColliders.map { mc ->
				if (mc.meshId in meshes) mc.copy(meshId = meshes.getValue(mc.meshId)) else mc
			},
			dynamicSurfaces = if (meshes.isEmpty()) next.dynamicSurfaces else next.dynamicSurfaces.map { ds ->
				if (ds.meshId in meshes) ds.copy(meshId = meshes.getValue(ds.meshId)) else ds
			},
			logicGraph = next.logicGraph?.let { forwardLogicGraph(it, parameters) },
			colliders = if (meshes.isEmpty() && deformers.isEmpty()) next.colliders else next.colliders.map { col ->
				val nextMesh = col.meshId?.let { meshes[it] ?: it }
				val nextDef = col.deformerId?.let { deformers[it] ?: it }
				if (nextMesh == col.meshId && nextDef == col.deformerId) col else col.copy(meshId = nextMesh, deformerId = nextDef)
			},
			landmarks = if (meshes.isEmpty()) next.landmarks else next.landmarks?.let { MetaRigLandmarksJson.forwardMeshes(it, meshes) },
		)
	}
}

/**
 * The IDs an export checks before writing: two objects of one kind under one ID (warps and rotations share one) cannot
 * be told apart by a runtime or by Cubism, so an export refuses them; an ID outside Cubism's alphabet only warns.
 */
object RigIdCheck {
	/**
	 * Every ID [model] exports, by kind, and what the runtime's advanced mode carries beside it ([advanced]): the
	 * skeleton's virtual bones among the deformers, the simulations and their colliders in kinds of their own.
	 */
	private fun all(model: PuppetModel, advanced: io.github.psd2live.format.model.AdvancedIR?): List<Pair<String, String>> = buildList {
		model.parameters.mapTo(this) { "parameter" to it.id.raw }; model.parts.mapTo(this) { "part" to it.id.raw }
		model.deformers.mapTo(this) { "deformer" to it.id.raw }; model.drawables.mapTo(this) { "mesh" to it.id.raw }
		fun walk(nodes: List<ParameterNode>) { for (n in nodes) if (n is ParameterNode.Group) { add("param_group" to n.id.raw); walk(n.children) } }
		walk(model.parameterTree)
		if (advanced != null) {
			advanced.virtualBones.mapTo(this) { "deformer" to it.id }
			advanced.simulations.mapTo(this) { "simulation" to it.id }
			advanced.colliders.mapTo(this) { "collider" to it.id }
		}
	}

	/** The model [preview] exports: interior effects lowered or dropped as the export resolves them ([RigIrCompiler]). */
	fun exported(preview: RigPreviewModel): PuppetModel = io.github.psd2live.core.interior.InteriorLifecycle.exportModel(
		preview.rig.puppet, preview.config.rigEdits, PhysicsCatalog.active(preview))

	/** `kind id` for each ID more than one object of its kind holds. */
	fun conflicts(model: PuppetModel, advanced: io.github.psd2live.format.model.AdvancedIR? = null): List<String> =
		all(model, advanced).groupingBy { it }.eachCount().filterValues { it > 1 }.keys.map { (kind, id) -> "$kind $id" }

	/** `kind id` for each ID outside Cubism's alphabet ([RigIdConversion.ID_PATTERN]). */
	fun invalid(model: PuppetModel, advanced: io.github.psd2live.format.model.AdvancedIR? = null): List<String> =
		all(model, advanced).filterNot { RigIdConversion.ID_PATTERN.matches(it.second) }.map { (kind, id) -> "$kind $id" }

	/** Fails an export of [model] that has [conflicts]; the warnings for [invalid] IDs otherwise. */
	fun checked(label: String, model: PuppetModel, advanced: io.github.psd2live.format.model.AdvancedIR? = null): List<String> {
		val conflicts = conflicts(model, advanced)
		require(conflicts.isEmpty()) { io.github.psd2live.i18n.tr("validation.idConflict", label, conflicts.joinToString()) }
		val invalid = invalid(model, advanced)
		return if (invalid.isEmpty()) emptyList() else listOf(io.github.psd2live.i18n.tr("validation.idInvalid", label, invalid.take(12).joinToString() +
			if (invalid.size > 12) " (+${invalid.size - 12})" else ""))
	}
}
