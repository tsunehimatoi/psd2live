/**
 * Unit tests for atlas tile dragging/rotation clamping, snapshot deduplication,
 * lazy material thumbnail caching, and deformer deletion row options.
 */
package io.github.psd2live.ui

import io.github.psd2live.application.WorkspaceCapture
import io.github.psd2live.application.atlas.WorkspaceAtlasPlacements
import io.github.psd2live.application.atlas.WorkspaceAtlasTile
import io.github.psd2live.application.atlas.WorkspaceTextureView
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.render.ImageTexture
import io.github.psd2live.render.TextureQuad
import io.github.psd2live.ui.state.TextureSnapshot
import io.github.psd2live.ui.state.placeDraggedTile
import io.github.psd2live.ui.state.placeDraggedTiles
import io.github.psd2live.ui.views.MaterialThumbnails
import io.github.psd2live.ui.views.deformerDeleteRows
import io.github.psd2live.ui.views.lazyContentKey
import io.github.psd2live.ui.views.texture.AtlasOverlaySceneCache
import io.github.psd2live.ui.views.texture.AtlasSceneInput
import io.github.psd2live.ui.views.texture.TileFrame
import io.github.psd2live.ui.views.texture.turnedTile
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextureAndPaintUiInteractionTest {

	@Test
	fun placeDraggedTileClampsUsingPostRotationAabb() {
		// A 40x200 source tile rotated 90 degrees has post-rotation AABB width=200, height=40.
		// On a 512x512 page, dragging to top-left must land cleanly at (0, 0) without overflowing y < 0
		// or being pushed down, and dragging to bottom-right must clamp to (312, 472).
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
			sourceX = 0,
			sourceY = 0,
			sourceWidth = 40,
			sourceHeight = 200,
		)

		val topLeftDraft = placeDraggedTile(tile, -200f, -200f, 512, 512) { _, _ -> false }
		assertEquals(0, topLeftDraft.x)
		assertEquals(0, topLeftDraft.y)

		val bottomRightDraft = placeDraggedTile(tile, 900f, 900f, 512, 512) { _, _ -> false }
		assertEquals(312, bottomRightDraft.x)
		assertEquals(472, bottomRightDraft.y)

		// Post-rotation AABB at (0, 0) must not be flagged outside by WorkspaceAtlasPlacements.
		val placed = WorkspaceAtlasPlacements.Placed("ribbon", 0, 0, 0, 200, 40, 90f, 40, 200)
		assertFalse(WorkspaceAtlasPlacements.outside(placed, 512, 512, 1))
	}

	@Test
	fun rotatedTileFrameMatchesAtlasIslandPlacementAndNeverOverflowsPageTop() {
		val placement = AtlasIslandPlacement(
			islandId = "hair",
			assetId = AssetId("asset_hair"),
			meshIds = listOf("mesh_hair"),
			page = 0,
			x = 10,
			y = 0,
			width = 300,
			height = 120,
			sourceX = 20,
			sourceY = 15,
			sourceWidth = 120,
			sourceHeight = 300,
			scaleX = 1f,
			scaleY = 1f,
			rotationDeg = 90f,
		)
		val tile = WorkspaceAtlasTile(
			layerId = "layer_hair",
			page = placement.page,
			x = placement.x,
			y = placement.y,
			width = placement.width,
			height = placement.height,
			scaleX = placement.scaleX,
			scaleY = placement.scaleY,
			density = 1f,
			locked = false,
			pinned = false,
			rotation = placement.rotationDeg,
			sourceX = placement.sourceX,
			sourceY = placement.sourceY,
			sourceWidth = placement.sourceWidth,
			sourceHeight = placement.sourceHeight,
		)

		val frame = TileFrame.of(tile)
		val corners = frame.corners()
		val expected = arrayOf(
			placement.assetPixelToPagePixel(20f, 15f),
			placement.assetPixelToPagePixel(140f, 15f),
			placement.assetPixelToPagePixel(140f, 315f),
			placement.assetPixelToPagePixel(20f, 315f),
		)
		for (k in 0..3) {
			assertTrue(abs(corners[k * 2] - expected[k][0]) < 1e-3f, "corner $k X mismatch: ${corners[k * 2]} vs ${expected[k][0]}")
			assertTrue(abs(corners[k * 2 + 1] - expected[k][1]) < 1e-3f, "corner $k Y mismatch: ${corners[k * 2 + 1]} vs ${expected[k][1]}")
			assertTrue(corners[k * 2] >= 10f - 1e-3f && corners[k * 2] <= 310f + 1e-3f)
			assertTrue(corners[k * 2 + 1] >= -1e-3f && corners[k * 2 + 1] <= 120f + 1e-3f)
		}
		assertTrue(frame.contains(160f, 60f))
		assertFalse(frame.contains(160f, -10f))

		// Turning 90° back to 0° must swap post-rotation AABB dimensions back to 120x300 around the same center.
		val upright = turnedTile(tile, frame.centre, 0f)
		assertEquals(120, upright.width)
		assertEquals(300, upright.height)
		assertEquals(0f, upright.rotation)
	}

	@Test
	fun atlasSnapshotDeduplicatesMeshAliasesAndSceneRendersBakedOrCroppedRotatedTiles() {
		fun patterned(w: Int, h: Int, seed: Int): LayerRaster {
			val rgba = ByteArray(w * h * 4)
			for (y in 0 until h) {
				for (x in 0 until w) {
					val o = (y * w + x) * 4
					rgba[o] = ((x * 5 + seed * 29 + 30) and 0xFF).toByte()
					rgba[o + 1] = ((y * 3 + seed * 17 + 60) and 0xFF).toByte()
					rgba[o + 2] = (((x + y) * 7 + seed * 41 + 90) and 0xFF).toByte()
					rgba[o + 3] = 255.toByte()
				}
			}
			return LayerRaster(w, h, rgba)
		}
		val aidA = AssetId("asset_a")
		val aidB = AssetId("asset_b")
		val pool = AssetPool(
			assets = listOf(
				ImageAsset(aidA, "Tall", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(patterned(80, 220, 1))),
				ImageAsset(aidB, "Small", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(patterned(60, 60, 2))),
			),
		)
		val records = listOf(
			SceneLayerRecord(LayerId("layer_a"), aidA, "Tall", order = 0, bounds = LayerBounds(0, 0, 80, 220)),
			SceneLayerRecord(LayerId("layer_b"), aidB, "Small", order = 1, bounds = LayerBounds(90, 0, 60, 60)),
		)
		// Mesh IDs differ from layer IDs (standard PSD scene) — atlas snapshot must count 2 tiles, never 4!
		val meshes = listOf(
			ArtMeshNode("mesh_a", "Tall", aidA, "layer_a", floatArrayOf(0f, 0f, 80f, 0f, 80f, 220f, 0f, 220f), floatArrayOf(10f, 10f, 70f, 10f, 70f, 210f, 10f, 210f), intArrayOf(0, 1, 2, 0, 2, 3)),
			ArtMeshNode("mesh_b", "Small", aidB, "layer_b", floatArrayOf(90f, 0f, 150f, 0f, 150f, 60f, 90f, 60f), floatArrayOf(0f, 0f, 60f, 0f, 60f, 60f, 0f, 60f), intArrayOf(0, 1, 2, 0, 2, 3)),
		)
		val config = AtlasPackConfig(pageSize = 512, maxPages = 1, safetyMarginPx = 2, rotationMode = AtlasRotationMode.ORTHOGONAL_90, compressUniformRegions = false)
		val doc = WorkspaceDocument(
			source = AssetBackedSourceArt(256, 256, pool, records),
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			assets = pool,
			scene = SceneState(canvasWidth = 256, canvasHeight = 256, layers = records, meshes = meshes),
			atlas = AtlasState(mode = AtlasMode.AUTO, config = config),
		)
		val (model, _) = PSD2LivePipeline().buildPreviewFromScene(pool, doc.scene, doc.atlas, config = PipelineConfig(atlas = doc.atlas))
		val capture = WorkspaceCapture(
			projectId = "proj-1",
			state = "s1",
			revision = "r1",
			historyHead = "h1",
			document = doc,
			model = model,
			auxiliary = JsonObject(emptyMap()),
			dirty = false,
			loadingIdentity = "id1",
		)
		val view = WorkspaceTextureView(capture)
		val snapshot = TextureSnapshot(view)

		assertEquals(2, snapshot.atlas.tiles.size, "Mesh ID aliases must not double-count tiles")
		assertEquals(2, snapshot.atlas.pages.single().tileCount, "Page tileCount must match canonical layer count")
		assertTrue(snapshot.matches(model.atlas), "TextureSnapshot.matches must remain true after deduplicating mesh aliases")
		val page0 = snapshot.atlas.pages.single()
		assertEquals(256, page0.width, "Small 2-tile scene must adaptively shrink from 512 to 256")
		val expectedOccupancy = snapshot.atlas.tiles.sumOf { it.width.toDouble() * it.height } / (page0.width.toDouble() * page0.height)
		assertTrue(abs(page0.occupancy - expectedOccupancy) < 1e-3, "Occupancy must match non-duplicated tile area (${page0.occupancy} vs $expectedOccupancy)")

		// Moving layer_a by 1px must not falsely collide with its own mesh_a alias.
		val tileA = snapshot.tilesByLayer.getValue("layer_a")
		val conflicts = view.conflicts(mapOf("layer_a" to tileA.copy(x = tileA.x + 1)))
		assertTrue(conflicts.single().overlaps.none { it == "mesh_a" }, "Must not self-collide with mesh alias")
		// On an adaptively shrunk 256x256 page under a 512px budget, moving/upscaling within 512px must not report outsidePage.
		val expandedMove = view.conflicts(mapOf("layer_a" to tileA.copy(x = 300, y = 300))).single()
		assertFalse(expandedMove.outsidePage, "Adaptive page check must allow valid placement within config.pageSize=512")
		assertTrue(expandedMove.overlaps.isEmpty(), "Adaptive placement at (300,300) must not overlap tiles at origin")
		assertFalse(snapshot.collides(tileA.copy(x = 300, y = 300), 300, 300, snapshot.tiles(0).filter { it.layerId != "layer_a" }))

		val cache = AtlasOverlaySceneCache()
		val viewport = CanvasViewport(1.0, 0.0, 0.0, 512f, 512f)
		val bakedImage = assertNotNull(snapshot.pageImage(0))
		// Unlifted static view uses the exact resident baked page image in one draw.
		val staticScene = cache.scene(
			AtlasSceneInput(
				snapshot = snapshot,
				tiles = snapshot.tiles(0),
				width = 512,
				height = 512,
				viewport = viewport,
				showPage = true,
				heatmap = false,
				meshes = null,
				selected = emptySet(),
				wireColor = 0,
				accentColor = 0,
				bakedPageImage = bakedImage,
				hasPendingTiles = false,
			),
		) { null }
		val staticQuad = assertNotNull(staticScene.overlay.items.singleOrNull() as? TextureQuad)
		assertTrue(staticQuad.texture is ImageTexture)

		// Lifted tile emits a cropped, accurately rotated TextureQuad staying strictly within page bounds.
		val liftedScene = cache.scene(
			AtlasSceneInput(
				snapshot = snapshot,
				tiles = snapshot.tiles(0),
				width = 512,
				height = 512,
				viewport = viewport,
				showPage = true,
				heatmap = false,
				meshes = null,
				selected = emptySet(),
				wireColor = 0,
				accentColor = 0,
				bakedPageImage = bakedImage,
				hasPendingTiles = false,
			),
		) { t -> if (t.layerId == "layer_a") TileFrame.of(t) else null }
		val quads = liftedScene.overlay.items.filterIsInstance<TextureQuad>()
		assertEquals(2, quads.size)
		val liftedQuad = quads.last()
		assertTrue(liftedQuad.u0 > 0f && liftedQuad.u1 < 1f && liftedQuad.v0 > 0f && liftedQuad.v1 < 1f, "Lifted tile must sample tight source crop UVs")
		val c = assertNotNull(liftedQuad.corners)
		for (k in 0..3) {
			val px = c[k * 2]
			val py = -c[k * 2 + 1]
			assertTrue(px >= tileA.x - 1e-3f && px <= tileA.x + tileA.width + 1e-3f, "Corner $k X=$px outside [${tileA.x}..${tileA.x + tileA.width}]")
			assertTrue(py >= tileA.y - 1e-3f && py <= tileA.y + tileA.height + 1e-3f, "Corner $k Y=$py outside [${tileA.y}..${tileA.y + tileA.height}]")
		}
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
