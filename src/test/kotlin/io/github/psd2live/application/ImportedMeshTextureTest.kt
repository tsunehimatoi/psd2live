/** Verifies that agents read and export the art of the meshes of an imported CMO3, which lies on shared atlas pages. */
package io.github.psd2live.application

import io.github.psd2live.codec.image.PngCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImportedMeshTextureTest : ImportedMeshStudio() {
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

	private fun JsonObject.rect(name: String) = getValue(name).jsonObject.let { rect -> listOf("left", "top", "width", "height").map { rect.getValue(it).jsonPrimitive.float } }
}
