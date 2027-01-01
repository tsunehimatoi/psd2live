/** Defers legacy parameter move/link edits targeting generator-owned parameters until after generation. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.core.RigIdConversion
import io.github.psd2live.core.RigStructureEdits
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.rig.edit.withParametersSyncedFromTree
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The edits of an old project that place or link a parameter one of its generators makes ([overlay]'s swings,
 * simulations and interior effects). The generators run after the other edits and put their parameters into a folder of
 * their own, so these edits wait for them.
 */
class LegacyPanelEdits(private val overlay: RigEditOverlay, private val lists: JsonObject, private val journal: List<JsonObject>) {
	private val generated: Set<String> = buildSet {
		for (entry in journal) {
			// An applied effect keeps its parameters without its generator.
			(entry["panel_after_generation"] as? JsonArray)?.forEach { add(it.jsonPrimitive.content) }
			if (RigIdConversion.isConversion(entry)) for (rename in RigIdConversion.renames(entry)) {
				if (rename.kind == "parameter" && remove(rename.from)) add(rename.to)
			}
			for (edit in edits(entry)) if (edit.field("kind") == "parameter" && edit.field("action") == "delete") remove(edit.field("id"))
		}
		overlay.swingEdits.forEach { addAll(it.parameterIds) }
		overlay.simEdits.forEach { addAll(it.outputParameters) }
		overlay.interiorEffects.forEach { addAll(it.parameterIds) }
	}

	fun waits(edit: JsonObject): Boolean = edit.field("kind") == "parameter" && edit.field("action") in setOf("move", "link") &&
		listOf("id", "partner_id", "before_id").any { edit.field(it) in generated }

	/** [model], with its generators' parameters in it, after these edits. */
	fun applyTo(model: PuppetModel): PuppetModel {
		// They run after the whole journal, so they have to name what its ID conversions made of their parameters.
		val listed = buildJsonObject {
			put("op", "structure")
			put("edits", JsonArray((lists["structure"] as? JsonArray).orEmpty()))
		}
		val waiting = RigIdConversion.forwarded(listOf(listed) + journal).flatMap(::edits).filter(::waits)
		return if (waiting.isEmpty()) model else RigStructureEdits.replay(model, waiting).withParametersSyncedFromTree()
	}

	private fun edits(entry: JsonObject): List<JsonObject> =
		if (entry.field("op") == "structure") entry.getValue("edits").jsonArray.map { it.jsonObject } else emptyList()

	private fun JsonObject.field(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull
}
