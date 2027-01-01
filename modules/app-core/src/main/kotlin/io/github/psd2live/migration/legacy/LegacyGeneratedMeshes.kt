/** Applies stored `meshSeeds` and `splitDrawableIds` so legacy projects retain original mesh topology and IDs. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigModelIdRemap
import io.github.psd2live.core.scene.TextureCoordinates
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The meshes an old project keeps for its layers, and their IDs.
 *
 * Old projects store the artwork and generate the rig from it on opening. So that later edits keep finding the vertices
 * and the meshes they were made on, they also store each layer's mesh (`meshSeeds`, `rig_mesh_seed` records) and its ID
 * (`splitDrawableIds`). Today's mesher may divide the same layer otherwise and number the meshes in another order.
 */
class LegacyGeneratedMeshes private constructor(private val meshes: Map<String, JsonObject>, private val ids: Map<String, String>) {
	val isEmpty: Boolean get() = meshes.isEmpty() && ids.isEmpty()

	/** Whether the project keeps the meshes its edits were made on, so that today's mesher cannot change them. */
	val keepsMeshes: Boolean get() = meshes.isNotEmpty()

	/** [rig], generated without deformers, with the meshes and IDs the project keeps. */
	fun applyTo(rig: BuiltRig, analysis: PipelineAnalysis): BuiltRig {
		val drawables = rig.puppet.drawables.map { drawable ->
			val stored = rig.layerIdByDrawableId[drawable.id.raw]?.let(meshes::get)?.get("mesh") as? JsonObject
			if (stored == null || drawable.parentDeformerId != null || drawable.geometryGrid != null) return@map drawable
			val uvs = TextureCoordinates(rig.puppet, drawable).toUvs(floats(stored, "canvas_uvs"))
			drawable.copy(mesh = DrawableMesh(floats(stored, "canvas_positions"), uvs, stored.getValue("triangles").jsonArray.map { it.jsonPrimitive.int }.toIntArray()))
		}
		return renamed(rig.copy(puppet = rig.puppet.copy(drawables = drawables)), analysis)
	}

	private fun renamed(rig: BuiltRig, analysis: PipelineAnalysis): BuiltRig {
		// A layer without an ID of its own in the project gets one that the others leave free.
		val assigned = RigBuilder.assignSplitDrawableIds(analysis, ids.mapValues { DrawableId(it.value) }).mapValues { it.value.raw }
		val names = rig.puppet.drawables.associate { it.id.raw to (rig.layerIdByDrawableId[it.id.raw]?.let(assigned::get) ?: it.id.raw) }
		if (names.all { it.key == it.value } || names.values.toSet().size != names.size) return rig
		fun <T> Map<String, T>.named() = mapKeys { names[it.key] ?: it.key }
		return rig.copy(
			puppet = RigModelIdRemap(drawables = names.filter { it.key != it.value }.entries.associate { DrawableId(it.key) to DrawableId(it.value) }).model(rig.puppet),
			layerIdByDrawableId = rig.layerIdByDrawableId.named(),
			pageByDrawableId = rig.pageByDrawableId.named(),
			sourceBoundsByDrawableId = rig.sourceBoundsByDrawableId.named(),
		)
	}

	private fun floats(stored: JsonObject, key: String): FloatArray = stored.getValue(key).jsonArray.map { it.jsonPrimitive.float }.toFloatArray()

	companion object {
		fun of(rigEdits: JsonObject, journal: List<JsonObject>): LegacyGeneratedMeshes {
			val meshes = LinkedHashMap((rigEdits["meshSeeds"] as? JsonObject).orEmpty().mapValues { it.value.jsonObject })
			for (record in journal) {
				if (record["op"]?.jsonPrimitive?.contentOrNull != "rig_mesh_seed") continue
				val mesh = record.getValue("mesh")
				if (mesh == JsonNull) meshes -= record.getValue("layer_id").jsonPrimitive.content
				else mesh.jsonObject.let { meshes[it.getValue("layer_id").jsonPrimitive.content] = it }
			}
			val pinned = (rigEdits["splitDrawableIds"] as? JsonObject).orEmpty()
			return LegacyGeneratedMeshes(meshes, (meshes.mapValues { it.value["id"] } + pinned)
				.mapNotNull { (layer, id) -> id?.jsonPrimitive?.contentOrNull?.let { layer to it } }.toMap())
		}
	}
}
