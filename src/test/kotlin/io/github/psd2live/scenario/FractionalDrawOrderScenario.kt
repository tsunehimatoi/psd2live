package io.github.psd2live.scenario

import io.github.psd2live.document.PipelineConfig
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.targets.cubism.cmo3.Cmo3GraphIndex
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshForm
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test

/**
 * A fractional draw order (the ruler's or the inspector's) reaches the cmo3 as whole numbers in the same stacking,
 * on a generated lip outline that carries deform paths as well as on a plain mesh (issue #39), for a document that
 * holds them from before the tools refused fractions.
 */
@org.junit.jupiter.api.Tag("integration")
class FractionalDrawOrderScenario {
	@TempDir lateinit var temp: Path

	@Test fun fractionalOrdersExportAsWholeNumbersInTheSameStacking() = Studio.run(temp, checks = emptySet()) {
		importPsd(Characters.mouthPsd(temp), PipelineConfig(atlasSize = 256, generatePhysics = false, exportMoc3 = false, mouthOutlineEnabled = true))
		val lip = puppet.drawables.first { "_lip_" in it.id.raw && puppet.deformPaths.any { path -> path.drawableId == it.id } }.id.raw
		val face = puppet.drawables.first { it.id.raw != lip && puppet.drawables.none { other -> other.maskedBy.contains(it.id) } && "_lip_" !in it.id.raw }.id.raw
		// The tools refuse a fraction now; a document authored before still holds them.
		edit("slip the lip outline between orders", "rig_edit_structure", req("edits" to listOf(
			mapOf("action" to "static", "kind" to "mesh", "id" to lip, "draw_order" to 25.5),
			mapOf("action" to "static", "kind" to "mesh", "id" to face, "draw_order" to 5.5))))

		val cmo3 = export("cmo3").single { it.toString().endsWith(".cmo3") }
		val sources = Cmo3GraphIndex(Cmo3.read(Files.readAllBytes(cmo3)).root as CModelSource).drawableSources
		val written = sources.associate { source ->
			Cmo3Import.idStrOf(source.id)!! to Cmo3Import.elementsOf(source.keyforms).filterIsInstance<CArtMeshForm>().map { it.drawOrder }
		}
		expect("keyforms", written.values.all { it.isNotEmpty() }) { "meshes written without keyforms: ${written.filterValues { it.isEmpty() }.keys}" }
		val stacking = puppet.drawables.sortedBy { it.drawOrder }.map { it.id.raw }
		val exported = puppet.drawables.map { it.id.raw }.sortedBy { written.getValue(it).first() }
		expect("stacking", stacking == exported) { "the cmo3 stacks $exported, the editor $stacking (${written.mapValues { it.value.distinct() }})" }
	}
}

/** Generated orders leave room between neighbours; a document saved before keeps its consecutive numbering. */
@org.junit.jupiter.api.Tag("integration")
class DrawOrderSpacingScenario {
	@TempDir lateinit var temp: Path

	@Test fun aDocumentWithoutTheSettingKeepsConsecutiveOrders() {
		val legacy = io.github.psd2live.document.WorkspaceSettingsCodec.encode(PipelineConfig()).let { kotlinx.serialization.json.JsonObject(it - "drawOrderStep") }
		kotlin.test.assertEquals(1, io.github.psd2live.document.WorkspaceSettingsCodec.decode(legacy).drawOrderStep)
		kotlin.test.assertEquals(10, io.github.psd2live.document.WorkspaceSettingsCodec.decode(io.github.psd2live.document.WorkspaceSettingsCodec.encode(PipelineConfig())).drawOrderStep)
		kotlin.test.assertEquals(listOf(10, 10, 5, 2, 1), listOf(1, 100, 101, 400, 900).map { io.github.psd2live.core.RigBuilder.generatedOrderStep(10, it) })
	}
}
