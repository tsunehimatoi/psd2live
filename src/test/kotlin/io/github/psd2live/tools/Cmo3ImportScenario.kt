/**
 * Developer end-to-end scenario (`PSD2LIVE_TOOLS=1`) verifying cmo3 import, layer splitting,
 * material tinting, project reopen, and round-trip cmo3 export.
 */
package io.github.psd2live.tools
import io.github.psd2live.rig.model.RigIrMapper

import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.scenario.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test

/**
 * A model finished elsewhere comes in as a cmo3: it is imported, edited past a checkpoint interval, one of its layers
 * split and another's material recoloured, the project reopened, and exported back to cmo3. The import is never regenerated, edits replay on it, and the
 * cmo3 written reads back to what the editor shows.
 *
 * A development tool: it runs the whole pipeline end to end, too long for the suite (PSD2LIVE_TOOLS=1).
 */
class Cmo3ImportScenario {
	@TempDir lateinit var temp: Path

	@BeforeEach fun tools() = requireTools()

	@Test fun importEditSplitReopenAndExportBack() {
		val source = temp.resolve("made-elsewhere")
		Files.createDirectories(source)
		val cmo3 = Studio(source, emptySet()).use { studio -> studio.open(Characters.figure()); studio.export("cmo3").single { it.toString().endsWith(".cmo3") } }
		Studio.run(temp, checks = setOf(Studio.Check.REPLAY)) {
			importCmo3(cmo3)
			expect("in the library", now.document.source.layers.filter { it.raster.width > 0 && it.raster.height > 0 }.all { layer -> now.document.assetOfLayer(layer.id.raw)
				?.raster?.rgba?.contentEquals(layer.raster.rgba) == true }) { "an imported ArtMesh's image is not a material" }
			val layer = now.document.scene.meshes.first { it.id == "ArtMeshBackHair" }.layerId
				?: now.document.source.layers.first().id.raw
			repeat(10) { edit("axis $it", "parameter_create", req("parameter_id" to "P$it", "name" to "P$it")) }
			expect("imported", now.document.atlas.mode == AtlasMode.EXTERNAL) { "an imported model lost EXTERNAL atlas mode" }
			edit("split an imported layer", "source_split_polygon", req("layer_id" to layer, "names" to listOf("Left", "Right"),
				"polygon" to listOf(listOf(0, 0), listOf(210, 0), listOf(210, 420), listOf(0, 420))))
			// Not written back as it came: an imported layer's material can change its pixels, and the atlas follows.
			val face = now.document.source.layers.first { it.id.raw != layer &&
				now.document.assetIdOfLayer(it.id.raw) != null && it.raster.width > 0 }.id.raw
			val before = now.document.source.layers.single { it.id.raw == face }.raster
			edit("tint an imported layer's material", "material_adjust", req("id" to now.document.assetIdOfLayer(face)!!.raw, "hue" to 120))
			expect("repainted", !now.document.source.layers.single { it.id.raw == face }.raster.rgba.contentEquals(before.rgba)) {
				"the imported layer did not take its material's new pixels" }
			reopen()
			val written = export("cmo3").single { it.toString().endsWith(".cmo3") }
			val readBack = step("read the cmo3 back") { RigIrMapper.fromIr(Cmo3Import.fromModelSource(Cmo3.read(Files.readAllBytes(written)).root as CModelSource)) }
			exportMatchesEditor(this, readBack, "cmo3")
		}
	}
}
