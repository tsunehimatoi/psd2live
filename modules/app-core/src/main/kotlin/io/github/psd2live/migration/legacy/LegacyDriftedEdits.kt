/** Filters out legacy per-vertex edits whose target meshes changed vertex count during regeneration. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.core.applyKeyformCopy
import io.github.psd2live.core.applyKeyformSet
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.document.RigKeyformCopyEdit
import io.github.psd2live.document.RigKeyformSetEdit
import io.github.psd2live.document.RigTargetKind
import io.github.psd2live.document.RigTargetRef
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Edits that hold a value for each vertex of a mesh that now has another number of vertices. Projects from before
 * checkpoints store neither the rig their edits were made on nor its meshes, and the generator has changed since. Old
 * releases left such an edit out, or its geometry, and opened the project without it.
 */
class LegacyDriftedEdits {
	/** What was left out, for the person who converts the project. */
	val skipped = ArrayList<String>()
	private val meshes = HashSet<String>()

	/** What of [entry] still applies to [model] after [failure]; null when it did not fail because its mesh has other vertices. */
	fun remaining(model: PuppetModel, entry: JsonObject, index: Int, failure: Exception): List<JsonObject>? {
		val op = entry.field("op") ?: return null
		val id = (entry.field(if (op == "copy") "destination" else "target") ?: entry.field("target"))?.let { target ->
			runCatching { SceneCommandApplier.target(model, target) }.getOrNull()?.takeIf { it.kind == RigTargetKind.ART_MESH }?.id
		} ?: entry.field("mesh_id") ?: entry.field("drawable_id") ?: entry.field("id")?.takeIf { op == "canvas_geometry" && entry.field("kind") !in setOf("warp", "rotation") }
		val mesh = meshOf(model, id ?: return null) ?: return null
		val otherCount = failure.message?.contains(MISMATCH) == true
		val rest = when (op) {
			"set" -> if (otherCount) listOfNotNull(JsonObject(entry - "geometry").takeIf { (entry["channels"] as? JsonObject)?.isNotEmpty() == true }) else return null
			"copy" -> if (otherCount) listOfNotNull(withoutGeometry((entry["channels"] as? JsonArray)?.map { it.jsonPrimitive.content })
				.takeIf { it.isNotEmpty() }?.let { JsonObject(entry + ("channels" to JsonArray(it.map(::JsonPrimitive)))) }) else return null
			else -> if (drifted(op, entry, mesh, failure) || op == "parameter_keys" && id in meshes) emptyList() else return null
		}
		skip(id, "journal entry #$index ($op)")
		return rest
	}

	private fun drifted(op: String, entry: JsonObject, mesh: DrawableMesh, failure: Exception): Boolean = when (op) {
		"canvas_geometry" -> ((entry["points"] as? JsonArray)?.size ?: entry["n"]?.jsonPrimitive?.intOrNull) != mesh.positions.size
		"vertex_group_put" -> (entry["weights"] as? JsonArray)?.size != mesh.vertexCount
		"influence_put" -> (entry["vertex_indices"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.any { it.jsonPrimitive.int !in 0 until mesh.vertexCount }
			?: ((entry["weights"] as? JsonArray)?.size != mesh.vertexCount)
		"surface_slice_put" -> (entry["indices"] as? JsonArray).orEmpty().any { it.jsonPrimitive.int !in 0 until mesh.vertexCount } ||
			(entry["uvs"] as? JsonArray)?.let { it.size != mesh.positions.size } == true
		// A path is tied to triangles rather than vertices.
		"path_put" -> failure is IndexOutOfBoundsException || failure.message?.contains("mesh triangle", ignoreCase = true) == true
		else -> false
	}

	fun apply(model: PuppetModel, edit: RigKeyformSetEdit): PuppetModel = withoutDrift(edit.target, { applyKeyformSet(model, edit) }) {
		if (edit.channels == null) model else applyKeyformSet(model, edit.copy(geometry = null))
	}

	fun apply(model: PuppetModel, edit: RigKeyformCopyEdit): PuppetModel = withoutDrift(edit.destinationTarget, { applyKeyformCopy(model, edit) }) {
		withoutGeometry(edit.channels).takeIf { it.isNotEmpty() }?.let { applyKeyformCopy(model, edit.copy(channels = it)) } ?: model
	}

	private fun withoutDrift(target: RigTargetRef, whole: () -> PuppetModel, rest: () -> PuppetModel): PuppetModel = try {
		whole()
	} catch (failure: IllegalArgumentException) {
		if (target.kind != RigTargetKind.ART_MESH || failure.message?.contains(MISMATCH) != true) throw failure
		skip(target.id, "a keyform")
		rest()
	}

	private fun skip(mesh: String, what: String) {
		meshes += mesh
		skipped += "$what of mesh $mesh, which now has other vertices"
	}

	private fun withoutGeometry(channels: List<String>?): List<String> = channels?.filterNot { it.equals("geometry", ignoreCase = true) }
		?: listOf("opacity", "draw_order", "multiply_color", "screen_color", "flip_x", "flip_y")

	private fun meshOf(model: PuppetModel, id: String): DrawableMesh? = model.drawables.firstOrNull { it.id.raw == id }?.mesh

	private fun JsonObject.field(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

	private companion object {
		const val MISMATCH = "position deltas size mismatch"
	}
}
