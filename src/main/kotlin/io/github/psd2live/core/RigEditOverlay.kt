package io.github.psd2live.core

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.algorithms.swing.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import io.github.psd2live.rig.edit.Pose
import io.github.psd2live.rig.edit.channelValueAt
import io.github.psd2live.rig.edit.geometryGridOf
import io.github.psd2live.rig.edit.withChannelKeyCaptured
import io.github.psd2live.rig.edit.withChannelKeyRemovedAt
import io.github.psd2live.rig.edit.withGeometryKeyRemoved
import io.github.psd2live.rig.edit.withParameterCreated
import io.github.psd2live.rig.edit.withParameterDeleted
import io.github.psd2live.rig.edit.withParameterRange
import io.github.psd2live.rig.edit.withParametersSyncedFromTree
import io.github.psd2live.rig.model.MeshDeltaInterpolator
import io.github.psd2live.rig.model.RotationPivotInterpolator
import io.github.psd2live.rig.model.WarpLatticeInterpolator
import io.github.psd2live.rig.model.axisIndexOf
import io.github.psd2live.rig.model.keyIndexAt
import io.github.psd2live.rig.model.withAxisCollapsed
import io.github.psd2live.rig.model.withAxisSeeded
import io.github.psd2live.rig.model.withFormCaptured
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyableTarget
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformOwner
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.edit.blendParametersIn
import io.github.psd2live.rig.edit.gridCoordinateOf
import io.github.psd2live.rig.edit.removeBlendBinding
import io.github.psd2live.rig.edit.removeBlendKey
import io.github.psd2live.rig.edit.withBlendShapeCaptured
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.channelGridsOf
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.core.legacy.RigGenerationJournal
import io.github.psd2live.core.legacy.RigGenerationFrames
import io.github.psd2live.core.legacy.RigGenerationScaffold
import io.github.psd2live.core.legacy.RigMeshActivation
import io.github.psd2live.core.legacy.SupersededEntryNote
import io.github.psd2live.core.legacy.StubTolerance
import io.github.psd2live.core.legacy.ReplayCheckpoints

import io.github.psd2live.document.*
import io.github.psd2live.core.interior.*
import java.util.Collections
import java.util.WeakHashMap

fun RigParameterEdit.asParameter(): Parameter = Parameter(ParameterId(id), name.trim(), min, max, default, kind, repeat)

fun RigTargetRef.asKeyformOwner(): KeyformOwner = when (kind) {
	RigTargetKind.ART_MESH -> KeyformOwner.Drawable(DrawableId(id))
	RigTargetKind.WARP_DEFORMER, RigTargetKind.ROTATION_DEFORMER -> KeyformOwner.Deformer(DeformerId(id))
	RigTargetKind.PART -> KeyformOwner.Part(PartId(id))
	RigTargetKind.GLUE -> KeyformOwner.Glue(DrawableId(id), DrawableId(secondaryId ?: id), glueId)
}

internal class ReplayState(val model: PuppetModel, val notes: List<SupersededEntryNote>)

internal class AuthoredReplay(val model: PuppetModel, val notes: List<SupersededEntryNote>)


private val idRenamesCache = Collections.synchronizedMap(WeakHashMap<RigEditOverlay, RigIdConversion.Renames>())
private val deferredPanelIdsCache = Collections.synchronizedMap(WeakHashMap<RigEditOverlay, Set<String>>())
private val stubToleranceCache = Collections.synchronizedMap(WeakHashMap<RigEditOverlay, java.util.IdentityHashMap<JsonObject, Set<String>>>())

internal val RigEditOverlay.idRenames: RigIdConversion.Renames get() = idRenamesCache[this] ?: RigIdConversion.renames(authoringJournal).also { idRenamesCache[this] = it }
private val RigEditOverlay.generatedIds: Set<String> get() = swingEdits.flatMap { it.parameterIds }.toSet() + simEdits.flatMap { it.outputParameters } + interiorEffects.flatMap { it.parameterIds }
private val RigEditOverlay.deferredPanelIds: Set<String> get() = deferredPanelIdsCache[this] ?: buildSet {
	val retained = LinkedHashSet<String>()
	for (command in authoringJournal) {
		(command[RigEditOverlay.PANEL_AFTER_GENERATION] as? kotlinx.serialization.json.JsonArray)?.forEach { retained += it.jsonPrimitive.content }
		if (RigIdConversion.isConversion(command)) for (rename in RigIdConversion.renames(command))
			if (rename.kind == "parameter" && retained.remove(rename.from)) retained += rename.to
		if (command["op"]?.jsonPrimitive?.contentOrNull == "structure") {
			for (entry in (command["edits"] as? kotlinx.serialization.json.JsonArray).orEmpty()) {
				val edit = entry.jsonObject
				if (edit["kind"]?.jsonPrimitive?.contentOrNull == "parameter" && edit["action"]?.jsonPrimitive?.contentOrNull == "delete") {
					retained -= edit.getValue("id").jsonPrimitive.content
				}
			}
		}
	}
	addAll(generatedIds + retained)
}.also { deferredPanelIdsCache[this] = it }

private val RigEditOverlay.stubTolerance: java.util.IdentityHashMap<JsonObject, Set<String>> get() =
	stubToleranceCache[this] ?: StubTolerance.of(authoringJournal).also { stubToleranceCache[this] = it }

fun RigEditOverlay.applyTo(base: PuppetModel, skins: PrimitiveSkins = PrimitiveSkins.None): PuppetModel = replay(base, authoredOnly = false, skins).model
internal fun RigEditOverlay.applyToReporting(base: PuppetModel, skins: PrimitiveSkins = PrimitiveSkins.None): GeneratedOverrides.Outcome = replay(base, authoredOnly = false, skins)
fun RigEditOverlay.authored(base: PuppetModel, skins: PrimitiveSkins = PrimitiveSkins.None): PuppetModel = replay(base, authoredOnly = true, skins).model
fun RigEditOverlay.authored(rig: BuiltRig): PuppetModel = authored(rig.puppet, rig.primitiveSkins)
private fun RigEditOverlay.replay(base: PuppetModel, authoredOnly: Boolean, skins: PrimitiveSkins): GeneratedOverrides.Outcome {
	val authored = replayAuthored(base, skins)
	if (authoredOnly) return GeneratedOverrides.Outcome(authored.model, emptyList(), authored.notes)
	return finish(authored.model, authored.notes)
}
private fun RigEditOverlay.replayEntry(state: ReplayState, command: JsonObject, skins: PrimitiveSkins): ReplayState {
	val model = state.model
	return try {
		ReplayState(when (command["op"]?.jsonPrimitive?.contentOrNull) {
			"structure" -> RigStructureEdits.replay(model, command.getValue("edits").jsonArray.map { it.jsonObject }.filterNot(::generatedPanelEdit))
			GeneratedOverrides.OP -> model
			else -> RigAuthoringJournal.replay(model, command, skins)
		}, state.notes)
	} catch (failure: java.util.concurrent.CancellationException) { throw failure } catch (failure: RuntimeException) {
		val index = authoringJournal.indexOfFirst { it === command }.coerceAtLeast(0)
		val stubs = stubTolerance[command]
		if (stubs != null && StubTolerance.onlyStubs(model, command, stubs)) {
			return ReplayState(model, state.notes + SupersededEntryNote(index,
				command["op"]?.jsonPrimitive?.contentOrNull.orEmpty(), StubTolerance.targets(model, command, stubs).sorted(),
				failure.message ?: failure.javaClass.simpleName))
		}
		if (checkpointIndex < 0) {
			recoverUncheckpointedMeshDrift(model, command, skins, failure, index, state.notes)?.let { (recovered, note) ->
				return ReplayState(recovered, state.notes + note)
			}
		}
		throw failure
	}
}

/**
 * Recovers an uncheckpointed historical mesh-vertex edit (`set`, `copy`, `canvas_geometry`, or `vertex_group_put`)
 * whose recorded vertex count no longer matches a freshly regenerated base mesh (for example when opening an older
 * archive after a mesher upgrade). Preserves any non-geometry channels on `set`/`copy` and records a
 * [SupersededEntryNote] instead of failing project open. Returns null for any non-topology failure so invalid edits
 * and explicit `mesh_baseline` guards still fail strictly.
 */
private fun recoverUncheckpointedMeshDrift(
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
			val deltas = (command["geometry"] as? JsonObject)?.get("positionDeltas") as? kotlinx.serialization.json.JsonArray ?: return null
			val drawable = model.findDrawable(ref.id) ?: return null
			val expected = drawable.mesh?.positions?.size ?: return null
			if (deltas.size == expected) return null
			val recovered = if ((command["channels"] as? JsonObject)?.isNotEmpty() == true) {
				RigAuthoringJournal.replay(model, JsonObject(command - "geometry"), skins)
			} else model
			recovered to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail)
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
			val fromCoord = (command["from"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.float } ?: return null
			val srcSize = srcDrawable.geometryGrid?.let { findCellAtCoordinate(it, fromCoord) }?.form?.positionDeltas?.size ?: return null
			val dstExpected = dstDrawable.mesh?.positions?.size ?: return null
			if (srcSize == dstExpected) return null
			val requestedChannels = (command["channels"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }
			val retainedChannels = retainedNonGeometryChannels(requestedChannels)
			val recovered = if (retainedChannels.isEmpty()) model else {
				val channelsOnly = JsonObject(command + ("channels" to kotlinx.serialization.json.JsonArray(retainedChannels.map { kotlinx.serialization.json.JsonPrimitive(it) })))
				RigAuthoringJournal.replay(model, channelsOnly, skins)
			}
			recovered to SupersededEntryNote(index, op, listOf(dstDrawable.id.raw), detail)
		}
		"canvas_geometry" -> {
			if (command["mesh_baseline"] != null) return null
			if (command["kind"]?.jsonPrimitive?.contentOrNull in setOf("warp", "rotation")) return null
			val id = command["id"]?.jsonPrimitive?.contentOrNull ?: return null
			val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: return null
			val expected = drawable.mesh?.positions?.size ?: return null
			val actual = CanvasGeometryJournal.size(command) ?: return null
			if (actual == expected) return null
			model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail)
		}
		VertexGroupJournal.PUT -> {
			val targetText = command["target"]?.jsonPrimitive?.contentOrNull ?: return null
			if (!targetText.startsWith("mesh:")) return null
			val id = targetText.removePrefix("mesh:")
			val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: return null
			val expected = drawable.mesh?.vertexCount ?: return null
			val actual = (command["weights"] as? kotlinx.serialization.json.JsonArray)?.size ?: return null
			if (actual == expected) return null
			model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail)
		}
		DeformInfluenceJournal.OP_PUT -> {
			val id = command["mesh_id"]?.jsonPrimitive?.contentOrNull ?: return null
			val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: return null
			val expected = drawable.mesh?.vertexCount ?: return null
			val sparse = command["vertex_indices"] as? kotlinx.serialization.json.JsonArray
			val drifted = if (sparse == null || sparse.isEmpty()) {
				val actual = (command["weights"] as? kotlinx.serialization.json.JsonArray)?.size ?: return null
				actual != expected
			} else {
				sparse.any { it.jsonPrimitive.intOrNull?.let { idx -> idx !in 0 until expected } == true }
			}
			if (!drifted) return null
			model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail)
		}
		DeformInfluenceJournal.SLICE_PUT -> {
			val id = command["mesh_id"]?.jsonPrimitive?.contentOrNull ?: return null
			val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: return null
			val mesh = drawable.mesh ?: return null
			val indices = command["indices"] as? kotlinx.serialization.json.JsonArray
			val uvs = command["uvs"] as? kotlinx.serialization.json.JsonArray
			val drifted = (indices != null && indices.any { it.jsonPrimitive.intOrNull?.let { idx -> idx !in 0 until mesh.vertexCount } == true }) ||
				(uvs != null && uvs.size != mesh.positions.size)
			if (!drifted) return null
			model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail)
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
			model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail)
		}
		"parameter_keys" -> {
			val targetText = command["target"]?.jsonPrimitive?.contentOrNull ?: return null
			val ref = runCatching { RigAuthoringJournal.target(model, targetText) }.getOrNull() ?: return null
			if (ref.kind != RigTargetKind.ART_MESH) return null
			val drawable = model.findDrawable(ref.id) ?: return null
			if (priorNotes.none { drawable.id.raw in it.targets }) return null
			model to SupersededEntryNote(index, op, listOf(drawable.id.raw), detail)
		}
		else -> null
	}
}

private fun retainedNonGeometryChannels(channels: List<String>?): List<String> =
	channels?.filterNot { it.equals("geometry", ignoreCase = true) }
		?: listOf("opacity", "draw_order", "multiply_color", "screen_color", "flip_x", "flip_y")
internal fun RigEditOverlay.generatedPanelEdit(edit: JsonObject): Boolean =
	edit["kind"]?.jsonPrimitive?.contentOrNull == "parameter" &&
		edit["action"]?.jsonPrimitive?.contentOrNull in setOf("move", "link") &&
		listOf("id", "partner_id", "before_id").any { field -> edit[field]?.jsonPrimitive?.contentOrNull in deferredPanelIds }

internal fun RigEditOverlay.replayAuthored(base: PuppetModel, skins: PrimitiveSkins = PrimitiveSkins.None): AuthoredReplay {
		// From the last checkpoint: its stored rig, bound to the base's atlas, then the entries after it.
		if (checkpointIndex >= 0) {
			val record = authoringJournal[checkpointIndex]
			val start = RigCheckpoint.authoredOn(record, base)
			val notes = RigCheckpoint.decode(record).authored.rig.supersededEntryNotes
			// At most [CHECKPOINT_INTERVAL] entries and the edit's own follow a checkpoint: they replay in full.
			var state = ReplayState(start, notes)
			for (command in afterCheckpoint) state = replayEntry(state, command, skins)
			return AuthoredReplay(state.model, state.notes)
		}
		// A journal without a checkpoint: one older builds wrote, or a new document's before its first edit checkpoints it.
		val earlyStructureEdits = structureEdits.filterNot(::generatedPanelEdit)
		// Everything the legacy stage reads, and what decides how the journal's structure edits split.
		val legacy = ReplayCheckpoints.Legacy(listOf(deletedParameterIds, parameterEdits, warpEdits, structureEdits,
			keyformSetEdits, keyformCopyEdits, keyformDeleteEdits, deferredPanelIds, io.github.psd2live.i18n.I18n.currentLanguage.tag, skins))
		// The notes ride in the checkpointed state, so a replay resumed from a checkpoint still reports every entry.
		val replayed = ReplayCheckpoints.replay(base, legacy, authoringJournal, start = {
			var model = base
			// 1. Delete removed parameters
			for (id in deletedParameterIds.sorted()) model = model.withParameterDeleted(ParameterId(id))
			// 2. Replay parameter creations and range/name updates
			for (edit in parameterEdits) {
				val id = ParameterId(edit.id)
				if (model.parameters.none { it.id == id }) {
					model = model.withParameterCreated(id, edit.name, edit.kind)
				}
				model = model.withParameterRange(id, edit.min, edit.default, edit.max)
				val desired = edit.asParameter()
				model = model.copy(parameters = model.parameters.map { current -> if (current.id == id) desired else current })
			}
			val journalWarpIds = structureEdits.filter { it["action"]?.jsonPrimitive?.contentOrNull == "create_warp" }.map { it.getValue("id").jsonPrimitive.content }.toSet()
			for (warp in warpEdits) if (warp.id !in journalWarpIds) model = warp.applyTo(model)
			model = RigStructureEdits.replay(model, earlyStructureEdits)
			val legacyNotes = ArrayList<SupersededEntryNote>()
			// 3. Apply keyform sets
			for ((setIndex, set) in keyformSetEdits.withIndex()) {
				val deltas = set.geometry?.positionDeltas
				val drawable = if (set.target.kind == RigTargetKind.ART_MESH && deltas != null) model.findDrawable(set.target.id) else null
				val expected = drawable?.mesh?.positions?.size
				if (drawable != null && expected != null && deltas != null && deltas.size != expected) {
					if (set.channels != null) {
						model = applyKeyformSet(model, set.copy(geometry = null))
					}
					legacyNotes += SupersededEntryNote(
						setIndex,
						"keyform_set",
						listOf(drawable.id.raw),
						"Mesh ${set.target.id} position deltas size mismatch: expected $expected, got ${deltas.size}",
					)
				} else {
					model = applyKeyformSet(model, set)
				}
			}
			// 4. Apply keyform copies
			for ((copyIndex, copy) in keyformCopyEdits.withIndex()) {
				val copyGeometry = copy.channels == null || copy.channels.any { it.equals("geometry", ignoreCase = true) }
				val srcDrawable = if (copyGeometry && copy.sourceTarget.kind == RigTargetKind.ART_MESH && copy.destinationTarget.kind == RigTargetKind.ART_MESH) {
					model.findDrawable(copy.sourceTarget.id)
				} else null
				val dstDrawable = if (srcDrawable != null) model.findDrawable(copy.destinationTarget.id) else null
				val srcSize = srcDrawable?.geometryGrid?.let { findCellAtCoordinate(it, copy.sourceCoordinate) }?.form?.positionDeltas?.size
				val dstExpected = dstDrawable?.mesh?.positions?.size
				if (dstDrawable != null && srcSize != null && dstExpected != null && srcSize != dstExpected) {
					val retained = retainedNonGeometryChannels(copy.channels)
					if (retained.isNotEmpty()) {
						model = applyKeyformCopy(model, copy.copy(channels = retained))
					}
					legacyNotes += SupersededEntryNote(
						copyIndex,
						"keyform_copy",
						listOf(dstDrawable.id.raw),
						"Mesh ${copy.destinationTarget.id} position deltas size mismatch: expected $dstExpected, got $srcSize",
					)
				} else {
					model = applyKeyformCopy(model, copy)
				}
			}
			// 5. Apply keyform deletions
			for (delete in keyformDeleteEdits) {
				model = applyKeyformDelete(model, delete)
			}
			ReplayState(model, legacyNotes)
		}) { state, command -> replayEntry(state, command, skins) }
		return AuthoredReplay(replayed.model, replayed.notes)
	}

internal fun RigEditOverlay.authoredFromCheckpoint(): Pair<AuthoredRig, String>? {
		if (checkpointIndex < 0) return null
		val after = afterCheckpoint
		if (after.any { it["op"]?.jsonPrimitive?.contentOrNull == ArtPrimitiveJournal.OP }) return null
		val stored = RigCheckpoint.decode(authoringJournal[checkpointIndex])
		var model = stored.authored.rig.puppet
		// A mesh created on artwork added after the checkpoint (an import a generation migration materializes)
		// samples a tile the stored atlas lacks; only the full build has it.
		val tiles = model.atlas.tiles.mapNotNullTo(HashSet()) { tile -> tile.source?.let { it.sourceId.raw to it.layerKey } }
		if (after.any { it["op"]?.jsonPrimitive?.contentOrNull == RasterMeshCreation.OP &&
				(it["source_id"]?.jsonPrimitive?.contentOrNull to it["source"]?.jsonPrimitive?.contentOrNull) !in tiles }) return null
		var notes = stored.authored.rig.supersededEntryNotes
		for (command in after) replayEntry(ReplayState(model, notes), command, PrimitiveSkins.None).let { model = it.model; notes = it.notes }
		return AuthoredRig(stored.authored.rig.copy(puppet = model, supersededEntryNotes = notes), stored.authored.visibilityTargets)
			.withJournalMeshes(after) to stored.bindingKey
	}

internal fun RigEditOverlay.extends(previous: RigEditOverlay): Boolean {
		if (previous === this) return true
		val journal = authoringJournal
		val before = previous.authoringJournal
		if (journal.size < before.size || (0 until before.size).any { journal[it] !== before[it] && journal[it] != before[it] }) return false
		if ((previous.checkpointIndex < 0 && !sameLegacyStage(previous)) || deferredPanelIds != previous.deferredPanelIds) return false
		return (before.size until journal.size).none { journal[it]["op"]?.jsonPrimitive?.contentOrNull in setOf(ArtPrimitiveJournal.OP, RigCheckpoint.OP) }
	}

internal fun RigEditOverlay.appendedTo(previous: RigEditOverlay, authored: AuthoredRig): AuthoredRig? {
		if (previous === this) return authored
		if (!extends(previous)) return null
		val added = authoringJournal.subList(previous.authoringJournal.size, authoringJournal.size)
		var model = authored.rig.puppet
		for (command in added) model = when (command["op"]?.jsonPrimitive?.contentOrNull) {
			"structure" -> RigStructureEdits.replay(model, command.getValue("edits").jsonArray.map { it.jsonObject }.filterNot(::generatedPanelEdit))
			GeneratedOverrides.OP -> model
			else -> RigAuthoringJournal.replay(model, command)
		}
		return AuthoredRig(authored.rig.copy(puppet = model), authored.visibilityTargets).withJournalMeshes(added)
	}

internal fun RigEditOverlay.finish(authored: PuppetModel, notes: List<SupersededEntryNote> = emptyList()): GeneratedOverrides.Outcome {
		// Generated axes exist only now: their panel placement and links replay afterwards, including moves of
		// another parameter relative to them.
		// They replay after the whole journal, so they name what its ID conversions after them made of their objects.
		val forwarded = RigIdConversion.forwarded(authoringJournal)
		val generatedPanelEdits = structureEdits.filter(::generatedPanelEdit).let { edits ->
			if (edits.isEmpty() || forwarded === authoringJournal) edits
			else RigIdConversion.forwarded(listOf(kotlinx.serialization.json.buildJsonObject {
				put("op", kotlinx.serialization.json.JsonPrimitive("structure")); put("edits", kotlinx.serialization.json.JsonArray(edits))
			}) + authoringJournal).first().getValue("edits").jsonArray.map { it.jsonObject }
		}
		val deferredJournalEdits = mutableListOf<kotlinx.serialization.json.JsonObject>()
		for (command in forwarded) if (command["op"]?.jsonPrimitive?.contentOrNull == "structure")
			deferredJournalEdits += command.getValue("edits").jsonArray.map { it.jsonObject }.filter(::generatedPanelEdit)
		var model = authored
		// Swings and simulations write their keyforms onto the replayed rig, in the document graph's order.
		model = DocumentGenerators.generate(model, this)
		// Edits of generated keyforms merge with what the generators produce now.
		val overrides = if (authoringJournal.none(GeneratedOverrides::isOverride)) GeneratedOverrides.Outcome(model, emptyList())
			else GeneratedOverrides.applyAll(model, forwarded, ArtPrimitiveJournal.replacementDrawables(this).keys)
		model = DeformInfluenceJournal.liftAllLegacyGlues(overrides.model)
		return GeneratedOverrides.Outcome(RigStructureEdits.replay(model, generatedPanelEdits + deferredJournalEdits).withParametersSyncedFromTree(), overrides.issues, notes)
	}

internal fun BuiltRig.withRigEdits(overlay: RigEditOverlay, layerVisibility: Map<String, Boolean> = emptyMap(),
                                 drawOrderOverrides: Map<String, Float> = emptyMap(),
                                 seeThrough: SeeThroughLayers.Settings = SeeThroughLayers.Settings.OFF): BuiltRig {
	if (overlay == RigEditOverlay.Empty) return withDrawOrderOverrides(drawOrderOverrides).withSeeThrough(seeThrough)
	return authoredRig(overlay).finished(overlay, layerVisibility, drawOrderOverrides, seeThrough)
}

/**
 * A rig with [RigEditOverlay.replayAuthored] applied: [rig]'s puppet is the authored state, its maps already name the
 * meshes the journal creates, and [visibilityTargets] are those meshes, in journal order, with the source layer whose
 * visibility the finished rig applies to them. The materialized state a revision stores (see the materialized rig design).
 */
internal data class AuthoredRig(val rig: BuiltRig, val visibilityTargets: List<Pair<String, String>>)

/** This base rig with [overlay]'s legacy edits and journal replayed, before any generator writes its keyforms. */
internal fun BuiltRig.authoredRig(overlay: RigEditOverlay): AuthoredRig {
	if (overlay == RigEditOverlay.Empty) return AuthoredRig(this, emptyList())
	val replayed = overlay.replayAuthored(puppet, primitiveSkins)
	// After a checkpoint its rig's maps hold every mesh up to it; the base's would miss what it stores.
	val start = if (overlay.checkpointIndex < 0) AuthoredRig(this, emptyList()) else
		RigCheckpoint.decode(overlay.authoringJournal[overlay.checkpointIndex]).authored.reboundTo(puppet.atlas, puppet.sources)
			// What the bangs cover is the base's: a checkpoint stored before it was recorded has none.
			.let { it.copy(rig = it.rig.copy(primitiveSkins = primitiveSkins, seeThrough = seeThrough ?: it.rig.seeThrough)) }
	return AuthoredRig(start.rig.copy(puppet = replayed.model, supersededEntryNotes = replayed.notes), start.visibilityTargets)
		.withJournalMeshes(overlay.afterCheckpoint)
}

/** [commands] - journal entries [rig]'s puppet already holds - recorded in the maps: the meshes they create, split or rebuild. */
internal fun AuthoredRig.withJournalMeshes(commands: List<JsonObject>): AuthoredRig {
	val model = rig.puppet
	val bounds = rig.sourceBoundsByDrawableId.toMutableMap()
	val layers = rig.layerIdByDrawableId.toMutableMap()
	val pages = rig.pageByDrawableId.toMutableMap()
	val copied = rig.copiedDrawableIds.toMutableSet()
	val visible = visibilityTargets.toMutableList()
	for (command in commands) {
		val op = command["op"]?.jsonPrimitive?.contentOrNull
		if (op == LayerDeletionJournal.OP) {
			for (id in LayerDeletionJournal.meshes(command)) {
				layers -= id; bounds -= id; pages -= id; copied -= id
				visible.removeAll { it.first == id }
			}
			continue
		}
		// A pasted mesh shows its original's layer without becoming that layer's mesh; a converted one keeps its layer
		// under the new ID.
		if (op == RigObjectPaste.OP) {
			for (copy in RigObjectPaste.copies(command)) if (copy.kind == "mesh") {
				copied += copy.newId
				layers[copy.id]?.let { layers[copy.newId] = it; visible += copy.newId to it }
				bounds[copy.id]?.let { bounds[copy.newId] = it }
				pages[copy.id]?.let { pages[copy.newId] = it }
			}
			continue
		}
		if (op == RigIdConversion.OP) {
			for (rename in RigIdConversion.renames(command)) if (rename.kind == "mesh") {
				layers.remove(rename.from)?.let { layers[rename.to] = it }
				if (copied.remove(rename.from)) copied += rename.to
				bounds.remove(rename.from)?.let { bounds[rename.to] = it }
				pages.remove(rename.from)?.let { pages[rename.to] = it }
				visible.replaceAll { if (it.first == rename.from) rename.to to it.second else it }
			}
			continue
		}
		if (op == SourcePartitionJournal.OP) {
			for (piece in SourcePartitionJournal.pieces(command)) {
				val id = piece.getValue("id").jsonPrimitive.content
				val drawable = model.drawables.singleOrNull { it.id.raw == id } ?: continue
				layers[id] = piece.getValue("layer_id").jsonPrimitive.content
				visible += id to layers.getValue(id)
				pages[id] = drawable.texturePage
				val canvas = piece.getValue("texture_canvas").jsonArray.map { it.jsonPrimitive.float }
				val xs = canvas.indices.step(2).map { canvas[it] }; val ys = canvas.indices.step(2).map { canvas[it + 1] }
				bounds[id] = Bounds(xs.min(), ys.min(), xs.max(), ys.max())
			}
			continue
		}
		if (op == ArtPrimitiveJournal.OP) {
			for (id in command.getValue("supersedes").jsonArray.map { it.jsonPrimitive.content }) {
				layers -= id; bounds -= id; pages -= id
			}
			for (primitive in ArtPrimitiveJournal.primitives(command)) {
				val id = primitive.getValue("id").jsonPrimitive.content
				val texturePage = model.drawables.singleOrNull { it.id.raw == id }?.texturePage
					?: model.surfaceSlices.singleOrNull { it.id.raw == id }?.texturePage
					?: continue
				layers[id] = primitive.getValue("layer_id").jsonPrimitive.content
				visible += id to layers.getValue(id)
				pages[id] = texturePage
				val edges = primitive.getValue("neutral_bounds").jsonArray.map { it.jsonPrimitive.float }
				require(edges.size == 4 && edges.all(Float::isFinite) && edges[2] >= edges[0] && edges[3] >= edges[1]) {
					"Invalid art primitive neutral bounds"
				}
				bounds[id] = Bounds(edges[0], edges[1], edges[2], edges[3])
			}
			continue
		}
		if (op != RasterMeshJournal.OP && op != RasterMeshCreation.OP && op != RigMeshActivation.OP) continue
		val id = command.getValue("id").jsonPrimitive.content
		if ((op == RasterMeshCreation.OP || op == RigMeshActivation.OP) && model.drawables.any { it.id.raw == id }) {
			layers[id] = command.getValue("layer_id").jsonPrimitive.content
			pages[id] = model.drawables.single { it.id.raw == id }.texturePage
		}
		val value = command["neutral_bounds"]?.jsonArray ?: continue
		val numbers = value.map { it.jsonPrimitive.content.toFloat() }
		require(numbers.size == 4 && numbers.all(Float::isFinite) && numbers[2] >= numbers[0] && numbers[3] >= numbers[1]) {
			"Invalid rebuilt mesh neutral bounds"
		}
		if (model.drawables.any { it.id.raw == id }) bounds[id] = Bounds(numbers[0], numbers[1], numbers[2], numbers[3])
	}
	return AuthoredRig(rig.copy(sourceBoundsByDrawableId = bounds, layerIdByDrawableId = layers, pageByDrawableId = pages,
		copiedDrawableIds = copied), visible)
}

/**
 * The finished rig: [overlay]'s generators, overrides and deferred panel edits on the authored state, then layer
 * visibility and draw orders, then the copies over the bangs [seeThrough] asks for, made from all of that.
 */
internal fun AuthoredRig.finished(overlay: RigEditOverlay, layerVisibility: Map<String, Boolean> = emptyMap(),
                                  drawOrderOverrides: Map<String, Float> = emptyMap(),
                                  seeThrough: SeeThroughLayers.Settings = SeeThroughLayers.Settings.OFF): BuiltRig {
	// Without edits the base is the rig: no generator runs (as [withRigEdits] has it).
	if (overlay == RigEditOverlay.Empty) return rig.withDrawOrderOverrides(drawOrderOverrides).withSeeThrough(seeThrough)
	val standalone = overlay.skeleton?.takeIf { it.enabled && overlay.modifierStack == null &&
        rig.skeletonInput == null && it.attachment !is BoneAttachment.SemanticSlot && it.attachment.available(rig.puppet) &&
        SkeletonRig.jointBones(it).none { bone -> rig.puppet.parameters.any { p -> p.id.raw == bone.parameterId } }
    }
    val binding = standalone?.let { SkeletonBindingInput.standalone(it, rig.puppet) }
    var virtual = rig.authoredVirtualBones
    val input = if (binding == null) rig.puppet else SkeletonRig.apply(rig.puppet, binding.spec, binding.frame,
        lockedTopology = SkeletonCanvasSkin.lockedTopology(rig.puppet, overlay, emptySet())) { folded ->
            virtual = folded.map { io.github.psd2live.rig.model.RigIrMapper.deformerToIr(it) as io.github.psd2live.format.model.Deformer.Rotation }
        }
    val outcome = overlay.finish(input, rig.supersededEntryNotes)
	var model = outcome.model
	for ((id, layer) in visibilityTargets) {
		val visible = layerVisibility[layer] ?: continue
		model = model.copy(
			drawables = model.drawables.map { if (it.id.raw == id) it.copy(isVisible = visible) else it },
			surfaceSlices = model.surfaceSlices.map { if (it.id.raw == id) it.copy(isVisible = visible) else it },
		)
	}
	model = ArtPrimitiveJournal.pruneAtlas(model, overlay)
	model = DepthSplit.alignFrontParents(model, overlay)
	// The base found the brows and bangs under the generators' IDs; the journal's conversions may have renamed them.
	val renamed = overlay.idRenames.of("mesh")
	val candidates = if (renamed.isEmpty()) rig.seeThrough else rig.seeThrough?.map { candidate ->
		candidate.copy(original = renamed[candidate.original] ?: candidate.original, bangs = candidate.bangs.map { renamed[it] ?: it })
	}
	return rig.copy(puppet = model, authoredVirtualBones = virtual, skeletonInput = binding ?: rig.skeletonInput, overrideIssues = outcome.issues, supersededEntryNotes = outcome.notes, seeThrough = candidates)
		.withDrawOrderOverrides(drawOrderOverrides).withSeeThrough(seeThrough)
}

/**
 * The channel a journal entry names, in any case, camel or snake (`drawOrder`, `draw_order`, `DRAW_ORDER`); null for
 * `geometry`. Every reader of a channel name goes through this, so a check and the edit it guards agree on the name.
 */
internal fun keyformChannelOf(name: String): FormChannel? {
    if (name.equals("geometry", ignoreCase = true)) return null
    val canonical = when (name.lowercase()) {
        "draworder" -> "DRAW_ORDER"
        "multiplycolor" -> "MULTIPLY_COLOR"
        "screencolor" -> "SCREEN_COLOR"
        "glueintensity" -> "GLUE_INTENSITY"
        "flipx" -> "FLIP_X"
        "flipy" -> "FLIP_Y"
        else -> name.uppercase()
    }


    return FormChannel.entries.firstOrNull { it.name == canonical }
        ?: throw IllegalArgumentException("Unknown keyform channel: $name")
}

internal fun applyKeyformDelete(model: PuppetModel, delete: RigKeyformDeleteEdit): PuppetModel {
    val requestedChannel = delete.channel?.let(::keyformChannelOf)
	val paramId = ParameterId(delete.parameterId)
	val param = model.parameters.firstOrNull { it.id == paramId } ?: return model
	val owner = delete.target.asKeyformOwner()
	if (param.kind == ParameterKind.BLEND_SHAPE) {
		return if (delete.keyValue == null) model.removeBlendBinding(owner, paramId)
		else model.removeBlendKey(owner, paramId, delete.keyValue)
	}
	var current = model

	val deleteGeometry = delete.channel == null || delete.channel.equals("geometry", ignoreCase = true)
	if (deleteGeometry) {
		val grid = current.geometryGridOf(owner)
		if (grid != null && grid.axisIndexOf(paramId) >= 0) {
			if (delete.keyValue != null) {
				val keyIndex = grid.keyIndexAt(paramId, delete.keyValue)
				if (keyIndex >= 0) {
					current = current.withGeometryKeyRemoved(owner, param, keyIndex)
				}
			} else {
				val collapsed = grid.withAxisCollapsed(paramId, param.default)
				current = current.withReplacedGeometryGrid(owner, collapsed)
			}
		}
	}

	val deleteChannels = delete.channel == null || !delete.channel.equals("geometry", ignoreCase = true)
	if (deleteChannels) {
        val targetCh = requestedChannel
		val channelFilter: (FormChannel) -> Boolean = { ch ->
			targetCh == null || ch == targetCh
		}
		val grids = current.channelGridsOf(owner)
		if (grids != null) {
			for ((channel, track) in grids.gridsByChannel) {
				if (channelFilter(channel) && track.axisIndexOf(paramId) >= 0) {
					if (delete.keyValue != null) {
						val keyIndex = track.keyIndexAt(paramId, delete.keyValue)
						if (keyIndex >= 0) {
							current = current.withChannelKeyRemovedAt(KeyableTarget(owner, channel), param, keyIndex)
						}
					} else {
						val survivingKey = track.axes[track.axisIndexOf(paramId)].keys.firstOrNull() ?: param.default
						val collapsed = track.withAxisCollapsed(paramId, survivingKey)
						val nextGrids = if (collapsed == null) {
							grids.gridsByChannel - channel
						} else {
							grids.gridsByChannel + (channel to collapsed)
						}
						current = current.withReplacedChannelGrids(owner, ChannelGrids(nextGrids))
					}
				}
			}
		}
	}
	return current
}

internal fun applyKeyformSet(model: PuppetModel, set: RigKeyformSetEdit, capturePose: Map<String, Float>? = null): PuppetModel {
	val blendTargets = model.blendParametersIn(set.coordinate)
	if (blendTargets.isNotEmpty()) {
		val owner = set.target.asKeyformOwner()
		val geo = set.geometry
		return model.withBlendShapeCaptured(
			owner,
			set.coordinate,
			observedMesh = geo?.positionDeltas?.toFloatArray(),
			observedWarp = geo?.controlPoints?.toFloatArray(),
			observedRotation = if (geo?.originX != null && geo.originY != null && geo.angle != null) {
				RotationPivotForm(geo.originX, geo.originY, geo.angle, geo.scale ?: 1f)
			} else null,
			channels = set.channels,
			poseCoordinate = capturePose ?: set.coordinate,
		)
	}
	val gridCoordinate = model.gridCoordinateOf(set.coordinate)
	val gridSet = if (gridCoordinate.size == set.coordinate.size) set else set.copy(coordinate = gridCoordinate)
	if (gridSet.coordinate.isEmpty()) return model
	var current = model
	val owner = gridSet.target.asKeyformOwner()
	val poseFn: (ParameterId) -> Float = { id ->
		gridSet.coordinate[id.raw] ?: (current.parameters.firstOrNull { it.id == id }?.default ?: 0f)
	}
	val poseMap: Pose = gridSet.coordinate.mapKeys { ParameterId(it.key) }

	// 1. Geometry edit
	val geo = set.geometry
	if (geo != null) {
		when (set.target.kind) {
			RigTargetKind.WARP_DEFORMER -> {
				val deformer = current.deformers.firstOrNull { it.id.raw == set.target.id } as? Deformer.Warp
				if (deformer != null && geo.controlPoints != null) {
					val expectedSize = (deformer.rows + 1) * (deformer.columns + 1) * 2
					require(geo.controlPoints.size == expectedSize) {
						"Warp ${set.target.id} control points size mismatch: expected $expectedSize, got ${geo.controlPoints.size}"
					}
					val form = WarpLatticeForm(geo.controlPoints.toFloatArray())
					val identity = FloatArray(expectedSize)
					for (r in 0..deformer.rows) for (c in 0..deformer.columns) {
						val i = (r * (deformer.columns + 1) + c) * 2
						identity[i] = c.toFloat() / deformer.columns
						identity[i + 1] = r.toFloat() / deformer.rows
					}
					var grid: KeyformGrid<WarpLatticeForm>? = deformer.geometryGrid
						?: KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), WarpLatticeForm(identity))))
					for ((paramName, _) in gridSet.coordinate) {
						val param = current.parameters.firstOrNull { it.id.raw == paramName }
							?: throw IllegalArgumentException("Parameter not found: $paramName")
						if (grid == null || grid.axisIndexOf(param.id) < 0) {
							grid = grid.withAxisSeeded(param, form)
								?: throw IllegalStateException("Cannot seed warp axis: $paramName")
						}
					}
					if (grid != null) {
						grid = grid.withFormCaptured(poseFn, form, WarpLatticeInterpolator)
						current = current.copy(
							deformers = current.deformers.map {
								if (it.id == deformer.id && it is Deformer.Warp) it.copy(geometryGrid = grid) else it
							},
						)
					}
				}
			}
			RigTargetKind.ROTATION_DEFORMER -> {
				val deformer = current.deformers.firstOrNull { it.id.raw == set.target.id } as? Deformer.Rotation
				if (deformer != null && geo.angle != null && geo.originX != null && geo.originY != null) {
					val form = RotationPivotForm(geo.originX, geo.originY, geo.angle, geo.scale ?: 1f)
					var grid: KeyformGrid<RotationPivotForm>? = deformer.geometryGrid
					for ((paramName, _) in gridSet.coordinate) {
						val param = current.parameters.firstOrNull { it.id.raw == paramName }
							?: throw IllegalArgumentException("Parameter not found: $paramName")
						if (grid == null || grid.axisIndexOf(param.id) < 0) {
							grid = grid.withAxisSeeded(param, form)
								?: throw IllegalStateException("Cannot seed rotation axis: $paramName")
						}
					}
					if (grid != null) {
						grid = grid.withFormCaptured(poseFn, form, RotationPivotInterpolator)
						current = current.copy(
							deformers = current.deformers.map {
								if (it.id == deformer.id && it is Deformer.Rotation) it.copy(geometryGrid = grid) else it
							},
						)
					}
				}
			}
			RigTargetKind.ART_MESH -> {
				val drawable = current.findDrawable(set.target.id)
				if (drawable != null && geo.positionDeltas != null) {
					val expectedDeltas = (drawable.mesh?.positions?.size ?: geo.positionDeltas.size)
					require(geo.positionDeltas.size == expectedDeltas) {
						"Mesh ${set.target.id} position deltas size mismatch: expected $expectedDeltas, got ${geo.positionDeltas.size}"
					}
					val form = MeshDeltaForm(geo.positionDeltas.toFloatArray())
					val neutralForm = MeshDeltaForm(FloatArray(expectedDeltas))
					var grid: KeyformGrid<MeshDeltaForm>? = drawable.geometryGrid
						?: KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), neutralForm)))
					for ((paramName, _) in gridSet.coordinate) {
						val param = current.parameters.firstOrNull { it.id.raw == paramName }
							?: throw IllegalArgumentException("Parameter not found: $paramName")
						if (grid == null || grid.axisIndexOf(param.id) < 0) {
							grid = grid.withAxisSeeded(param, neutralForm)
								?: throw IllegalStateException("Cannot seed drawable axis: $paramName")
						}
					}
					if (grid != null) {
						grid = grid.withFormCaptured(poseFn, form, MeshDeltaInterpolator)
						current = current.copy(
							drawables = current.drawables.map {
								if (it.id == drawable.id) it.copy(geometryGrid = grid) else it
							},
						)
					}
				}
			}
			RigTargetKind.PART, RigTargetKind.GLUE -> {
				// Parts and glues do not hold standalone geometry
			}
		}
	}

	// 2. Channels edit
	val ch = set.channels
	if (ch != null) {
		val channelEntries = buildList<Pair<FormChannel, ChannelValue>> {
			ch.opacity?.let { add(FormChannel.OPACITY to ChannelValue.Scalar(it.coerceIn(0f, 1f))) }
			ch.drawOrder?.let { add(FormChannel.DRAW_ORDER to ChannelValue.Scalar(it.coerceIn(0f, 1000f))) }
			ch.multiplyColor?.let { add(FormChannel.MULTIPLY_COLOR to ChannelValue.Color(ColorRgb(it[0].coerceIn(0f, 1f), it[1].coerceIn(0f, 1f), it[2].coerceIn(0f, 1f)))) }
			ch.screenColor?.let { add(FormChannel.SCREEN_COLOR to ChannelValue.Color(ColorRgb(it[0].coerceIn(0f, 1f), it[1].coerceIn(0f, 1f), it[2].coerceIn(0f, 1f)))) }
			ch.glueIntensity?.let { add(FormChannel.GLUE_INTENSITY to ChannelValue.Scalar(it.coerceIn(0f, 1f))) }
			ch.flipX?.let { add(FormChannel.FLIP_X to ChannelValue.Flag(it)) }
			ch.flipY?.let { add(FormChannel.FLIP_Y to ChannelValue.Flag(it)) }
		}
		for ((channel, value) in channelEntries) {
			for ((paramName, _) in gridSet.coordinate) {
				val param = current.parameters.firstOrNull { it.id.raw == paramName } ?: continue
				current = current.withChannelKeyCaptured(KeyableTarget(owner, channel), param, poseMap, value)
			}
		}
	}
	return current
}

internal fun applyKeyformCopy(model: PuppetModel, copy: RigKeyformCopyEdit): PuppetModel {
	val sourceOwner = copy.sourceTarget.asKeyformOwner()
	val sourcePose: Pose = copy.sourceCoordinate.mapKeys { ParameterId(it.key) }

	var extractedGeo: RigKeyformGeometryEdit? = null
	val copyGeometry = copy.channels == null || copy.channels.any { it.equals("geometry", ignoreCase = true) }
	if (copyGeometry) {
		when (copy.sourceTarget.kind) {
			RigTargetKind.WARP_DEFORMER -> {
				val warp = model.deformers.firstOrNull { it.id.raw == copy.sourceTarget.id } as? Deformer.Warp
				val grid = warp?.geometryGrid
				if (grid != null) {
					val cell = findCellAtCoordinate(grid, copy.sourceCoordinate)
					if (cell != null) {
						extractedGeo = RigKeyformGeometryEdit(controlPoints = cell.form.controlPoints.toList())
					}
				}
			}
			RigTargetKind.ROTATION_DEFORMER -> {
				val rot = model.deformers.firstOrNull { it.id.raw == copy.sourceTarget.id } as? Deformer.Rotation
				val grid = rot?.geometryGrid
				if (grid != null) {
					val cell = findCellAtCoordinate(grid, copy.sourceCoordinate)
					if (cell != null) {
						extractedGeo = RigKeyformGeometryEdit(
							originX = cell.form.originX,
							originY = cell.form.originY,
							angle = cell.form.angle,
							scale = cell.form.scale,
						)
					}
				}
			}
			RigTargetKind.ART_MESH -> {
				val drawable = model.findDrawable(copy.sourceTarget.id)
				val grid = drawable?.geometryGrid
				if (grid != null) {
					val cell = findCellAtCoordinate(grid, copy.sourceCoordinate)
					if (cell != null) {
						extractedGeo = RigKeyformGeometryEdit(positionDeltas = cell.form.positionDeltas.toList())
					}
				}
			}
			RigTargetKind.PART, RigTargetKind.GLUE -> {}
		}
	}

	val channelsEdit: RigKeyformChannelsEdit? = run {
		var opacity: Float? = null
		var drawOrder: Float? = null
		var multiplyColor: List<Float>? = null
		var screenColor: List<Float>? = null
		var glueIntensity: Float? = null
		var flipX: Boolean? = null
		var flipY: Boolean? = null
		var foundAny = false

		fun shouldCopy(name: String): Boolean =
			copy.channels == null || copy.channels.any { it.equals(name, ignoreCase = true) }

		if (shouldCopy("opacity")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.OPACITY), sourcePose) as? ChannelValue.Scalar)?.let {
				opacity = it.value
				foundAny = true
			}
		}
		if (shouldCopy("draw_order") || shouldCopy("drawOrder")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.DRAW_ORDER), sourcePose) as? ChannelValue.Scalar)?.let {
				drawOrder = it.value
				foundAny = true
			}
		}
		if (shouldCopy("multiply_color") || shouldCopy("multiplyColor")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.MULTIPLY_COLOR), sourcePose) as? ChannelValue.Color)?.let {
				multiplyColor = listOf(it.color.red, it.color.green, it.color.blue)
				foundAny = true
			}
		}
		if (shouldCopy("screen_color") || shouldCopy("screenColor")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.SCREEN_COLOR), sourcePose) as? ChannelValue.Color)?.let {
				screenColor = listOf(it.color.red, it.color.green, it.color.blue)
				foundAny = true
			}
		}
		if (shouldCopy("glue_intensity") || shouldCopy("glueIntensity")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.GLUE_INTENSITY), sourcePose) as? ChannelValue.Scalar)?.let {
				glueIntensity = it.value
				foundAny = true
			}
		}
		if (shouldCopy("flip_x") || shouldCopy("flipX")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.FLIP_X), sourcePose) as? ChannelValue.Flag)?.let {
				flipX = it.flag
				foundAny = true
			}
		}
		if (shouldCopy("flip_y") || shouldCopy("flipY")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.FLIP_Y), sourcePose) as? ChannelValue.Flag)?.let {
				flipY = it.flag
				foundAny = true
			}
		}

		if (foundAny) {
			RigKeyformChannelsEdit(
				opacity = opacity,
				drawOrder = drawOrder,
				multiplyColor = multiplyColor,
				screenColor = screenColor,
				glueIntensity = glueIntensity,
				flipX = flipX,
				flipY = flipY,
			)
		} else null
	}

	if (extractedGeo == null && channelsEdit == null) return model
	return applyKeyformSet(
		model,
		RigKeyformSetEdit(
			target = copy.destinationTarget,
			coordinate = copy.destinationCoordinate,
			geometry = extractedGeo,
			channels = channelsEdit,
		),
	)
}

internal fun <TForm> findCellAtCoordinate(
	grid: KeyformGrid<TForm>,
	coordinate: Map<String, Float>,
): io.github.psd2live.rig.model.KeyformCell<TForm>? {
	val indices = IntArray(grid.axes.size)
	for (axisIndex in grid.axes.indices) {
		val axis = grid.axes[axisIndex]
		val requestedValue = coordinate[axis.parameterId.raw] ?: return null
		val keyIndex = grid.keyIndexAt(axis.parameterId, requestedValue)
		if (keyIndex < 0) return null
		indices[axisIndex] = keyIndex
	}
	val linear = grid.linearIndexOf(indices)
	return grid.cellsByLinearIndex[linear]
}

internal fun PuppetModel.findDrawable(id: String): Drawable? =
	drawables.firstOrNull { it.id.raw == id || it.id.raw == "artmesh_$id" || it.id.raw.removePrefix("artmesh_") == id }

internal fun PuppetModel.withReplacedChannelGrids(owner: KeyformOwner, channelGrids: ChannelGrids): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable ->
			copy(drawables = drawables.map { if (it.id == owner.id) it.copy(channelGrids = channelGrids) else it })
		is KeyformOwner.Part ->
			copy(parts = parts.map { if (it.id == owner.id) it.copy(channelGrids = channelGrids) else it }).withDerivedRenderRoot()
		is KeyformOwner.Deformer ->
			copy(
				deformers = deformers.map { deformer ->
					if (deformer.id != owner.id) deformer else when (deformer) {
						is Deformer.Warp -> deformer.copy(channelGrids = channelGrids)
						is Deformer.Rotation -> deformer.copy(channelGrids = channelGrids)
					}
				},
			)
		is KeyformOwner.Glue ->
			copy(
				glues = glues.map { glue ->
					if (owner.matches(glue)) glue.copy(channelGrids = channelGrids) else glue
				},
			)
	}

@Suppress("UNCHECKED_CAST")
internal fun PuppetModel.withReplacedGeometryGrid(owner: KeyformOwner, grid: KeyformGrid<*>?): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable ->
			copy(
				drawables = drawables.map {
					if (it.id == owner.id) it.copy(geometryGrid = grid as KeyformGrid<MeshDeltaForm>?) else it
				},
			)
		is KeyformOwner.Deformer ->
			copy(
				deformers = deformers.map { deformer ->
					if (deformer.id != owner.id) deformer else when (deformer) {
						is Deformer.Warp -> deformer.copy(geometryGrid = grid as KeyformGrid<WarpLatticeForm>?)
						is Deformer.Rotation -> deformer.copy(geometryGrid = grid as KeyformGrid<RotationPivotForm>?)
					}
				},
			)
		is KeyformOwner.Part, is KeyformOwner.Glue -> this
	}
