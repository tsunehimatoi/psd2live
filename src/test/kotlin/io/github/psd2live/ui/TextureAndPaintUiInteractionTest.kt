package io.github.psd2live.ui

import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.TileTurn
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.ui.state.placeDraggedTile
import io.github.psd2live.ui.state.placeDraggedTiles
import io.github.psd2live.ui.views.MaterialThumbnails
import io.github.psd2live.ui.views.deformerDeleteRows
import io.github.psd2live.ui.views.lazyContentKey
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextureAndPaintUiInteractionTest {

	@Test
	fun placeDraggedTileClampsUsingRotatedBounds() {
		// 200x40 tile rotated 90 degrees about its center (100, 20) spans:
		// x in [80, 120] and y in [-80, 120] when origin is (0, 0).
		// On a 512x512 page, dragging to (0, 0) must clamp y >= 80 so top edge doesn't go negative,
		// and dragging to (512, 512) must clamp x <= 512 - 120 = 392 and y <= 512 - 120 = 392.
		val tile = WorkspaceAtlasTile(
			layerId = "ribbon",
			page = 0,
			x = 100,
			y = 100,
			width = 200,
			height = 40,
			scaleX = 1f,
			scaleY = 1f,
			density = 1f,
			locked = false,
			pinned = false,
			rotation = 90f,
		)

		val topLeftDraft = placeDraggedTile(tile, -200f, -200f, 512, 512) { _, _ -> false }
		val tlBox = TileTurn.bounds(topLeftDraft.x.toFloat(), topLeftDraft.y.toFloat(), 200f, 40f, 90f)
		assertTrue(tlBox[0] >= -0.5f, "Rotated minX must stay inside page: ${tlBox[0]}")
		assertTrue(tlBox[1] >= -0.5f, "Rotated minY must stay inside page: ${tlBox[1]}")

		val bottomRightDraft = placeDraggedTile(tile, 900f, 900f, 512, 512) { _, _ -> false }
		val brBox = TileTurn.bounds(bottomRightDraft.x.toFloat(), bottomRightDraft.y.toFloat(), 200f, 40f, 90f)
		assertTrue(brBox[2] <= 512.5f, "Rotated maxX must stay inside page: ${brBox[2]}")
		assertTrue(brBox[3] <= 512.5f, "Rotated maxY must stay inside page: ${brBox[3]}")
	}

	@Test
	fun placeDraggedTilesMovesMultiSelectionTogetherWithinBounds() {
		val a = WorkspaceAtlasTile("a", 0, 50, 50, 60, 40, 1f, 1f, 1f, locked = false, pinned = false)
		val b = WorkspaceAtlasTile("b", 0, 150, 120, 80, 60, 1f, 1f, 1f, locked = false, pinned = false)
		val draft = placeDraggedTiles(a, listOf(a, b), dx = 30f, dy = -20f, pageWidth = 512, pageHeight = 512) { false }
		assertEquals(setOf("a", "b"), draft.placements.keys)
		assertEquals(80 to 30, draft.placements["a"])
		assertEquals(180 to 100, draft.placements["b"])

		// Pushing far right must stop the whole group together when tile b hits the right edge (512 - 80 = 432 -> dx = 282).
		val clamped = placeDraggedTiles(a, listOf(a, b), dx = 1000f, dy = 0f, pageWidth = 512, pageHeight = 512) { false }
		assertEquals(50 + 282 to 50, clamped.placements["a"])
		assertEquals(432 to 120, clamped.placements["b"])
	}

	@Test
	fun materialThumbnailsLazyKeyNeverDecodesPngAndBoundsLru() {
		MaterialThumbnails.clear()
		val rgba = ByteArray(4 * 4 * 4) { 255.toByte() }
		val png = PngCodec.write(RasterImage(4, 4, rgba))
		val decodeCount = AtomicInteger(0)
		val lazyPixels = EncodedPngPixelData(png, decoder = {
			decodeCount.incrementAndGet()
			val d = PngCodec.read(it)
			LayerRaster(d.width, d.height, d.rgba)
		})
		val lazyAsset = ImageAsset(
			id = AssetId("lazy-cmo3"),
			name = "page0",
			folderId = null,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.CMO3_LAYER,
			pixels = lazyPixels,
		)

		// Computing cache key & checking cached thumbnail on EDT must NOT decode PNG bytes!
		val key = lazyAsset.pixels.lazyContentKey()
		assertTrue(key.isNotEmpty())
		assertNull(MaterialThumbnails.cached(lazyAsset, 64))
		assertEquals(0, decodeCount.get(), "Lazy PNG must not decode on cache lookup")
		assertFalse(lazyPixels.hasDecodedRaster)

		// Distinct assets with different pixel contents produce distinct keys and respect MAX_ENTRIES LRU bound.
		for (i in 0 until MaterialThumbnails.MAX_ENTRIES + 20) {
			val bytes = ByteArray(2 * 2 * 4)
			bytes[0] = (i and 0xFF).toByte()
			bytes[1] = ((i ushr 8) and 0xFF).toByte()
			bytes[3] = 255.toByte()
			val asset = ImageAsset(
				id = AssetId("asset-$i"),
				name = "a-$i",
				folderId = null,
				kind = AssetKind.BITMAP,
				origin = AssetOrigin.USER_IMPORT,
				pixels = DirectRasterPixelData(LayerRaster(2, 2, bytes)),
			)
			MaterialThumbnails.make(asset, 64)
		}
		assertTrue(MaterialThumbnails.size() <= MaterialThumbnails.MAX_ENTRIES)
		MaterialThumbnails.clear()
		assertEquals(0, MaterialThumbnails.size())
	}

	@Test
	fun deformerDeleteRowsExposeUnwrapAndSubtreeModesWhenChildrenExist() {
		val leaf = deformerDeleteRows(listOf("d1"), "d1", hasChildren = false)
		assertEquals(1, leaf.size)
		assertFalse(leaf.single().deleteSubtree)

		val parent = deformerDeleteRows(listOf("d1"), "d1", hasChildren = true)
		assertEquals(2, parent.size)
		assertFalse(parent[0].deleteSubtree)
		assertEquals("canvas.hierarchy.deleteDeformerOnly", parent[0].labelKey)
		assertTrue(parent[1].deleteSubtree)
		assertEquals("canvas.hierarchy.deleteDeformerSubtree", parent[1].labelKey)

		val chain = deformerDeleteRows(listOf("d1", "d2"), "d2", hasChildren = true)
		assertEquals(3, chain.size)
		assertTrue(chain.any { it.deleteSubtree && it.idsInnermostFirst == listOf("d2") })
	}
}
