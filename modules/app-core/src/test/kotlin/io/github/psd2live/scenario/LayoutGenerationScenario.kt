/**
 * Integration scenario verifying layout-first workflows: generating on existing imported topology,
 * explicit presets, sparse/empty layouts, and merging pending layers or reclassifications.
 */
package io.github.psd2live.scenario

import io.github.psd2live.document.*
import io.github.psd2live.application.WorkspaceLayoutPreview
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.project.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import java.nio.file.Files

/**
 * Place first, generate later, and generate again: imported images keep editable topology through generation,
 * explicit presets bind without recreating meshes, sparse/empty layouts edit & export cleanly, and pending layers
 * or reclassifications merge into the rig while keeping user edits.
 */
@org.junit.jupiter.api.Tag("integration")
class LayoutGenerationScenario {
	@TempDir lateinit var temp: Path

	@Test fun importedImagesHaveEditableMeshesAndGenerateOnTheirExistingTopology() {
		val head = Characters.head(physics = false)
		val empty = head.copy(source = WorkspaceSourceArt(64, 64, emptyList(), emptyList()),
			layout = WorkspaceLayout(generation = WorkspaceGeneration.NotGenerated))
		Studio.run(temp, empty, setOf(Studio.Check.REPLAY)) {
			val layer = importImages("import an image onto the empty canvas", listOf(Characters.disc(temp))).single()
			val id = mesh(layer)
			val topology = puppet.drawables.single { it.id.raw == id }.mesh!!.indices.toList()
			edit("classify the image", "layer_classify", req("layer_id" to layer, "role" to "face"))
			edit("generate from its tag", "rig_generate", req())
			expect("bound", mesh(layer) == id && puppet.drawables.single { it.id.raw == id }.mesh!!.indices.toList() == topology &&
				motion(id, "ParamAngleX", 30f) > 0.1) { "the image was not bound on its existing mesh" }
		}
	}

	@Test fun explicitPresetsBindAnImportedMeshWithoutCreatingItAgain() {
		val head = Characters.head(physics = false)
		val document = head.copy(rigEdits = head.rigEdits.copy(modifierStack = RigModifierStack().toJson()))
		Studio.run(temp, document, setOf(Studio.Check.REPLAY)) {
			edit("initialize presets", "modifier_initialize", req("modifiers" to "recommended"))
			val originalIds = puppet.drawables.map { it.id }.toSet()
			val layer = importImages("import onto the generated rig", listOf(Characters.disc(temp, size = 12))).single()
			val id = mesh(layer)
			edit("classify the imported paint", "layer_classify", req("layer_id" to layer, "role" to "neck", "part" to "shadow"))
			structural("give the imported mesh a manual warp", "canvas_warp" to req(
				"id" to "PaintWarp", "name" to "Paint warp", "meshes" to listOf(id)))
			edit("create a manual axis", "parameter_create", req("parameter_id" to "ParamPaint", "name" to "Paint", "min" to -1, "max" to 1))
			edit("key the manual warp", "rig_deform", req("changes" to listOf(mapOf("target" to "warp:PaintWarp",
				"key" to mapOf("ParamPaint" to 1), "operations" to listOf(mapOf("type" to "translate", "delta" to listOf(0.2, 0)))))))
			val topology = puppet.drawables.single { it.id.raw == id }.mesh!!.indices.toList()
			val displacement = motion(id, "ParamPaint", 1f)
			expect("manual control", displacement > 1) { "the authored key does not move the imported mesh" }
			val previousHead = now.historyHead
			val historySize = runtime.history().selections.size
			edit("generate with the existing presets", "rig_generate", req())
			fun verify() {
				val imported = puppet.drawables.single { it.id.raw == id }
				expect("same identities", mesh(layer) == id && puppet.drawables.map { it.id }.containsAll(originalIds)) {
					"generation renamed an existing drawable"
				}
				val deformers = puppet.deformers.associateBy { it.id }
				val parents = generateSequence(imported.parentDeformerId) { deformers[it]?.parent }
				expect("same topology and manual control", imported.mesh!!.indices.toList() == topology &&
					parents.any { it.raw == "PaintWarp" } && kotlin.math.abs(motion(id, "ParamPaint", 1f) - displacement) < .01) {
					"generation changed the imported topology or the original warp's control"
				}
				expect("single mesh owner", meshes(layer) == listOf(id) && puppet.drawables.count { it.id.raw == id } == 1 &&
					(now.document.scene.meshes.isEmpty() || now.document.scene.meshes.count { it.id == id } == 1)) {
					"generation added a second mesh owner"
				}
				expect("generated once", now.document.layout.generation == WorkspaceGeneration.Generated && head().parentId == previousHead &&
					runtime.history().selections.size == historySize + 1) { "generation left pending work or added the wrong history" }
			}
			verify()
			reopen()
			verify()
		}
	}

	@Test fun emptyAndSparseLayoutsUseTheOrdinaryEditingWorkspace() {
		for (count in listOf(0, 1)) {
			val head = Characters.head(physics = false)
			val art = head.source
			val source = WorkspaceSourceArt(art.widthPx, art.heightPx, art.layers.take(count), art.groups)
			Studio.run(Files.createDirectories(temp.resolve("layers-$count")), head.copy(source = source,
				layout = WorkspaceLayout(generation = WorkspaceGeneration.NotGenerated)), setOf(Studio.Check.REPLAY)) {
				expect("ready", puppet.drawables.size == count && puppet.deformers.isEmpty() && puppet.parameters.isEmpty()) { "the layout is not an empty editing rig" }
				structural("create a parameter group before generation", "rig_edit_structure" to req("edits" to listOf(mapOf(
					"kind" to "param_group", "action" to "create", "id" to "UserGroup", "name" to "User group", "parent_id" to null))))
				edit("create an axis before generation", "parameter_create", req("parameter_id" to "ParamUser", "name" to "User"))
				if (count > 0) {
					val id = puppet.drawables.first().id.raw
					structural("create a warp before generation", "canvas_warp" to req("id" to "UserWarp", "name" to "User warp", "meshes" to listOf(id)))
					edit("rebuild a mesh before generation", "layer_mesh_rebuild", req("layer_id" to now.model.rig.layerIdByDrawableId.getValue(id)))
				}
				reopen("save the editable layout")
				allow("REGENERATION_CONFLICT")
				edit("generate a sparse rig", "rig_generate", req())
				expect("preserved", puppet.parameters.any { it.id.raw == "ParamUser" }) { "generation discarded user objects" }
				if (count > 0) {
					val exported = export("cmo3").single { it.toString().endsWith(".cmo3") }
					val read = RigIrMapper.fromIr(Cmo3Import.fromModelSource(Cmo3.read(Files.readAllBytes(exported)).root as CModelSource))
					expect("export", read.drawables.size == count) { "the sparse rig did not export its meshes" }
					for (layer in now.document.source.layers.map { it.id.raw })
						edit("delete $layer", "layer_delete", req("layer_id" to layer))
					expect("empty again", puppet.drawables.isEmpty()) { "deleting the final layer left a mesh" }
					reopen("save the emptied workspace")
				}
			}
		}
	}

	@Test fun layersPlacedLaterAndReclassificationsJoinTheRigKeepingUserEdits() = Studio.run(temp, Characters.withPlacedHat(), setOf(Studio.Check.REPLAY)) {
		val placed = mesh("hat")
		expect("placed", !WorkspaceLayoutPreview.isPendingMesh(placed)) { "the placed hat has a temporary mesh: $placed" }
		val pending = inspect("generation").getValue("pending_layers").jsonArray.map { it.jsonPrimitive.content }
		expect("placed", pending == listOf("hat")) { "inspect lists $pending as pending" }
		val sleeve = mesh("sleeve_r")
		structural("give the right sleeve a warp and a custom axis",
			"canvas_warp" to req("id" to "SleeveWarp", "name" to "Sleeve warp", "meshes" to listOf(sleeve)),
			"parameter_create" to req("parameter_id" to "ParamFlap", "name" to "Flap", "min" to -1, "max" to 1),
			"keyform_apply" to req("changes" to listOf(mapOf("target" to "warp:SleeveWarp", "key" to mapOf("ParamFlap" to 0), "op" to "seed"))),
			"rig_deform" to req("changes" to listOf(mapOf("target" to "warp:SleeveWarp", "key" to mapOf("ParamFlap" to 1),
				"operations" to listOf(mapOf("type" to "translate", "delta" to listOf(0, 0.2)))))))
		structural("the pending hat is editable", "canvas_warp" to req("id" to "HatWarp", "name" to "Hat", "meshes" to listOf(placed)))
		edit("move the hat down a little", "layer_set_canvas_rect", req("layer_id" to "hat", "rect" to mapOf("left" to 0, "top" to 6, "width" to 420, "height" to 420)))
		expect("moved", now.document.source.layers.single { it.id.raw == "hat" }.transform.f == 6f && motion(sleeve, "ParamFlap", 1f) > 3.0) {
			"moving a pending layer failed or touched user axis" }

		// A classification waits for generation without changing the rig until rig_generate.
		val beforeClassify = hash()
		edit("reclassify the right sleeve", "layer_classify", req("layer_id" to "sleeve_r", "role" to "objects", "side" to "none"))
		expect("pending classification", hash() == beforeClassify && "sleeve_r" in now.document.layout.generation.pendingClassifications) {
			"classification changed the rig before generating" }
		val row = inspect("layers").getValue("items").jsonArray.map { it.jsonObject }.single { it.getValue("id").jsonPrimitive.content == "sleeve_r" }
		expect("pending row", row["role"]?.jsonPrimitive?.content == "objects" && row["pending"]?.jsonPrimitive?.boolean == true) { "inspect shows $row" }

		allow("REGENERATION_CONFLICT")
		edit("generate again", "rig_generate", req())
		expect("generated", mesh("hat") == placed && puppet.deformers.any { it.id.raw == "HatWarp" } && mesh("sleeve_r") == sleeve &&
			motion(sleeve, "ParamFlap", 1f) > 3.0 && now.document.layerOverrides["sleeve_r"]?.tag == SemanticTag.OBJECTS &&
			now.document.layout.generation == WorkspaceGeneration.Generated) { "generation lost edits or left pending work" }
		reopen()
		expect("reopened", motion(sleeve, "ParamFlap", 1f) > 3.0) { "reopening lost user edits" }
	}
}
