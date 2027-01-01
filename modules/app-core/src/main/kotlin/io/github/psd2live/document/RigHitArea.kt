/** Hit area data model, validation, JSON codec, and mesh-ID rewriting helpers. */
package io.github.psd2live.document

import kotlinx.serialization.json.*

/**
 * A hit area the user set up: a named region a runtime host hit-tests (Cubism's model3 `HitAreas`, the `.p2lrt`
 * `HITA` chunk), covering what its [meshes] draw. [id] is the area's own ID (`HitAreaHead`), [name] what a host asks
 * for (`Head`). Areas are tested in list order, the first one hit winning.
 */
data class RigHitArea(val id: String, val name: String, val meshes: List<String>) {
	init {
		require(RigHitAreaSpec.ID.matches(id)) { "Hit area ID $id must be 1-64 ASCII letters, digits or underscores and start with a letter" }
		require(name.isNotBlank() && name.length <= RigHitAreaSpec.MAX_NAME) { "Hit area name must be 1..${RigHitAreaSpec.MAX_NAME} characters" }
		require(meshes.isNotEmpty() && meshes.all { it.isNotBlank() }) { "Hit area $id needs at least one mesh" }
		require(meshes.distinct().size == meshes.size) { "Hit area $id names a mesh twice" }
	}
}


object RigHitAreaSpec {
	/** Cubism's ID alphabet, as parameter IDs use it. */
	val ID = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
	const val MAX_NAME = 64
	const val MAX_AREAS = 64

	/** Whether [areas] can be a document's: distinct IDs, at most [MAX_AREAS]. */
	fun problem(areas: List<RigHitArea>): String? = when {
		areas.size > MAX_AREAS -> "At most $MAX_AREAS hit areas"
		areas.map { it.id }.distinct().size != areas.size -> "Duplicate hit area IDs"
		else -> null
	}

	fun toJson(area: RigHitArea): JsonObject = buildJsonObject {
		put("id", area.id); put("name", area.name)
		putJsonArray("meshes") { area.meshes.forEach { add(JsonPrimitive(it)) } }
	}

	fun fromJson(json: JsonObject): RigHitArea = RigHitArea(
		json.getValue("id").jsonPrimitive.content, json.getValue("name").jsonPrimitive.content,
		json.getValue("meshes").jsonArray.map { it.jsonPrimitive.content })

	/**
	 * [areas] with each mesh of [replacements] replaced by the meshes it maps to, in place: an ID conversion (one new ID),
	 * a split (its pieces) or a deletion (none). An area left without meshes is dropped; a mesh reached twice is kept once.
	 */
	fun replaceMeshes(areas: List<RigHitArea>, replacements: Map<String, List<String>>): List<RigHitArea> =
		if (replacements.isEmpty() || areas.none { area -> area.meshes.any { it in replacements } }) areas
		else areas.mapNotNull { area ->
			area.meshes.flatMap { replacements[it] ?: listOf(it) }.distinct().takeIf { it.isNotEmpty() }?.let { area.copy(meshes = it) }
		}

	/** [replaceMeshes] for an ID conversion of meshes, [renames] from old to new ID. */
	fun renameMeshes(areas: List<RigHitArea>, renames: Map<String, String>): List<RigHitArea> =
		replaceMeshes(areas, renames.mapValues { listOf(it.value) })
}
