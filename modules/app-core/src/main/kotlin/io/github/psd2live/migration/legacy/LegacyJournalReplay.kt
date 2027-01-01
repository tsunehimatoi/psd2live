/** Replays legacy `authoringJournal` commands onto a rig model during migration. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.DeformPathTools
import io.github.psd2live.core.MeshSpatialResampler
import io.github.psd2live.core.RigIdConversion
import io.github.psd2live.core.RigModelIdRemap
import io.github.psd2live.core.RigStructureEdits
import io.github.psd2live.core.RigWarpTopology
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.core.scene.TextureCoordinates
import io.github.psd2live.document.RigTargetKind
import io.github.psd2live.rig.edit.MeshTopologyEdit
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.edit.withDrawablesDeleted
import io.github.psd2live.rig.edit.withMeshTopologyEdit
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.GluePair
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CancellationException
import kotlin.math.abs

/**
 * Replays the `authoringJournal` of an old project: the edits its author made, in order, on the rig they were made on.
 *
 * Most records are still scene commands, which [SceneCommandApplier] applies. The rest are read here as the release that
 * wrote them (up to 4.1.4) replayed them.
 */
object LegacyJournalReplay {
	private const val PASTE = "object_paste"
	private const val MESH_REBUILD = "canvas_mesh_rebuild"
	private const val LAYER_DELETE = "layer_delete"
	private val rewritten = setOf(PASTE, MESH_REBUILD, LAYER_DELETE, LegacyCreatedObjects.MESH, LegacyCreatedObjects.DEFORMER)

	/** Splits and regenerations of builds before checkpoints. Later ones store a checkpoint after them, and replay starts there. */
	private val unconverted = setOf(
		"art_primitive", "canvas_depth_split", "canvas_source_partition", "rig_mesh_activation",
		"rig_generation_frames", "rig_generation_scaffold", "rig_generation_transition",
	)

	const val ELSEWHERE = "Open the project in PSD2Live 4.1.4 or earlier"

	/** How far, relative to a warp's size, a recorded surface may lie from the warp it was resampled from. */
	private const val SURFACE_TOLERANCE = 1e-4f

	/** Whether [entry] changes the rig. Checkpoints, mesh seeds and generator settings are records about it. */
	fun changesRig(entry: JsonObject): Boolean = op(entry).let { it in rewritten || it in unconverted || SceneCommandApplier.isSupportedOp(it) }

	/** Whether [entry] made old releases generate the rig with its deleted layers too, and take their meshes out after the edits. */
	fun keepsDeletedLayers(entry: JsonObject): Boolean = op(entry) in setOf("layer_membership", LegacyCreatedObjects.MESH)

	/** [authored] after the entries of [journal] from [startIndex] on, with what it knows of each mesh kept with that mesh. */
	fun replay(
		authored: AuthoredRig,
		journal: List<JsonObject>,
		startIndex: Int = 0,
		panel: LegacyPanelEdits? = null,
		drifted: LegacyDriftedEdits? = null,
		checkCancelled: () -> Unit = {},
	): AuthoredRig {
		for (index in startIndex until journal.size) if (op(journal[index]) == LegacyCreatedObjects.MESH) {
			try {
				LegacyCreatedObjects.requireComplete(journal[index])
			} catch (failure: Exception) {
				throw unreadable(index, op(journal[index]), failure)
			}
		}
		val start = LegacyCreatedObjects.prepared(authored.rig, journal.drop(startIndex).filter { op(it) == LegacyCreatedObjects.MESH })
		// A pasted mesh is shown while the layer of its original is, also when the mesh was hidden by itself.
		val followers = authored.visibilityTargets.mapTo(HashSet()) { it.first }
		val layers = carry(start.layerIdByDrawableId.mapValues { (mesh, layer) -> layer to (mesh in followers) }, journal, startIndex) { (layer, _) -> layer to true }
		return AuthoredRig(
			start.copy(
				puppet = replay(start.puppet, journal, startIndex, panel, drifted, checkCancelled),
				layerIdByDrawableId = layers.mapValues { it.value.first },
				pageByDrawableId = carry(start.pageByDrawableId, journal, startIndex),
				sourceBoundsByDrawableId = carry(start.sourceBoundsByDrawableId, journal, startIndex),
			),
			layers.filterValues { it.second }.map { (mesh, layer) -> mesh to layer.first },
		)
	}

	fun replay(
		model: PuppetModel,
		journal: List<JsonObject>,
		startIndex: Int = 0,
		panel: LegacyPanelEdits? = null,
		drifted: LegacyDriftedEdits? = null,
		checkCancelled: () -> Unit = {},
	): PuppetModel {
		var puppet = model
		for (index in startIndex until journal.size) {
			checkCancelled()
			val entry = journal[index]
			if (!changesRig(entry)) continue
			val op = op(entry)
			check(op !in unconverted) {
				"Legacy journal entry #$index ($op) cannot be converted. $ELSEWHERE"
			}
			try {
				puppet = apply(puppet, entry, panel)
			} catch (cancelled: CancellationException) {
				throw cancelled
			} catch (failure: Exception) {
				puppet = drifted?.remaining(puppet, entry, index, failure)?.fold(puppet) { model, rest -> apply(model, rest, panel) }
					?: throw unreadable(index, op, failure)
			}
		}
		return puppet
	}

	private fun unreadable(index: Int, op: String?, failure: Exception) = IllegalStateException(
		"Failed to replay legacy journal entry #$index (op=$op): ${failure.message ?: failure.javaClass.simpleName}. $ELSEWHERE", failure)

	/**
	 * [byMesh], a value per mesh ID, for the meshes as [journal] leaves them: pasted, renamed and deleted ones included.
	 * Keeps the order, because a layer's own mesh is the first one that shows it. A pasted mesh gets what [pasted] makes
	 * of its original's value.
	 */
	fun <T> carry(byMesh: Map<String, T>, journal: List<JsonObject>, startIndex: Int = 0, pasted: (T) -> T = { it }): Map<String, T> {
		var result = LinkedHashMap(byMesh)
		for (index in startIndex until journal.size) {
			val entry = journal[index]
			when (op(entry)) {
				PASTE -> for (copy in copies(entry)) if (copy.kind == "mesh") result[copy.id]?.let { result[copy.newId] = pasted(it) }
				LAYER_DELETE -> result -= meshes(entry).toSet()
				RigIdConversion.OP -> {
					val renamed = RigIdConversion.renames(entry).filter { it.kind == "mesh" }.associate { it.from to it.to }
					result = result.entries.associateTo(LinkedHashMap()) { (id, value) -> (renamed[id] ?: id) to value }
				}
			}
		}
		return result
	}

	private fun apply(model: PuppetModel, entry: JsonObject, panel: LegacyPanelEdits?): PuppetModel = when (op(entry)) {
		// An edit may name a mesh or a parent the generated rig no longer has. Old releases skipped it and kept the rest.
		"structure" -> RigStructureEdits.replay(model, entry.getValue("edits").jsonArray.map { it.jsonObject }.filterNot { panel?.waits(it) == true })
		PASTE -> paste(model, copies(entry))
		LAYER_DELETE -> deleteMeshes(model, meshes(entry).mapTo(HashSet(), ::DrawableId))
		MESH_REBUILD -> rebuildMesh(model, entry)
		RigWarpTopology.OP -> changeWarpTopology(model, entry)
		LegacyCreatedObjects.MESH -> LegacyCreatedObjects.createMesh(model, entry)
		LegacyCreatedObjects.DEFORMER -> LegacyCreatedObjects.createDeformer(model, entry)
		else -> SceneCommandApplier.compile(model, JsonArray(listOf(onCurrentMesh(model, entry)))).first
	}

	private fun op(entry: JsonObject): String? = entry["op"]?.jsonPrimitive?.contentOrNull

	/** [entry] bound to the mesh it names as that mesh is now, through the anchors recorded with it. */
	private fun onCurrentMesh(model: PuppetModel, entry: JsonObject): JsonObject {
		val op = op(entry)
		if (op != "set" && op != "path_put") return entry
		val target = entry["target"]?.jsonPrimitive?.contentOrNull ?: return entry
		val ref = SceneCommandApplier.target(model, target).takeIf { it.kind == RigTargetKind.ART_MESH } ?: return entry
		val mesh = model.drawables.firstOrNull { it.id.raw == ref.id }?.mesh ?: return entry
		return when {
			op == "set" -> MeshSpatialResampler.resampleSetCommandForMesh(entry, mesh)
			MeshSpatialResampler.isPathPutValidForMesh(entry, mesh) -> null
			else -> MeshSpatialResampler.rebindPathPutCommand(entry, mesh)
		} ?: entry
	}

	/**
	 * A new lattice for a warp. The record checks the warp it was made on by a checksum that later versions compute from
	 * another text, so the surface is compared instead: the recorded forms have to be this warp's, resampled.
	 */
	private fun changeWarpTopology(model: PuppetModel, entry: JsonObject): PuppetModel {
		val now = RigWarpTopology.prepare(model, entry.text("id"), entry.getValue("rows").jsonPrimitive.int, entry.getValue("columns").jsonPrimitive.int)
		require(listOf("forms", "blends").all { sameSurfaces(entry.getValue(it), now.getValue(it)) }) { "Warp topology baseline changed" }
		return RigWarpTopology.replay(model, JsonObject(entry + ("expected" to now.getValue("expected"))))
	}

	private fun sameSurfaces(recorded: JsonElement, current: JsonElement): Boolean {
		if (recorded == JsonNull || current == JsonNull) return recorded == current
		val a = recorded.jsonArray
		val b = current.jsonArray
		if (a.size != b.size) return false
		if (a.firstOrNull() is JsonArray || a.any { it == JsonNull }) return a.indices.all { sameSurfaces(a[it], b[it]) }
		val from = a.map { it.jsonPrimitive.float }
		val size = if (from.isEmpty()) 0f else from.max() - from.min()
		return from.indices.all { abs(from[it] - b[it].jsonPrimitive.float) <= size * SURFACE_TOLERANCE }
	}

	fun deleteMeshes(model: PuppetModel, ids: Set<DrawableId>): PuppetModel = model.withDrawablesDeleted(ids).let { remaining ->
		remaining.copy(
			deformPaths = remaining.deformPaths.filterNot { it.drawableId in ids },
			vertexGroups = remaining.vertexGroups.filterNot { it.drawableId in ids },
		)
	}

	/** Another mesh for a drawable. The record names, for each new vertex, the old ones its keyforms come from. */
	private fun rebuildMesh(model: PuppetModel, entry: JsonObject): PuppetModel {
		val id = DrawableId(entry.text("id"))
		val drawable = requireNotNull(model.drawables.singleOrNull { it.id == id }) { "Mesh not found: ${id.raw}" }
		val original = requireNotNull(drawable.mesh) { "Mesh ${id.raw} has no mesh" }
		// Old imported meshes rest on the canvas, and the record then also holds that rest in the parent's space.
		val previous = if ("previous_parent_points" in entry) DrawableMesh(entry.floats("previous_parent_points"), original.uvs, original.indices) else original
		val welds = entry.ints("glue_map")
		val parent = entry.getValue("parent").jsonPrimitive.contentOrNull
		// The modifiers run after the edits, so a parent one of them makes does not exist yet.
		val beforeModifiers = parent != null && model.deformers.none { it.id.raw == parent }
		require(welds.size == original.vertexCount && previous.positions.size == original.positions.size &&
			(beforeModifiers || drawable.parentDeformerId?.raw == parent)) { "Mesh ${id.raw} is not the one that was rebuilt" }
		val texture = TextureCoordinates(model, drawable)
		val artwork = entry.floats("texture_canvas")
		val points = if (beforeModifiers) onArtwork(original, texture.toCanvas(original.uvs), artwork) else entry.floats("points")
		val mesh = DrawableMesh(points, texture.toUvs(artwork), entry.ints("triangles"))
		val sources = entry.getValue("sources").jsonArray.map { it.jsonArray }.map { source ->
			fun old(index: Int) = source[index].jsonPrimitive.int.also { require(it in 0 until previous.vertexCount) { "Invalid source vertex" } }
			fun weight(index: Int) = source[index].jsonPrimitive.float
			if (source.size == 1) VertexSource.FromOld(old(0))
			else VertexSource.BarycentricOf(old(0), old(1), old(2), weight(3), weight(4), weight(5))
		}
		require(mesh.positions.size == mesh.uvs.size && sources.size == mesh.vertexCount && (mesh.indices + welds).all { it in 0 until mesh.vertexCount }) {
			"Invalid rebuilt mesh ${id.raw}"
		}
		val rebuilt = (if (previous === original) model else resting(model, drawable, previous)).withMeshTopologyEdit(id, MeshTopologyEdit(mesh, sources))
		val paths = model.deformPaths.filter { it.drawableId == id }.associate { it.id to SceneCommandApplier.rebindDeformPath(it, previous, mesh) }
		return rebuilt.copy(
			deformPaths = rebuilt.deformPaths.map { paths[it.id] ?: it },
			glues = model.glues.map { glue ->
				if (glue.meshA != id && glue.meshB != id) glue
				else glue.copy(pairs = glue.pairs.map { pair ->
					GluePair(
						if (glue.meshA == id) welds[pair.indexA] else pair.indexA,
						if (glue.meshB == id) welds[pair.indexB] else pair.indexB,
						pair.weightA,
						pair.weightB,
					)
				})
			},
		)
	}

	/** Where [mesh], whose vertices show the artwork at [shown], has the points of the artwork at [points]. */
	fun onArtwork(mesh: DrawableMesh, shown: FloatArray, points: FloatArray): FloatArray {
		val placed = FloatArray(points.size)
		for (vertex in 0 until points.size / 2) {
			val at = DeformPathTools.bind(shown, mesh.indices, points[vertex * 2], points[vertex * 2 + 1])
			for (axis in 0..1) {
				placed[vertex * 2 + axis] = at.wa * mesh.positions[at.a * 2 + axis] + at.wb * mesh.positions[at.b * 2 + axis] + at.wc * mesh.positions[at.c * 2 + axis]
			}
		}
		return placed
	}

	/** [model] with [drawable] resting at [rest], and the offsets of its keyforms and blend shapes leading where they led. */
	private fun resting(model: PuppetModel, drawable: Drawable, rest: DrawableMesh): PuppetModel {
		val from = requireNotNull(drawable.mesh).positions
		fun moved(offsets: FloatArray) = FloatArray(offsets.size) { offsets[it] + from[it] - rest.positions[it] }
		val rested = drawable.copy(
			mesh = rest,
			geometryGrid = drawable.geometryGrid?.let { grid ->
				KeyformGrid(grid.axes, grid.cells.map { KeyformCell(it.coordinate, MeshDeltaForm(moved(it.form.positionDeltas))) })
			},
			blendShapes = drawable.blendShapes.map { shape ->
				shape.copy(forms = shape.forms.map { form -> form?.let { MeshForm(moved(it.positionDeltas), it.drawOrder, it.opacity, it.multiplyColor, it.screenColor) } })
			},
		)
		return model.copy(drawables = model.drawables.map { if (it.id == drawable.id) rested else it })
	}

	private fun meshes(layerDelete: JsonObject): List<String> = layerDelete.getValue("meshes").jsonArray.map { it.jsonPrimitive.content }

	private class Copy(val kind: String, val id: String, val newId: String, val paths: Map<String, String>) {
		/** Warps and rotations share one namespace. */
		val namespace: String get() = if (kind == "warp" || kind == "rotation") "deformer" else kind
	}

	private fun copies(paste: JsonObject): List<Copy> = paste.getValue("objects").jsonArray.map { it.jsonObject }.map { copied ->
		Copy(copied.text("kind"), copied.text("id"), copied.text("new_id"),
			copied["paths"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty())
	}

	/**
	 * Copies of objects, each right after its original and under the ID the record gives it. References between copies
	 * lead to the copies. A glue is copied with both its meshes, a path and a vertex group with their mesh; a copied
	 * parameter is a new axis, and the keyforms stay on the original's.
	 */
	private fun paste(model: PuppetModel, copies: List<Copy>): PuppetModel {
		val byNamespace = copies.groupBy { it.namespace }.mapValues { (namespace, group) ->
			val existing = RigIdConversion.ids(model, namespace)
			for (copy in group) {
				require(copy.id in existing) { "Pasted ${copy.kind} not found: ${copy.id}" }
				require(copy.newId !in existing) { "Pasted ${copy.kind} ID already exists: ${copy.newId}" }
			}
			group.associate { it.id to it.newId }
		}
		fun ids(namespace: String) = byNamespace[namespace].orEmpty().entries
		val remap = RigModelIdRemap(
			drawables = ids("mesh").associate { DrawableId(it.key) to DrawableId(it.value) },
			deformers = ids("deformer").associate { DeformerId(it.key) to DeformerId(it.value) },
			parts = ids("part").associate { PartId(it.key) to PartId(it.value) },
		)
		val parameters = ids("parameter").associate { ParameterId(it.key) to ParameterId(it.value) }

		fun <T> List<T>.withCopies(copyOf: (T) -> T?): List<T> = flatMap { listOfNotNull(it, copyOf(it)) }
		fun withCopiedChildren(children: List<OrgChild>) = children.withCopies { child -> remap.child(child).takeIf { it != child } }
		fun withCopiedParameters(nodes: List<ParameterNode>): List<ParameterNode> = nodes.flatMap { node ->
			when (node) {
				is ParameterNode.Param -> listOfNotNull(node, parameters[node.id]?.let(ParameterNode::Param))
				is ParameterNode.Group -> listOf(node.copy(children = withCopiedParameters(node.children)))
			}
		}
		return model.copy(
			drawables = model.drawables.withCopies { drawable -> if (drawable.id in remap.drawables) remap.drawable(drawable) else null },
			deformers = model.deformers.withCopies { deformer -> if (deformer.id in remap.deformers) remap.deformer(deformer) else null },
			// The children of a copied part are copied with it. Any other copy joins the part its original is in.
			parts = model.parts.flatMap { part ->
				if (part.id in remap.parts) listOf(part, remap.part(part)) else listOf(part.copy(children = withCopiedChildren(part.children)))
			},
			rootChildren = withCopiedChildren(model.rootChildren),
			glues = model.glues + model.glues.filter { it.meshA in remap.drawables && it.meshB in remap.drawables }.map { remap.glue(it).copy(id = null) },
			deformPaths = model.deformPaths + copies.filter { it.kind == "mesh" }.flatMap { copy ->
				model.deformPaths.filter { it.drawableId.raw == copy.id }.map { path ->
					path.copy(id = requireNotNull(copy.paths[path.id]) { "Pasted path ${path.id} has no ID" }, drawableId = DrawableId(copy.newId))
				}
			},
			vertexGroups = model.vertexGroups + model.vertexGroups.mapNotNull { group -> remap.drawables[group.drawableId]?.let { group.copy(drawableId = it) } },
			parameters = model.parameters.withCopies { parameter -> parameters[parameter.id]?.let { parameter.copy(id = it) } },
			parameterTree = withCopiedParameters(model.parameterTree),
		).withDerivedRenderRoot()
	}

	private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
	private fun JsonObject.floats(key: String): FloatArray = getValue(key).jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
	private fun JsonObject.ints(key: String): IntArray = getValue(key).jsonArray.map { it.jsonPrimitive.int }.toIntArray()
}
