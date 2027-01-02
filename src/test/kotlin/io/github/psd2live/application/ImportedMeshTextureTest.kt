/** Verifies that agents list, read and export the meshes of an imported CMO3, whose art lies on shared atlas pages. */
package io.github.psd2live.application

import io.github.psd2live.codec.image.PngCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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

	private suspend fun WorkspaceOperations.texture(id: String) = registry.invoke("layer_get_texture", buildJsonObject { put("layer_id", id) }, context).data

	private suspend fun WorkspaceOperations.inspect(request: JsonObjectBuilder.() -> Unit): List<JsonObject> =
		registry.invoke("workspace_inspect", buildJsonObject { request(); put("limit", 64) }, context).data.getValue("items").jsonArray.map { it.jsonObject }

	private fun JsonObject.rect(name: String) = getValue(name).jsonObject.let { rect -> listOf("left", "top", "width", "height").map { rect.getValue(it).jsonPrimitive.float } }

	private companion object {
		val MESHES = setOf("Over", "Back", "Face", "Mouth", "Hidden", "Fine", "Swatch", "Clear", "Wide", "Uneven")
	}
}
