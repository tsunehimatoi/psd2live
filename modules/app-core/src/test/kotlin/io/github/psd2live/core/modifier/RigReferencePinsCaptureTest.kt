/** Verifies capturing pinned reference grid layers as PNG resources in RigReferencePinsCapture. */
package io.github.psd2live.core.modifier

import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RigReferencePinsCaptureTest {
	private fun sampleArt(): SourceArt {
		val rgba = ByteArray(4 * 4 * 4) { i ->
			when (i % 4) {
				0 -> 220.toByte()
				1 -> 120.toByte()
				2 -> 80.toByte()
				else -> 255.toByte()
			}
		}
		val refLayer = object : SourceLayer {
			override val id = LayerId("refgrid_test_0_0")
			override val name = "Ref Yaw -30"
			override val groupPath = ""
			override val order = 0
			override val bounds = LayerBounds(10, 20, 100, 100)
			override val opacity = 1f
			override val clipped = false
			override val blend = LayerBlend.Normal
			override val raster = LayerRaster(4, 4, rgba)
		}
		return object : SourceArt {
			override val layers = listOf(refLayer)
			override val widthPx = 512
			override val heightPx = 512
		}
	}

	@Test
	fun capturesPinnedReferenceGridCellsAsPngResources() {
		val art = sampleArt()
		val pins = mapOf(
			"refgrid_test_0_0" to listOf(mapOf("ParamAngleX" to -30f, "ParamAngleY" to 15f)),
			"missing_layer" to listOf(mapOf("ParamAngleX" to 30f)),
		)
		val ctx = RigReferencePinsCapture.capture(art, pins)
		assertEquals("reference_pins/1", ctx.values.getValue("schema").jsonPrimitive.content)
		assertEquals(512f, ctx.values.getValue("canvas").jsonObject.getValue("width").jsonPrimitive.float)
		val arr = ctx.values.getValue("pins").jsonArray
		assertEquals(1, arr.size)
		val entry = arr[0].jsonObject
		assertEquals("refgrid_test_0_0", entry.getValue("id").jsonPrimitive.content)
		assertEquals(4, entry.getValue("width").jsonPrimitive.int)
		assertEquals(4, entry.getValue("height").jsonPrimitive.int)
		val resKey = entry.getValue("png").jsonPrimitive.content
		assertEquals("ref:refgrid_test_0_0", resKey)
		val res = ctx.resources[resKey]
		assertNotNull(res)
		val decoded = ImageIO.read(ByteArrayInputStream(res.read()))
		assertEquals(4, decoded.width)
		assertEquals(4, decoded.height)
		val pt = entry.getValue("points").jsonArray[0].jsonObject
		assertEquals(-30f, pt.getValue("ParamAngleX").jsonPrimitive.float)
		assertEquals(15f, pt.getValue("ParamAngleY").jsonPrimitive.float)
	}

	@Test
	fun emptyPinsProducesZeroResources() {
		val ctx = RigReferencePinsCapture.capture(sampleArt(), emptyMap())
		assertEquals("reference_pins/1", ctx.values.getValue("schema").jsonPrimitive.content)
		assertTrue(ctx.values.getValue("pins").jsonArray.isEmpty())
		assertTrue(ctx.resources.isEmpty())
	}
}
