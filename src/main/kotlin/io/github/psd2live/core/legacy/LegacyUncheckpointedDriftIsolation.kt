package io.github.psd2live.core.legacy

import io.github.psd2live.core.*
import io.github.psd2live.document.*
import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.*

/**
 * Isolates historical pre-solidification mesh-drift tolerance out of the modern solidified [RigEditOverlay] pipeline.
 *
 * Active ONLY for unsolidified legacy projects (`meshSeeds.isEmpty() && checkpointIndex < 0`). Every dropped or
 * partially stripped geometry/weight/path command is tagged with [SupersededEntryNote.dataLost] = `true` so
 * quality diagnostics and the open-time migration gateway surface it as an explicit `warning` (`validity`),
 * never silently masquerading data loss as `info`.
 */
internal object LegacyUncheckpointedDriftIsolation {

	fun recoverJournalEntry(
		model: PuppetModel,
		command: JsonObject,
		skins: PrimitiveSkins,
		failure: RuntimeException,
		index: Int,
		priorNotes: List<SupersededEntryNote>,
	): Pair<PuppetModel, SupersededEntryNote>? {
		val op = command["op"]?.jsonPrimitive?.contentOrNull ?: return null
		val detail = failure.message ?: failure.javaClass.simpleName
		return when (op) {
			"set" -> {
				if (failure.message?.contains("position deltas size mismatch") != true) return null
				val targetText = command["target"]?.jsonPrimitive?.contentOrNull ?: return null
				val ref = runCatching { RigAuthoringJournal.target(model, targetText) }.getOrNull() ?: return null
				if (ref.kind != RigTargetKind.ART_MESH) return null
				val deltas = (command["geometry"] as? JsonObject)?.get("positionDeltas") as? JsonArray ?: return null
				val drawable = model.findDrawable(ref.id) ?: return null
				val expected = drawable.mesh?.positions?.size ?: return null
				if (deltas.size == expected) return null
				val recovered = if ((command["channels"] as? JsonObject)?.isNotEmpty() == true) {
					RigAuthoringJournal.replay(model, JsonObject(command - "geometry"), skins)
				} else model
				recovered to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail, dataLost = true)
			}
			"copy" -> {
				if (failure.message?.contains("position deltas size mismatch") != true) return null
				val srcText = command["target"]?.jsonPrimitive?.contentOrNull ?: return null
				val dstText = command["destination"]?.jsonPrimitive?.contentOrNull ?: srcText
				val srcRef = runCatching { RigAuthoringJournal.target(model, srcText) }.getOrNull() ?: return null
				val dstRef = runCatching { RigAuthoringJournal.target(model, dstText) }.getOrNull() ?: return null
				if (srcRef.kind != RigTargetKind.ART_MESH || dstRef.kind != RigTargetKind.ART_MESH) return null
				val srcDrawable = model.findDrawable(srcRef.id) ?: return null
				val dstDrawable = model.findDrawable(dstRef.id) ?: return null
				val fromObj = command["from"] as? JsonObject ?: return null
				val fromCoord = LinkedHashMap<String, Float>(fromObj.size)
				for ((k, v) in fromObj) {
					val f = (v as? JsonPrimitive)?.floatOrNull ?: return null
					if (!f.isFinite()) return null
					fromCoord[k] = f
				}
				val srcSize = srcDrawable.geometryGrid?.let { findCellAtCoordinate(it, fromCoord) }?.form?.positionDeltas?.size ?: return null
				val dstExpected = dstDrawable.mesh?.positions?.size ?: return null
				if (srcSize == dstExpected) return null
				val rawChannels = command["channels"]
				val requestedChannels = when (rawChannels) {
					null, JsonNull -> null
					is JsonArray -> {
						val parsed = ArrayList<String>(rawChannels.size)
						for (el in rawChannels) {
							val text = (el as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
							parsed += text
						}
						parsed
					}
					else -> return null
				}
				val retainedChannels = retainedNonGeometryChannels(requestedChannels)
				val recovered = if (retainedChannels.isEmpty()) model else {
					val channelsOnly = JsonObject(command + ("channels" to JsonArray(retainedChannels.map(::JsonPrimitive))))
					RigAuthoringJournal.replay(model, channelsOnly, skins)
				}
				recovered to SupersededEntryNote(index, op, listOf(dstDrawable.id.raw), detail, dataLost = true)
			}
			"canvas_geometry" -> {
				if (command["mesh_baseline"] != null) return null
				if (command["kind"]?.jsonPrimitive?.contentOrNull in setOf("warp", "rotation")) return null
				val id = command["id"]?.jsonPrimitive?.contentOrNull ?: return null
				val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: return null
				val expected = drawable.mesh?.positions?.size ?: return null
				val actual = CanvasGeometryJournal.size(command) ?: return null
				if (actual == expected) return null
				model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail, dataLost = true)
			}
			VertexGroupJournal.PUT -> {
				val targetText = command["target"]?.jsonPrimitive?.contentOrNull ?: return null
				if (!targetText.startsWith("mesh:")) return null
				val id = targetText.removePrefix("mesh:")
				val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: return null
				val expected = drawable.mesh?.vertexCount ?: return null
				val actual = (command["weights"] as? JsonArray)?.size ?: return null
				if (actual == expected) return null
				model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail, dataLost = true)
			}
			DeformInfluenceJournal.OP_PUT -> {
				val id = command["mesh_id"]?.jsonPrimitive?.contentOrNull ?: return null
				val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: return null
				val expected = drawable.mesh?.vertexCount ?: return null
				val sparse = command["vertex_indices"] as? JsonArray
				val drifted = if (sparse == null || sparse.isEmpty()) {
					val actual = (command["weights"] as? JsonArray)?.size ?: return null
					actual != expected
				} else {
					sparse.any { it.jsonPrimitive.intOrNull?.let { idx -> idx !in 0 until expected } == true }
				}
				if (!drifted) return null
				model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail, dataLost = true)
			}
			DeformInfluenceJournal.SLICE_PUT -> {
				val id = command["mesh_id"]?.jsonPrimitive?.contentOrNull ?: return null
				val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: return null
				val mesh = drawable.mesh ?: return null
				val indices = command["indices"] as? JsonArray
				val uvs = command["uvs"] as? JsonArray
				val drifted = (indices != null && indices.any { it.jsonPrimitive.intOrNull?.let { idx -> idx !in 0 until mesh.vertexCount } == true }) ||
					(uvs != null && uvs.size != mesh.positions.size)
				if (!drifted) return null
				model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail, dataLost = true)
			}
			"path_put" -> {
				val id = command["drawable_id"]?.jsonPrimitive?.contentOrNull
					?: command["target"]?.jsonPrimitive?.contentOrNull?.removePrefix("mesh:")
					?: return null
				val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: return null
				if (drawable.mesh == null) return null
				val isTopologyFailure = failure is IndexOutOfBoundsException ||
					failure.message?.contains("mesh triangle", ignoreCase = true) == true
				if (!isTopologyFailure) return null
				model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail, dataLost = true)
			}
			"parameter_keys" -> {
				val targetText = command["target"]?.jsonPrimitive?.contentOrNull ?: return null
				val ref = runCatching { RigAuthoringJournal.target(model, targetText) }.getOrNull() ?: return null
				if (ref.kind != RigTargetKind.ART_MESH) return null
				val drawable = model.findDrawable(ref.id) ?: return null
				if (priorNotes.none { drawable.id.raw in it.targets }) return null
				model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail, dataLost = true)
			}
			else -> null
		}
	}

	fun replayLegacyKeyformSets(
		startModel: PuppetModel,
		edits: List<RigKeyformSetEdit>,
		allowLegacyDrift: Boolean,
		notesOut: MutableList<SupersededEntryNote>,
	): PuppetModel {
		var model = startModel
		for ((setIndex, set) in edits.withIndex()) {
			val deltas = set.geometry?.positionDeltas
			val drawable = if (allowLegacyDrift && set.target.kind == RigTargetKind.ART_MESH && deltas != null) {
				model.findDrawable(set.target.id)
			} else null
			val expected = drawable?.mesh?.positions?.size
			if (allowLegacyDrift && drawable != null && expected != null && deltas != null && deltas.size != expected) {
				if (set.channels != null) {
					model = applyKeyformSet(model, set.copy(geometry = null))
				}
				notesOut += SupersededEntryNote(
					setIndex,
					"keyform_set",
					listOf(drawable.id.raw),
					"Mesh ${set.target.id} position deltas size mismatch: expected $expected, got ${deltas.size}",
					dataLost = true,
				)
			} else {
				model = applyKeyformSet(model, set)
			}
		}
		return model
	}

	fun replayLegacyKeyformCopies(
		startModel: PuppetModel,
		edits: List<RigKeyformCopyEdit>,
		allowLegacyDrift: Boolean,
		notesOut: MutableList<SupersededEntryNote>,
	): PuppetModel {
		var model = startModel
		for ((copyIndex, copy) in edits.withIndex()) {
			val copyGeometry = copy.channels == null || copy.channels.any { it.equals("geometry", ignoreCase = true) }
			val srcDrawable = if (allowLegacyDrift && copyGeometry &&
				copy.sourceTarget.kind == RigTargetKind.ART_MESH &&
				copy.destinationTarget.kind == RigTargetKind.ART_MESH
			) {
				model.findDrawable(copy.sourceTarget.id)
			} else null
			val dstDrawable = if (srcDrawable != null) model.findDrawable(copy.destinationTarget.id) else null
			val srcSize = srcDrawable?.geometryGrid?.let { findCellAtCoordinate(it, copy.sourceCoordinate) }?.form?.positionDeltas?.size
			val dstExpected = dstDrawable?.mesh?.positions?.size
			if (allowLegacyDrift && dstDrawable != null && srcSize != null && dstExpected != null && srcSize != dstExpected) {
				val retained = retainedNonGeometryChannels(copy.channels)
				if (retained.isNotEmpty()) {
					model = applyKeyformCopy(model, copy.copy(channels = retained))
				}
				notesOut += SupersededEntryNote(
					copyIndex,
					"keyform_copy",
					listOf(dstDrawable.id.raw),
					"Mesh ${copy.destinationTarget.id} position deltas size mismatch: expected $dstExpected, got $srcSize",
					dataLost = true,
				)
			} else {
				model = applyKeyformCopy(model, copy)
			}
		}
		return model
	}

	fun retainedNonGeometryChannels(channels: List<String>?): List<String> =
		channels?.filterNot { it.equals("geometry", ignoreCase = true) }
			?: listOf("opacity", "draw_order", "multiply_color", "screen_color", "flip_x", "flip_y")
}
