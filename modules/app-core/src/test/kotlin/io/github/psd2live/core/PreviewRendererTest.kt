/**
 * Verifies PreviewRenderer layer flattening against full compositing, canvas cropping with
 * preserved opacity, empty/out-of-canvas handling, and cancellation support.
 */
package io.github.psd2live.core

import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PreviewRendererTest {
	private fun layer(name: String, bounds: LayerBounds, argb: Long, opacity: Float = 1f): WorkspaceSourceLayer {
		val pixel = byteArrayOf((argb shr 16).toByte(), (argb shr 8).toByte(), argb.toByte(), (argb shr 24).toByte())
		return WorkspaceSourceLayer(LayerId(name), name, "", SourceLayerKind.Raster, true, 0, bounds, opacity, false, LayerBlend.Normal,
			ChannelMask.ALL, LayerRaster(bounds.width, bounds.height, ByteArray(bounds.width * bounds.height * 4) { pixel[it % 4] }), null, null, false)
	}

	private val back = layer("back", LayerBounds(0, 0, 16, 12), 0xFF204060)
	private val blush = layer("blush", LayerBounds(4, 2, 6, 5), 0xFFFF0000, opacity = .2f)
	private val cape = layer("cape", LayerBounds(-5, 8, 9, 20), 0xFF00FF00)
	private val source = WorkspaceSourceArt(16, 12, listOf(back, blush, cape), emptyList())

	@Test fun flattensLayersAsTheCompositeDoes() {
		val whole = assertNotNull(PreviewRenderer.flatten(source, source.layers))
		assertEquals(listOf(0, 0, 16, 12), listOf(whole.left, whole.top, whole.image.width, whole.image.height))
		fun pixels(image: java.awt.image.BufferedImage) = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
		assertContentEquals(pixels(PreviewRenderer.composite(source)), pixels(whole.image))
	}

	@Test fun flattenedLayersCoverTheirPartOfTheCanvasAndKeepTheirOpacity() {
		val alone = assertNotNull(PreviewRenderer.flatten(source, listOf(blush)))
		assertEquals(listOf(4, 2, 6, 5), listOf(alone.left, alone.top, alone.image.width, alone.image.height))
		assertEquals(0x33FF0000, alone.image.getRGB(0, 0))

		// The cape hangs over the left and the bottom edge.
		val cropped = assertNotNull(PreviewRenderer.flatten(source, listOf(cape)))
		assertEquals(listOf(0, 8, 4, 4), listOf(cropped.left, cropped.top, cropped.image.width, cropped.image.height))
		assertEquals(0xFF00FF00.toInt(), cropped.image.getRGB(3, 3))
	}

	@Test fun flattensNothingOutsideTheCanvasAndStopsWhenCancelled() {
		assertNull(PreviewRenderer.flatten(source, emptyList()))
		assertNull(PreviewRenderer.flatten(source, listOf(layer("away", LayerBounds(40, 40, 4, 4), 0xFFFFFFFF))))
		var drawn = 0
		assertFailsWith<CancellationException> {
			PreviewRenderer.flatten(source, source.layers) { if (++drawn == 2) throw CancellationException() }
		}
		assertEquals(2, drawn)
	}
}
