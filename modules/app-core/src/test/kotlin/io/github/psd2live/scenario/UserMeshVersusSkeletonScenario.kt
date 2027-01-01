/** Integration tests verifying that user mesh topology edits and skeleton regeneration commute and stay settled. */
package io.github.psd2live.scenario

import io.github.psd2live.document.*
import io.github.psd2live.application.WorkspaceReadSession
import io.github.psd2live.core.quality.SkeletonBindingQuality
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.DrawableId
import java.nio.file.Path
import kotlin.test.Test

/**
 * The user's own topology and the skeleton's regeneration commute. A sleeve gets the user's mesh and the skeleton is
 * put on, in either order; a bone then moves, Update Generated Rig has nothing left to do, and the project reopens
 * as it was.
 */
@org.junit.jupiter.api.Tag("integration")
class UserMeshVersusSkeletonScenario {
	@TempDir lateinit var temp: Path

	@Test fun skeletonThenRebuild() = scenario(rebuildFirst = false)

	private fun scenario(rebuildFirst: Boolean, scale: Float = 1f) = Studio.run(temp, Characters.figure(scale = scale), checks = setOf(Studio.Check.REPLAY)) {
		val generated = puppet.drawables.single { it.id.raw == mesh("sleeve_l") }.mesh!!.vertexCount
		if (rebuildFirst) { rebuildSleeve(); skeleton(scale = scale) } else { skeleton(scale = scale); rebuildSleeve() }
		expect("user topology", puppet.drawables.single { it.id.raw == mesh("sleeve_l") }.mesh!!.vertexCount > generated) { "the sleeve lost the user's topology" }
		assertSkinned("both applied")
		skeleton(elbow = 310f, scale = scale, name = "move the elbow")
		assertSkinned("elbow moved")
		expect("update generated rig", !updateGenerated()) { "a settled rig still had something to update" }
		reopen()
		assertSkinned("reopened")
	}

	/** Rebuild-first followed by skeleton and structure edits stays settled with zero stale merges. */
	@Test fun rebuildThenSkeletonAndStructureEditStaySettled() = Studio.run(temp, Characters.figure(), checks = emptySet()) {
		rebuildSleeve(); skeleton()
		expect("settled", WorkspaceReadSession(runtime.read()).staleRegenerations().isEmpty()) { "a fresh merge reports a repair" }
		val codes = inspect().getValue("quality").jsonObject.getValue("regeneration").jsonObject.getValue("findings").jsonArray
			.map { it.jsonObject.getValue("code").jsonPrimitive.content }
		expect("no repair needed", "REGENERATION_REPAIR_AVAILABLE" !in codes) { "unexpected repair finding: $codes" }
		edit("blend the top", "rig_edit_structure", req("edits" to listOf(
			mapOf("action" to "static", "kind" to "mesh", "id" to mesh("top"), "blend_mode" to "Multiply"))))
		expect("still settled", WorkspaceReadSession(runtime.read()).staleRegenerations().isEmpty()) { "an edit introduced stale regenerations" }
		expect("no update needed", !updateGenerated("update")) { "a settled rig still had something to update" }
		Oracles.replays(this, "settled")
		Oracles.quality(this, "settled", emptySet())
		assertSkinned("settled")
		reopen()
		assertSkinned("reopened")
	}

	/** The figure's bones, at [scale] as [Characters.figure] scales the art. */
	private fun Studio.spec(elbow: Float, scale: Float) = SkeletonSpec(bones = listOf(
		SkeletonBone("upper", "Upper body", null, BoneRole.UPPER_BODY, Side.NONE, 210f * scale, 240f * scale, 210f * scale, 115f * scale, listOf(mesh("top"))),
		SkeletonBone("lower", "Lower body", null, BoneRole.LOWER_BODY, Side.NONE, 210f * scale, 240f * scale, 210f * scale, 290f * scale, listOf(mesh("skirt"))),
		SkeletonBone("armL", "Upper arm", "upper", BoneRole.UPPER_ARM, Side.LEFT, 262f * scale, 134f * scale, elbow * scale, 134f * scale, listOf(mesh("sleeve_l"))),
		SkeletonBone("foreL", "Forearm", "armL", BoneRole.FOREARM, Side.LEFT, elbow * scale, 134f * scale, 340f * scale, 134f * scale),
	))

	private fun Studio.skeleton(elbow: Float = 300f, scale: Float = 1f, name: String = "put the skeleton on") =
		edit(name, "skeleton_put", req("spec" to spec(elbow, scale).toJson()))

	/** The user's own topology for the sleeve: subdivided via canvas topology edit. */
	private fun Studio.rebuildSleeve() {
		val id = DrawableId(mesh("sleeve_l"))
		val mesh = puppet.drawables.single { it.id == id }.mesh!!
		edit("subdivide sleeve triangle", "canvas_topology", req("id" to id.raw, "action" to "subdivide",
			"vertices" to mesh.indices.take(3).toList()))
	}

	private fun Studio.assertSkinned(label: String) {
		expect(label, SkeletonBindingQuality.issues(puppet, now.document.rigEdits.skeleton).isEmpty()) {
			"binding issues: ${SkeletonBindingQuality.issues(puppet, now.document.rigEdits.skeleton)}"
		}
		val sleeve = puppet.drawables.single { it.id.raw == mesh("sleeve_l") }
		val axes = sleeve.geometryGrid?.axes.orEmpty().map { it.parameterId }
		expect(label, sleeve.blendShapes.none { it.parameterId in axes }) { "a bone moves the sleeve twice (blend shape and keyform axis)" }
		expect(label, motion(mesh("sleeve_l"), "ParamArmLA", 60f) > 20.0) { "the upper arm does not turn the sleeve" }
		expect(label, motion(mesh("sleeve_l"), "ParamArmLB", 60f) > 2.0) { "the forearm does not bend the sleeve" }
		expect(label, motion(mesh("sleeve_l"), "ParamSkelUpperBody", 20f) > 10.0) { "the upper body does not carry the sleeve" }
		expect(label, motion(mesh("top"), "ParamSkelUpperBody", 20f) > 10.0) { "the upper body does not bend the top" }
	}
}
