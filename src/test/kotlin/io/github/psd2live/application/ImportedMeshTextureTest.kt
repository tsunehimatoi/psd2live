/** Verifies that agents list, read, export and paint the meshes of an imported CMO3, whose art lies on shared atlas pages. */
package io.github.psd2live.application

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.art.LayerRaster
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ImportedMeshTextureTest : ImportedMeshStudio() {
	@Test
	fun theLayerListHoldsTheMeshesOfAnImportedModel() = imported { at ->
		val rows = inspect { put("scope", "layers") }.associateBy { it.getValue("id").jsonPrimitive.content }
		assertEquals(emptySet(), MESHES - rows.keys, at)
		fun row(id: String) = rows.getValue(id)
		assertEquals(listOf(40f, 40f, 56f, 56f), row("Face").getValue("bounds").jsonArray.map { it.jsonPrimitive.float }, "$at: where it lies at rest")
		assertEquals("Face", row("Face").getValue("name").jsonPrimitive.content, at)
		assertEquals("unknown", row("Face").getValue("role").jsonPrimitive.content, at)
		assertEquals(setOf("Hidden"), MESHES.filterNotTo(HashSet()) { row(it).getValue("visible").jsonPrimitive.boolean }, at)
		assertTrue(MESHES.none { "mesh" in row(it) }, "$at: no mesh of them is generated from a layer")
		assertEquals(listOf("Face"), inspect { put("scope", "layers"); put("parent", "Head") }.map { it.getValue("id").jsonPrimitive.content }, "$at: under the deformer")

		val overview = registry.invoke("workspace_overview", buildJsonObject { put("limit", 64) }, context).data
		val listed = overview.getValue("layers").jsonObject.getValue("items").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
		assertEquals(emptySet(), MESHES - listed.toSet(), "$at: the overview")
	}

	@Test
	fun theTextureOfAnImportedMeshIsItsArt() = imported { at ->
		texture("Face").let { face ->
			assertEquals(listOf(40f, 40f, 16f, 16f), face.rect("canvas_rect"), at)
			assertEquals("Face", face.getValue("name").jsonPrimitive.content, at)
		}
		texture("Fine").let { fine ->
			assertEquals(listOf(8f, 40f, 16f, 16f), fine.rect("canvas_rect"), at)
			val raster = fine.getValue("raster").jsonObject
			assertEquals(32 to 32, raster.getValue("width").jsonPrimitive.int to raster.getValue("height").jsonPrimitive.int, at)
			assertEquals(2f, fine.getValue("native_density").jsonObject.getValue("x").jsonPrimitive.float, at)
		}
		assertEquals("Layer not found: Nobody", assertFailsWith<IllegalArgumentException>(at) { texture("Nobody") }.message)
	}

	@Test
	fun theArtOfAnImportedMeshIsExported() = onHosts { host, name ->
		suspend fun check(at: String) {
			val file = temp.resolve("Face $at.png".replace(",", ""))
			commit(host, "layer_export_png") { put("layer_id", "Face"); put("path", file.toString()) }
			val image = PngCodec.read(Files.readAllBytes(file))
			fun pixel(x: Int, y: Int) = List(4) { image.rgba[(y * image.width + x) * 4 + it].toInt() and 0xFF }
			assertEquals(listOf(16, 16), listOf(image.width, image.height), at)
			assertEquals(listOf(BLUE, YELLOW, CLEAR), listOf(pixel(3, 3), pixel(11, 2), pixel(14, 14)), at)
		}
		check("$name, right after the import")
		commit(host, "atlas_pack") { put("shape", "mesh") }
		check("$name, with its atlas packed")
		assertEquals("Source layer not found: Nobody", assertFailsWith<IllegalArgumentException> {
			commit(host, "layer_export_png") { put("layer_id", "Nobody"); put("path", temp.resolve("nobody.png").toString()) }
		}.message)
	}

	@Test
	fun aBucketFillsTheMeshAndNoneOfItsNeighbours() = painted { host, at ->
		val before = host.page()
		commit(host, "source_paint_bucket") { put("layer_id", "Over"); point(20, 16); color(ORANGE) }
		layer("Over").let { over ->
			for ((x, y) in listOf(16.1f to 8.1f, 23.9f to 8.1f, 20f to 16f, 16.1f to 23.9f, 23.9f to 23.9f)) over.shows(ORANGE, x, y, at)
		}
		val changed = before.changedIn(host.page())
		assertEquals(emptySet(), (64 until 80).flatMap { x -> (0 until 16).map { x to it } }.toSet() - changed, "$at: all of the mesh's own pixels")
		// The page goes on to the right and below; to the left another mesh shows its pixels up to the very edge.
		assertEquals(emptySet(), changed.filterTo(HashSet()) { (x, y) -> x !in 64..81 || y !in 0..17 }, "$at: nothing else")
	}

	@Test
	fun aBucketStopsAtAnotherColour() = painted { host, at ->
		commit(host, "source_paint_bucket") { put("layer_id", "Back"); point(12, 16); color(ORANGE) }
		layer("Back").let { back ->
			back.shows(ORANGE, 12f, 16f, at)
			back.shows(GREEN, 20f, 16f, at)
		}
		layer("Face").shows(BLUE, 40.2f, 40.2f, "$at: the mesh beside it on the page")
	}

	@Test
	fun aStrokeLandsWhereItIsDrawn() = painted { host, at ->
		commit(host, "source_paint_pencil") {
			put("layer_id", "Face"); putJsonArray("points") { add(buildPoint(40, 44)); add(buildPoint(60, 44)) }; put("radius", 1); color(ORANGE)
		}
		layer("Face").let { face ->
			face.shows(ORANGE, 44f, 44f, at)
			face.shows(ORANGE, 50f, 44f, at)
			face.shows(BLUE, 43f, 48f, "$at: below the stroke")
			face.shows(CLEAR, 55f, 44f, "$at: beside the triangle")
		}
		// It shows the whole patch of which the other mesh is a triangle, so the stroke ends in it where the triangle does.
		layer("Hidden").let { hidden ->
			hidden.shows(ORANGE, 44f, 12f, at)
			hidden.shows(YELLOW, 54.5f, 12f, "$at: a part of the page the painted mesh does not show")
		}
	}

	@Test
	fun aFineMeshIsPaintedAtItsOwnDensity() = painted { host, at ->
		// One column of the page: half a unit wide.
		commit(host, "source_paint_shape") {
			put("layer_id", "Fine"); put("shape", "rectangle"); put("from", buildPoint(12, 42)); put("to", buildPoint(12.5, 50)); put("filled", true); color(ORANGE)
		}
		layer("Fine").let { fine ->
			fine.shows(ORANGE, 12.25f, 46f, at)
			fine.shows(BLACK, 11.75f, 46f, at)
			fine.shows(BLACK, 12.75f, 46f, at)
			fine.shows(WHITE, 12.25f, 53f, at)
		}
	}

	@Test
	fun aMeshStretchedOverAFewPixelsIsFilled() = painted { host, at ->
		commit(host, "source_paint_bucket") { put("layer_id", "Swatch"); point(30, 59); put("tolerance", 255); color(BLUE) }
		for (x in listOf(20f, 30f, 40f)) layer("Swatch").shows(BLUE, x, 59.5f, at)
	}

	@Test
	fun aMeshIsFilledAndStroked() = painted { host, at ->
		commit(host, "layer_mesh_fill_stroke") {
			put("target", "mesh:Face"); put("fill_color", "#000000"); put("stroke_color", "#ff8000"); put("stroke_width", 2); put("smoothness", 0)
		}
		layer("Face").let { face ->
			face.shows(BLACK, 44f, 44f, at)
			face.shows(ORANGE, 40.5f, 46f, at)
			face.shows(CLEAR, 54f, 54f, "$at: beside the triangle")
		}
		layer("Back").shows(GREEN, 23.8f, 16f, "$at: the mesh beside it on the page")
	}

	@Test
	fun erasingAndClearingLeaveTheMesh() = painted { host, at ->
		commit(host, "source_paint_eraser") { put("layer_id", "Back"); putJsonArray("points") { add(buildPoint(12, 16)) }; put("radius", 2); put("hardness", 1) }
		layer("Back").let { back ->
			back.shows(CLEAR, 12f, 16f, at)
			back.shows(RED, 12f, 22f, at)
		}
		commit(host, "source_paint_clear") { put("layer_id", "Back") }
		layer("Back").shows(CLEAR, 20f, 20f, at)
		layer("Face").shows(BLUE, 40.2f, 40.2f, "$at: the mesh beside it on the page")
		assertTrue(host.runtime.capture().model.rig.puppet.drawables.any { it.id.raw == "Back" }, at)
	}

	@Test
	fun aMeshIsPaintedOnACanvasTooLargeToPaintAsAWhole() = onHeadless(canvas = 4200f) { host ->
		commit(host, "source_paint_bucket") { put("layer_id", "Over"); point(20, 16); color(ORANGE) }
		commit(host, "layer_mesh_fill_stroke") { put("target", "mesh:Back"); put("fill_color", "#000000"); put("stroke_enabled", false) }
		layer("Over").shows(ORANGE, 20f, 16f, "filled from a point")
		layer("Back").shows(BLACK, 16f, 16f, "filled as a whole")
	}

	@Test
	fun paintOutsideTheMeshChangesNothing() = painted { host, at ->
		val state = host.stateToken()
		commit(host, "source_paint_pencil") { put("layer_id", "Face"); putJsonArray("points") { add(buildPoint(20, 20)) }; put("radius", 2); color(ORANGE) }
		assertEquals(state, host.stateToken(), at)
	}

	@Test
	fun anImportedMeshIsNotRebuiltFromPaint() = onHeadless { host ->
		val failure = assertFailsWith<Throwable> {
			commit(host, "source_paint_bucket") { put("layer_id", "Over"); point(20, 16); color(ORANGE); put("rebuild_mesh", true) }
		}
		assertTrue("rebuild_mesh" in failure.message.orEmpty(), failure.message)
	}

	@Test
	fun paintIsUndoneAndSaved() = onHeadless { host ->
		commit(host, "source_paint_bucket") { put("layer_id", "Over"); point(20, 16); color(ORANGE) }
		commit(host, "history_undo") {}
		layer("Over").shows(MAGENTA, 20f, 16f, "undone")
		commit(host, "history_redo") {}
		layer("Over").shows(ORANGE, 20f, 16f, "done again")
		val file = temp.resolve("painted.psd2live")
		host.saveProjectAt(file)
		host.openProjectAt(file, discardUnsaved = true)
		layer("Over").shows(ORANGE, 20f, 16f, "opened again")
		layer("Back").shows(RED, 12f, 16f, "opened again")
	}

	/** Runs [check] on a fresh import and on one with its atlas packed. */
	private fun painted(check: suspend WorkspaceOperations.(WorkspaceHost<*>, String) -> Unit) {
		onHeadless { host -> check(host, "right after the import") }
		onHeadless { host ->
			commit(host, "atlas_pack") { put("shape", "mesh") }
			check(host, "with the atlas packed")
		}
	}

	private suspend fun WorkspaceOperations.texture(id: String) = registry.invoke("layer_get_texture", buildJsonObject { put("layer_id", id) }, context).data

	private suspend fun WorkspaceOperations.inspect(request: JsonObjectBuilder.() -> Unit): List<JsonObject> =
		registry.invoke("workspace_inspect", buildJsonObject { request(); put("limit", 64) }, context).data.getValue("items").jsonArray.map { it.jsonObject }

	private fun JsonObject.rect(name: String) = getValue(name).jsonObject.let { rect -> listOf("left", "top", "width", "height").map { rect.getValue(it).jsonPrimitive.float } }

	private fun JsonObjectBuilder.point(x: Int, y: Int) = put("point", buildPoint(x, y))
	private fun buildPoint(x: Number, y: Number) = buildJsonArray { add(x); add(y) }
	private fun JsonObjectBuilder.color(rgba: List<Int>) = putJsonArray("color") { rgba.forEach { add(it) } }

	/** The page as it came with the model and as paint changes it, whatever the atlas is made of by now. */
	private fun WorkspaceHost<*>.page(): LayerRaster = runtime.capture().document.assets.assets.single { it.width == PAGE && it.height == PAGE }.raster

	private fun LayerRaster.changedIn(other: LayerRaster): Set<Pair<Int, Int>> = (0 until width * height)
		.filter { pixel -> (0..3).any { rgba[pixel * 4 + it] != other.rgba[pixel * 4 + it] } }.mapTo(HashSet()) { it % width to it / width }

	private companion object {
		val MESHES = setOf("Over", "Back", "Face", "Mouth", "Hidden", "Fine", "Swatch", "Clear", "Wide", "Uneven")
	}
}
