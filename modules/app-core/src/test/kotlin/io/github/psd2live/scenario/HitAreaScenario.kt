/**
 * Integration scenario verifying hit area presets, reordering, hit-testing, hidden meshes,
 * splits, deletions, dangling references, and export to model3.json, p2lrt, and psd-pose.
 */
package io.github.psd2live.scenario

import io.github.psd2live.application.WorkspaceHitAreaEdits
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.format.compile.CapabilityProfile
import io.github.psd2live.format.compile.CapabilityScan
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.compile.Feature
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.HitAreaIR
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.targets.runtime.P2lrt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Hit areas on a generated figure: presets, reordering, refusals, hit-testing, hidden meshes, splits & deletions,
 * save/reopen, cmo3 replacement preservation, and export to model3.json / p2lrt / psd-pose loss reports.
 */
@org.junit.jupiter.api.Tag("integration")
class HitAreaScenario {
	@TempDir lateinit var temp: Path

	@Test fun hitAreasAreEditedHitTestedHiddenSplitReopenedAndExported() = Studio.run(temp, Characters.figure(), setOf(Studio.Check.REPLAY)) {
		val face = mesh("face"); val top = mesh("top"); val skirt = mesh("skirt")
		fun areas() = now.document.rigEdits.hitAreas
		edit("set up Head and Body", WorkspaceHitAreaEdits.PRESET, req())
		expect("presets", areas().map { Triple(it.id, it.name, it.meshes) } ==
			listOf(Triple("HitAreaHead", "Head", listOf(face)), Triple("HitAreaBody", "Body", listOf(top)))) { "presets ${areas()}" }
		edit("a skirt area before Body", WorkspaceHitAreaEdits.PUT, req("id" to "HitAreaSkirt", "name" to "Skirt",
			"meshes" to listOf("mesh:$skirt"), "before_id" to "HitAreaBody"))
		edit("Body covers the skirt too", WorkspaceHitAreaEdits.PUT, req("id" to "HitAreaBody", "name" to "Torso", "meshes" to listOf("mesh:$top", "mesh:$skirt")))
		expect("order", areas().map { it.id } == listOf("HitAreaHead", "HitAreaSkirt", "HitAreaBody") && areas()[2].name == "Torso") { "areas ${areas()}" }
		refused("an unknown mesh", WorkspaceHitAreaEdits.PUT, req("id" to "HitAreaHat", "meshes" to listOf("mesh:nothing")))
		refused("a taken ID", WorkspaceHitAreaEdits.PUT, req("id" to "HitAreaSkirt", "new_id" to "HitAreaHead"))
		refused("a new area without meshes", WorkspaceHitAreaEdits.PUT, req("id" to "HitAreaHat", "name" to "Hat"))
		refused("an ID outside Cubism's alphabet", WorkspaceHitAreaEdits.PUT, req("id" to "Hit-Hat", "meshes" to listOf("mesh:$face")))

		fun hit(x: Float, y: Float) = WorkspaceHitAreaEdits.test(areas(), now.model, emptyMap(), x, y)?.id
		expect("hit test", hit(210f, 70f) == "HitAreaHead" && hit(210f, 270f) == "HitAreaSkirt" && hit(210f, 180f) == "HitAreaBody" && hit(10f, 10f) == null) {
			"hit test mismatch" }

		val kept = areas()
		reopen()
		expect("reopened", areas() == kept) { "reopened as ${areas()}" }

		val model3 = export("moc3").single { it.toString().endsWith(".model3.json") }
		val entries = Json.parseToJsonElement(Files.readString(model3)).jsonObject.getValue("HitAreas").jsonArray.map {
			it.jsonObject.getValue("Name").jsonPrimitive.content to it.jsonObject.getValue("Id").jsonPrimitive.content
		}
		expect("model3", entries == listOf("Head" to face, "Skirt" to skirt, "Torso" to top, "Torso" to skirt)) { "model3 HitAreas $entries" }
		expect("model3 loss", losses.any { it.getValue("object").jsonPrimitive.content == "HitAreaBody" && it.getValue("handling").jsonPrimitive.content == "approximated" }) { "losses $losses" }
		val p2lrt = String(Files.readAllBytes(export("p2lrt").single { it.toString().endsWith(".p2lrt") }), Charsets.ISO_8859_1)
		expect("p2lrt", "HITA" in p2lrt && "HitAreaSkirt" in p2lrt) { "p2lrt missing HITA" }
		export("psd-pose")
		expect("psd-pose loss", losses.count { it.getValue("note").jsonPrimitive.content.startsWith("Hit areas") } == 3) { "losses $losses" }

		// Hidden mesh is not hit and dropped when exporting without hidden meshes; cmo3 replacement keeps areas.
		edit("hide the skirt", "object_edit_appearance", req("edits" to listOf(mapOf("action" to "visibility", "kind" to "mesh", "id" to skirt, "visible" to false))))
		expect("hidden not hit", hit(210f, 270f) == null) { "hidden skirt was hit" }
		val visibleModel3 = export("moc3", mapOf("hidden_meshes" to "false")).single { it.toString().endsWith(".model3.json") }
		val visibleNames = Json.parseToJsonElement(Files.readString(visibleModel3)).jsonObject.getValue("HitAreas").jsonArray.map { it.jsonObject.getValue("Name").jsonPrimitive.content }
		expect("hidden dropped", visibleNames == listOf("Head", "Torso")) { "visible HitAreas $visibleNames" }
		expect("hidden loss", losses.any { it.getValue("object").jsonPrimitive.content == skirt && it.getValue("handling").jsonPrimitive.content == "dropped" }) { "losses $losses" }
		val cmo3 = Files.readAllBytes(export("cmo3").single { it.toString().endsWith(".cmo3") })
		val lazyImport = io.github.psd2live.core.import.Cmo3ModelImport.prepareLazyScene(cmo3, config = now.model.config)
		expect("cmo3 lazy import", lazyImport.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL &&
			lazyImport.scene.meshes.any { it.id == face }) { "lazy cmo3 import lost face mesh" }

		// Split carries mesh into area; layer deletion removes it cleanly.
		edit("split top", "source_split_polygon", req("layer_id" to "top", "names" to listOf("TopL", "TopR"),
			"piece_ids" to listOf("top_l", "top_r"), "polygon" to listOf(listOf(150, 100), listOf(210, 100), listOf(210, 250), listOf(150, 250))))
		val pieces = meshes("top_l") + meshes("top_r")
		expect("split", pieces.size == 2 && areas().first { it.id == "HitAreaBody" }.meshes == pieces + skirt) { "split areas ${areas()}" }
		expect("split hit", hit(180f, 180f) == "HitAreaBody") { "left piece not hit" }
		edit("delete skirt layer", "layer_delete", req("layer_id" to "skirt"))
		expect("deleted layer", areas().map { it.id to it.meshes } == listOf("HitAreaHead" to listOf(face), "HitAreaBody" to pieces)) { "after delete ${areas()}" }
		edit("delete Body", WorkspaceHitAreaEdits.DELETE, req("id" to "HitAreaBody"))
		expect("deleted area", areas().map { it.id } == listOf("HitAreaHead")) { "areas ${areas()}" }
	}

	@Test fun danglingHitAreasAndTargetCapabilitiesAreReported() {
		val ir = RigIR(Canvas(1f, 1f), emptyList(), hitAreas = listOf(HitAreaIR("HitAreaBody", "Body", listOf("top", "skirt")), HitAreaIR("HitAreaHead", "Head", listOf("face"))))
		assertEquals(listOf("HitAreaBody", "HitAreaHead"), P2lrt.version1Losses(ir).map { it.objectId })
		assertEquals(emptyList(), Moc3Target.hitAreaLosses(ir))
		assertEquals(listOf("HitAreaBody", "HitAreaHead"), CapabilityScan.scan(ir, CapabilityProfile(), ExportOptions("x")).map { it.objectId })
		assertEquals(listOf("HitAreaBody", "HitAreaBody", "HitAreaHead"), CapabilityScan.scan(ir, CapabilityProfile(hitAreas = true), ExportOptions("x"))
			.filter { it.feature == Feature.STRUCTURE }.map { it.objectId })

		val ghost = RigHitArea("HitAreaGhost", "Ghost", listOf("ArtMeshGone"))
		val head = Characters.head(physics = false)
		Studio.run(temp, head.copy(rigEdits = head.rigEdits.copy(hitAreas = listOf(ghost))), checks = emptySet()) {
			val face = mesh("face")
			edit("add face beside gone mesh", WorkspaceHitAreaEdits.PUT, req("id" to "HitAreaGhost", "meshes" to listOf("mesh:ArtMeshGone", "mesh:$face")))
			refused("new missing mesh", WorkspaceHitAreaEdits.PUT, req("id" to "HitAreaGhost", "meshes" to listOf("mesh:ArtMeshGone", "mesh:AlsoGone")))
			edit("back to gone mesh", WorkspaceHitAreaEdits.PUT, req("id" to "HitAreaGhost", "meshes" to listOf("mesh:ArtMeshGone")))
			val p2lrt = String(Files.readAllBytes(export("p2lrt").single { it.toString().endsWith(".p2lrt") }), Charsets.ISO_8859_1)
			expect("no fallback", "HITA" !in p2lrt) { "p2lrt fell back to automatic areas" }
			expect("p2lrt loss", losses.any { it.getValue("object").jsonPrimitive.content == "HitAreaGhost" && it.getValue("handling").jsonPrimitive.content == "dropped" }) { "losses $losses" }
			val model3 = export("moc3").single { it.toString().endsWith(".model3.json") }
			expect("model3", "HitAreas" !in Json.parseToJsonElement(Files.readString(model3)).jsonObject) { Files.readString(model3) }
			expect("moc3 loss", losses.any { it.getValue("object").jsonPrimitive.content == "HitAreaGhost" }) { "losses $losses" }
		}
	}
}
