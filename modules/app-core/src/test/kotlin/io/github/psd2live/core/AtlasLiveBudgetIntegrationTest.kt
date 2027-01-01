/**
 * End-to-end integration tests for AtlasPackConfig controls in the unified AtlasEngine pipeline.
 */
package io.github.psd2live.core

import io.github.psd2live.application.atlas.atlasBudgetNotices
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Live production end-to-end tests verifying that ALL 5 [AtlasPackConfig] controls genuinely execute inside
 * [AtlasEngine.packClassifiedLayers] through the single unified [AtlasEngine] kernel.
 */
class AtlasLiveBudgetIntegrationTest {
	@Test
	fun liveBleedEdgeColorsExtrudesTransparentSafetyRingAndPreservesAuthoredZeroAlphaRgb() {
		// 16x16 bright magenta square; pixel (0,0) explicitly carries alpha=0 with authored RGB (0x11, 0x22, 0x33).
		val w = 16
		val h = 16
		val rgba = ByteArray(w * h * 4)
		for (y in 0 until h) {
			for (x in 0 until w) {
				val o = (y * w + x) * 4
				if (x == 0 && y == 0) {
					rgba[o] = 0x11.toByte()
					rgba[o + 1] = 0x22.toByte()
					rgba[o + 2] = 0x33.toByte()
					rgba[o + 3] = 0
				} else {
					rgba[o] = 220.toByte()
					rgba[o + 1] = 40.toByte()
					rgba[o + 2] = 180.toByte()
					rgba[o + 3] = 255.toByte()
				}
			}
		}
		val layer = makeLayer("bleed_tile", w, h, rgba)

		val noBleed = AtlasEngine.packClassifiedLayers(
			layers = listOf(layer),
			config = AtlasPackConfig(pageSize = 256, maxPages = 1, safetyMarginPx = 3, bleedEdgeColors = false, compressUniformRegions = false),
		)
		val withBleed = AtlasEngine.packClassifiedLayers(
			layers = listOf(layer),
			config = AtlasPackConfig(pageSize = 256, maxPages = 1, safetyMarginPx = 3, bleedEdgeColors = true, compressUniformRegions = false),
		)

		val pOff = noBleed.placementByLayerId.getValue("bleed_tile")
		val pOn = withBleed.placementByLayerId.getValue("bleed_tile")
		val imgOff = noBleed.pages.single().image
		val imgOn = withBleed.pages.single().image
		// Outside pixel at (p.x + p.width, p.y + 8) is in the 3px safety ring right of the tile.
		assertEquals(0, imgOff.getRGB(pOff.x + pOff.width, pOff.y + 8), "bleedEdgeColors=false must leave transparent safety ring zeroed")
		val bled1 = imgOn.getRGB(pOn.x + pOn.width, pOn.y + 8)
		val bled3 = imgOn.getRGB(pOn.x + pOn.width + 2, pOn.y + 8)
		assertEquals(0, bled1 ushr 24, "Bleed must keep alpha == 0")
		assertEquals((220 shl 16) or (40 shl 8) or 180, bled1 and 0x00FFFFFF, "Ring 1 must extrude edge RGB")
		assertEquals((220 shl 16) or (40 shl 8) or 180, bled3 and 0x00FFFFFF, "Ring 3 must extrude edge RGB")
		assertEquals(0, imgOn.getRGB(pOn.x + pOn.width + 3, pOn.y + 8), "Pixels beyond safetyMarginPx=3 must remain untouched")
		assertEquals(0x00112233, imgOff.getRGB(pOff.x, pOff.y), "bleedEdgeColors=false must preserve authored non-zero RGB at alpha=0")
		assertEquals(0, imgOn.getRGB(pOn.x, pOn.y) ushr 24, "bleedEdgeColors=true must keep alpha == 0 on transparent corners")
	}

	@Test
	fun liveRotationModesNoneOrthogonal90AndFreeAngleOperateInPackAndArrange() {
		// 1. Mixed wide/tall strips that cannot fit upright on one 256x256 page at fit=1, but DO fit with ORTHOGONAL_90!
		val strips = listOf(
			makeLayer("tall_left", 60, 230, patternedRgba(60, 230, 1)),
			makeLayer("wide_a", 210, 50, patternedRgba(210, 50, 2)),
			makeLayer("wide_b", 210, 50, patternedRgba(210, 50, 3)),
		)
		val noneConfig = AtlasPackConfig(
			pageSize = 256,
			maxPages = 4,
			safetyMarginPx = 2,
			rotationMode = AtlasRotationMode.NONE,
			compressUniformRegions = false,
			allowHollowNesting = false,
		)
		val orthoConfig = noneConfig.copy(rotationMode = AtlasRotationMode.ORTHOGONAL_90)
		val noneAtlas = AtlasEngine.packClassifiedLayers(strips, noneConfig)
		val orthoAtlas = AtlasEngine.packClassifiedLayers(strips, orthoConfig)

		assertTrue(noneAtlas.placementByLayerId.values.all { it.rotation == 0f }, "NONE must keep every tile at 0°")
		assertTrue(noneAtlas.pages.size >= 2, "Strips cannot fit upright on 1 page of 256x256 (got ${noneAtlas.pages.size})")
		assertEquals(1, orthoAtlas.pages.size, "ORTHOGONAL_90 must pack all 3 strips onto 1 page of 256x256")
		val rotated = orthoAtlas.placementByLayerId.values.filter { it.rotation != 0f }
		assertTrue(rotated.isNotEmpty(), "ORTHOGONAL_90 must rotate at least one strip to fit")
		assertTrue(rotated.all { abs(it.rotation) == 90f }, "ORTHOGONAL_90 must only emit ±90° turns")

		// Verify MANUAL mode also preserves rotation and non-negative coordinates.
		val arranged = AtlasEngine.packClassifiedLayers(strips, orthoConfig, mode = AtlasMode.MANUAL)
		assertTrue(arranged.placementByLayerId.values.any { abs(it.rotation) == 90f }, "MANUAL mode must preserve 90° rotation")
		assertTrue(arranged.placementByLayerId.values.all { it.x >= 0 && it.y >= 0 }, "All arranged coordinates must stay non-negative")

		// 2. FREE_ANGLE on a 45° diagonal ribbon ArtMesh rotates to its OBB angle!
		val diagAid = io.github.psd2live.document.asset.AssetId("diag")
		val diagPool = io.github.psd2live.document.asset.AssetPool(
			assets = listOf(
				io.github.psd2live.document.asset.ImageAsset(
					id = diagAid,
					name = "diag",
					folderId = null,
					kind = io.github.psd2live.document.asset.AssetKind.BITMAP,
					origin = io.github.psd2live.document.asset.AssetOrigin.PSD_LAYER,
					pixels = io.github.psd2live.document.asset.DirectRasterPixelData(LayerRaster(200, 200, diagonalRibbonRgba(200, 14f))),
				),
			),
		)
		val pad = 14f * 1.42f
		val diagPts = floatArrayOf(pad, 0f, 200f, 200f - pad, 200f - pad, 200f, 0f, pad)
		val diagMesh = io.github.psd2live.document.scene.ArtMeshNode(
			id = "diag",
			name = "diag",
			assetId = diagAid,
			layerId = "diag",
			restPositions = diagPts,
			assetUvs = diagPts.copyOf(),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val freeConfig = AtlasPackConfig(
			pageSize = 512,
			maxPages = 1,
			safetyMarginPx = 2,
			rotationMode = AtlasRotationMode.FREE_ANGLE,
			compressUniformRegions = false,
			allowHollowNesting = false,
		)
		val freeOut = AtlasEngine.solveAndBake(diagPool, listOf(diagMesh), freeConfig, AtlasMode.AUTO)
		val diagPlacement = freeOut.plan.placementForMesh("diag")!!
		assertTrue(
			diagPlacement.rotationDeg != 0f && abs(diagPlacement.rotationDeg) != 90f,
			"FREE_ANGLE must choose a non-orthogonal OBB angle for a 45° ribbon, got ${diagPlacement.rotationDeg}",
		)
		assertTrue(
			diagPlacement.x >= 0 && diagPlacement.y >= 0 &&
				diagPlacement.x + diagPlacement.width <= 512 &&
				diagPlacement.y + diagPlacement.height <= 512,
		)
	}

	@Test
	fun liveAllowHollowNestingControlsInteriorCavityNestingInPackAndArrange() {
		// 200x200 hollow O-ring ArtMesh (24px wall -> 152x152 inner cavity) + 64x64 inner patterned square on a 256x256 page!
		// 200 + 64 = 264 > 256 horizontally and vertically, so nesting inside the cavity is the ONLY way to fit on 1 page!
		val ringAid = io.github.psd2live.document.asset.AssetId("ring")
		val innerAid = io.github.psd2live.document.asset.AssetId("inner")
		val pool = io.github.psd2live.document.asset.AssetPool(
			assets = listOf(
				io.github.psd2live.document.asset.ImageAsset(
					id = ringAid, name = "ring", folderId = null,
					kind = io.github.psd2live.document.asset.AssetKind.BITMAP,
					origin = io.github.psd2live.document.asset.AssetOrigin.PSD_LAYER,
					pixels = io.github.psd2live.document.asset.DirectRasterPixelData(LayerRaster(200, 200, hollowRingRgba(200, 24))),
				),
				io.github.psd2live.document.asset.ImageAsset(
					id = innerAid, name = "inner", folderId = null,
					kind = io.github.psd2live.document.asset.AssetKind.BITMAP,
					origin = io.github.psd2live.document.asset.AssetOrigin.PSD_LAYER,
					pixels = io.github.psd2live.document.asset.DirectRasterPixelData(LayerRaster(64, 64, patternedRgba(64, 64, 9))),
				),
			),
		)
		val s = 200f; val b = 24f; val sb = s - b
		val ringPts = floatArrayOf(0f, 0f, s, 0f, s, s, 0f, s, b, b, sb, b, sb, sb, b, sb)
		val ringIdx = intArrayOf(0, 1, 5, 0, 5, 4, 1, 2, 6, 1, 6, 5, 2, 3, 7, 2, 7, 6, 3, 0, 4, 3, 4, 7)
		val ringMesh = io.github.psd2live.document.scene.ArtMeshNode(
			id = "ring", name = "ring", assetId = ringAid, layerId = "ring",
			restPositions = ringPts, assetUvs = ringPts.copyOf(), indices = ringIdx,
		)
		val innerPts = floatArrayOf(0f, 0f, 64f, 0f, 64f, 64f, 0f, 64f)
		val innerMesh = io.github.psd2live.document.scene.ArtMeshNode(
			id = "inner", name = "inner", assetId = innerAid, layerId = "inner",
			restPositions = innerPts, assetUvs = innerPts.copyOf(), indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)

		val noHollowConfig = AtlasPackConfig(
			pageSize = 256,
			maxPages = 4,
			safetyMarginPx = 2,
			rotationMode = AtlasRotationMode.NONE,
			compressUniformRegions = false,
			allowHollowNesting = false,
		)
		val hollowConfig = noHollowConfig.copy(allowHollowNesting = true)

		val withoutHollow = AtlasEngine.solveAndBake(pool, listOf(ringMesh, innerMesh), noHollowConfig, AtlasMode.AUTO)
		val withHollow = AtlasEngine.solveAndBake(pool, listOf(ringMesh, innerMesh), hollowConfig, AtlasMode.AUTO)

		assertTrue(withoutHollow.plan.placements.size == 2, "allowHollowNesting=false must still pack both islands cleanly")
		assertEquals(1, withHollow.pages.size, "allowHollowNesting=true must nest inner inside ring on 1 page")
		assertEquals(1f, withHollow.plan.fit, 0f, "allowHollowNesting=true must fit at full 1.0 scale on 1 page")

		val rp = withHollow.plan.placementForMesh("ring")!!
		val ip = withHollow.plan.placementForMesh("inner")!!
		assertEquals(0, rp.page)
		assertEquals(0, ip.page)
		assertTrue(
			ip.x >= rp.x + 24 && ip.y >= rp.y + 24 && ip.x + ip.width <= rp.x + rp.width - 24 && ip.y + ip.height <= rp.y + rp.height - 24,
			"Inner tile ($ip) must sit cleanly inside hollow cavity of ring ($rp)",
		)
		// Verify both ring wall pixels AND nested inner tile pixels survived masked compositing without clobbering!
		val bakedPage = withHollow.pages.single()
		val pageImg = PreviewRenderer.rasterImage(bakedPage.width, bakedPage.height, bakedPage.rgba)
		assertNotEquals(0, pageImg.getRGB(rp.x + 10, rp.y + 10) ushr 24, "Ring outer wall must remain opaque")
		assertNotEquals(0, pageImg.getRGB(ip.x + 10, ip.y + 10) ushr 24, "Nested inner tile must remain opaque")
	}

	@Test
	fun liveCompressUniformRegionsCollapsesSolidLayerAndAutoUncollapsesWhenPainted() {
		val solidRgba = ByteArray(128 * 128 * 4)
		for (i in 0 until 128 * 128) {
			val o = i * 4
			solidRgba[o] = 40
			solidRgba[o + 1] = 180.toByte()
			solidRgba[o + 2] = 220.toByte()
			solidRgba[o + 3] = 255.toByte()
		}
		val solidLayer = makeLayer("solid_bg", 128, 128, solidRgba)

		val uncompressedConfig = AtlasPackConfig(pageSize = 512, maxPages = 1, safetyMarginPx = 2, compressUniformRegions = false)
		val compressedConfig = uncompressedConfig.copy(compressUniformRegions = true)

		val rawAtlas = AtlasEngine.packClassifiedLayers(listOf(solidLayer), uncompressedConfig)
		val rawTile = rawAtlas.placementByLayerId.getValue("solid_bg")
		assertEquals(128 to 128, rawTile.width to rawTile.height)
		assertTrue(rawAtlas.collapsedLayerIds.isEmpty())

		val collapsedAtlas = AtlasEngine.packClassifiedLayers(listOf(solidLayer), compressedConfig)
		val collapsedTile = collapsedAtlas.placementByLayerId.getValue("solid_bg")
		assertEquals(5 to 5, collapsedTile.width to collapsedTile.height, "128x128 uniform layer must collapse to (1+2*2)^2 swatch")
		assertTrue("solid_bg" in collapsedAtlas.collapsedLayerIds)
		assertTrue(
			atlasBudgetNotices(collapsedAtlas, compressedConfig, emptyMap()).isEmpty(),
			"Intentionally collapsed solid swatch must not emit false density-shrink notices",
		)

		// Painting 1 contrasting pixel immediately uncollapses the layer back to full 128x128!
		val paintedRgba = solidRgba.copyOf().also {
			it[0] = 250.toByte(); it[1] = 10; it[2] = 10; it[3] = 255.toByte()
		}
		val paintedAtlas = AtlasEngine.packClassifiedLayers(listOf(makeLayer("solid_bg", 128, 128, paintedRgba)), compressedConfig)
		val paintedTile = paintedAtlas.placementByLayerId.getValue("solid_bg")
		assertEquals(128 to 128, paintedTile.width to paintedTile.height)
		assertTrue(paintedAtlas.collapsedLayerIds.isEmpty())
	}

	@Test
	fun liveShrinkTailPageShrinksLastPageToMinimalPowerOfTwo() {
		val small = makeLayer("small", 100, 100, patternedRgba(100, 100, 4))
		val fixedConfig = AtlasPackConfig(pageSize = 2048, maxPages = 1, safetyMarginPx = 2, shrinkTailPage = false, compressUniformRegions = false)
		val shrinkConfig = fixedConfig.copy(shrinkTailPage = true)

		val fixedAtlas = AtlasEngine.packClassifiedLayers(listOf(small), fixedConfig)
		val shrunkAtlas = AtlasEngine.packClassifiedLayers(listOf(small), shrinkConfig)

		assertEquals(2048, fixedAtlas.pages.single().width)
		assertEquals(2048, fixedAtlas.pages.single().height)
		assertEquals(256, shrunkAtlas.pages.single().width, "Tail page with 100x100 tile must shrink to 256px")
		assertEquals(256, shrunkAtlas.pages.single().height)
	}

	private fun makeLayer(id: String, width: Int, height: Int, rgba: ByteArray): ClassifiedLayer {
		var opaque = 0
		for (i in 0 until width * height) if ((rgba[i * 4 + 3].toInt() and 0xFF) > 0) opaque++
		val source = WorkspaceSourceLayer(
			id = LayerId(id),
			name = id,
			groupPath = "",
			kind = SourceLayerKind.Raster,
			visible = true,
			order = 0,
			bounds = LayerBounds(0, 0, width, height),
			opacity = 1f,
			clipped = false,
			blend = LayerBlend.Normal,
			channelMask = ChannelMask.ALL,
			raster = LayerRaster(width, height, rgba),
			sourceAssetId = null,
			sourceSpatialReferenceId = null,
			derived = false,
		)
		return ClassifiedLayer(
			source = source,
			semantic = LayerSemantic(SemanticTag.UNKNOWN, normalizedName = id, confidence = 1f, type = LayerType.PRESET),
			bounds = Bounds(0f, 0f, width.toFloat(), height.toFloat()),
			centroidX = width / 2f,
			centroidY = height / 2f,
			opaquePixels = opaque,
		)
	}

	private fun patternedRgba(w: Int, h: Int, seed: Int): ByteArray = ByteArray(w * h * 4).also { out ->
		for (y in 0 until h) {
			for (x in 0 until w) {
				val o = (y * w + x) * 4
				out[o] = ((x * 5 + seed * 37) and 0xFF).toByte()
				out[o + 1] = ((y * 7 + seed * 53) and 0xFF).toByte()
				out[o + 2] = (((x + y) * 3 + seed * 19) and 0xFF).toByte()
				out[o + 3] = 255.toByte()
			}
		}
	}

	private fun hollowRingRgba(size: Int, wall: Int): ByteArray = ByteArray(size * size * 4).also { out ->
		for (y in 0 until size) {
			for (x in 0 until size) {
				if (x < wall || x >= size - wall || y < wall || y >= size - wall) {
					val o = (y * size + x) * 4
					out[o] = ((40 + x) and 0xFF).toByte()
					out[o + 1] = ((80 + y) and 0xFF).toByte()
					out[o + 2] = 200.toByte()
					out[o + 3] = 255.toByte()
				}
			}
		}
	}

	private fun diagonalRibbonRgba(size: Int, halfWidth: Float): ByteArray = ByteArray(size * size * 4).also { out ->
		val margin = ceil(halfWidth * 1.6f).toInt()
		for (y in margin until size - margin) {
			for (x in margin until size - margin) {
				val dist = abs(x - y) / 1.4142135f
				if (dist <= halfWidth) {
					val o = (y * size + x) * 4
					out[o] = ((x * 3 + 30) and 0xFF).toByte()
					out[o + 1] = ((y * 3 + 60) and 0xFF).toByte()
					out[o + 2] = 180.toByte()
					out[o + 3] = 255.toByte()
				}
			}
		}
	}
}
