/**
 * Verifies pasted copies, ID conversion, sidecar migration, skeleton boundaries, and see-through copy protection.
 */
package io.github.psd2live.scenario

import io.github.psd2live.application.WorkspaceFailure
import io.github.psd2live.application.WorkspaceHitAreaEdits
import io.github.psd2live.application.WorkspaceObjectEdits
import io.github.psd2live.core.ModelExpressions
import io.github.psd2live.core.SeeThroughLayers
import io.github.psd2live.rig.model.DrawableId
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test

/**
 * Pasted copies and converted IDs through splits, deletions, draw-order/transform edits, sidecars, regeneration,
 * skeleton boundaries, and see-through copies.
 */
@org.junit.jupiter.api.Tag("integration")
class ObjectOpsScenario {
	@TempDir lateinit var temp: Path

	private fun convert(vararg renames: Pair<String, String>) =
		req("renames" to renames.map { (target, id) -> mapOf("target" to target, "id" to id) })

	private fun Studio.pasteMesh(label: String, sourceMeshId: String): String {
		val before = ids().toHashSet()
		edit(label, WorkspaceObjectEdits.PASTE, req("sources" to listOf("mesh:$sourceMeshId")))
		val generated = now.model.rig.seeThroughCopies.keys
		return ids().single { it !in before && it !in generated }
	}

	private fun Studio.ids() = puppet.drawables.map { it.id.raw }

	private fun Throwable.mentions(text: String) = generateSequence(this) { it.cause }.any { text in it.message.orEmpty() }

	@Test fun pasteConvertDrawOrderAndChainedSplitOnHead() = Studio.run(temp, Characters.head(physics = false), setOf(Studio.Check.REPLAY)) {
		val face = mesh("face")
		val copy = pasteMesh("paste the face", face)
		expect("pasted", mesh("face") == face && copy in ids()) { "the face layer names ${meshes("face")}" }

		// Pasted copy keeps its own draw order, reference opacity preview, and canvas place.
		fun order(id: String) = puppet.drawables.single { it.id.raw == id }.drawOrder
		val faceOrder = order(face)
		val copyOrderKey = now.model.rig.ownLayerIdByDrawableId[copy] ?: copy
		edit("order the copy", "layer_draw_order", req("target" to "mesh:$copy", "order" to 900))
		expect("copy ordered", order(copy) == 900f && order(face) == faceOrder && now.model.config.drawOrderOverrides.keys == setOf(copyOrderKey)) {
			"the copy draws at ${order(copy)}, the face at ${order(face)}, overrides=${now.model.config.drawOrderOverrides.keys}" }
		val preview = io.github.psd2live.ui.state.ReferenceOpacityDraft(io.github.psd2live.ui.state.ReferenceTarget.Layer("face"), 0.3f).preview(now.model)
		expect("preview", preview.rig.puppet.drawables.single { it.id.raw == face }.opacity == 0.3f &&
			preview.rig.puppet.drawables.single { it.id.raw == copy }.opacity == puppet.drawables.single { it.id.raw == copy }.opacity) {
			"reference opacity preview leaked to pasted copy" }
		val copyBoundsBefore = bounds(copy)
		edit("move the face layer", "layer_transform", req("layer_id" to "face", "translate" to listOf(4, 2)))
		expect("copy stays", bounds(copy).contentEquals(copyBoundsBefore) && !bounds(face).contentEquals(copyBoundsBefore)) {
			"the copy moved with its original's layer" }

		// Convert both, reuse freed ID on hair, split hair, reopen, delete/undo face.
		val hair = mesh("hair")
		edit("convert face and copy", WorkspaceObjectEdits.CONVERT_ID, convert("mesh:$face" to "ArtMeshCheek", "mesh:$copy" to "ArtMeshCheekCopy"))
		edit("give hair the face's old ID", WorkspaceObjectEdits.CONVERT_ID, convert("mesh:$hair" to face))
		expect("converted", mesh("face") == "ArtMeshCheek" && mesh("hair") == face && copy !in ids()) { "converted IDs unexpected: ${ids()}" }
		edit("split the hair", "source_split_polygon", req("layer_id" to "hair", "names" to listOf("Upper", "Lower"),
			"piece_ids" to listOf("upper", "lower"), "polygon" to listOf(listOf(0, 0), listOf(64, 0), listOf(64, 30), listOf(0, 30))))
		expect("split", mesh("face") == "ArtMeshCheek" && "ArtMeshCheekCopy" in ids() && meshes("upper").size == 1 && meshes("lower").size == 1) {
			"after split: ${ids()}" }
		reopen()
		edit("delete the face", "layer_delete", req("layer_id" to "face"))
		expect("face deleted", "ArtMeshCheek" !in ids() && "ArtMeshCheekCopy" in ids()) { "deleting original face should remove only ArtMeshCheek without collateral damage: ${ids()}" }
		undo("take the deletion back")
		expect("restored", mesh("face") == "ArtMeshCheek" && "ArtMeshCheekCopy" in ids()) { "the face came back as ${meshes("face")}" }
		edit("delete the lower hair", "layer_delete", req("layer_id" to "lower"))
		expect("deleted", mesh("face") == "ArtMeshCheek" && "ArtMeshCheekCopy" in ids() && meshes("lower").isEmpty()) {
			"deleting the hair piece touched the face: ${ids()}" }
	}

	@Test fun conversionFollowsSidecarsRegenerationAndRefusesSkeletonAndGeneratedObjects() = Studio.run(temp, Characters.figure(physics = true), setOf(Studio.Check.REPLAY)) {
		// Hit areas, standard & authored expressions, and pose groups follow converted IDs.
		val face = mesh("face"); val top = mesh("top")
		edit("set up Head and Body", WorkspaceHitAreaEdits.PRESET, req())
		edit("convert face and top", WorkspaceObjectEdits.CONVERT_ID, convert("mesh:$face" to "ArtMeshHead", "mesh:$top" to "ArtMeshTop"))
		expect("hit area", now.document.rigEdits.hitAreas.single { it.id == "HitAreaHead" }.meshes == listOf("ArtMeshHead")) { "Head did not follow conversion" }
		edit("rename the top", "rig_edit_structure", req("edits" to listOf(mapOf("action" to "rename", "kind" to "mesh", "id" to "ArtMeshTop", "name" to "Shirt"))))

		fun paramIds() = puppet.parameters.mapTo(HashSet()) { it.id.raw }
		val standard = ModelExpressions.standard.flatMap { it.entries }.map { it.parameterId }.first { it in paramIds() }
		edit("convert a standard parameter", WorkspaceObjectEdits.CONVERT_ID, convert("parameter:$standard" to "ParamStandardRenamed"))
		val effective = ModelExpressions.effective(now.document.rigEdits, paramIds()).flatMap { it.entries }.map { it.parameterId }
		expect("standard expressions", "ParamStandardRenamed" in effective && standard !in effective) { "standard expressions name $effective" }

		edits("an axis, an expression on it and a pose group",
			"parameter_create" to req("parameter_id" to "ParamTail", "name" to "Tail", "min" to -10, "max" to 10),
			"expression_create" to req("id" to "joy", "name" to "Joy", "values" to mapOf("ParamTail" to 4)))
		val parts = puppet.parts.map { it.id.raw }
		edit("group two parts", "pose_add_group", req("parts" to listOf(parts[0], parts[1])))
		edit("convert the axis and a part", WorkspaceObjectEdits.CONVERT_ID, convert("parameter:ParamTail" to "ParamTailSwing", "part:${parts[0]}" to "PartRenamed"))
		expect("expression", now.document.rigEdits.expressions.orEmpty().single { it.id == "joy" }.entries.map { it.parameterId } == listOf("ParamTailSwing")) { "Joy lost converted param" }
		expect("pose", now.document.rigEdits.pose!!.groups.single().parts.map { it.partId } == listOf("PartRenamed", parts[1])) { "pose lost converted part" }

		// Converted mesh survives regeneration; converted/pasted sleeves are excluded from skeleton auto & bind.
		edit("convert right sleeve", WorkspaceObjectEdits.CONVERT_ID, convert("mesh:${mesh("sleeve_r")}" to "ArtMeshSleeveRight"))
		val pastedSleeve = pasteMesh("paste left sleeve", mesh("sleeve_l"))
		edit("reclassify right sleeve", "layer_classify", req("layer_id" to "sleeve_r", "role" to "objects"))
		expect("regenerated", meshes("top") == listOf("ArtMeshTop") && puppet.drawables.single { it.id.raw == "ArtMeshTop" }.name == "Shirt") {
			"converted top did not survive regeneration" }

		edit("apply proposed skeleton", "skeleton_auto", req())
		val bones = now.document.rigEdits.skeleton!!.bones
		val bound = bones.flatMap { it.drawableIds }
		expect("auto", "ArtMeshSleeveRight" !in bound && pastedSleeve !in bound && mesh("sleeve_l") in bound) { "the armature binds $bound" }
		val bone = bones.first { it.drawableIds.isNotEmpty() && !it.role.anchor }
		for ((name, meshId) in listOf("bind converted" to "ArtMeshSleeveRight", "bind pasted" to pastedSleeve)) {
			expect(name, refused(name, "skeleton_bind", req("drawable_id" to meshId, "bone_id" to bone.id)).mentions("converted or made after")) { "$name refusal mismatch" }
		}
		expect("bound mesh", refused("convert bound mesh", WorkspaceObjectEdits.CONVERT_ID, convert("mesh:${bone.drawableIds.first()}" to "ArtMeshBound")).mentions("skeleton")) { "bound mesh not refused" }
		expect("bone param", refused("convert bone param", WorkspaceObjectEdits.CONVERT_ID, convert("parameter:${bone.parameterId}" to "ParamBone")).mentions("skeleton")) { "bone param not refused" }

		// Generator-owned simulation parameters are excluded from find/paste/rename.
		edit("simulate the back hair", "model_apply_preset", req("preset" to "back_hair"))
		val authored = now.model.authored.rig.puppet
		val generated = puppet.parameters.map { it.id.raw }.filter { id -> authored.parameters.none { it.id.raw == id } }
		expect("generated", generated.isNotEmpty()) { "the simulation added no parameter" }
		val found = WorkspaceObjectEdits.find(now.model, req("kinds" to listOf("parameter"), "field" to "id"))
		expect("find", found.none { it.id in generated }) { "find lists generated parameters" }
		refused("paste a generated parameter", WorkspaceObjectEdits.PASTE, req("sources" to listOf("parameter:${generated.first()}")))
		edit("rename every parameter", WorkspaceObjectEdits.RENAME, req("kinds" to listOf("parameter"), "field" to "name", "suffix" to " (edited)"))
	}

	@Test fun copiesOverTheBangsBesidePastedCopies() = Studio.run(temp, Characters.browed(), setOf(Studio.Check.REPLAY)) {
		val brow = mesh("brow_l"); val hair = mesh("front_hair")
		val through = SeeThroughLayers.copyId(DrawableId(brow)).raw
		fun copies() = now.model.rig.seeThroughCopies
		expect("copies", copies()[through] == brow) { "copies ${copies()}" }
		val pastedBrow = pasteMesh("paste the brow", brow)
		expect("pasted", pastedBrow in ids() && pastedBrow !in copies().keys && mesh("brow_l") == brow) {
			"the pasted brow $pastedBrow; copies ${copies()}" }
		for ((name, operation, request) in listOf(
			Triple("paste the copy over the bangs", WorkspaceObjectEdits.PASTE, req("sources" to listOf("mesh:$through"))),
			Triple("convert the copy over the bangs", WorkspaceObjectEdits.CONVERT_ID, convert("mesh:$through" to "ArtMeshThrough")),
			Triple("duplicate onto the copy over the bangs", WorkspaceObjectEdits.MESH_DUPLICATE, req("source" to "mesh:$brow", "targets" to listOf("mesh:$through"))),
		)) {
			val failure = WorkspaceFailure.from(refused(name, operation, request))
			expect(name, failure.code == "generated_copy") { "refused as ${failure.toJson()}" }
		}
		edit("convert the brow and the bangs", WorkspaceObjectEdits.CONVERT_ID, convert("mesh:$brow" to "ArtMeshBrowLeft", "mesh:$hair" to "ArtMeshBangs"))
		val renamed = SeeThroughLayers.copyId(DrawableId("ArtMeshBrowLeft")).raw
		expect("converted", copies()[renamed] == "ArtMeshBrowLeft" && through !in ids() &&
			puppet.drawables.single { it.id.raw == renamed }.maskedBy == listOf(DrawableId("ArtMeshBangs"))) {
			"copies ${copies()}" }
		reopen()
		edit("delete the brow", "layer_delete", req("layer_id" to "brow_l"))
		expect("deleted", listOf("ArtMeshBrowLeft", renamed).none { it in ids() } && pastedBrow in ids()) { "deleting original brow should remove only ArtMeshBrowLeft and its overlay: ${ids()}" }
		undo("take the deletion back")
		expect("restored", listOf("ArtMeshBrowLeft", pastedBrow, renamed).all { it in ids() }) { "missing after undo: ${ids()}" }
	}
}
