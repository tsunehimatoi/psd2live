/** Integration tests for material library import, organization, painting, linking/forking, SVG splitting, and PSD export. */
package io.github.psd2live.scenario

import io.github.psd2live.document.*
import io.github.psd2live.application.WorkspaceLayoutPreview
import io.github.psd2live.application.WorkspaceLayoutState
import io.github.psd2live.application.WorkspaceMaterialFiles
import io.github.psd2live.application.WorkspaceMaterialQueries
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.project.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.codec.psd.PsdReader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test

/**
 * The material library: files read into folders and items, organised, tagged, painted, linked/forked across layers,
 * SVG vector import/density/split, empty layout placement, saved/reopened, and exported back out as PSD.
 */
@org.junit.jupiter.api.Tag("integration")
class MaterialLibraryScenario {
	@TempDir lateinit var temp: Path

	private val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="40" height="20" viewBox="0 0 40 20"><rect x="2" y="2" width="36" height="16" fill="#c04080"/></svg>"""

	@Test fun materialsAreImportedOrganisedPaintedLinkedForkedAndExportedAsPsd() = Studio.run(temp, Characters.head(physics = false), setOf(Studio.Check.REPLAY)) {
		val files = Files.createDirectories(temp.resolve("files"))
		val psd = Characters.headPsd(files)
		val disc = Characters.disc(files, size = 24)
		val badge = files.resolve("badge.svg").also { Files.writeString(it, svg) }
		edit("import the files", "material_add", req("paths" to listOf(psd, disc, badge).map { it.toAbsolutePath().toString() }))
		val library = now.document.assets
		val headFolder = library.folders.single { it.name == "head" && it.parentId == null }
		expect("imported", library.assets.count { it.folderId == headFolder.id } == now.document.source.layers.size && headFolder.origin == psd.fileName.toString()) { "PSD folder mismatch" }
		val vector = library.assets.single { it.name == "badge" }
		expect("vector", vector.kind == io.github.psd2live.document.asset.AssetKind.VECTOR && vector.raster.width == 40 && vector.raster.height == 20) { "SVG read mismatch" }
		val hairItem = library.assets.single { it.folderId == headFolder.id && it.name == "hair" }
		expect("placement", hairItem.defaultPlacement != null) { "PSD layer lost placement" }

		edit("make props folder", "material_folder_create", req("name" to "props", "id" to "props"))
		val discItem = library.assets.single { it.name == "disc" }
		edit("move into props", "material_move", req("ids" to listOf(vector.id.raw, discItem.id.raw), "folder_id" to "props"))
		edit("tag props", "material_tag", req("ids" to listOf("props"), "add" to listOf("headwear", "装饰")))

		edit("place badge", "layer_place", req("material_id" to vector.id.raw, "rect" to mapOf("left" to 10, "top" to 4, "width" to 30, "height" to 15), "layer_id" to "badge"))
		val badgeLayer = now.document.source.layers.single { it.id.raw == "badge" }
		expect("placed", now.document.assetIdOfLayer("badge") == vector.id && "badge" in now.document.layout.generation.pendingLayerIds &&
			now.document.layerOverrides["badge"]?.tag == SemanticTag.HEADWEAR && now.document.layout.layerTags["badge"] == setOf("装饰")) { "placed badge state mismatch" }
		refused("a material in use cannot be deleted", "material_delete", req("ids" to listOf("props")))

		edit("sharpen vector", "material_set_resolution", req("id" to vector.id.raw, "width" to 80, "height" to 40))
		expect("resolution", now.document.source.layers.single { it.id.raw == "badge" }.let { it.raster.width == 80 && it.canvasRect() == badgeLayer.canvasRect() }) { "resolution mismatch" }

		// Replace with disc and place a second linked copy; painting propagates across both until forked.
		edit("replace badge with disc", "layer_replace_image", req("layer_id" to "badge", "material_id" to discItem.id.raw))
		edit("place second disc", "layer_place", req("material_id" to discItem.id.raw, "rect" to mapOf("left" to 34, "top" to 4, "width" to 24, "height" to 24), "layer_id" to "badge2"))
		fun pixels(id: String) = now.document.source.layers.single { it.id.raw == id }.raster
		fun discRaster() = now.document.assets.asset(discItem.id)!!.raster
		edit("paint material", "material_paint", req("id" to discItem.id.raw, "mode" to "brush",
			"points" to listOf(listOf(2, 12), listOf(22, 12)), "radius" to 2, "color" to listOf(255, 0, 0, 255)))
		expect("linked paint", !discRaster().rgba.contentEquals(discItem.raster.rgba) &&
			pixels("badge").rgba.contentEquals(discRaster().rgba) && pixels("badge2").rgba.contentEquals(discRaster().rgba)) { "linked paint did not propagate" }
		edit("adjust material", "material_adjust", req("id" to discItem.id.raw, "flip" to "horizontal", "hue" to 20))
		expect("adjusted", pixels("badge").rgba.contentEquals(discRaster().rgba)) { "adjustment did not reach layer" }

		// Direct material_set_pixels via inline RGBA (zero staging buffer).
		val updatedRgba = discRaster().rgba.copyOf().also { out ->
			out[0] = 0; out[1] = 0; out[2] = 255.toByte(); out[3] = 255.toByte()
		}
		edit("apply pixel replacement", "material_set_pixels", req(
			"id" to discItem.id.raw,
			"rgba_base64" to java.util.Base64.getEncoder().encodeToString(updatedRgba),
			"width" to discRaster().width,
			"height" to discRaster().height,
		))
		expect("set pixels", discRaster().rgba.contentEquals(updatedRgba)) { "material_set_pixels did not update raster" }

		// Forking decouples badge from badge2; painting vector rasterizes it.
		edit("fork badge", "material_fork", req("layer_ids" to listOf("badge")))
		val own = now.document.assetIdOfLayer("badge")!!
		expect("forked", own != discItem.id) { "fork did not create new material" }
		val beforeForkPaint = discRaster()
		edit("paint badge alone", "source_paint_brush", req("layer_id" to "badge", "points" to listOf(listOf(18, 10)), "radius" to 2, "color" to listOf(0, 255, 0, 255)))
		expect("decoupled", discRaster() === beforeForkPaint && pixels("badge2").rgba.contentEquals(beforeForkPaint.rgba) &&
			now.document.assets.asset(own)!!.raster.rgba.contentEquals(pixels("badge").rgba)) { "forked paint leaked to shared material" }
		edit("paint vector", "material_paint", req("id" to vector.id.raw, "mode" to "clear"))
		expect("rasterized", now.document.assets.asset(vector.id)?.kind == io.github.psd2live.document.asset.AssetKind.BITMAP) { "painted vector stayed VECTOR" }

		allow("REGENERATION_CONFLICT")
		edit("generate", "rig_generate", req())
		expect("generated", !WorkspaceLayoutPreview.isPendingMesh(mesh("badge"))) { "badge did not generate" }
		reopen()
		expect("reopened", now.document.assets.folder(headFolder.id)?.origin == headFolder.origin &&
			now.document.assetIdOfLayer("badge") == own && now.document.assetIdOfLayer("badge2") == discItem.id) { "reopened library mismatch" }

		val state = WorkspaceLayoutState(now.document.layout, now.document.source.layers, emptySet(),
			now.document.source.widthPx, now.document.source.heightPx, now.document.assets, now.document.layerAssetIds())
		val (bytes, count) = WorkspaceMaterialQueries.psd(state, headFolder.id)
		val back = PsdReader.read(bytes)
		expect("exported psd", count == back.layers.size && back.layers.map { it.name }.toSet() == Characters.head(physics = false).source.layers.map { it.id.raw }.toSet()) {
			"exported PSD layers: ${back.layers.map { it.name }}" }
		expect("exported bounds", back.layers.single { it.name == "hair" }.bounds ==
			io.github.psd2live.application.WorkspaceMaterialEdits.enclosing(requireNotNull(hairItem.defaultPlacement))) { "exported layer moved" }
	}

	@Test fun vectorImportDensitySplitAndEmptyLayoutPlacementSurviveUndoAndReopen() = Studio.run(temp,
		WorkspaceDocument(WorkspaceSourceArt(128, 128, emptyList(), emptyList()), emptyMap(), emptyMap(), emptyMap(),
			RigEditOverlay.Empty, Characters.head(physics = false).settings, layout = WorkspaceLayout(generation = WorkspaceGeneration.NotGenerated)),
		setOf(Studio.Check.REPLAY)) {
		expect("empty", puppet.drawables.isEmpty()) { "an empty project shows meshes" }
		val files = Files.createDirectories(temp.resolve("svg_files"))
		// Place PSD folder centered on a larger canvas, then generate.
		val headPsdPath = Characters.headPsd(files)
		val psdEntries = WorkspaceMaterialFiles.read(listOf(headPsdPath))
		edit("import head psd", "material_add", req("paths" to listOf(headPsdPath.toAbsolutePath().toString())))
		val folder = now.document.assets.folders.single()
		edit("place whole head", "layer_place", req("material_id" to folder.id))
		expect("placed", now.document.source.layers.size == psdEntries.size && puppet.drawables.size == psdEntries.size) { "placed counts off" }
		val hairItem = now.document.assets.assets.single { it.name == "hair" }
		val hairRect = now.document.source.layers.single { now.document.assetIdOfLayer(it.id.raw) == hairItem.id }.canvasRect()
		val from = requireNotNull(hairItem.defaultPlacement)
		expect("centred", hairRect.left == from.left + 32f && hairRect.top == from.top + 32f && hairRect.width == from.width) { "PSD not centred: $from -> $hairRect" }
		edit("generate", "rig_generate", req())
		expect("generated", puppet.deformers.isNotEmpty()) { "placed head did not generate" }

		// SVG import -> 4x density -> replace with composite SVG -> split into aligned VECTOR layers -> undo/redo/reopen.
		val singlePath = files.resolve("ribbon.svg").also {
			Files.writeString(it, """<svg xmlns="http://www.w3.org/2000/svg" width="30" height="20" viewBox="0 0 30 20"><rect x="2" y="2" width="26" height="16" fill="#3399ff"/></svg>""")
		}
		val compositePath = files.resolve("composite.svg").also {
			Files.writeString(it, """
				<svg xmlns="http://www.w3.org/2000/svg" width="80" height="80" viewBox="0 0 80 80">
				  <g id="part_a"><rect x="4" y="4" width="24" height="24" fill="#cc4466"/></g>
				  <g id="part_b"><circle cx="60" cy="60" r="12" fill="#44aa88"/></g>
				</svg>
			""".trimIndent())
		}
		step("import svg as layer") {
			io.github.psd2live.application.WorkspaceImageLayerCommands(runtime).importImages(
				now.projectId, now.state, listOf(singlePath), io.github.psd2live.application.ImageLayerInsertion(), "import svg", MutationAuthor.USER)
		}
		val importedLayer = now.document.source.layers.single { it.name == "ribbon" }
		val importedMatId = requireNotNull(now.document.assetIdOfLayer(importedLayer.id.raw)).raw
		expect("imported svg", now.document.assets.asset(importedMatId)?.kind == io.github.psd2live.document.asset.AssetKind.VECTOR) { "not VECTOR" }
		edit("set svg density 4x", "material_set_resolution", req("id" to importedMatId, "density" to 4.0))
		expect("density 4x", now.document.source.layers.single { it.id == importedLayer.id }.let { it.raster.width == 120 && it.raster.height == 80 }) { "density failed" }
		step("replace with composite svg") {
			io.github.psd2live.application.atlas.WorkspaceTextureCommands(runtime).execute(now.projectId, now.state,
				io.github.psd2live.application.atlas.WorkspaceTextureEdit.ReplaceImage(importedLayer.id.raw,
					io.github.psd2live.application.atlas.WorkspaceTextureImage.File(compositePath)), MutationAuthor.USER)
		}
		val compMatId = requireNotNull(now.document.assetIdOfLayer(importedLayer.id.raw)).raw
		val state = WorkspaceLayoutState(now.document.layout, now.document.source.layers, emptySet(), 128, 128,
			now.document.assets, now.document.layerAssetIds())
		expect("svg_parts", (WorkspaceMaterialQueries.get(state, compMatId)["svg_parts"] as? kotlinx.serialization.json.JsonArray)?.size == 2) { "missing svg_parts" }
		edit("split composite svg", "material_split_svg", req("layer_id" to importedLayer.id.raw, "mode" to "groups",
			"density" to 2.0, "place_layers" to true, "replace_source_layer" to true))
		expect("split created", now.document.source.layers.none { it.id == importedLayer.id } &&
			now.document.source.layers.filter { it.name == "part_a" || it.name == "part_b" }.let { ls ->
				ls.size == 2 && ls.all { now.document.assetOfLayer(it.id.raw)?.kind == io.github.psd2live.document.asset.AssetKind.VECTOR }
			}) { "SVG split failed" }
		undo()
		expect("undo split", now.document.source.layers.any { it.id == importedLayer.id }) { "undo did not restore SVG layer" }
		redo()
		reopen()
		expect("reopen split", now.document.source.layers.filter { it.name == "part_a" || it.name == "part_b" }.let { ls ->
			ls.size == 2 && ls.all { now.document.assetOfLayer(it.id.raw)?.svg != null }
		}) { "split SVG lost on reopen" }
	}
}
