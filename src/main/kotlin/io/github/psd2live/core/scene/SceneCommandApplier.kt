package io.github.psd2live.core.scene

import io.github.psd2live.core.CanvasEdits
import io.github.psd2live.core.DeformPathTools
import io.github.psd2live.core.GeneratedOverrides
import io.github.psd2live.core.KeyformMirror
import io.github.psd2live.core.KeyformTools
import io.github.psd2live.core.MeshSpatialResampler
import io.github.psd2live.core.ParameterKeyEdits
import io.github.psd2live.core.PuppetSourceAtlas
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.RigIdConversion
import io.github.psd2live.core.RigMeshDuplication
import io.github.psd2live.core.RigStructureEdits
import io.github.psd2live.core.RigWarpTopology
import io.github.psd2live.core.SkeletonRig
import io.github.psd2live.core.applyKeyformCopy
import io.github.psd2live.core.applyKeyformDelete
import io.github.psd2live.core.applyKeyformSet
import io.github.psd2live.core.applyTo
import io.github.psd2live.core.glueVertexWeights
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.RigKeyformChannelsEdit
import io.github.psd2live.document.RigKeyformCopyEdit
import io.github.psd2live.document.RigKeyformDeleteEdit
import io.github.psd2live.document.RigKeyformGeometryEdit
import io.github.psd2live.document.RigKeyformSetEdit
import io.github.psd2live.document.RigTargetKind
import io.github.psd2live.document.RigTargetRef
import io.github.psd2live.document.RigWarpEdit
import io.github.psd2live.rig.edit.withParameterCreated
import io.github.psd2live.rig.edit.withParameterRange
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.BoneId
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.DeformPathPoint
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.SurfaceSlice
import io.github.psd2live.rig.model.VertexGroup
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.rig.model.cellsByLinearIndex
import io.github.psd2live.rig.model.deformPathCanvasScaleRig
import io.github.psd2live.rig.model.gridCorners
import io.github.psd2live.rig.model.partByDrawable
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.hypot
import kotlin.math.round

/**
 * Immediate-Mode command applicator for live interactive and MCP scene edits.
 *
 * Applies transient command payloads directly onto a live [PuppetModel] once without recording
 * or replaying any persisted journal.
 */
internal object SceneCommandApplier {
	const val VERTEX_GROUP_PUT = "vertex_group_put"
	const val VERTEX_GROUP_DELETE = "vertex_group_delete"
	const val VERTEX_GROUP_RULE = "vertex_group_rule"
	const val REST_POSITIONS_KEY = "rest_positions"

	private val supportedOps: Set<String> = setOf(
		GeneratedOverrides.OP,
		RigWarpTopology.OP,
		SceneBezierEdits.OP,
		"canvas_geometry",
		"canvas_topology",
		"canvas_create_warp",
		"canvas_create_rotation",
		"canvas_create_glue",
		"canvas_glue_edit",
		"path_put",
		"path_delete",
		"path_deform",
		VERTEX_GROUP_PUT,
		VERTEX_GROUP_DELETE,
		VERTEX_GROUP_RULE,
		"set",
		"copy",
		"delete",
		"deform",
		"seed",
		"warp",
		"parameter_keys",
		"structure",
		RigIdConversion.OP,
		RigMeshDuplication.OP,
		"influence_put",
		"influence_delete",
		"surface_slice_put",
		"surface_slice_delete",
		"bone_put",
		"bone_delete",
		KeyformMirror.OP,
	) + KeyformTools.OPS

	fun isSupportedOp(op: String?): Boolean = op != null && op in supportedOps

	fun target(text: String): RigTargetRef {
		val pair = text.split(':', limit = 2)
		require(pair.size == 2 && pair[1].isNotBlank()) { "Use the kind:id reference returned by inspect" }
		if (RigTargetKind.fromString(pair[0]) == RigTargetKind.GLUE) {
			val meshes = pair[1].split(':', limit = 2)
			require(meshes.size == 2 && meshes.all { it.isNotBlank() }) { "An authored Glue ID requires model-aware resolution" }
			return RigTargetRef(RigTargetKind.GLUE, meshes[0], meshes[1])
		}
		return RigTargetRef(RigTargetKind.fromString(pair[0]), pair[1])
	}

	fun target(model: PuppetModel, text: String): RigTargetRef {
		val pair = text.split(':', limit = 2)
		require(pair.size == 2 && pair[1].isNotBlank()) { "Use the kind:id reference returned by inspect" }
		if (RigTargetKind.fromString(pair[0]) != RigTargetKind.GLUE) return target(text)
		val glue = model.glues.firstOrNull { it.id == pair[1] }
		if (glue != null) return RigTargetRef(RigTargetKind.GLUE, glue.meshA.raw, glue.meshB.raw, glueId = glue.id)
		return target(text).also { reference ->
			require(model.glues.any { it.meshA.raw == reference.id && it.meshB.raw == reference.secondaryId }) { "Glue not found: ${pair[1]}" }
		}
	}

	fun encodeDeformPath(path: DeformPath): JsonObject = buildJsonObject {
		put("op", "path_put"); put("id", path.id); put("target", "mesh:${path.drawableId.raw}")
		put("path_units", "cubism")
		put("width", path.width); put("hardness", path.hardness); put("closed", path.closed); put("level", path.editLevel)
		put("points", JsonArray(path.points.map { p ->
			buildJsonObject {
				put("a", p.a); put("b", p.b); put("c", p.c)
				put("wa", p.wa); put("wb", p.wb); put("wc", p.wc)
				put("corner", p.corner)
			}
		}))
	}

	fun applyDeformPath(model: PuppetModel, command: JsonObject): PuppetModel {
		val id = command.getValue("id").jsonPrimitive.content
		if (command.getValue("op").jsonPrimitive.content == "path_delete") {
			require(model.deformPaths.any { it.id == id }) { "Path not found: $id" }
			return model.copy(deformPaths = model.deformPaths.filterNot { it.id == id })
		}
		val ref = target(command.getValue("target").jsonPrimitive.content)
		require(ref.kind == RigTargetKind.ART_MESH) { "Deform paths require an ArtMesh" }
		val drawable = model.drawables.single { it.id.raw == ref.id }
		val mesh = requireNotNull(drawable.mesh)
		val nativeUnits = command["path_units"]?.jsonPrimitive?.content == "cubism"
		val width = command.getValue("width").jsonPrimitive.float
		val hardness = command.getValue("hardness").jsonPrimitive.float
		val path = DeformPath(
			id = id,
			drawableId = DrawableId(ref.id),
			points = command.getValue("points").jsonArray.map { e ->
				val p = e.jsonObject
				DeformPathPoint(
					p.getValue("a").jsonPrimitive.int,
					p.getValue("b").jsonPrimitive.int,
					p.getValue("c").jsonPrimitive.int,
					p.getValue("wa").jsonPrimitive.float,
					p.getValue("wb").jsonPrimitive.float,
					p.getValue("wc").jsonPrimitive.float,
					p["corner"]?.jsonPrimitive?.boolean ?: false,
				)
			},
			width = if (nativeUnits) width else width * deformPathCanvasScaleRig(model, drawable),
			hardness = if (nativeUnits) hardness else hardness * 100f,
			closed = command["closed"]?.jsonPrimitive?.boolean ?: false,
			editLevel = command["level"]?.jsonPrimitive?.int ?: 2,
		)
		for (p in path.points) {
			p.position(mesh.positions)
			require(mesh.indices.indices.step(3).any { i -> mesh.indices[i] == p.a && mesh.indices[i + 1] == p.b && mesh.indices[i + 2] == p.c }) {
				"Path must bind to an existing mesh triangle"
			}
		}
		require(model.deformPaths.none { it.id == id && it.drawableId != path.drawableId }) { "Path belongs to another mesh" }
		return model.copy(deformPaths = model.deformPaths.filterNot { it.id == id } + path)
	}

	fun rebindDeformPath(path: DeformPath, previous: DrawableMesh, replacement: DrawableMesh): DeformPath {
		val positions = DeformPathTools.positions(path, previous.positions)
		return path.copy(
			points = positions.mapIndexed { index, (x, y) ->
				DeformPathTools.bind(replacement.positions, replacement.indices, x, y, path.points[index].corner)
			},
		)
	}

	fun encodeVertexGroup(group: VertexGroup, restPositions: FloatArray? = null): JsonObject = buildJsonObject {
		put("op", VERTEX_GROUP_PUT); put("target", "mesh:${group.drawableId.raw}")
		put("name", group.name); put("kind", group.kind.jsonName)
		put("weights", JsonArray(group.weights.map { JsonPrimitive(roundWeight(it)) }))
		if (restPositions != null && restPositions.size == group.weights.size * 2) {
			val norm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(restPositions)
			put(REST_POSITIONS_KEY, JsonArray(norm.map { JsonPrimitive(roundWeight(it)) }))
		}
	}

	fun deleteVertexGroup(drawableId: String, name: String): JsonObject = buildJsonObject {
		put("op", VERTEX_GROUP_DELETE); put("target", "mesh:$drawableId"); put("name", name)
	}

	fun applyVertexGroup(model: PuppetModel, command: JsonObject): PuppetModel {
		val drawableId = meshTargetOf(command)
		val name = command.getValue("name").jsonPrimitive.content
		if (command.getValue("op").jsonPrimitive.content == VERTEX_GROUP_DELETE) {
			return model.copy(vertexGroups = model.vertexGroups.filterNot { it.drawableId == drawableId && it.name == name })
		}
		val kindName = command.getValue("kind").jsonPrimitive.content
		if (kindName.lowercase() in VertexGroupKind.RETIRED) return model
		val mesh = requireNotNull(model.drawables.singleOrNull { it.id == drawableId }?.mesh) { "Mesh not found: ${drawableId.raw}" }
		val storedWeights = command.getValue("weights").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
		val restAnchors = command[REST_POSITIONS_KEY]?.jsonArray
		val weights = if (storedWeights.size == mesh.vertexCount) {
			storedWeights
		} else if (restAnchors != null && restAnchors.size == storedWeights.size * 2 && storedWeights.isNotEmpty() && mesh.vertexCount > 0) {
			val srcNorm = FloatArray(restAnchors.size) { restAnchors[it].jsonPrimitive.float }
			val dstNorm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(mesh.positions)
			FloatArray(mesh.vertexCount) { v ->
				val tx = dstNorm[v * 2]; val ty = dstNorm[v * 2 + 1]
				var best = 0; var bestD = Float.POSITIVE_INFINITY
				for (i in storedWeights.indices) {
					val d = hypot(srcNorm[i * 2] - tx, srcNorm[i * 2 + 1] - ty)
					if (d < bestD) { bestD = d; best = i }
				}
				storedWeights[best].coerceIn(0f, 1f)
			}
		} else {
			require(storedWeights.size == mesh.vertexCount) { "Vertex group has ${storedWeights.size} weights for ${mesh.vertexCount} vertices" }
			storedWeights
		}
		val kind = VertexGroupKind.parse(kindName)
		val group = VertexGroup(name, drawableId, kind, weights)
		return model.copy(vertexGroups = model.vertexGroups.filterNot { it.drawableId == drawableId && it.name == name } + group)
	}

	fun compileVertexGroupRule(model: PuppetModel, command: JsonObject): JsonObject {
		val drawableId = meshTargetOf(command)
		val name = command.getValue("name").jsonPrimitive.content
		val mesh = requireNotNull(model.drawables.singleOrNull { it.id == drawableId }?.mesh) { "Mesh not found: ${drawableId.raw}" }
		val existing = model.vertexGroups.firstOrNull { it.drawableId == drawableId && it.name == name }
		val kind = command["kind"]?.jsonPrimitive?.content?.let(VertexGroupKind::parse) ?: existing?.kind
			?: throw IllegalArgumentException("kind is required for a new vertex group")
		val value = command["value"]?.jsonPrimitive?.float ?: 1f
		require(value.isFinite() && value in 0f..1f) { "value must be within 0..1" }
		val count = mesh.vertexCount
		val positions = mesh.positions
		val canvas = runCatching { SkeletonRig.restCanvas(model)[drawableId] }.getOrNull()
			?.takeIf { it.size == positions.size } ?: positions
		val base = existing?.weights ?: FloatArray(count)
		val rule = command.getValue("rule").jsonPrimitive.content
		val computed: FloatArray = when (rule) {
			"fill" -> FloatArray(count) { value }
			"outline" -> {
				val outline = outlineVertices(mesh.indices, count)
				FloatArray(count) { if (it in outline) value else base[it] }
			}
			"gradient" -> {
				val from = command.point("from")
				val to = command.point("to")
				val start = command["start"]?.jsonPrimitive?.float ?: 1f
				val end = command["end"]?.jsonPrimitive?.float ?: 0f
				val dx = to.first - from.first
				val dy = to.second - from.second
				val length2 = dx * dx + dy * dy
				require(length2 > 1e-6f) { "Gradient needs two distinct points" }
				FloatArray(count) {
					val t = (((canvas[it * 2] - from.first) * dx + (canvas[it * 2 + 1] - from.second) * dy) / length2).coerceIn(0f, 1f)
					(start + (end - start) * t).coerceIn(0f, 1f)
				}
			}
			"glue" -> {
				val weights = glueVertexWeights(model, drawableId, count)
				FloatArray(count) { if (weights[it] > 0f) weights[it] * value else base[it] }
			}
			"region" -> {
				val rect = command.getValue("rect").jsonArray.map { it.jsonPrimitive.float }
				require(rect.size == 4) { "rect is [x0, y0, x1, y1]" }
				val (x0, x1) = minOf(rect[0], rect[2]) to maxOf(rect[0], rect[2])
				val (y0, y1) = minOf(rect[1], rect[3]) to maxOf(rect[1], rect[3])
				FloatArray(count) {
					val x = canvas[it * 2]
					val y = canvas[it * 2 + 1]
					if (x in x0..x1 && y in y0..y1) value else base[it]
				}
			}
			else -> throw IllegalArgumentException("Unknown vertex group rule: $rule (fill, outline, gradient, glue, region)")
		}
		val mode = command["mode"]?.jsonPrimitive?.content ?: "replace"
		val combined = FloatArray(count) {
			when (mode) {
				"replace" -> computed[it]
				"max" -> maxOf(base[it], computed[it])
				"min" -> minOf(base[it], computed[it])
				"add" -> (base[it] + computed[it]).coerceIn(0f, 1f)
				"subtract" -> (base[it] - computed[it]).coerceIn(0f, 1f)
				else -> throw IllegalArgumentException("Unknown mode: $mode (replace, max, min, add, subtract)")
			}
		}
		return encodeVertexGroup(VertexGroup(name, drawableId, kind, combined), canvas)
	}

	fun glueSideWeights(model: PuppetModel, drawableId: DrawableId, vertexCount: Int): FloatArray =
		glueVertexWeights(model, drawableId, vertexCount)

	fun apply(model: PuppetModel, edit: JsonObject): PuppetModel {
		validateGlueBindings(model, edit)
		return when (val op = edit.getValue("op").jsonPrimitive.content) {
			GeneratedOverrides.OP -> GeneratedOverrides.apply(model, edit).model
			RigWarpTopology.OP -> RigWarpTopology.replay(model, edit)
			SceneBezierEdits.OP -> SceneBezierEdits.apply(model, edit)
			"canvas_geometry", "canvas_topology", "canvas_create_warp", "canvas_create_rotation", "canvas_create_glue", "canvas_glue_edit" ->
				CanvasEdits.apply(model, edit)
			"path_put", "path_delete" -> applyDeformPath(model, edit)
			VERTEX_GROUP_PUT, VERTEX_GROUP_DELETE -> applyVertexGroup(model, edit)
			"set" -> applyKeyformSet(
				model,
				RigKeyformSetEdit(
					target = target(model, edit.text("target")),
					coordinate = edit.coordinate("key"),
					geometry = edit["geometry"]?.jsonObject?.let { g ->
						RigKeyformGeometryEdit(
							controlPoints = g.floats("controlPoints"),
							positionDeltas = g.floats("positionDeltas"),
							originX = g.number("originX"),
							originY = g.number("originY"),
							angle = g.number("angle"),
							scale = g.number("scale"),
						)
					},
					channels = edit["channels"]?.jsonObject?.let { c ->
						RigKeyformChannelsEdit(
							opacity = c.number("opacity"),
							drawOrder = c.number("drawOrder"),
							multiplyColor = c.floats("multiplyColor"),
							screenColor = c.floats("screenColor"),
							glueIntensity = c.number("glueIntensity"),
							flipX = c["flipX"]?.jsonPrimitive?.boolean,
							flipY = c["flipY"]?.jsonPrimitive?.boolean,
						)
					},
				),
			)
			"copy" -> applyKeyformCopy(
				model,
				RigKeyformCopyEdit(
					sourceTarget = target(model, edit.text("target")),
					sourceCoordinate = edit.coordinate("from"),
					destinationTarget = target(model, edit["destination"]?.jsonPrimitive?.content ?: edit.text("target")),
					destinationCoordinate = edit.coordinate("key"),
					channels = edit["channels"]?.jsonArray?.map { it.jsonPrimitive.content },
				),
			)
			"delete" -> applyKeyformDelete(
				model,
				RigKeyformDeleteEdit(
					target = target(model, edit.text("target")),
					parameterId = edit.text("parameter"),
					keyValue = edit.number("value"),
					channel = edit["channel"]?.jsonPrimitive?.content,
				),
			)
			"warp" -> RigWarpEdit.fromJson(edit.getValue("warp").jsonObject).applyTo(model)
			"parameter_keys" -> ParameterKeyEdits.apply(model, edit)
			"structure" -> RigStructureEdits.apply(model, edit.getValue("edits").jsonArray.map { it.jsonObject })
			RigIdConversion.OP -> RigIdConversion.apply(model, edit)
			RigMeshDuplication.OP -> applyMeshDuplicate(model, edit)
			"influence_put" -> applyInfluencePut(model, edit)
			"influence_delete" -> applyInfluenceDelete(model, edit)
			"surface_slice_put" -> applySurfaceSlicePut(model, edit)
			"surface_slice_delete" -> applySurfaceSliceDelete(model, edit)
			"bone_put" -> applyBonePut(model, edit)
			"bone_delete" -> applyBoneDelete(model, edit)
			else -> error("Unknown scene edit operation: $op")
		}
	}

	/** Validates and applies [commands] sequentially onto [model], returning `(updatedModel, materializedCommands)`. */
	fun compile(model: PuppetModel, commands: JsonArray): Pair<PuppetModel, List<JsonObject>> {
		var current = model
		val out = ArrayList<JsonObject>(commands.size)
		for (element in commands) {
			val raw = element.jsonObject
			val op = raw["op"]?.jsonPrimitive?.contentOrNull
			val expanded: List<JsonObject> = when {
				op == "deform" || op == "seed" -> listOf(compileDeformOrSeed(current, raw, op))
				op == "path_deform" -> listOf(compilePathDeform(current, raw))
				op == KeyformMirror.OP -> KeyformMirror.compile(current, raw)
				op in KeyformTools.OPS -> KeyformTools.compile(current, raw)
				op == VERTEX_GROUP_RULE -> listOf(compileVertexGroupRule(current, raw))
				op == "set" -> listOf(completedRotation(current, raw))
				else -> listOf(raw)
			}
			for (cmd in expanded) {
				val mat = if (cmd["op"]?.jsonPrimitive?.contentOrNull == "set") completedRotation(current, cmd) else cmd
				current = apply(current, mat)
				out += mat
			}
		}
		return current to out
	}

	private fun compileDeformOrSeed(model: PuppetModel, command: JsonObject, op: String): JsonObject {
		val ref = target(model, command.text("target"))
		val key = command.coordinate("key")
		require(key.isNotEmpty()) { "Specify the exact destination key" }
		val kind = command.text("target").substringBefore(':')
		val geometry = RigGeometryTools.geometry(model, kind, ref.id, key)
		require(geometry.axes.all { it.parameterId.raw in key }) { "KEY_INCOMPLETE: include all directly bound geometry axes" }
		val points = if (op == "seed") geometry.points else RigGeometryTools.transform(
			geometry,
			command.getValue("operations").jsonArray,
			command["selection"]?.jsonObject ?: JsonObject(emptyMap()),
		)
		return buildJsonObject {
			put("op", "set"); put("target", command.getValue("target")); put("key", command.getValue("key"))
			putJsonObject("geometry") {
				put(
					if (kind == "warp") "controlPoints" else "positionDeltas",
					JsonArray(points.indices.map { JsonPrimitive(if (kind == "warp") points[it] else points[it] - geometry.base[it]) }),
				)
			}
		}
	}

	private fun compilePathDeform(model: PuppetModel, command: JsonObject): JsonObject {
		val ref = target(model, command.text("target"))
		require(ref.kind == RigTargetKind.ART_MESH) { "Path deform requires an ArtMesh target" }
		val pathId = command.text("path_id")
		val key = command.coordinate("key")
		require(key.isNotEmpty()) { "Specify the exact destination key" }
		val geometry = RigGeometryTools.geometry(model, "mesh", ref.id, key)
		require(geometry.axes.all { it.parameterId.raw in key }) { "KEY_INCOMPLETE: include all directly bound geometry axes" }
		val movedPoints = command.getValue("moved_points").jsonArray.map { elem ->
			when (elem) {
				is JsonArray -> elem[0].jsonPrimitive.float to elem[1].jsonPrimitive.float
				is JsonObject -> elem.getValue("x").jsonPrimitive.float to elem.getValue("y").jsonPrimitive.float
				else -> error("Moved point must be [x, y] or {x, y}")
			}
		}
		val deformed = DeformPathTools.deform(
			geometry.base,
			model.deformPaths,
			pathId,
			movedPoints,
			deformPathCanvasScaleRig(model, model.drawables.single { it.id.raw == ref.id }),
		)
		return buildJsonObject {
			put("op", "set"); put("target", command.getValue("target")); put("key", command.getValue("key"))
			putJsonObject("geometry") {
				put("positionDeltas", JsonArray(deformed.indices.map { JsonPrimitive(deformed[it] - geometry.base[it]) }))
			}
		}
	}

	private fun applyMeshDuplicate(model: PuppetModel, command: JsonObject): PuppetModel {
		val targets = RigMeshDuplication.plan(model, command)
		val byId = targets.associateBy { it.id }
		return model.copy(
			drawables = model.drawables.map { d ->
				val replacement = byId[d.id] ?: return@map d
				d.copy(mesh = replacement.mesh, geometryGrid = null)
			},
		)
	}

	private fun parseInfluenceSource(command: JsonObject): InfluenceSource {
		val kind = command.getValue("source_kind").jsonPrimitive.content
		val sourceId = command["source_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
		return when (kind) {
			"bone" -> InfluenceSource.Bone(BoneId(requireNotNull(sourceId) { "Bone influence requires source_id" }))
			"deformer_chain" -> InfluenceSource.DeformerChain(sourceId?.let(::DeformerId))
			else -> error("Unknown influence source_kind: $kind")
		}
	}

	private fun parseInfluenceBlendMode(raw: String?, source: InfluenceSource): InfluenceBlendMode = when (raw?.lowercase()) {
		"weighted_sum" -> InfluenceBlendMode.WEIGHTED_SUM
		"skin_lbs" -> InfluenceBlendMode.SKIN_LBS
		"skin_dqs" -> InfluenceBlendMode.SKIN_DQS
		null -> when (source) {
			is InfluenceSource.Bone -> InfluenceBlendMode.SKIN_DQS
			is InfluenceSource.DeformerChain -> InfluenceBlendMode.WEIGHTED_SUM
		}
		else -> error("Unknown influence blend_mode: $raw")
	}

	private fun applyInfluencePut(model: PuppetModel, command: JsonObject): PuppetModel {
		val meshId = DrawableId(command.getValue("mesh_id").jsonPrimitive.content)
		val drawable = model.drawables.firstOrNull { it.id == meshId } ?: return model
		val mesh = drawable.mesh ?: return model
		val source = parseInfluenceSource(command)
		val id = command["id"]?.jsonPrimitive?.contentOrNull ?: when (source) {
			is InfluenceSource.Bone -> "infl:${meshId.raw}:bone:${source.boneId.raw}"
			is InfluenceSource.DeformerChain -> "infl:${meshId.raw}:deformer:${source.deformerId?.raw ?: "root"}"
		}
		val prior = drawable.influences.firstOrNull { it.id == id || (it.id == null && it.source == source) }
		val blendMode = command["blend_mode"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
			?.let { parseInfluenceBlendMode(it, source) } ?: prior?.blendMode ?: parseInfluenceBlendMode(null, source)
		val rawWeights = command.getValue("weights").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
		val rawIndices = command["vertex_indices"]?.jsonArray?.map { it.jsonPrimitive.int }?.toIntArray() ?: IntArray(0)
		if (rawIndices.isEmpty()) {
			require(rawWeights.size == mesh.vertexCount) { "Dense influence weights (${rawWeights.size}) must match mesh vertex count (${mesh.vertexCount})" }
		} else {
			require(rawWeights.size == rawIndices.size && rawIndices.all { it in 0 until mesh.vertexCount }) {
				"Sparse influence weights/indices mismatch or out of range"
			}
		}
		val intensity = command["intensity"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.floatOrNull ?: prior?.intensity ?: 1f
		val intensityChannels = if ("intensity_channels" in command) {
			command["intensity_channels"]?.takeUnless { it is JsonNull }?.jsonArray?.mapNotNull { entry ->
				val obj = entry.jsonObject
				val paramId = ParameterId(obj.getValue("parameter").jsonPrimitive.content)
				val keys = obj.getValue("keys").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
				val values = obj.getValue("values").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
				if (keys.isEmpty() || keys.size != values.size) null
				else KeyformGrid<ChannelValue>(
					listOf(KeyformAxis(paramId, keys)),
					keys.indices.map { i -> KeyformCell(intArrayOf(i), ChannelValue.Scalar(values[i]) as ChannelValue) },
				)
			}.orEmpty()
		} else prior?.intensityChannels.orEmpty()
		val groupId = if ("group_id" in command) command["group_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull else prior?.groupId
		val order = command["order"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.intOrNull ?: prior?.order ?: 0
		val influence = DeformInfluence(
			source = source,
			weights = rawWeights,
			blendMode = blendMode,
			vertexIndices = rawIndices,
			intensity = intensity,
			intensityChannels = intensityChannels,
			intensityModulators = prior?.intensityModulators.orEmpty(),
			sourceRestPositions = prior?.sourceRestPositions,
			localOffsets = prior?.localOffsets,
			localShapes = prior?.localShapes.orEmpty(),
			id = id,
			groupId = groupId,
			order = order,
		)
		return model.copy(drawables = model.drawables.map { d ->
			if (d.id != meshId) d else {
				val filtered = d.influences.filterNot { it.id == id || (it.id == null && it.source == source) }
				d.copy(influences = filtered + influence)
			}
		})
	}

	private fun applyInfluenceDelete(model: PuppetModel, command: JsonObject): PuppetModel {
		val meshId = DrawableId(command.getValue("mesh_id").jsonPrimitive.content)
		val id = command["id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
		val source = if (command["source_kind"] != null) parseInfluenceSource(command) else null
		return model.copy(drawables = model.drawables.map { d ->
			if (d.id != meshId) d else d.copy(influences = d.influences.filterNot { existing ->
				(id != null && existing.id == id) || (id == null && source != null && existing.source == source)
			})
		})
	}

	private fun applySurfaceSlicePut(model: PuppetModel, command: JsonObject): PuppetModel {
		val sliceId = DrawableId(command.getValue("id").jsonPrimitive.content)
		val hostId = DrawableId(command.getValue("mesh_id").jsonPrimitive.content)
		val host = model.drawables.firstOrNull { it.id == hostId } ?: return model
		val hostMesh = host.mesh ?: return model
		val name = command["name"]?.jsonPrimitive?.contentOrNull ?: host.name
		val rawIndices = command["indices"]?.jsonArray?.map { it.jsonPrimitive.int }?.toIntArray()
		val indices = rawIndices ?: hostMesh.indices.copyOf()
		require(indices.size % 3 == 0 && indices.all { it in 0 until hostMesh.vertexCount }) {
			"Surface slice indices invalid for host mesh vertex count (${hostMesh.vertexCount})"
		}
		val drawOrder = command["draw_order"]?.jsonPrimitive?.float ?: host.drawOrder
		val opacity = command["opacity"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.float ?: host.opacity
		val requestedPartId = command["part_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull?.let(::PartId)
		val hostPartId = model.partByDrawable()[hostId]
		val partId = if (requestedPartId != null && model.parts.any { it.id == requestedPartId }) requestedPartId else hostPartId
		val uvs = command["uvs"]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray()
		val slice = SurfaceSlice(
			id = sliceId,
			name = name,
			meshId = hostId,
			indices = indices,
			uvs = uvs,
			partId = partId,
			blendMode = host.blendMode,
			maskedBy = host.maskedBy,
			drawOrder = drawOrder,
			opacity = opacity,
			invertMask = host.invertMask,
			isVisible = host.isVisible,
			isSelectable = host.isSelectable,
			texturePage = host.texturePage,
			atlasTileId = host.atlasTileId,
		)
		val nextSlices = model.surfaceSlices.filterNot { it.id == sliceId } + slice
		fun strip(children: List<OrgChild>) = children.filterNot { it == OrgChild.Drawable(sliceId) }
		val nextParts = model.parts.map { p ->
			val cleaned = strip(p.children)
			if (p.id == partId) p.copy(children = cleaned + OrgChild.Drawable(sliceId)) else p.copy(children = cleaned)
		}
		val nextRoot = strip(model.rootChildren) + if (partId == null) listOf(OrgChild.Drawable(sliceId)) else emptyList()
		return model.copy(surfaceSlices = nextSlices, parts = nextParts, rootChildren = nextRoot).withDerivedRenderRoot()
	}

	private fun applySurfaceSliceDelete(model: PuppetModel, command: JsonObject): PuppetModel {
		val sliceId = DrawableId(command.getValue("id").jsonPrimitive.content)
		fun strip(old: List<OrgChild>) = old.filterNot { it == OrgChild.Drawable(sliceId) }
		return model.copy(
			surfaceSlices = model.surfaceSlices.filterNot { it.id == sliceId },
			parts = model.parts.map { it.copy(children = strip(it.children)) },
			rootChildren = strip(model.rootChildren),
		).withDerivedRenderRoot()
	}

	private fun applyBonePut(model: PuppetModel, command: JsonObject): PuppetModel {
		val boneId = BoneId(command.getValue("id").jsonPrimitive.content)
		val name = command["name"]?.jsonPrimitive?.contentOrNull ?: boneId.raw
		val parent = command["parent"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
		if (parent != null) {
			require(parent != boneId.raw) { "Bone cannot parent itself: ${boneId.raw}" }
			val boneById = model.bones.associateBy { it.id.raw }
			val deformerById = model.deformers.associateBy { it.id.raw }
			var cur: String? = parent
			val visited = HashSet<String>()
			while (cur != null && visited.add(cur)) {
				require(cur != boneId.raw) { "Bone parenting cycle detected involving ${boneId.raw} and $parent" }
				cur = boneById[cur]?.parent ?: deformerById[cur]?.parent?.raw
			}
		}
		val prior = model.bones.firstOrNull { it.id == boneId }
		val partId = if ("part_id" in command) command["part_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull?.let(::PartId) else prior?.partId
		val restX = command["rest_x"]?.jsonPrimitive?.float ?: 0f
		val restY = command["rest_y"]?.jsonPrimitive?.float ?: 0f
		val restAngle = command["rest_angle"]?.jsonPrimitive?.float ?: 0f
		val length = command["length"]?.jsonPrimitive?.float ?: 0f
		val paramRaw = command["parameter_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
		val rawMinAngle = command["min_angle"]?.jsonPrimitive?.float ?: -45f
		val rawMaxAngle = command["max_angle"]?.jsonPrimitive?.float ?: 45f
		val minAngle = minOf(rawMinAngle, rawMaxAngle)
		val maxAngle = maxOf(rawMinAngle, rawMaxAngle)
		val direction = command["direction"]?.jsonPrimitive?.float ?: 1f
		var updated = model
		val grid = if (paramRaw != null) {
			val paramId = ParameterId(paramRaw)
			if (updated.parameters.none { it.id == paramId }) {
				updated = updated
					.withParameterCreated(paramId, paramRaw, ParameterKind.NORMAL)
					.withParameterRange(paramId, minAngle, maxAngle, 0f.coerceIn(minAngle, maxAngle))
			}
			val param = updated.parameters.first { it.id == paramId }
			val keys = listOf(param.min, param.default, param.max).distinct().sorted().toFloatArray()
			KeyformGrid(
				listOf(KeyformAxis(paramId, keys)),
				keys.indices.map { i ->
					val angle = (keys[i] - param.default) * direction
					KeyformCell(intArrayOf(i), RotationPivotForm(restX, restY, angle, 1f))
				},
			)
		} else {
			prior?.geometryGrid ?: KeyformGrid(emptyList(), listOf(KeyformCell(IntArray(0), RotationPivotForm(restX, restY, 0f, 1f))))
		}
		val bone = Bone(
			id = boneId,
			name = name,
			parent = parent,
			partId = partId,
			restX = restX,
			restY = restY,
			restAngle = restAngle,
			length = length,
			geometryGrid = grid,
			isSelectable = prior?.isSelectable ?: true,
			isVisible = prior?.isVisible ?: true,
			isEnabled = prior?.isEnabled ?: true,
		)
		return updated.copy(bones = updated.bones.filterNot { it.id == boneId } + bone)
	}

	private fun applyBoneDelete(model: PuppetModel, command: JsonObject): PuppetModel {
		val boneId = BoneId(command.getValue("id").jsonPrimitive.content)
		val deletedBone = model.bones.firstOrNull { it.id == boneId }
		val remainingBones = model.bones.filterNot { it.id == boneId }
		val remainingBoneIds = remainingBones.mapTo(HashSet()) { it.id.raw }
		val deformerIds = model.deformers.mapTo(HashSet()) { it.id.raw }
		val boneParentRaw = deletedBone?.parent?.takeIf { it != boneId.raw && (it in remainingBoneIds || it in deformerIds) }
		val reparentDeformer = deletedBone?.parent?.takeIf { it != boneId.raw && it in deformerIds }?.let(::DeformerId)
		val deletedAsDeformerId = DeformerId(boneId.raw)
		val boneCollidesWithDeformer = boneId.raw in deformerIds
		val updatedBones = remainingBones.map { b -> if (b.parent == boneId.raw) b.copy(parent = boneParentRaw?.takeIf { it != b.id.raw }) else b }
		val updatedDeformers = if (boneCollidesWithDeformer) model.deformers else model.deformers.map { deformer ->
			if (deformer.parent != deletedAsDeformerId) deformer else {
				val nextParent = reparentDeformer?.takeIf { it != deformer.id }
				when (deformer) {
					is Deformer.Warp -> deformer.copy(parent = nextParent)
					is Deformer.Rotation -> deformer.copy(parent = nextParent)
				}
			}
		}
		val updatedDrawables = model.drawables.map { d ->
			val nextParent = if (!boneCollidesWithDeformer && d.parentDeformerId == deletedAsDeformerId) reparentDeformer else d.parentDeformerId
			val filtered = d.influences.filterNot {
				it.source == InfluenceSource.Bone(boneId) ||
					(!boneCollidesWithDeformer && it.source == InfluenceSource.DeformerChain(deletedAsDeformerId))
			}
			d.copy(parentDeformerId = nextParent, influences = filtered)
		}
		return model.copy(bones = updatedBones, deformers = updatedDeformers, drawables = updatedDrawables)
	}

	private fun completedRotation(model: PuppetModel, command: JsonObject): JsonObject {
		val geometry = command["geometry"] as? JsonObject ?: return command
		val fields = listOf("originX", "originY", "angle", "scale")
		if (fields.all { it in geometry } || fields.none { it in geometry }) return command
		val ref = target(model, command.text("target"))
		if (ref.kind != RigTargetKind.ROTATION_DEFORMER) return command
		val rotation = model.deformers.firstOrNull { it.id.raw == ref.id } as? Deformer.Rotation ?: return command
		val grid = requireNotNull(rotation.geometryGrid) { "Rotation ${rotation.id.raw} has no keyform to complete a partial geometry from" }
		val key = command.coordinate("key")
		val defaults = model.parameters.associate { it.id to it.default }
		val cells = cellsByLinearIndex(grid)
		val corners = requireNotNull(gridCorners(grid) { key[it.raw] ?: defaults[it] ?: 0f }) { "No rotation keyform at the key" }
		val shown = FloatArray(4)
		for (corner in corners) requireNotNull(cells[corner.linearIndex]).form.let { form ->
			shown[0] += corner.weight * form.originX; shown[1] += corner.weight * form.originY
			shown[2] += corner.weight * form.angle; shown[3] += corner.weight * form.scale
		}
		return JsonObject(command + ("geometry" to JsonObject(fields.withIndex().associate { (i, field) -> field to (geometry[field] ?: JsonPrimitive(shown[i])) })))
	}

	private fun validateGlueBindings(model: PuppetModel, edit: JsonObject) {
		val op = edit["op"]?.jsonPrimitive?.contentOrNull
		if (op !in setOf("set", "copy", "delete", "parameter_keys")) return
		val references = listOfNotNull(edit["target"]?.jsonPrimitive?.contentOrNull, edit["destination"]?.jsonPrimitive?.contentOrNull)
		if (references.none { target(model, it).kind == RigTargetKind.GLUE }) return
		if (op == "set") {
			require(edit["geometry"] == null) { "Glue targets do not support geometry edits" }
		}
	}

	private fun meshTargetOf(command: JsonObject): DrawableId {
		val ref = target(command.getValue("target").jsonPrimitive.content)
		require(ref.kind == RigTargetKind.ART_MESH) { "Vertex groups require an ArtMesh target" }
		return DrawableId(ref.id)
	}

	private fun outlineVertices(indices: IntArray, count: Int): Set<Int> {
		val edgeCounts = HashMap<Long, Int>()
		fun addEdge(a: Int, b: Int) {
			val lo = minOf(a, b); val hi = maxOf(a, b)
			val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
			edgeCounts[key] = (edgeCounts[key] ?: 0) + 1
		}
		var i = 0
		while (i + 2 < indices.size) {
			addEdge(indices[i], indices[i + 1])
			addEdge(indices[i + 1], indices[i + 2])
			addEdge(indices[i + 2], indices[i])
			i += 3
		}
		val out = HashSet<Int>()
		for ((k, c) in edgeCounts) {
			if (c == 1) {
				val a = (k ushr 32).toInt()
				val b = (k and 0xFFFFFFFFL).toInt()
				if (a in 0 until count) out += a
				if (b in 0 until count) out += b
			}
		}
		return out
	}

	private fun roundWeight(v: Float): Float = (round(v.coerceIn(0f, 1f) * 10000f) / 10000f)
	private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
	private fun JsonObject.number(key: String) = this[key]?.jsonPrimitive?.float
	private fun JsonObject.floats(key: String) = this[key]?.jsonArray?.map { it.jsonPrimitive.float }
	private fun JsonObject.coordinate(key: String) = getValue(key).jsonObject.mapValues { it.value.jsonPrimitive.float }
	private fun JsonObject.point(key: String): Pair<Float, Float> {
		val arr = getValue(key).jsonArray
		require(arr.size == 2) { "$key must be [x, y]" }
		return arr[0].jsonPrimitive.float to arr[1].jsonPrimitive.float
	}
}
